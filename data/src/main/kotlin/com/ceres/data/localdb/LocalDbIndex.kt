package com.ceres.data.localdb

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption


class LocalDbIndex(
    val dataset: String,
    val kind: Int,
    val market: Int,
) {

    /** 一只票在包里的位置与体检信息。 */
    class Entry(
        val code: String,
        val packNo: Int,
        val offset: Int,
        val barCount: Int,
        val firstDay: Int,
        val lastDay: Int,
        val crc: Int,
        /**
         * 价格小数位（A 股 2、ETF/LOF 3、转债 4）。
         *
         * 为什么放进索引（v2 新增）：建库器"续传"时要**重写整个包**（把本批新数据和包里已有的票拼在一起），
         * 重写就得知道每只票的 decimal；而 decimal 原本只存在 payload 的子头里，
         * 重写时要么先读整包（10MB）再回填，要么就把它抄进索引。索引多 1 字节，换掉一次 10MB 的读。
         */
        val decimal: Int = 2,
    ) {
        /** 这段占用的字节数（子头 7 + 记录 × 26），读时先按这个数申请缓冲。 */
        val bytes: Int get() = SUB_HEADER_BYTES + barCount * LocalDbFormat.RECORD_BYTES
    }

    /** 代码 → 条目。索引是**读一次就整份在内存**的，不需要并发安全的特殊结构。 */
    val entries: HashMap<String, Entry> = HashMap(4096)

    fun put(e: Entry) {
        entries[e.code] = e
    }

    fun get(code: String): Entry? = entries[code]

    fun firstDayOverall(): Int = entries.values.minOfOrNull { it.firstDay } ?: -1

    fun lastDayOverall(): Int = entries.values.maxOfOrNull { it.lastDay } ?: -1

    /** 索引落盘（tmp + fsync + ATOMIC_MOVE：断电要么旧索引、要么新索引，不会有半截）。 */
    fun writeTo(file: File, builtAt: Int) {
        val list = entries.values.sortedBy { it.code }
        val size = LocalDbFormat.INDEX_HEADER_BYTES + list.size * LocalDbFormat.INDEX_ENTRY_BYTES
        val buf = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(LocalDbFormat.INDEX_MAGIC)
        buf.put(LocalDbFormat.VERSION.toByte())
        buf.put(kind.toByte())
        buf.put(market.toByte())
        buf.putInt(list.size)
        buf.putInt(builtAt)
        // crc 先占位，最后回填：索引自身坏了就没法知道"哪一条可信"，比 pack 更需要完整性。
        // 头部布局（20B）：magic 0-3 | version 4 | kind 5 | market 6 | count 7-10 | builtAt 11-14 | crc 15-18 | pad 19
        buf.putInt(0)
        buf.put((0).toByte()) // 补齐到 20 字节头部
        for (e in list) {
            buf.put(ascii6(e.code))
            buf.putShort(e.packNo.toShort())
            buf.putInt(e.offset)
            buf.putShort(e.barCount.toShort())
            buf.putShort(e.firstDay.toShort())
            buf.putShort(e.lastDay.toShort())
            buf.put(e.decimal.toByte())
            buf.putInt(e.crc)
        }
        val bytes = buf.array()
        val crc = LocalDbFormat.crc32(bytes, LocalDbFormat.INDEX_HEADER_BYTES, bytes.size - LocalDbFormat.INDEX_HEADER_BYTES)
        // 回填偏移必须是 15（不是 16）：crc 字段起点 = 4+1+1+1+4( count)+4(builtAt)。
        // 曾写成 16，导致写入的 crc 整体右移一字节 → load 时 crc 永远不符 → 索引整份作废、
        // 表现是"库里有文件但读回来永远是 null"，不报任何错。
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(15, crc)
        atomicWrite(file, bytes)
    }

    companion object {
        /** 子头：code 6 + decimal 1。 */
        /**
         * 每只票在本包里的子头长度：`code 6 + decimal 1 + count 2` = **9 字节**。
         *
         * 踩过的坑：这里曾写 7（漏了 count 的 2 字节），于是 `Entry.bytes` 与实际写入量差 2，
         * 单包到 1600 根时 `ByteBuffer` 越界（`BufferOverflowException`）。凡是"常量 + 偏移"
         * 的地方都要和 `writePack` 的实际 put 顺序对齐，改一处等于改三处（这里、Entry.bytes、读侧跳过）。
         */
        const val SUB_HEADER_BYTES = 9

        /** 索引读不出来 = 本地库对这批数据"没有可用索引"，直接当空库（不会崩，只是退回网络）。 */
        fun load(file: File, dataset: String): LocalDbIndex? {
            if (!file.isFile) return null
            val bytes = try {
                if (file.length() > 32L * 1024 * 1024) return null // 索引不该有这么大，明显坏了
                Files.readAllBytes(file.toPath())
            } catch (t: Throwable) {
                return null
            }
            if (bytes.size < LocalDbFormat.INDEX_HEADER_BYTES) return null
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (buf.int != LocalDbFormat.INDEX_MAGIC) return null
            val version = buf.get().toInt() and 0xFF
            // 版本必须**完全相等**：v1 的条目是 22B 且没有 decimal，按 v2 布局解会错位，
            // 解出来的 offset/barCount 全是垃圾但"看起来像数字"。宁可当空库重拉。
            if (version != LocalDbFormat.VERSION) return null
            val kind = buf.get().toInt() and 0xFF
            val market = buf.get().toInt() and 0xFF
            val count = buf.int
            buf.int // builtAt
            val crc = buf.int
            buf.get()
            val bodyFrom = LocalDbFormat.INDEX_HEADER_BYTES
            if (count < 0 || bodyFrom + count * LocalDbFormat.INDEX_ENTRY_BYTES != bytes.size) return null
            if (LocalDbFormat.crc32(bytes, bodyFrom, bytes.size - bodyFrom) != crc) return null
            val idx = LocalDbIndex(dataset, kind, market)
            for (i in 0 until count) {
                val code = String(bytes, bodyFrom + i * LocalDbFormat.INDEX_ENTRY_BYTES, 6, Charsets.US_ASCII)
                val p = ByteBuffer.wrap(bytes, bodyFrom + i * LocalDbFormat.INDEX_ENTRY_BYTES, LocalDbFormat.INDEX_ENTRY_BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN)
                p.position(p.position() + 6)
                idx.put(
                    Entry(
                        code = code,
                        packNo = p.short.toInt(),
                        offset = p.int,
                        barCount = p.short.toInt(),
                        firstDay = p.short.toInt(),
                        lastDay = p.short.toInt(),
                        decimal = p.get().toInt() and 0xFF,
                        crc = p.int,
                    ),
                )
            }
            return idx
        }

        /** 代码定长 6 字节 ASCII（`000001`），不足补 `\0`；不是 ASCII 的代码（港美）不进库。 */
        fun ascii6(code: String): ByteArray {
            val out = ByteArray(6)
            for (i in 0 until minOf(6, code.length)) out[i] = code[i].code.toByte()
            return out
        }

        /**
         * 原子写：同目录 tmp → fsync → ATOMIC_MOVE。
         * 为什么必须同一目录：跨文件系统的 move 不是原子的，会退化成"复制+删除"。
         */
        fun atomicWrite(target: File, bytes: ByteArray) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            java.io.FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (t: Throwable) {
                // 少数文件系统不支持 ATOMIC_MOVE（老 FUSE/部分 SD 卡）：退回普通 move，
                // 但先删目标，避免留下两份都能读的中间态
                Files.deleteIfExists(target.toPath())
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
