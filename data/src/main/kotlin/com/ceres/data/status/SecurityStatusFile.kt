package com.ceres.data.status

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32

/** 交易与风险共用一份快照；校验失败整批放弃，不接受半份证据（可能恰好漏掉复牌）。 */
internal object SecurityStatusFile {
    private const val MAGIC = 0x53544101 // STA + version
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_ROWS = 50_000

    fun read(file: File): List<SecurityEvidence> {
        if (!file.exists()) return emptyList()
        require(file.length() in 16L..MAX_BYTES.toLong())
        val bytes = file.readBytes()
        val crc = CRC32().apply { update(bytes, 0, bytes.size - 8) }
        return DataInputStream(bytes.inputStream()).use { input ->
            require(input.readInt() == MAGIC)
            val count = input.readInt()
            require(count in 0..MAX_ROWS)
            val rows = List(count) {
                val secid = input.readUTF()
                val from = input.readUTF()
                val through = input.readUTF()
                val source = input.readUTF()
                val fetched = input.readLong()
                val announced = input.readUTF().ifEmpty { null }
                when (val type = input.readUTF()) {
                    "RISK" -> DelistingRisk(secid, from, through, source, input.readUTF(), fetched, announced)
                    else -> SecurityStatus(secid, SecurityKind.valueOf(type), from, through, source, fetched, announced)
                }
            }
            require(input.readLong() == crc.value && input.read() == -1)
            rows
        }
    }

    fun write(file: File, rows: List<SecurityEvidence>) {
        require(rows.size <= MAX_ROWS)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(rows.size)
            for (row in rows) {
                out.writeUTF(row.secid)
                out.writeUTF(row.fromDay)
                out.writeUTF(row.throughDay)
                out.writeUTF(row.source)
                out.writeLong(row.fetchedAtMs)
                out.writeUTF(row.announcedDay.orEmpty())
                when (row) {
                    is SecurityStatus -> out.writeUTF(row.kind.name)
                    is DelistingRisk -> {
                        out.writeUTF("RISK")
                        out.writeUTF(row.reason)
                    }
                }
                require(bytes.size() <= MAX_BYTES - 8)
            }
            out.writeLong(CRC32().apply { update(bytes.toByteArray()) }.value)
        }
        val dir = requireNotNull(file.parentFile)
        check(dir.isDirectory || dir.mkdirs() || dir.isDirectory)
        val tmp = File.createTempFile("status", ".tmp", dir)
        try {
            tmp.outputStream().use { bytes.writeTo(it); it.fd.sync() }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }
}
