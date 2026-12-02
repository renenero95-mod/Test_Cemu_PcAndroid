package dev.console2android.core.xex

import dev.console2android.core.pe.PeLoadResult
import dev.console2android.core.pe.PeLoader
import dev.console2android.core.pe.PeParser
import dev.console2android.core.pe.PeResult
import dev.console2android.core.pe.PpcCoverage
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Static report about the PE image inside an XEX2 whose payload is stored in the clear (not encrypted, not compressed).
 * For encrypted or compressed payloads nothing is read: decryption/decompression is not implemented and will not be added.
 * Nothing is relocated, imported, loaded or executed; code sections are only decoded to measure instruction coverage.
 * Layout assumptions (payload = memory-layout image at the header's data offset; PE headers auto-detected) are unconfirmed
 * for real files and exercised on synthetic data only.
 */
object XexPayloadReport {
    private const val HEADER_READ = 8192
    private const val MAX_SCAN_BYTES = 64L * 1024 * 1024

    private fun mappingLine(raf: RandomAccessFile, peOff: Long, size: Long): String {
        val len = size - peOff
        if (len > MAX_SCAN_BYTES) return "Static mapping: not attempted (payload larger than ${MAX_SCAN_BYTES shr 20} MiB)."
        val blob = ByteArray(len.toInt()).also { raf.seek(peOff); raf.readFully(it) }
        return when (val r = PeLoader.load(blob, memoryLayout = true)) {
            is PeLoadResult.Refused -> "Static mapping: refused - ${r.reason}."
            is PeLoadResult.Loaded -> "Static mapping: ok, ${r.image.regions.size - 1} section(s) at their preferred base, entry 0x${r.image.entry.toString(16)}. No imports are resolved, so this is not runnable by itself."
        }
    }

    fun describe(file: File): String {
        val info = XexFormatInfo.read(file) ?: return "Header not readable as XEX2."
        when (info.payload) {
            PayloadClass.ENCRYPTED -> return "Payload is encrypted. It is not read: this app does not decrypt anything, so no code analysis is possible."
            PayloadClass.COMPRESSED -> return "Payload is compressed (${XexFormatInfo.compressionName(info.compressionCode)}). Decompression is not implemented, so no code analysis is possible."
            PayloadClass.UNKNOWN -> return "Payload type unknown (file-format info not readable); nothing analysed."
            PayloadClass.PLAIN -> {}
        }
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val size = raf.length()
                val prefix = ByteArray(minOf(size, 64L * 1024).toInt()).also { raf.readFully(it) }
                val header = (XexHeaderProbe.probe(prefix, size) as? XexProbeResult.Parsed)?.header ?: return "Header not parseable."
                val peOff = header.peDataOffset
                if (peOff < XexHeaderProbe.BASE_HEADER_SIZE || peOff + 0x40 > size) return "Data offset 0x${peOff.toString(16)} is outside the file."
                val head = ByteArray(minOf(HEADER_READ.toLong(), size - peOff).toInt()).also { raf.seek(peOff); raf.readFully(it) }
                val pe = when (val r = PeParser.parse(head)) {
                    is PeResult.NotPe -> return "Payload is not a readable PE image: ${r.reason}."
                    is PeResult.Success -> r.image
                }
                val sb = StringBuilder()
                sb.append("PE image: ${pe.machineName()}, ${pe.sections.size} sections, image base 0x${pe.imageBase.toString(16)}, entry RVA 0x${pe.entryPointRva.toString(16)}, headers ${if (pe.bigEndianHeaders) "big" else "little"}-endian.")
                if (!pe.isPowerPc) { sb.append(" Not PowerPC: no coverage computed."); return sb.toString() }
                var budget = MAX_SCAN_BYTES
                val parts = ArrayList<PpcCoverage>()
                for (s in pe.sections) {
                    sb.append("\n• ${s.name.ifEmpty { "(unnamed)" }}: VA 0x${s.virtualAddress.toString(16)}, size 0x${s.virtualSize.toString(16)}${if (s.isExecutable || s.isCode) ", code" else ""}")
                    if (!(s.isExecutable || s.isCode)) continue
                    val len = minOf(if (s.rawSize > 0) s.rawSize else s.virtualSize, s.virtualSize.coerceAtLeast(s.rawSize)).coerceAtLeast(0)
                    // payload is treated as a memory-layout image (offset = virtual address); the raw pointer is the fallback
                    val start = if (peOff + s.virtualAddress + len <= size) s.virtualAddress else s.rawPointer
                    if (start < 0 || len <= 0 || peOff + start + len > size || len > budget) { sb.append(" - skipped (outside file or scan limit)"); continue }
                    if (start != s.rawPointer) sb.append(" (raw pointer 0x${s.rawPointer.toString(16)} differs from VA; VA used)")
                    val buf = ByteArray(len.toInt()); raf.seek(peOff + start); raf.readFully(buf); budget -= len
                    val cov = PpcCoverage.scan(buf, bigEndian = pe.machine != 0x1F0)
                    parts += cov
                    sb.append(" - ").append(cov.describe())
                }
                if (parts.size > 1) sb.append("\nAll code: ").append(PpcCoverage.merge(parts).describe())
                sb.append("\n").append(mappingLine(raf, peOff, size))
                if (parts.isNotEmpty()) sb.append("\nCoverage is a static upper bound on what is missing; running real code would additionally need an import/kernel layer, which is not implemented.")
                sb.toString()
            }
        } catch (e: IOException) {
            "Could not read the payload (${e.javaClass.simpleName})."
        }
    }
}
