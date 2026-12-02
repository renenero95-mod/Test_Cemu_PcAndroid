package dev.console2android.core.pe

/** One section-table entry of a PE32 image. Offsets are relative to the start of the image blob. */
data class PeSection(
    val name: String,
    val virtualSize: Long,
    val virtualAddress: Long,
    val rawSize: Long,
    val rawPointer: Long,
    val characteristics: Long,
) {
    val isCode: Boolean get() = (characteristics and 0x20L) != 0L
    val isExecutable: Boolean get() = (characteristics and 0x2000_0000L) != 0L
}

/** Headers of a PE32 image (information only: sections are described, nothing is relocated, imported or executed). */
data class PeImage(
    val bigEndianHeaders: Boolean,
    val machine: Int,
    val imageBase: Long,
    val entryPointRva: Long,
    val sizeOfImage: Long,
    val sections: List<PeSection>,
    /** Import data directory (index 1 of the optional header's data directories); 0 when absent. */
    val importDirRva: Long = 0,
    val importDirSize: Long = 0,
) {
    val isPowerPc: Boolean get() = machine in 0x1F0..0x1F3
    fun machineName(): String = when (machine) {
        0x1F0 -> "PowerPC (little-endian)"; 0x1F1 -> "PowerPC with FPU"; 0x1F2 -> "PowerPC (big-endian)"; 0x1F3 -> "PowerPC 64-bit"
        else -> "machine 0x${machine.toString(16)}"
    }
}

sealed interface PeResult {
    data class Success(val image: PeImage) : PeResult
    data class NotPe(val reason: String) : PeResult
}

/**
 * Parser for PE32 headers. Header byte order is auto-detected (both are tried, the first that yields a consistent PE32
 * header wins) because the byte order used by console images could not be confirmed offline; synthetic images only.
 */
object PeParser {
    const val MAX_SECTIONS = 96

    fun parse(b: ByteArray): PeResult {
        if (b.size < 0x40 || b[0] != 'M'.code.toByte() || b[1] != 'Z'.code.toByte()) return PeResult.NotPe("no MZ signature")
        var last = "inconsistent PE headers"
        for (big in listOf(true, false)) {
            when (val r = tryParse(b, big)) {
                is PeResult.Success -> return r
                is PeResult.NotPe -> last = r.reason
            }
        }
        return PeResult.NotPe(last)
    }

    private fun tryParse(b: ByteArray, big: Boolean): PeResult {
        fun u16(o: Int): Int = if (o < 0 || o + 2 > b.size) -1 else if (big) ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF) else ((b[o + 1].toInt() and 0xFF) shl 8) or (b[o].toInt() and 0xFF)
        fun u32(o: Int): Long {
            if (o < 0 || o + 4 > b.size) return -1
            var v = 0L
            for (k in 0 until 4) { val x = (b[if (big) o + k else o + 3 - k].toLong() and 0xFF); v = (v shl 8) or x }
            return v
        }
        val lfanew = u32(0x3C)
        if (lfanew < 0x40 || lfanew + 24 > b.size) return PeResult.NotPe("PE header offset out of range")
        val p = lfanew.toInt()
        if (b[p] != 'P'.code.toByte() || b[p + 1] != 'E'.code.toByte() || b[p + 2] != 0.toByte() || b[p + 3] != 0.toByte()) return PeResult.NotPe("no PE signature")
        val machine = u16(p + 4); val nSections = u16(p + 6); val optSize = u16(p + 20)
        if (nSections !in 1..MAX_SECTIONS) return PeResult.NotPe("implausible section count $nSections")
        val opt = p + 24
        if (optSize < 96 || opt + optSize > b.size) return PeResult.NotPe("optional header out of range")
        if (u16(opt) != 0x10B) return PeResult.NotPe("not a PE32 optional header")
        val entry = u32(opt + 16); val imageBase = u32(opt + 28); val sizeOfImage = u32(opt + 56)
        val table = opt + optSize
        if (table + nSections * 40 > b.size) return PeResult.NotPe("section table out of range")
        val sections = ArrayList<PeSection>()
        for (i in 0 until nSections) {
            val o = table + i * 40
            val name = String(CharArray(8) { k -> val c = b[o + k].toInt() and 0xFF; if (c in 0x21..0x7E) c.toChar() else '\u0000' }).trimEnd('\u0000')
            sections += PeSection(name, u32(o + 8), u32(o + 12), u32(o + 16), u32(o + 20), u32(o + 36))
        }
        // data directories start at optional-header offset 96 (PE32); entry 1 = import table
        val nDirs = if (optSize >= 96) u32(opt + 92) else 0L
        val impRva = if (nDirs >= 2 && optSize >= 112) u32(opt + 104) else 0L
        val impSize = if (nDirs >= 2 && optSize >= 112) u32(opt + 108) else 0L
        return PeResult.Success(PeImage(big, machine, imageBase, entry, sizeOfImage, sections, maxOf(impRva, 0), maxOf(impSize, 0)))
    }
}
