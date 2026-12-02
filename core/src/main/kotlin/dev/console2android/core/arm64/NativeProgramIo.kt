package dev.console2android.core.arm64

/**
 * Canonical text index of a [NativeProgram] (stored next to the raw code blob in a Converted Game Package). The index carries no code, only the segment table and the
 * coverage report; the code blob is bound to it by the package manifest hashes. [parse] validates every range, so a damaged or hostile index is rejected, never trusted.
 */
object NativeProgramIo {
    const val FORMAT = "C2ANATIVE 1"

    fun writeIndex(np: NativeProgram): String = buildString {
        append(FORMAT).append('\n')
        append("codegen ").append(A64CodeGen.VERSION).append('\n')
        append("addr32 ").append(if (np.addr32) 1 else 0).append('\n')
        append("code ").append(np.code.size).append('\n')
        append("coverage ").append(np.coverage.totalSteps).append(' ').append(np.coverage.nativeSteps).append('\n')
        for ((k, v) in np.coverage.notNative.toSortedMap()) append("notnative ").append(k).append(' ').append(v).append('\n')
        for (s in np.segments.sortedBy { it.startPc }) {
            append("seg ").append(s.startPc.toString(16)).append(' ').append(s.codeOffset).append(' ').append(s.codeSize).append(' ').append(if (s.terminator) 1 else 0).append(' ')
            append(if (s.stepPcs.isEmpty()) "-" else s.stepPcs.joinToString(",") { it.toString(16) }).append('\n')
        }
    }

    /** Null when the index is malformed or does not fit [code]. */
    fun parse(index: String, code: ByteArray): NativeProgram? {
        val lines = index.split('\n').let { if (it.lastOrNull() == "") it.dropLast(1) else it }
        if (lines.firstOrNull() != FORMAT) return null
        var addr32: Boolean? = null; var codeSize = -1; var total = -1; var native = -1
        val notNative = sortedMapOf<String, Int>(); val segs = ArrayList<NativeSegment>()
        var codegen: String? = null
        for (l in lines.drop(1)) {
            val p = l.split(' ')
            try {
                when (p[0]) {
                    "codegen" -> { if (p.size != 2) return null; codegen = p[1] }
                    "addr32" -> { if (p.size != 2 || p[1] !in listOf("0", "1")) return null; addr32 = p[1] == "1" }
                    "code" -> { if (p.size != 2) return null; codeSize = p[1].toInt() }
                    "coverage" -> { if (p.size != 3) return null; total = p[1].toInt(); native = p[2].toInt() }
                    "notnative" -> { if (p.size != 3) return null; notNative[p[1]] = p[2].toInt() }
                    "seg" -> {
                        if (p.size != 6) return null
                        val pcs = if (p[5] == "-") LongArray(0) else p[5].split(',').map { java.lang.Long.parseUnsignedLong(it, 16) }.toLongArray()
                        segs += NativeSegment(java.lang.Long.parseUnsignedLong(p[1], 16), pcs, p[4] == "1", p[2].toInt(), p[3].toInt())
                    }
                    else -> return null
                }
            } catch (e: NumberFormatException) { return null }
        }
        if (addr32 == null || codegen != A64CodeGen.VERSION || codeSize != code.size || total < 0 || native < 0 || native > total) return null
        var prevEnd = 0
        for (s in segs.sortedBy { it.codeOffset }) {
            if (s.codeOffset < prevEnd || s.codeOffset % 4 != 0 || s.codeSize <= 0 || s.codeSize % 4 != 0 || s.codeOffset.toLong() + s.codeSize > code.size) return null
            prevEnd = s.codeOffset + s.codeSize
        }
        if (segs.map { it.startPc }.toSet().size != segs.size) return null
        return NativeProgram(addr32, code, segs, NativeCoverage(total, native, notNative))
    }
}
