package dev.console2android.core.xex

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

enum class PayloadClass {
    /** Neither encrypted nor compressed according to the file-format info header. */
    PLAIN,
    /** Not encrypted, but compressed (basic / LZX / delta): decompression is not implemented. */
    COMPRESSED,
    /** Encrypted: decryption is not implemented and will not be added. */
    ENCRYPTED,
    /** The file-format info header is missing, truncated or has unknown codes. */
    UNKNOWN,
}

/**
 * Interpretation of a few publicly documented XEX2 optional headers. Information only: nothing here reads, decrypts,
 * decompresses or executes the payload. Layout from public format descriptions; validated on synthetic files only.
 */
data class XexFormatInfo(
    val entryPoint: Long?,
    val baseAddress: Long?,
    val encryptionCode: Int?,
    val compressionCode: Int?,
    val payload: PayloadClass,
    val notes: List<String>,
    /** From the execution-info header (experimental layout). */
    val titleId: Long? = null,
    val mediaId: Long? = null,
    /** Original module name from the PE-name header, reduced to printable ASCII. */
    val moduleName: String? = null,
) {
    fun describe(): String {
        val sb = StringBuilder()
        sb.append("Payload: ").append(
            when (payload) {
                PayloadClass.PLAIN -> "not encrypted, not compressed"
                PayloadClass.COMPRESSED -> "not encrypted, compressed (${compressionName(compressionCode)})"
                PayloadClass.ENCRYPTED -> "encrypted (type ${encryptionCode}), compression ${compressionName(compressionCode)}"
                PayloadClass.UNKNOWN -> "unknown (file format info not readable)"
            },
        )
        moduleName?.let { sb.append(" · module ").append(it) }
        titleId?.let { sb.append(" · title ID ").append("%08X".format(it)).append(" (experimental layout)") }
        entryPoint?.let { sb.append(" · entry point 0x").append(it.toString(16)) }
        baseAddress?.let { sb.append(" · base address 0x").append(it.toString(16)) }
        notes.forEach { sb.append(" · ").append(it) }
        return sb.toString()
    }

    companion object {
        const val KEY_FILE_FORMAT_INFO = 0x000003FFL
        const val KEY_ENTRY_POINT = 0x00010100L
        const val KEY_BASE_ADDRESS = 0x00010201L
        const val KEY_EXECUTION_INFO = 0x00040006L
        const val KEY_ORIGINAL_NAME = 0x000183FFL
        private const val PREFIX = 64 * 1024

        fun compressionName(code: Int?): String = when (code) {
            0 -> "none"; 1 -> "basic"; 2 -> "normal (LZX)"; 3 -> "delta"; null -> "unknown"; else -> "code $code"
        }

        /** Reads the header (at most 64 KiB plus 8 bytes at the format-info offset) of [file]. Returns null when it is not a parseable XEX2. */
        fun read(file: File): XexFormatInfo? = try {
            RandomAccessFile(file, "r").use { raf ->
                val size = raf.length()
                val prefix = ByteArray(minOf(size, PREFIX.toLong()).toInt()).also { raf.readFully(it) }
                val probe = XexHeaderProbe.probe(prefix, size) as? XexProbeResult.Parsed ?: return null
                val h = probe.header
                fun inline(key: Long) = h.optionalHeaders.firstOrNull { it.key == key }?.value
                val notes = ArrayList<String>()
                var enc: Int? = null; var comp: Int? = null
                val fmt = h.optionalHeaders.firstOrNull { it.key == KEY_FILE_FORMAT_INFO }
                if (fmt == null) {
                    notes += if (h.optionalHeadersTruncated) "optional header table only partly inspected" else "no file-format info header"
                } else if (fmt.value < XexHeaderProbe.BASE_HEADER_SIZE || fmt.value + 8 > size) {
                    notes += "file-format info offset is outside the file"
                } else {
                    val b = ByteArray(8); raf.seek(fmt.value); raf.readFully(b)
                    enc = ((b[4].toInt() and 0xFF) shl 8) or (b[5].toInt() and 0xFF)
                    comp = ((b[6].toInt() and 0xFF) shl 8) or (b[7].toInt() and 0xFF)
                }
                val payload = when {
                    enc == null || comp == null -> PayloadClass.UNKNOWN
                    enc != 0 -> PayloadClass.ENCRYPTED
                    comp != 0 -> PayloadClass.COMPRESSED
                    else -> PayloadClass.PLAIN
                }
                fun u32At(off: Long): Long? {
                    if (off < XexHeaderProbe.BASE_HEADER_SIZE || off + 4 > size) return null
                    val b = ByteArray(4); raf.seek(off); raf.readFully(b)
                    return ((b[0].toLong() and 0xFF) shl 24) or ((b[1].toLong() and 0xFF) shl 16) or ((b[2].toLong() and 0xFF) shl 8) or (b[3].toLong() and 0xFF)
                }
                val execOff = h.optionalHeaders.firstOrNull { it.key == KEY_EXECUTION_INFO }?.value
                val titleId = execOff?.let { u32At(it + 12) }
                val mediaId = execOff?.let { u32At(it) }
                val nameOff = h.optionalHeaders.firstOrNull { it.key == KEY_ORIGINAL_NAME }?.value
                val name = nameOff?.takeIf { it >= XexHeaderProbe.BASE_HEADER_SIZE && it + 4 < size }?.let { off ->
                    val n = minOf(96L, size - off - 4).toInt()
                    val b = ByteArray(n); raf.seek(off + 4); raf.readFully(b)
                    val end = b.indexOf(0).let { if (it < 0) n else it }
                    String(CharArray(end) { i -> val c = b[i].toInt() and 0xFF; if (c in 0x20..0x7E) c.toChar() else '_' }).takeIf { it.isNotEmpty() }
                }
                XexFormatInfo(inline(KEY_ENTRY_POINT), inline(KEY_BASE_ADDRESS), enc, comp, payload, notes, titleId, mediaId, name)
            }
        } catch (e: IOException) {
            null
        }
    }
}
