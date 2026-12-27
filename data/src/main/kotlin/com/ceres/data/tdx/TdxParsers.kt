package com.ceres.data.tdx

import com.ceres.data.units.Units

/**
 * 响应体解析。每个函数对应 AxData 里同名 parser，字段顺序一字不差地照抄。
 *
 * 三条贯穿全文件的防御原则（也是 AxData 原版的做法）：
 * 1) 任何读取都先查剩余长度，不够就抛 [TdxProtocolException]，绝不越界读；
 * 2) 变长整数/紧凑浮点的单位换算集中在 scale()/avg 上，单位陷阱只在一处出现；
 * 3) 记录边界靠"下一条记录的 (market, code) 标记"定位，不依赖尾部长度，
 *    因为不同服务器/不同版本的尾部字段长度会变（这是实测踩过的坑）。
 */
internal object TdxParsers {

    /** 价格整数 → 元。TDX 的原始价按 10^decimal 缩放，个股=2、ETF/部分基金=3。 */

    fun scale(raw: Int, decimal: Int): Double = Units.tdxPrice(raw, decimal)

    /**
     * 批量快照（legacy 0x053E 五档 / explicit 0x054C 一档+指标）。
     *
     * 响应：u16 填充 + u16 count + count 条记录。
     * 记录头固定：market(u8) + code(6B ASCII) + active1(u16)，
     * 之后是 5 个 varint 价格增量，价格 = close_raw/10^decimal，
     * 昨收/开/高/低 = (close_raw + 对应增量)/10^decimal ——
     * 注意这些"增量"是相对**收盘价**的，不是相对昨收，算错就会把涨停价算成负数。
     */
    fun parseQuotes(
        payload: ByteArray,
        orders: List<TdxOrder>,
        decimals: IntArray,
        levels: Int,
        explicit: Boolean,
    ): List<TdxQuote> {
        val c = Cursor(payload)
        c.skip(2) // 头部填充，服务端未定义
        val count = c.u16()
        // 身份校验是硬性的：服务端对"它自己列表里没有的标的"**不报错**，而是回一条与请求毫无
        // 关系的记录（实测请求 1.113050 南银转债 → 回 1.600839 四川长虹、字段全 0）。

        // 规则：回条的 market+code 必须与请求项一一对应，错一条**整批判失败**（交给上层回落 HTTP），

        if (count != orders.size) {
            throw TdxProtocolException("tdx 快照回条数不符：req ${orders.size} 只，resp $count 条")
        }
        val out = ArrayList<TdxQuote>(count)
        for (i in 0 until count) {
            val start = c.pos
            val nextMarker = if (i + 1 < orders.size) orders[i + 1].marker else null
            val end = recordEnd(payload, start + 9, nextMarker)
            val decimal = decimals.getOrElse(i) { 2 }
            val q = parseQuoteRecord(payload, start, end, decimal, levels, explicit)
            val want = orders[i]
            if (q.market != want.market || q.code != want.code) {
                throw TdxProtocolException(
                    "tdx 回包与请求不符：req ${want.market}.${want.code} got ${q.market}.${q.code}",
                )
            }
            out.add(q)
            c.pos = end
        }
        return out
    }


    fun parseRefresh(payload: ByteArray, orders: List<TdxOrder>, decimals: IntArray): List<TdxQuoteDelta> {
        if (payload.isEmpty()) return emptyList()
        val plain = ByteArray(payload.size) { (payload[it].toInt() xor 0x93).toByte() }
        val count = TdxWire.leU16(plain, 0)
        if (count == 0) return emptyList()
        // 三道闸门（**2026-11-28 按 tdx 的子协议实测重写**，见 preview/build/tdx-delta-boundary.txt）。
        // 0x0547 与 0x053E 是同一类"按请求顺序回记录"的报文，服务端对我们不认识的标的同样会
        // **回别人的记录**，所以身份必须逐条比对，绝不按下标对齐。
        //
        // 与快照的关键区别：增量**只回**版本号比传入 cursor 新的那些票，已同步的票完全不出现在
        // payload 里（实测：req 6 只="3 只已同步+3 只版本更新"，resp 3 条；全批已同步时 resp 0 条）。
        // 所以条数门不能是"count == 请求数"—— 那会把一条**合法**的部分回包判死，而
        // `HybridRepository.deltaTry` 对 Err 的反应是清掉该批全部 cursor（:1473），
        // 结果就是开市后每轮都退化成 80 只全量，增量等于没有。
        //
        // 现在的规则：`count ≤ 请求数`，且回记录的身份必须构成请求序列的**递增子序列**
        // （§7 已实测回包顺序 == 请求顺序：位置 [2, 117, 233] 单调递增，缺席的 4 只完全不出现）。
        // 这样"少给几只"（合法、上层保持旧值）与"给错几只 / 串号 / 乱序"（非法、整批判死）被区分开。
        if (count > orders.size) {
            throw TdxProtocolException("tdx 增量回条数不符：req ${orders.size} 只，resp $count 条")
        }
        var pos = 2
        val out = ArrayList<TdxQuoteDelta>(count)
        // 上一条记录对上的请求下标：下一条只能更靠后（递增子序列），否则就是乱序或串号。
        var lastOrderIdx = -1
        for (i in 0 until count) {
            val start = pos
            // 回包记录头本身就是 (market, code)：先按身份在**请求序列里**定位它对的是哪一只。
            // 必须先定位、再算记录边界：`recordEnd` 的 `nextMarker` 是"下一条记录的头"，
            // 它对应的是**请求里紧跟在 idx 之后**的那只，不是"第 i+1 条记录"——
            // 跳票时两者不是同一只，拿 `orders[i+1]` 去扫会把记录边界拉长（2026-11-28 tdx 指出）。
            val gotMarket = plain[start].toInt() and 0xFF
            val gotCode = String(plain, start + 1, 6, Charsets.US_ASCII)
            var idx = -1
            for (k in (lastOrderIdx + 1) until orders.size) {
                if (orders[k].market == gotMarket && orders[k].code == gotCode) { idx = k; break }
            }
            if (idx < 0) {
                throw TdxProtocolException(
                    "tdx 增量回包与请求不符：get $gotMarket.$gotCode 不对应请求序列里的任何后续标的" +
                        "（req ${orders.size} 只，已对上 ${lastOrderIdx + 1} 只）",
                )
            }
            lastOrderIdx = idx
            // 记录边界 = "之后最近的一个**请求标的**的记录头"。
            // 不能只找 `orders[idx+1]` 的 marker：下一只没变化时它根本不在 payload 里（0x0547 只回变化项），
            // 那样会退化成"扫 market+6 位数字"的模糊匹配。这里在所有后续请求标的里取**最早出现**的那个。
            val nextStart = nearestMarker(plain, start + 9, orders, idx)
            val end = if (nextStart > start + 9) nextStart else recordEnd(plain, start + 9, null)
            val c = Cursor(plain, start)
            val decimal = decimals.getOrElse(idx) { 2 }
            c.skip(7) // market(1) + code(6)：已经在上面按身份读过了，这里只推进偏移
            c.skip(2) // active
            val closeRaw = c.varint()
            val preCloseDiff = c.varint()
            val openDiff = c.varint()
            val highDiff = c.varint()
            val lowDiff = c.varint()
            val cursorRaw = c.u32()
            c.varint() // status/reserved
            val totalHand = c.varint()
            val currentHand = c.varint()
            val amount = TdxWire.compactFloat(c.u32().toInt())
            val inside = c.varint()
            val outside = c.varint()
            c.varint() // 未使用
            c.varint() // 开盘金额（原始值，×10 才是元，口径不确定就不暴露）
            val bids = ArrayList<TdxLevel>(5)
            val asks = ArrayList<TdxLevel>(5)
            for (lv in 0 until 5) {
                val bd = c.varint()
                val ad = c.varint()
                val bv = c.varint()
                val av = c.varint()
                bids.add(TdxLevel(scale(closeRaw + bd, decimal), bv.toLong()))
                asks.add(TdxLevel(scale(closeRaw + ad, decimal), av.toLong()))
            }
            // 第三道闸门（requireSane 的解析层版本）：价格与昨收同时为 0 的记录不是"停牌"，
            // 是"这条记录没意义"。停牌时服务端给的是昨收价 + 0 量，price 仍然是正数。
            // 转债允许成交量为 0（当天没成交），所以按**价格**判而不是按量判。
            val price = scale(closeRaw, decimal)
            val prevClose = scale(closeRaw + preCloseDiff, decimal)
            if (price <= 0.0 || prevClose <= 0.0) {
                throw TdxProtocolException(
                    "tdx 增量记录无有效价格：${gotMarket}.$gotCode price=$price prevClose=$prevClose",
                )
            }
            out.add(
                TdxQuoteDelta(
                    market = gotMarket,
                    code = gotCode,
                    price = price,
                    prevClose = prevClose,
                    open = scale(closeRaw + openDiff, decimal),
                    high = scale(closeRaw + highDiff, decimal),
                    low = scale(closeRaw + lowDiff, decimal),
                    volumeLots = totalHand.toLong(),
                    currentLots = currentHand.toLong(),
                    amount = amount,
                    insideLots = inside.toLong(),
                    outsideLots = outside.toLong(),
                    bids = bids,
                    asks = asks,
                    cursor = cursorRaw,
                )
            )
            pos = end
        }
        return out
    }

    private fun parseQuoteRecord(
        payload: ByteArray,
        start: Int,
        end: Int,
        decimal: Int,
        levels: Int,
        explicit: Boolean,
    ): TdxQuote {
        val c = Cursor(payload, start)
        val market = c.u8()
        val code = String(payload, start + 1, 6, Charsets.US_ASCII)
        c.skip(6)
        c.skip(2) // active1
        val closeRaw = c.varint()
        val preCloseDiff = c.varint()
        val openDiff = c.varint()
        val highDiff = c.varint()
        val lowDiff = c.varint()
        // 服务端"时间"字段（AxData 记作 server_time_raw / time_raw）。
        //
        // **这个字段的编码没有解开，本层不拿它当行情时刻用**（实测 2026-11-24 15:09 收盘后、
        // 同一批量取：600519=14,968,301、000001=15,121,771、上证指数=14,671,064、
        // 兴业转债=1,498,908,858）。三点证据说明它既不是 HHMMSS 也不是"同一次快照的服务端时间"：
        //   ① 同一批量里各票互不相同（差 15 万~30 万），若是服务端时钟应一致；
        //   ② 既非 150000（YYYYMMDD 式也不成立），也不符合任何已知时间标度；
        //   ③ 上游 AxData 的 models 里叫 server_time_raw，但 snapshot_normalize 的输出字段表
        //      里**完全没有时间字段**，等于上游也没解出来。
        // 与其按"可能是 HHMMSS"去瞎猜（那是编数据，比没有时间更糟），不如把原始值原样留着，
        // 让上层显示"时间未知"。要真实时刻就用 0x0FC5 逐笔的 lastMinute（已验证 1500/1430 可靠）。
        val timeRaw = c.varint()
        c.varint() // 未定义（AxData 记为 _neg_price_or_aux_raw）
        val totalHand = c.varint()
        val currentHand = c.varint()
        val amount = TdxWire.compactFloat(c.u32().toInt())
        val inside = c.varint()
        val outside = c.varint()
        c.varint() // 未定义
        c.varint() // 开盘金额原始值
        val bids = ArrayList<TdxLevel>(levels)
        val asks = ArrayList<TdxLevel>(levels)
        for (lv in 0 until levels) {
            val bd = c.varint()
            val ad = c.varint()
            val bv = c.varint()
            val av = c.varint()
            bids.add(TdxLevel(scale(closeRaw + bd, decimal), bv.toLong()))
            asks.add(TdxLevel(scale(closeRaw + ad, decimal), av.toLong()))
        }
        // explicit 的尾部（涨速/短周期换手/委托比）不在固定偏移上，只能按"本记录实际剩余字节"读
        var riseSpeed: Double? = null
        var entrust: Double? = null
        if (explicit) {
            val tailLen = end - c.pos
            if (tailLen >= 6) {
                riseSpeed = ((payload[c.pos + 2].toInt() and 0xFF) or ((payload[c.pos + 3].toInt() and 0xFF) shl 8))
                    .let { Units.tdxHundredthsToPct(if (it >= 0x8000) it - 0x10000 else it) }
            }
            if (tailLen >= 30) entrust = TdxWire.leF32(payload, c.pos + 26).toDouble()
        }
        return TdxQuote(
            market = market,
            code = code,
            price = scale(closeRaw, decimal),
            prevClose = scale(closeRaw + preCloseDiff, decimal),
            open = scale(closeRaw + openDiff, decimal),
            high = scale(closeRaw + highDiff, decimal),
            low = scale(closeRaw + lowDiff, decimal),
            volumeLots = totalHand.toLong(),
            currentLots = currentHand.toLong(),
            amount = amount,
            insideLots = inside.toLong(),
            outsideLots = outside.toLong(),
            bids = bids,
            asks = asks,
            timeRaw = timeRaw,
            riseSpeed = riseSpeed,
            entrustRatio = entrust,
        )
    }

    /**
     * 当日分时（0x0537）。
     * 响应：u16 count + u16 保留 + count×(price varint, avg varint, volume varint)。
     * 陷阱：**第一个点是绝对值，之后都是相对第一个点的增量**，逐点累加才对；
     * 价格 ÷100、均价 ÷10000（均价精度高一位，直接 ÷100 会得到 0.01 元量级的偏差）。
     */
    /**
     * 财务回包按"请求集"过滤（2026-11-26 自查补的可测接缝）。
     *
     * 为什么单独抽出来：`0x0010` 的记录里带 market+code，但服务端可能把 A 的财务挂到 B 名下
     * （`0x053E` 已实测会回别人的记录）。这个判断是纯函数，抽出来探针才能喂合成数据验证
     * "身份不符的记录一定不会进缓存"，否则只能靠肉眼看代码。
     *
     * @param want 本次请求的 "market.code" 集合
     * @param onDrop 每条被丢弃时回调（仓库层用它记 warn，探针用它收集证据）
     */
    internal fun filterFinanceByIdentity(
        got: List<TdxFinance>,
        want: Set<String>,
        onDrop: (String) -> Unit = {},
    ): List<TdxFinance> {
        if (want.isEmpty()) return got
        val keep = ArrayList<TdxFinance>(got.size)
        for (f in got) {
            val key = "${f.market}.${f.code}"
            if (key in want) keep += f else onDrop(key)
        }
        return keep
    }

    /**
     * K 线 OHLC 结构自检的容差（元）。四价理论上有严格不等式，但服务端给的是整分/整厘，
     * 遇到除权当日或极低价的票会出现"开=高=低"之类的退化解，留 1 分钱余量避免误杀。
     */
    private const val KLINE_TOLERANCE = 0.011

    fun parseTodayIntraday(payload: ByteArray, decimal: Int): List<TdxTrendPoint> {
        val c = Cursor(payload)
        val count = c.u16()
        c.u16() // 保留
        val out = ArrayList<TdxTrendPoint>(count)
        var firstPrice = 0
        var firstAvg = 0
        for (i in 0 until count) {
            val p = c.varint()
            val a = c.varint()
            val v = c.varint()
            if (i == 0) {
                firstPrice = p
                firstAvg = a
            }
            val priceRaw = if (i == 0) p else firstPrice + p
            val avgRaw = if (i == 0) a else firstAvg + a
            out.add(
                TdxTrendPoint(
                    time = minuteLabel(i),
                    price = scale(priceRaw, decimal),
                    // 均价的"两个额外小数位"是相对价格小数位而言的：个股 dec=2 → /10^4（等价旧写死的 /10000），
                    // ETF dec=3 → /10^5，转债 dec=4 → /10^6。写死 /10000 会让 ETF 均价大 10 倍
                    // （510300 现价 4.012 而均价 40.13）、转债大 100 倍（113052 现价 111.05 而均价 11093）。
                    avg = Units.tdxAveragePrice(avgRaw, decimal),
                    volume = v.toLong(),
                )
            )
        }
        return out
    }

    /** 分时的时间标签只有 minute_index，没有真实时间字段：0..119 是上午，120..是下午。 */
    private fun minuteLabel(index: Int): String {
        val total = if (index < 120) 9 * 60 + 30 + index + 1 else 13 * 60 + (index - 119)
        return "%02d:%02d".format(total / 60, total % 60)
    }

    /**
     * 历史分时（0x0FB4）：u16 count + f32 昨收 + count×(priceDelta, auxDelta, volume)，价格累加 ÷100。
     * 用它补"个股页往前翻几天分时"，边界与 today_intraday 相同。
     */
    fun parseHistoricalIntraday(payload: ByteArray, decimal: Int): List<TdxTrendPoint> {
        val c = Cursor(payload)
        val count = c.u16()
        c.f32() // 昨收（前收，这里不用，UI 从快照拿）
        val out = ArrayList<TdxTrendPoint>(count)
        var acc = 0
        var avgAcc = 0
        for (i in 0 until count) {
            acc += c.varint()
            avgAcc += c.varint()
            val v = c.varint()
            out.add(
                TdxTrendPoint(
                    time = minuteLabel(i),
                    price = scale(acc, decimal),
                    // 同当日分时：均价按 decimal+2 定标，否则 ETF/转债的历史分时均价同样放大 10/100 倍。
                    // 另外要防"停牌/无成交点"：那种点服务端给 avg=0 或极小数，
                    // 直接画会让均价线贴到 0（实测 510300 多日分时出现 min=5.4e-4），
                    // 所以低于价格 1/100 的均价一律视为无效、退化成该点价格。
                    avg = Units.tdxAveragePrice(avgAcc, decimal).let { a ->
                        val p = scale(acc, decimal)
                        if (p > 0 && a < p / 100.0) p else a
                    },
                    volume = v.toLong(),
                )
            )
        }
        return out
    }

    /**
     * K 线（0x052D）。响应：u16 count + count 根。
     * 每根：4 字节时间域 + 4 个 varint 价格增量（**单位千分之一**）+ u32 量(compact) + u32 额(compact)。
     * 陷阱：
     * - 增量是"累计"的：open=上一根 close+openΔ，close=open+closeΔ，high=open+highΔ，low=open+lowΔ；
     * - 第一根的基准 lastClose=0，所以首根各价就是它自己的增量；
     * - 量的 compact 值 ÷100 才是"手"，额直接是"元"。
     */
    fun parseKlines(
        payload: ByteArray,
        period: Int,
        indexMode: Boolean = false,
        /** 每手多少"股/张"：A股/ETF=100，可转债=10（转债 1 手=10 张，wire 单位是张）。 */
        sharesPerHand: Int = 100,
    ): List<TdxBar> {
        val c = Cursor(payload)
        val count = c.u16()
        val out = ArrayList<TdxBar>(count)
        var lastCloseMilli = 0
        for (i in 0 until count) {
            c.require(4, "kline 时间域")
            val timeBytes = c.bytes(4)
            val openD = c.varint()
            val closeD = c.varint()
            val highD = c.varint()
            val lowD = c.varint()
            val openMilli = lastCloseMilli + openD
            val closeMilli = openMilli + closeD
            val highMilli = openMilli + highD
            val lowMilli = openMilli + lowD
            lastCloseMilli = closeMilli
            val volumeWire = TdxWire.compactFloat(c.u32().toInt())
            val amountRaw = TdxWire.compactFloat(c.u32().toInt())
            if (indexMode) c.skip(4) // 指数多两个 u16：上涨家数/下跌家数
            val open = Units.tdxKlinePrice(openMilli)
            val close = Units.tdxKlinePrice(closeMilli)
            val high = Units.tdxKlinePrice(highMilli)
            val low = Units.tdxKlinePrice(lowMilli)
            // 结构自检（2026-11-26 自查补）：`0x052D` 回包**不带 market/code 回显**，
            // 所以"这条腿有没有串号/错位"没法像快照那样逐条核对。但解析错位（少跳 4 字节、
            // 指数多出来的涨跌家数、varint 读偏）几乎必然破坏 OHLC 的物理不变式：
            // 最高 ≥ 最低、开/收落在 [最低, 最高] 内、四价为正。
            // 这几条只依赖"这是一根 K 线"这件事，与是哪只票无关 —— 是目前唯一可用的旁证。
            // 例外：前复权拉得很久时，早期价格可能被除权因子压到 0 或负数（真实的复权结果，
            // 不是解析错），那种行四价都 ≤0，跳过不变式检查（仍要求 high ≥ low）。
            val adjustable = high > 0.0 && low > 0.0
            if (high < low ||
                (adjustable && (open < low - KLINE_TOLERANCE || open > high + KLINE_TOLERANCE ||
                    close < low - KLINE_TOLERANCE || close > high + KLINE_TOLERANCE))
            ) {
                throw TdxProtocolException(
                    "K 线结构异常（第 ${i + 1}/$count 根）：O=$open H=$high L=$low C=$close，疑似解析错位",
                )
            }
            val lots = klineVolumeLots(volumeWire, period, sharesPerHand)
            // 量额互补推算：服务端对部分周期/代码（日线最后几根、指数、1/5 分钟线）会把
            // amount 的 compact float 写成 0，UI 就会显示「额0」——看着像掉数据。
            // 两边只能有一个为 0 时才补，两个都有值就原样用，绝不覆盖真实值。
            // 单位约定不变：volume=手、amount=元；均价取 OHLC 四价均值（比只用收盘价更抗单根影线）。
            val avg = (open + high + low + close) / 4.0
            var amount = amountRaw
            var volume = lots
            if (amount <= 0.0 && volume > 0 && avg > 0.0) {
                amount = Units.amountFromPriceLots(avg, volume)
            } else if (volume <= 0 && amount > 0.0 && avg > 0.0) {
                volume = Units.lotsFromAmount(amount, avg)
            }
            out.add(
                TdxBar(
                    date = klineTimeLabel(timeBytes, period),
                    open = open,
                    close = close,
                    high = high,
                    low = low,
                    volume = volume,
                    amount = amount,
                )
            )
        }
        return out
    }

    /**
     * K 线成交量单位陷阱（实测对账过）：
     * 分钟线/日线的 volume 原始值单位是**股**（÷100 才是手），
     * 周/月/季/年线的原始值单位**已经是手**（不再 ÷100）。
     * 验证：600519 最近 5 个日线 sumV=214849 手、sumAmt=311.66 亿，与同一周的周线
     * amount=311.66 亿完全一致，而周线 volume=2148 —— 差 100 倍，就是这条规则。
     * 照抄 AxData（它一律 ÷100）会把周线量缩小 100 倍。
     */
    private fun klineVolumeLots(volumeWire: Double, period: Int, sharesPerHand: Int = 100): Long {
        // 转债（1 手 = 10 张）的 wire 单位与股票不同，而且**随周期再变一次**（实测 113052）：
        //  · 日线/分钟线：wire 已经是手（1,193,366 与快照当日总量一致，额 1.3238e9 自洽）
        //  · 周/月/季/年线：wire 是「手/100」，要 ×100 才对得上（周线 43,674 → 4,367,400 手，
        //    同周 5 个日线合计 4,367,404 手，额 4.868e9 ✓）
        if (sharesPerHand != 100) {
            return if (period == 5 || period == 6 || period == 10 || period == 11) {
                (volumeWire * 100.0).toLong()
            } else {
                volumeWire.toLong()
            }
        }
        return Units.tdxKlineLots(volumeWire, period)
    }

    /**
     * K 线时间域解码，两套编码：
     * - 分钟周期：u16 packedDate（year=(p>>11)+2004, month=(p%2048)/100, day=(p%2048)%100）+ u16 当日分钟数；
     * - 日/周/月：u32 yyyymmdd，时间统一记 15:00（收盘）。
     */
    private fun klineTimeLabel(raw: ByteArray, period: Int): String {
        if (TdxPeriod.isMinute(period)) {
            val packed = TdxWire.leU16(raw, 0)
            val minuteOfDay = TdxWire.leU16(raw, 2)
            val year = (packed shr 11) + 2004
            val month = (packed % 2048) / 100
            val day = (packed % 2048) % 100
            return "%04d-%02d-%02d %02d:%02d".format(year, month, day, minuteOfDay / 60, minuteOfDay % 60)
        }
        val v = TdxWire.leU32(raw, 0).toInt()
        return "%04d-%02d-%02d".format(v / 10000, (v / 100) % 100, v % 100)
    }

    /**
     * 逐笔成交（0x0FC5 / 0x0FC6 共用记录结构）。
     * 响应：u16 count + 记录；历史版多 4 字节 f32 昨收（headerBytes=6）。
     * 记录：u16 分钟数 + varint(priceΔ, volume, orderCount, status, tail)。
     * **价格标度坑**：price 要累加后 ÷10^decimal（个股 = /100），不是固定 ÷10000。
     * AxData 原版写死 10000，实测贵州茅台会变成 14.86 元（真值 1485.75），这里按 decimal 修正。
     * status: 0=主动买、1=主动卖、2=中性（尾盘集合竞价）、5=盘后/特殊成交（只统计 0/1）。
     */
    fun parseTrades(payload: ByteArray, headerBytes: Int, decimal: Int): List<TdxTrade> {
        if (payload.isEmpty()) return emptyList()
        val c = Cursor(payload)
        val count = c.u16()
        if (headerBytes > 2) c.skip(headerBytes - 2)
        val out = ArrayList<TdxTrade>(count)
        var acc = 0
        // 每手股数：转债 1 手 = 10 张，其余（A股/ETF/LOF）1 手 = 100。
        // 判据与价格定标同源（转债 decimal=4），这样"价格少一位 + 每手 10 张"在同一个分支里，
        // 不会出现改了一处忘了另一处（实测漏掉这行会让转债逐笔合计金额正好放大 10 倍）。
        val handSize = if (decimal >= 4) Units.SHEETS_PER_BOND_HAND.toInt() else 100
        var lastMinutes = -1
        for (i in 0 until count) {
            c.require(2, "逐笔时间")
            val minutes = c.u16()
            val priceDelta = c.varint()
            val volume = c.varint()
            val orderCount = c.varint()
            val status = c.varint()
            c.varint() // tail（未定义）
            acc += priceDelta
            // 结构自检（2026-11-26 自查补）：`0x0FC5` 同样**没有 market/code 回显**。
            // 侧证只能落在"这一页逐笔本身的物理性质"上：
            //  · 分钟数必须在 09:15~15:30 之外还留余量（盘后固定价格交易到 15:30，容忍 0..2400 分钟）；
            //  · 页内时间**不递减**（服务端逐笔是时间升序，实测每页都是）；
            //  · 价格累计值 > 0（转债/低价股都在 1 元以上，0 说明 varint 读偏了）。
            // 三条同时不满足才抛：单条偶发（如某天首笔在 09:25）不该误杀。
            if (acc <= 0 || minutes > 2400) {
                throw TdxProtocolException(
                    "逐笔结构异常（第 ${i + 1}/$count 笔）：minute=$minutes priceRaw=$acc，疑似解析错位",
                )
            }
            if (i > 0 && minutes < lastMinutes) {
                throw TdxProtocolException(
                    "逐笔时间倒流（第 ${i + 1}/$count 笔）：$lastMinutes → $minutes，疑似错位或换序",
                )
            }
            lastMinutes = minutes
            out.add(
                TdxTrade(
                    time = "%02d:%02d".format(minutes / 60, minutes % 60),
                    // 逐笔价定标：A 股/ETF 用 1e-decimal（茅台 148575→1485.75）；
                    // 转债原始价少一位小数（实测 acc 111,045 对应真值 111.045），
                    // 所以 divisor 是 1e(decimal-1)。用 1e-4 会把转债逐笔价算成 11.10 元，
                    // 与当日高低价（110.7~111.2）差 10 倍——而它不抛异常，只是整列数字都错。
                    price = if (decimal >= 4) scale(acc, decimal - 1) else scale(acc, decimal),
                    volume = volume.toLong(),
                    // varint() 现在返回 Long（0x0FC5 与其它报文共用同一个 reader），
                    // 这里要的是"笔数"，取低 32 位足够（单笔笔数不会超过 2^31）。
                    orderCount = orderCount.toInt(),
                    status = status,
                    handSize = handSize,
                )
            )
        }
        return out
    }

    /**
     * 财务/股本（0x0010）。响应：u16 count + count×143 字节（market 1 + code 6 + 136 字节体）。
     * 单位陷阱：所有 f32 都要再乘系数——股数 ×10000 变"股"，金额 ×1000 变"元"，
     * eps/bps 是每股值不乘。这是算 PE/市值/换手唯一的来源（报价报文里没有这些字段）。
     */
    fun parseFinance(payload: ByteArray): List<TdxFinance> {
        val c = Cursor(payload)
        val count = c.u16()
        val out = ArrayList<TdxFinance>(count)
        for (i in 0 until count) {
            c.require(143, "财务记录")
            val market = c.u8()
            val code = String(c.bytes(6), Charsets.US_ASCII)
            val body = c.bytes(136)
            fun f32(off: Int) = TdxWire.leF32(body, off)
            // 股本类是「万股」（×10000=股），金额类是「千元」（×1000=元）：倍数不同，混用会差 10 倍
            fun share(off: Int) = Units.tdxFinanceShares(f32(off).toDouble()).toLong()
            fun amount(off: Int) = Units.tdxFinanceMoney(f32(off).toDouble())
            out.add(
                TdxFinance(
                    market = market,
                    code = code,
                    floatShare = share(0),
                    totalShare = share(16),
                    eps = f32(40).toDouble(),
                    bps = f32(128).toDouble(),
                    netProfit = amount(120),
                    revenue = amount(80),
                    netAssets = amount(76),
                    totalAssets = amount(44),
                    industry = TdxWire.leU16(body, 6),
                    province = TdxWire.leU16(body, 4),
                    updatedDate = TdxWire.leU32(body, 8).toInt(),
                    ipoDate = TdxWire.leU32(body, 12).toInt(),
                )
            )
        }
        return out
    }

    /**
     * 集合竞价（0x056A）。响应：u16 count + count×16 字节定长记录。
     * 记录：u16 分钟数 + f32 价 + u32 已匹配量 + i32 未匹配量（正买负卖）+ 1 字节保留 + 1 字节秒。
     * 竞价阶段价格是"虚拟撮合价"，只有 9:15-9:25 才有意义。
     */
    fun parseAuction(payload: ByteArray): List<TdxAuctionTick> {
        val c = Cursor(payload)
        val count = c.u16()
        val out = ArrayList<TdxAuctionTick>(count)
        for (i in 0 until count) {
            c.require(16, "竞价记录")
            val minutes = c.u16()
            val price = c.f32()
            val matched = c.u32()
            val unmatched = c.i32()
            c.skip(2) // 保留 + 秒（秒位实测恒 0/60 边界，不参与 UI）
            out.add(
                TdxAuctionTick(
                    time = "%02d:%02d".format(minutes / 60, minutes % 60),
                    price = price.toDouble(),
                    matched = matched,
                    unmatched = unmatched.toLong(),
                )
            )
        }
        return out
    }

    /** 代码表总数（0x044E）：u16 count。 */
    fun parseSecurityCount(payload: ByteArray): Int {
        val c = Cursor(payload)
        return c.u16()
    }

    /**
     * 代码表分页（0x044D）。响应：u16 count + count×37 字节。
     * 记录：code[0:6] + multiple[6:8] + name GBK[8:24] + f32[24:28] + decimal[28] + 昨收 f32[29:33] + 4 字节保留。
     * decimal 是这行唯一能拿到"价格该除以几"的地方，必须随代码一起缓存下来。
     */
    fun parseSecurityList(payload: ByteArray, market: Int): List<TdxCode> {
        val c = Cursor(payload)
        val count = c.u16()
        val out = ArrayList<TdxCode>(count)
        for (i in 0 until count) {
            c.require(37, "代码表记录")
            val code = String(c.bytes(6), Charsets.US_ASCII)
            c.skip(2) // multiple（未定义，多数为 1）
            val nameBytes = c.bytes(16)
            val name = String(nameBytes, TdxWire.GBK).trim { it == '\u0000' || it == ' ' }
            c.skip(4)
            val decimal = c.u8()
            val prevClose = c.f32().toDouble()
            c.skip(4)
            out.add(
                TdxCode(
                    market = market,
                    code = code,
                    name = name,
                    decimal = decimal,
                    prevClose = prevClose,
                    kind = TdxKind.classify(market, code),
                )
            )
        }
        return out
    }

    /**
     * 找下一条记录的起点。
     *
     * 为什么必须"找"而不是"算"：快照记录尾部长度随服务器版本变化（legacy 有 trading_status
     * + 4 个 varint + 可选 4 字节；explicit 是 22~56 字节的指标块），
     * 唯一稳定的锚点是记录头的 (market byte + 6 位 ASCII 代码)，而请求里我们已经知道下一条是谁。
     */
    /**
     * 在 [from] 之后，[orders] 里 [afterIdx] 之后那些标的的 marker 中，**最早出现**的位置。
     *
     * 为什么需要：0x0547 只回"版本号变了"的票，请求序列中间那些没变化的票在 payload 里不存在。
     * 只拿 `orders[afterIdx + 1]` 的 marker 当边界，一旦它恰好没回来就只能退回模糊扫描
     * （`market ∈ 0..2` + 6 位数字），而记录体里的变长整数有可能撞上这个形状。
     * 取"所有后续 marker 的最早出现"，得到的边界与"按请求顺序回记录"这一实测事实一致。
     *
     * @return 命中位置；一个都没找到时返回 -1（调用方退回 [recordEnd] 的模糊扫描）。
     */
    private fun nearestMarker(payload: ByteArray, from: Int, orders: List<TdxOrder>, afterIdx: Int): Int {
        var best = -1
        for (k in (afterIdx + 1) until orders.size) {
            val hit = indexOf(payload, orders[k].marker, from)
            if (hit >= 0 && (best < 0 || hit < best)) best = hit
        }
        return best
    }

    private fun recordEnd(payload: ByteArray, from: Int, nextMarker: ByteArray?): Int {
        if (nextMarker != null) {
            val idx = indexOf(payload, nextMarker, from)
            if (idx >= 0) return idx
        }
        var p = from
        while (p <= payload.size - 9) {
            val m = payload[p].toInt() and 0xFF
            if (m in 0..2 && isDigitAt(payload, p + 1, 6)) return p
            p++
        }
        return payload.size
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray, from: Int): Int {
        if (needle.isEmpty()) return -1
        val last = hay.size - needle.size
        var p = from
        while (p <= last) {
            var k = 0
            while (k < needle.size && hay[p + k] == needle[k]) k++
            if (k == needle.size) return p
            p++
        }
        return -1
    }

    private fun isDigitAt(data: ByteArray, off: Int, len: Int): Boolean {
        if (off + len > data.size) return false
        for (i in 0 until len) {
            val b = data[off + i].toInt()
            if (b < 0x30 || b > 0x39) return false
        }
        return true
    }
}
