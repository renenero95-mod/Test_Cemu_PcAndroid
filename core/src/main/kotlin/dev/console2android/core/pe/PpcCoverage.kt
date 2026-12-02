package dev.console2android.core.pe

import dev.console2android.core.ppc.PpcDecoder
import dev.console2android.core.ppc.Unsupported

/**
 * Static coverage of a code region against the modelled PowerPC subset: every aligned word is decoded (never executed).
 * Words inside code sections that are data (jump tables, literals) count as unsupported, so this is an upper bound on what
 * is missing, not an exact instruction count.
 */
data class PpcCoverage(
    val totalWords: Long,
    val zeroWords: Long,
    val supportedWords: Long,
    val unsupportedByKey: Map<String, Long>,
) {
    val unsupportedWords: Long get() = totalWords - zeroWords - supportedWords
    val nonZeroWords: Long get() = totalWords - zeroWords
    fun percentSupported(): Double = if (nonZeroWords == 0L) 100.0 else supportedWords * 100.0 / nonZeroWords

    fun describe(top: Int = 10): String {
        val sb = StringBuilder("$totalWords words ($zeroWords zero/padding): ${"%.1f".format(percentSupported())}% of the others decode to the modelled subset")
        if (unsupportedByKey.isNotEmpty()) {
            sb.append("; most frequent unsupported: ")
            sb.append(unsupportedByKey.entries.sortedByDescending { it.value }.take(top).joinToString(", ") { "${it.key}×${it.value}" })
        }
        return sb.toString()
    }

    companion object {
        /** Histogram key: primary opcode, plus the extended opcode for the opcodes that have one. */
        fun keyOf(w: Int): String {
            val op = w ushr 26
            return when (op) {
                31 -> "op31/xo${(w ushr 1) and 0x3FF}"
                19 -> "op19/xo${(w ushr 1) and 0x3FF}"
                59, 63 -> "op$op/xo${(w ushr 1) and 0x3FF}"
                4 -> "op4(vmx)"
                else -> "op$op"
            }
        }

        fun scan(code: ByteArray, bigEndian: Boolean = true): PpcCoverage {
            var total = 0L; var zero = 0L; var ok = 0L
            val bad = HashMap<String, Long>()
            var i = 0
            while (i + 4 <= code.size) {
                val w = if (bigEndian) ((code[i].toInt() and 0xFF) shl 24) or ((code[i + 1].toInt() and 0xFF) shl 16) or ((code[i + 2].toInt() and 0xFF) shl 8) or (code[i + 3].toInt() and 0xFF)
                else ((code[i + 3].toInt() and 0xFF) shl 24) or ((code[i + 2].toInt() and 0xFF) shl 16) or ((code[i + 1].toInt() and 0xFF) shl 8) or (code[i].toInt() and 0xFF)
                total++
                if (w == 0) zero++
                else if (PpcDecoder.decode(w) is Unsupported) bad.merge(keyOf(w), 1L, Long::plus) else ok++
                i += 4
            }
            return PpcCoverage(total, zero, ok, bad)
        }

        fun merge(parts: List<PpcCoverage>): PpcCoverage {
            val m = HashMap<String, Long>()
            parts.forEach { p -> p.unsupportedByKey.forEach { (k, v) -> m.merge(k, v, Long::plus) } }
            return PpcCoverage(parts.sumOf { it.totalWords }, parts.sumOf { it.zeroWords }, parts.sumOf { it.supportedWords }, m)
        }
    }
}
