package com.ceres.data.tdx

import java.io.File
import java.io.IOException

/**
 * 代码表（security_list）的本地二进制库。
 *
 * 为什么需要：`0x044D` 的沪深全量有 5.2 万条，冷启要 33 次分页请求 ≈ 2s（实测 2123ms），
 * 而报价/分时/K 线全都依赖它——没有 decimal 就分不清 ETF(3 位) 和转债(4 位)，
 * 价格会直接错 10~100 倍。所以它必须在**每次冷启动**都能秒级就位。
 *
 * 做法：把 [TdxCode] 的五个有效字段按定长写盘（无 JSON、无反射、无第三方库），
 * 一次读盘 5.2 万条 ≈ 20~40ms；文件头写版本号与写入时间，供上层决定是否还需要联网增量刷新。
 *
 * 坑：不要用 Java 序列化（版本一变就废、体积大 3 倍）；不要用 JSON（5.2 万条解析要 800ms+，等于没优化）。
 */
internal class TdxCodeStore(private val dir: File) {

    companion object {
        /**
         * 文件格式版本：字段顺序/含义一变就 +1，旧文件自动作废，避免读到错位的 decimal。
         * v4：名称上限 16 → 32 字节（v3 只给 16 字节 UTF-8 = 5 个汉字，
         * 服务端给的是 16 字节 **GBK**（最多 8 个汉字），转 UTF-8 后 24 字节，
         * 按 16 字节硬截会把汉字切成半个 → 界面显示成「沪深300ETF华�」）。
         */
        private const val VERSION = 4
        private const val MAGIC = "TDXC"
        /** 记录 6 位代码 + market + decimal + kind + 名称长度 + 昨收 f32 + 名称。 */
        private const val FILE_PREFIX = "tdx-codes"
        /** 名称最大字节数：16 字节 GBK ≈ 24 字节 UTF-8，留 32 字节余量（长度字段是 1 字节，够）。 */
        private const val MAX_NAME_BYTES = 32
    }

    /**
     * **每个市场一个文件**（沪/深各一份）。早先用单文件，结果第二个市场 save 时把第一个覆盖掉，
     * 冷启时另一个市场永远 miss，等于白存（实测热启仍有 1928ms，就是因为深市读不到、又联网拉了一遍）。
     */
    private fun fileOf(market: Int): File = File(dir, "$FILE_PREFIX-$market.bin")

    data class Snapshot(
        /** 写入时间（epoch ms），上层用它判断新鲜度。 */
        val savedAt: Long,
        val market: Int,
        val codes: List<TdxCode>,
    )

    /** 保存一个市场的全量代码表；失败只记日志，绝不让缓存问题影响取数。 */
    fun save(market: Int, codes: List<TdxCode>) {
        if (codes.isEmpty()) return
        try {
            dir.mkdirs()
            val file = fileOf(market)
            val tmp = File(dir, "$FILE_PREFIX-$market.tmp")
            tmp.outputStream().buffered(1 shl 16).use { out ->
                val hd = java.io.DataOutputStream(out)
                hd.writeBytes(MAGIC)
                hd.writeInt(VERSION)
                hd.writeLong(System.currentTimeMillis())
                hd.writeInt(market)
                hd.writeInt(codes.size)
                // 名称 UTF-8，先写长度再写字节。
                // **必须按「字符边界」截断**：直接 `coerceAtMost` 切字节会把最后那个汉字切成半个
                // （UTF-8 一汉字 3 字节），读回来就变成 U+FFFD，界面显示「沪深300ETF华�」。
                for (c in codes) {
                    val nb = utf8Prefix(c.name, MAX_NAME_BYTES)
                    val n = nb.size
                    hd.write(ascii6(c.code))
                    hd.writeByte(market)
                    hd.writeByte(c.decimal)
                    hd.writeByte(c.kind.ordinal)
                    hd.writeByte(n)
                    hd.write(nb, 0, n)
                    hd.writeFloat(c.prevClose.toFloat())
                }
                hd.flush()
            }
            if (!tmp.renameTo(file)) {
                // 某些文件系统 rename 会失败（目标被占用）：退化成复制 + 删临时
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (e: IOException) {
            System.err.println("[tdx] 代码表写盘失败（不影响取数）：${e.message}")
        }
    }

    /** 读取某市场的代码表；版本不符/文件不存在/长度不足都返回 null，由调用方回退到网络。 */
    fun load(market: Int): Snapshot? {
        val f = fileOf(market)
        if (!f.isFile || f.length() < 13) return null
        try {
            f.inputStream().buffered(1 shl 16).use { ins ->
                val din = java.io.DataInputStream(ins)
                val magic = ByteArray(4)
                din.readFully(magic)
                if (String(magic, Charsets.US_ASCII) != MAGIC) return null
                if (din.readInt() != VERSION) return null
                val savedAt = din.readLong()
                if (din.readInt() != market) return null
                val count = din.readInt()
                if (count <= 0 || count > 200_000) return null
                val out = ArrayList<TdxCode>(count)
                val kinds = TdxKind.values()
                val nameBuf = ByteArray(MAX_NAME_BYTES)
                for (i in 0 until count) {
                    val codeBytes = ByteArray(6)
                    din.readFully(codeBytes)
                    din.readByte() // market 已按整体存，这里跳过
                    val decimal = din.readByte().toInt()
                    val kindOrd = din.readByte().toInt()
                    val n = din.readByte().toInt() and 0xFF
                    if (n > nameBuf.size) return null // 损坏：宁可重新联网
                    din.readFully(nameBuf, 0, n)
                    val prevClose = din.readFloat().toDouble()
                    out.add(
                        TdxCode(
                            market = market,
                            code = String(codeBytes, Charsets.US_ASCII),
                            name = String(nameBuf, 0, n, Charsets.UTF_8),
                            decimal = decimal,
                            prevClose = prevClose,
                            kind = kinds.getOrElse(kindOrd) { TdxKind.OTHER },
                        )
                    )
                }
                return Snapshot(savedAt, market, out)
            }
        } catch (e: IOException) {
            // 文件被截断/被杀进程写坏：删掉重来，不要每轮都受它拖累
            System.err.println("[tdx] 代码表读盘失败，忽略本地库：${e.message}")
            runCatching { f.delete() }
            return null
        }
    }

    fun clear() {
        runCatching { dir.listFiles { f -> f.name.startsWith(FILE_PREFIX) }?.forEach { it.delete() } }
    }

    /** 取字符串的 UTF-8 前缀，**不切断多字节字符**（切了就是 U+FFFD 乱码）。 */
    private fun utf8Prefix(s: String, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(maxBytes)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
            if (out.size() + bytes.size > maxBytes) break
            out.write(bytes)
            i += Character.charCount(cp)
        }
        return out.toByteArray()
    }

    private fun ascii6(code: String): ByteArray {
        val b = ByteArray(6) { '0'.code.toByte() }
        val src = code.toByteArray(Charsets.US_ASCII)
        System.arraycopy(src, 0, b, 0, src.size.coerceAtMost(6))
        return b
    }
}
