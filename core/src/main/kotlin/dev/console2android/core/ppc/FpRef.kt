package dev.console2android.core.ppc

/**
 * Reference floating-point semantics of the modelled subset (interpreter side). FPR values are raw 64-bit patterns.
 *
 * Model (FPSCR is NOT modelled; Rc=1 forms are unsupported; no exceptions are ever trapped; rounding is always nearest-even):
 * - NaN results are made host-independent: if the arithmetic result is NaN, the first NaN operand in the order A, B, C is returned quieted
 *   (single-precision ops additionally truncate the payload to 23 bits); with no NaN operand the default NaN 0x7FF8000000000000 is returned.
 *   The NaN-operand priority order is an assumption.
 * - Single-precision ops round their operands to single first (architecturally undefined for non-single operands) and compute in single.
 * - fctiw/fctiwz leave 0xFFF80000 in the upper word (undefined by the architecture, fixed here); NaN converts to the most negative integer.
 * - Load/store single: lfs/stfs convert NaNs by moving the top 23 fraction bits (a NaN whose truncated fraction is 0 gets the quiet bit).
 */
internal object FpRef {
    private const val QUIET = 0x0008_0000_0000_0000L
    private const val DEFAULT_NAN = 0x7FF8_0000_0000_0000L
    private const val SIGN = Long.MIN_VALUE

    fun d(b: Long): Double = Double.fromBits(b)
    fun isNan(b: Long): Boolean = (b and Long.MAX_VALUE) > 0x7FF0_0000_0000_0000L

    private fun nanOf(single: Boolean, ops: List<Long>): Long {
        for (o in ops) if (isNan(o)) { val q = o or QUIET; return if (single) q and -0x2000_0000L else q }
        return DEFAULT_NAN
    }

    fun arith(kind: FpKind, single: Boolean, a: Long, b: Long, c: Long): Long {
        if (kind == FpKind.SEL) return if (d(a) >= 0.0) c else b
        if (single) {
            val fa = d(a).toFloat(); val fb = d(b).toFloat(); val fc = d(c).toFloat()
            val r: Float = when (kind) {
                FpKind.ADD -> fa + fb
                FpKind.SUB -> fa - fb
                FpKind.MUL -> fa * fc
                FpKind.DIV -> fa / fb
                FpKind.SQRT -> Math.sqrt(fb.toDouble()).toFloat()
                FpKind.MADD -> Math.fma(fa, fc, fb)
                FpKind.MSUB -> Math.fma(fa, fc, -fb)
                FpKind.NMADD -> -Math.fma(fa, fc, fb)
                FpKind.NMSUB -> -Math.fma(fa, fc, -fb)
                FpKind.SEL -> 0f
            }
            // for the negated forms the NaN test is on the magnitude path: a NaN result never has its sign changed
            return if (r.isNaN()) nanOf(true, operands(kind, a, b, c)) else r.toDouble().toRawBits()
        }
        val da = d(a); val db = d(b); val dc = d(c)
        val raw: Double = when (kind) {
            FpKind.ADD -> da + db
            FpKind.SUB -> da - db
            FpKind.MUL -> da * dc
            FpKind.DIV -> da / db
            FpKind.SQRT -> Math.sqrt(db)
            FpKind.MADD, FpKind.NMADD -> Math.fma(da, dc, db)
            FpKind.MSUB, FpKind.NMSUB -> Math.fma(da, dc, -db)
            FpKind.SEL -> 0.0
        }
        if (raw.isNaN()) return nanOf(false, operands(kind, a, b, c))
        val negate = kind == FpKind.NMADD || kind == FpKind.NMSUB
        return (if (negate) -raw else raw).toRawBits()
    }

    private fun operands(kind: FpKind, a: Long, b: Long, c: Long): List<Long> = when (kind) {
        FpKind.ADD, FpKind.SUB, FpKind.DIV -> listOf(a, b)
        FpKind.MUL -> listOf(a, c)
        FpKind.SQRT -> listOf(b)
        else -> listOf(a, b, c)
    }

    fun unary(kind: FpUnKind, b: Long): Long = when (kind) {
        FpUnKind.MR -> b
        FpUnKind.NEG -> b xor SIGN
        FpUnKind.ABS -> b and Long.MAX_VALUE
        FpUnKind.NABS -> b or SIGN
        FpUnKind.RSP -> if (isNan(b)) (b or QUIET) and -0x2000_0000L else d(b).toFloat().toDouble().toRawBits()
        FpUnKind.CTIW -> ctiw(b, false)
        FpUnKind.CTIWZ -> ctiw(b, true)
        FpUnKind.CTID -> ctid(b, false)
        FpUnKind.CTIDZ -> ctid(b, true)
        FpUnKind.CFID -> b.toDouble().toRawBits()
    }

    private fun ctiw(b: Long, trunc: Boolean): Long {
        val x = d(b)
        val i: Int = if (x.isNaN()) Int.MIN_VALUE else {
            val r = if (trunc) (if (x < 0) Math.ceil(x) else Math.floor(x)) else Math.rint(x)
            if (r >= 2147483648.0) Int.MAX_VALUE else if (r < -2147483648.0) Int.MIN_VALUE else r.toInt()
        }
        return (0xFFF8_0000L shl 32) or (i.toLong() and 0xFFFF_FFFFL)
    }

    private fun ctid(b: Long, trunc: Boolean): Long {
        val x = d(b)
        if (x.isNaN()) return Long.MIN_VALUE
        val r = if (trunc) (if (x < 0) Math.ceil(x) else Math.floor(x)) else Math.rint(x)
        return r.toLong() // saturating
    }

    /** CR field nibble: LT=8, GT=4, EQ=2, UN=1. */
    fun compare(a: Long, b: Long): Int {
        val x = d(a); val y = d(b)
        return if (x.isNaN() || y.isNaN()) 1 else if (x < y) 8 else if (x > y) 4 else 2
    }

    fun loadSingle(w: Long): Long {
        val exp = ((w ushr 23) and 0xFF).toInt(); val frac = w and 0x7FFFFF
        return if (exp == 0xFF && frac != 0L) ((w ushr 31) shl 63) or (0x7FFL shl 52) or (frac shl 29)
        else Float.fromBits(w.toInt()).toDouble().toRawBits()
    }

    fun storeSingle(b: Long): Long {
        if (isNan(b)) {
            var frac = (b ushr 29) and 0x7FFFFF
            if (frac == 0L) frac = 0x400000
            return ((b ushr 63) shl 31) or 0x7F80_0000L or frac
        }
        return d(b).toFloat().toRawBits().toLong() and 0xFFFF_FFFFL
    }
}
