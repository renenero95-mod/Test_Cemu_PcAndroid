package dev.console2android.core.convert

import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1ParseResult
import dev.console2android.core.library.SourceKind
import dev.console2android.core.pe.PeLoadResult
import dev.console2android.core.pe.PeLoader
import dev.console2android.core.xex.PayloadClass
import dev.console2android.core.xex.XexFormatInfo
import dev.console2android.core.xex.XexHeaderProbe
import dev.console2android.core.xex.XexProbeResult
import java.io.File
import java.io.IOException

/** Outcome of turning a stored source into a [GuestImage]. */
internal sealed interface SourceLoad {
    class Ok(val image: GuestImage) : SourceLoad
    /** Valid input that this app cannot convert (reason is shown to the person; never "fixed" by guessing). */
    class Unsupported(val code: String, val message: String) : SourceLoad
    /** Parse failure with the underlying structured events. */
    class Malformed(val events: List<dev.console2android.core.diag.DiagnosticEvent>) : SourceLoad
    class Failed(val code: String, val message: String) : SourceLoad
}

/**
 * Source → guest image. FX1: the synthetic container. PE: a PowerPC PE32 file mapped at its preferred base. XEX2: only when the file-format info
 * header says the payload is neither encrypted nor compressed, in which case the payload at the header's data offset is treated as a memory-layout
 * PE image (unconfirmed assumption for real files; synthetic data only). Encrypted or compressed payloads are never read: no decryption or decompression exists.
 */
internal object SourceImages {
    /** Larger PE/XEX sources are refused before being read into memory. */
    const val MAX_PE_SOURCE_BYTES = 96L * 1024 * 1024

    fun supports(kind: SourceKind) = kind == SourceKind.C2AFX1 || kind == SourceKind.PE || kind == SourceKind.XEX2

    fun load(kind: SourceKind, file: File): SourceLoad {
        return try {
            when (kind) {
                SourceKind.C2AFX1 -> when (val r = Fx1.parse(file.readBytes())) {
                    is Fx1ParseResult.Failure -> SourceLoad.Malformed(r.events)
                    is Fx1ParseResult.Success -> SourceLoad.Ok(GuestImage.fromFx1(r.image))
                }
                SourceKind.PE -> {
                    if (file.length() > MAX_PE_SOURCE_BYTES) return SourceLoad.Unsupported("PE-TOO-LARGE", "The PE file is larger than ${MAX_PE_SOURCE_BYTES shr 20} MiB.")
                    fromPe(file.readBytes(), memoryLayout = false, what = "PE image")
                }
                SourceKind.XEX2 -> loadXex(file)
                else -> SourceLoad.Unsupported("FORMAT-UNSUPPORTED", "Conversion of $kind sources is not implemented.")
            }
        } catch (e: IOException) {
            SourceLoad.Failed("SOURCE-READ", "The source could not be read (${e.javaClass.simpleName}).")
        } catch (e: OutOfMemoryError) {
            SourceLoad.Failed("SOURCE-MEMORY", "Not enough memory to read the source.")
        }
    }

    private fun fromPe(blob: ByteArray, memoryLayout: Boolean, what: String): SourceLoad = when (val r = PeLoader.load(blob, memoryLayout)) {
        is PeLoadResult.Refused -> SourceLoad.Unsupported("PE-REFUSED", "The $what was not loaded: ${r.reason}.")
        is PeLoadResult.Loaded -> {
            val (img, why) = GuestImage.fromPe(r.image)
            if (img == null) SourceLoad.Unsupported("PE-REFUSED", "The $what was not loaded: $why.") else SourceLoad.Ok(img)
        }
    }

    private fun loadXex(file: File): SourceLoad {
        val info = XexFormatInfo.read(file) ?: return SourceLoad.Unsupported("FORMAT-UNSUPPORTED", "The XEX header could not be read.")
        when (info.payload) {
            PayloadClass.ENCRYPTED -> return SourceLoad.Unsupported("FORMAT-UNSUPPORTED", " The XEX payload is encrypted; decryption is not implemented and will not be added.")
            PayloadClass.COMPRESSED -> return SourceLoad.Unsupported("FORMAT-UNSUPPORTED", " The XEX payload is compressed; decompression is not implemented.")
            PayloadClass.UNKNOWN -> return SourceLoad.Unsupported("FORMAT-UNSUPPORTED", " The XEX payload state could not be determined.")
            PayloadClass.PLAIN -> {}
        }
        val size = file.length()
        val prefix = file.inputStream().use { s -> ByteArray(minOf(size, 64L * 1024).toInt()).also { var o = 0; while (o < it.size) { val n = s.read(it, o, it.size - o); if (n < 0) break; o += n } } }
        val header = (XexHeaderProbe.probe(prefix, size) as? XexProbeResult.Parsed)?.header
            ?: return SourceLoad.Unsupported("FORMAT-UNSUPPORTED", " The XEX payload is not encrypted or compressed, but the header could not be parsed.")
        val off = header.peDataOffset
        if (off < XexHeaderProbe.BASE_HEADER_SIZE || off + 0x40 > size) return SourceLoad.Unsupported("FORMAT-UNSUPPORTED", " The XEX payload is not encrypted or compressed, but the data offset 0x${off.toString(16)} is outside the file.")
        val len = size - off
        if (len > MAX_PE_SOURCE_BYTES) return SourceLoad.Unsupported("PE-TOO-LARGE", "The XEX payload is larger than ${MAX_PE_SOURCE_BYTES shr 20} MiB.")
        val blob = file.inputStream().use { s ->
            var skipped = 0L
            while (skipped < off) { val n = s.skip(off - skipped); if (n <= 0) throw IOException("skip"); skipped += n }
            ByteArray(len.toInt()).also { var o = 0; while (o < it.size) { val n = s.read(it, o, it.size - o); if (n < 0) throw IOException("eof"); o += n } }
        }
        return when (val r = fromPe(blob, memoryLayout = true, what = "XEX payload")) {
            is SourceLoad.Unsupported -> SourceLoad.Unsupported("FORMAT-UNSUPPORTED", " The XEX payload is not encrypted or compressed, but it could not be loaded as a PowerPC PE image: ${r.message.substringAfter(": ")}")
            else -> r
        }
    }
}
