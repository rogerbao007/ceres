package com.ceres.data.tdx

import java.nio.charset.Charset

/**
 * 通达信 7709 二进制协议的「字节层」：帧编码/解码 + 各种小体量原语的读取。
 *
 * 为什么要单独一层：这层每个函数都对应 AxData(Python) `_tdx_wire/_binary.py` 与
 * `protocol/frame.py` 里的一个函数，逐字段照抄可以让"报文为什么这么解"有据可查；
 * 上层 Parser 只关心"第几个字段是什么"，不关心字节序与变长整数。
 *
 * 全部实现只用 JDK：ByteArray + java.nio.charset + java.util.zip.Inflater，
 * 因为 data 层要和桌面预览(:preview 纯 JVM)共用，不能引入任何第三方库。
 */

/** 协议层错误：长度不足、帧头不对、解压失败。与 IOException 区分开，便于上层决定是否重试。 */
class TdxProtocolException(message: String) : Exception(message)


class TdxUnavailableException(
    message: String,
    val reason: TdxUnavailableReason,
) : Exception(message)

/**
 * [TdxUnavailableException] 的三种原因 —— **必须分开**，否则冷启头两秒和"这票 TDX 不支持"
 * 在日志里长得一模一样，事后谁都查不出来是哪一种。
 *
 * - [TABLE_LOADING]：代码表还没落进内存（冷启前 ~2.4s 的 33 页 `security_list`）。**正常现象**，
 *   一天只该记一次日志（否则自选每 3 秒刷一次就刷屏），下一次请求就会走 TDX。
 * - [NOT_IN_TABLE]：代码表已就绪，但这只票确实不在里面（如南银转债 113050：TDX 53002 条表里没有，
 *   服务端还会回一条别人的记录）。**这只票永久走 HTTP**，日志要能看出是"这只票"而不是"整体坏了"。
 * - [MARKET_UNSUPPORTED]：市场号本身不归 TDX 管（港股 116、美股 105、期货 113…）。**代码问题**，
 *   正常路径下 `TdxOrder.parse()` 就该返回 null，走到这里说明有调用方绕过了归一。
 */
enum class TdxUnavailableReason {
    TABLE_LOADING,
    NOT_IN_TABLE,
    MARKET_UNSUPPORTED,

    /**
     * 交易时段之外（尤其 09:15 集合竞价之前）TDX 的 A 股快照整批 `price=0`：**这一腿此刻就是没有数据**，
     * 既不是"这只票不在表里"，也不是"市场不归它管"。必须与前三者分开，否则盘前会被判成
     * `NOT_IN_TABLE`（永久走 HTTP 的语义），或干脆被当成 `Ok(Breadth(0,0,0,0,0))` 交出去。
     */
    NO_SESSION_DATA,
}

/**
 * 带边界检查的读取游标。
 *
 * 为什么不用 ByteBuffer：TDX 报文里混着"变长整数 + 定长小端字段"，
 * 用游标逐字段推进比 ByteBuffer 的 position/limit 心智负担小；
 * 且所有读取都做 remaining 检查，服务器返回半截数据时抛 TdxProtocolException 而不是越界。
 */
internal class Cursor(val data: ByteArray, var pos: Int = 0) {

    fun remaining(): Int = data.size - pos

    fun require(n: Int, what: String) {
        if (n < 0) throw TdxProtocolException("$what: 负数长度 $n")
        if (remaining() < n) throw TdxProtocolException("$what: 需要 $n 字节，只剩 ${remaining()}")
    }

    fun skip(n: Int) {
        require(n, "skip")
        pos += n
    }

    fun u8(): Int {
        require(1, "u8")
        return data[pos++].toInt() and 0xFF
    }

    /** 小端无符号 16 位。 */
    fun u16(): Int {
        require(2, "u16")
        val v = (data[pos].toInt() and 0xFF) or ((data[pos + 1].toInt() and 0xFF) shl 8)
        pos += 2
        return v
    }

    /** 小端有符号 16 位（涨速等字段是百分之一单位的负数）。 */
    fun i16(): Int {
        val v = u16()
        return if (v >= 0x8000) v - 0x10000 else v
    }


    fun u32(): Long {
        require(4, "u32")
        val v = (data[pos].toLong() and 0xFF) or
            ((data[pos + 1].toLong() and 0xFF) shl 8) or
            ((data[pos + 2].toLong() and 0xFF) shl 16) or
            ((data[pos + 3].toLong() and 0xFF) shl 24)
        pos += 4
        return v
    }

    /** 小端有符号 32 位（集合竞价未匹配量有正负号）。 */
    fun i32(): Int = u32().toInt()

    /** 小端 IEEE754 单精度。 */
    fun f32(): Float {
        require(4, "f32")
        var bits = 0
        for (i in 3 downTo 0) bits = (bits shl 8) or (data[pos + i].toInt() and 0xFF)
        pos += 4
        return java.lang.Float.intBitsToFloat(bits)
    }

    fun bytes(n: Int): ByteArray {
        require(n, "bytes")
        val out = data.copyOfRange(pos, pos + n)
        pos += n
        return out
    }

    /**
     * TDX 自己的变长整数（行情/K线/分时/逐笔全靠它）。
     *
     * 与 protobuf varint 的差别有两处，照抄 AxData `consume_tdx_signed_varint`：
     * 1) 第一个字节低 6 位是数据、bit6 是符号、bit7 表示"还有后续"；
     * 2) 后续字节的移位从 6 开始（不是 7），每字节 7 位。
     * 正因为移位不是 7 的整数倍，用标准 varint 解会全错。
     */
    fun varint(): Int {
        require(1, "varint")
        val start = pos
        var shift = 6
        var first = data[pos].toInt() and 0xFF
        var value = first and 0x3F
        val negative = (first and 0x40) != 0
        pos++
        if ((first and 0x80) != 0) {
            while (true) {
                require(1, "varint 续字节")
                val cur = data[pos].toInt() and 0xFF
                value += (cur and 0x7F) shl shift
                shift += 7
                pos++
                if ((cur and 0x80) == 0) break
            }
        }
        // 防御：像 0x40 之后的溢出（shift > 28）在 Int 里已经没意义了，直接报错好过静默错位。
        if (shift > 35) throw TdxProtocolException("varint 过长，起始偏移 $start")
        return if (negative) -value else value
    }
}

internal object TdxWire {

    /** 请求帧魔数（"TDX" 的私有前缀）：0x0C。 */
    const val REQUEST_PREFIX: Byte = 0x0C

    /** 请求帧里的 control 字节，固定 0x01。 */
    const val REQUEST_CONTROL: Byte = 0x01

    /** 响应帧魔数：B1 CB 74 00。 */
    val RESPONSE_PREFIX: ByteArray = byteArrayOf(0xB1.toByte(), 0xCB.toByte(), 0x74, 0x00)

    /** 服务器名/证券名都是 GBK；Android 与桌面 JVM 都自带 GBK charset。 */
    val GBK: Charset = Charset.forName("GBK")

    /**
     * 组请求帧。
     *
     * 布局（12 字节头，与 AxData `RequestFrame.to_bytes` 的 `"<BIBHHH"` 完全一致）：
     *   [0]    0x0C 魔数
     *   [1:5]  msg_id  (u32 LE，单连接内递增，用来把响应认领回来)
     *   [5]    control 0x01
     *   [6:8]  length = body.size + 2  (u16 LE)
     *   [8:10] length 再写一遍（服务端两个字段都读，照抄避免踩坑）
     *   [10:12] msg_type = 命令码 (u16 LE)
     *   [12:]  body
     *
     * 注意 length 是 body+2 而不是 body：这 2 字节是两个 length 字段自身的差值约定，
     * 少写这 2 会得到 length 校验错或 socket 被对端关闭。
     */
    fun buildRequest(msgId: Int, command: Int, body: ByteArray): ByteArray {
        val length = body.size + 2
        if (length > 0xFFFF) throw TdxProtocolException("请求体过长: ${body.size}")
        val out = ByteArray(12 + body.size)
        out[0] = REQUEST_PREFIX
        putU32(out, 1, msgId)
        out[5] = REQUEST_CONTROL
        putU16(out, 6, length)
        putU16(out, 8, length)
        putU16(out, 10, command)
        System.arraycopy(body, 0, out, 12, body.size)
        return out
    }

    fun putU16(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    fun putU32(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    fun leU16(data: ByteArray, off: Int): Int =
        (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8)

    fun leU32(data: ByteArray, off: Int): Long =
        (data[off].toLong() and 0xFF) or
            ((data[off + 1].toLong() and 0xFF) shl 8) or
            ((data[off + 2].toLong() and 0xFF) shl 16) or
            ((data[off + 3].toLong() and 0xFF) shl 24)

    fun leF32(data: ByteArray, off: Int): Float {
        var bits = 0
        for (i in 3 downTo 0) bits = (bits shl 8) or (data[off + i].toInt() and 0xFF)
        return java.lang.Float.intBitsToFloat(bits)
    }

    /** GBK 解码并去掉结尾的 0 填充（证券名固定 16 字节，短的用 0 填）。 */
    fun gbkText(data: ByteArray, from: Int, to: Int): String {
        val end = to.coerceAtMost(data.size)
        if (from >= end) return ""
        return String(data, from, end - from, GBK).trim { it == '\u0000' || it == ' ' }
    }

    /**
     * TDX「紧凑浮点」：行情的成交额、K线的量与额、财务的股本金额都用它。
     *
     * 这是把 4 字节当成 (logpoint,3 个尾数字节) 的浮点编码，照抄 AxData `decode_compact_float`。
     * 关键陷阱：必须先按**有符号**32位取 logpoint（负指数代表很小的金额），
     * 按无符号解会把小成交量解成天文数字。
     */
    fun compactFloat(raw: Int): Double {
        if (raw == 0) return 0.0
        val signed = raw
        val logPoint = signed shr 24
        val hleax = (signed shr 16) and 0xFF
        val lheax = (signed shr 8) and 0xFF
        val lleax = signed and 0xFF
        val base = Math.pow(2.0, (logPoint * 2 - 0x7F).toDouble())
        val high = if (hleax > 0x80) base * (64.0 + (hleax and 0x7F)) / 64.0 else base * hleax / 128.0
        val scale = if ((hleax and 0x80) != 0) 2.0 else 1.0
        val middle = base * lheax / 32768.0 * scale
        val low = base * lleax / 8388608.0 * scale
        return base + high + middle + low
    }

    /**
     * 解压响应体。TDX 只在"压缩长度 != 原始长度"时才用 zlib 压缩，
     * 所以这里必须先比较两个长度字段，否则 pure-payload 的响应会被当成坏数据。
     */
    fun inflate(data: ByteArray, expected: Int): ByteArray {
        val inflater = java.util.zip.Inflater()
        try {
            inflater.setInput(data)
            val out = ByteArray(expected)
            var written = 0
            while (written < expected && !inflater.finished()) {
                val n = inflater.inflate(out, written, expected - written)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                written += n
            }
            if (written != expected) {
                throw TdxProtocolException("zlib 解压长度不符: 期望 $expected, 实得 $written")
            }
            return out
        } catch (e: java.util.zip.DataFormatException) {
            // 不吞异常：包成协议错误往上抛，调用方会在日志里看到原文
            throw TdxProtocolException("zlib 解压失败: ${e.message}")
        } finally {
            inflater.end()
        }
    }
}
