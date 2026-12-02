package dev.console2android.core.ir

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Floating-point semantics for the IR executor. Written independently of ppc/FpRef.kt (BigDecimal/BigInteger based conversions,
 * explicit bit manipulation) but implementing the same documented model; the differential tests compare the two.
 */
internal object FpIr {
    private val SIGN_BIT = 1L shl 63
    private fun exponentAllOnes(b: Long) = ((b ushr 52) and 0x7FF) == 0x7FFL
    fun nan(b: Long) = exponentAllOnes(b) && (b and 0xF_FFFF_FFFF_FFFFL) != 0L

    private fun firstNan(single: Boolean, ops: List<Long>): Long {
        val hit = ops.firstOrNull { nan(it) } ?: return 0x7FF8_0000_0000_0000L
        val quiet = hit or (1L shl 51)
        return if (single) quiet and (0xFFFF_FFFFL shl 32 or 0xE000_0000L) else quiet
    }

    fun bin(kind: FBinKind, single: Boolean, a: Long, b: Long): Long {
        val da = Double.fromBits(a); val db = Double.fromBits(b)
        val order = listOf(a, b)
        if (single) {
            val fa = da.toFloat(); val fb = db.toFloat()
            val r = when (kind) { FBinKind.ADD -> fa + fb; FBinKind.SUB -> fa - fb; FBinKind.MUL -> fa * fb; FBinKind.DIV -> fa / fb }
            return if (r.isNaN()) firstNan(true, order) else r.toDouble().toRawBits()
        }
        val r = when (kind) { FBinKind.ADD -> da + db; FBinKind.SUB -> da - db; FBinKind.MUL -> da * db; FBinKind.DIV -> da / db }
        return if (r.isNaN()) firstNan(false, order) else r.toRawBits()
    }

    fun fma(kind: FFmaKind, single: Boolean, a: Long, c: Long, b: Long): Long {
        val order = listOf(a, b, c)
        val subtract = kind == FFmaKind.MSUB || kind == FFmaKind.NMSUB
        val negate = kind == FFmaKind.NMADD || kind == FFmaKind.NMSUB
        if (single) {
            val fa = Double.fromBits(a).toFloat(); val fc = Double.fromBits(c).toFloat(); val fb = Double.fromBits(b).toFloat()
            val r = Math.fma(fa, fc, if (subtract) -fb else fb)
            if (r.isNaN()) return firstNan(true, order)
            return (if (negate) -r else r).toDouble().toRawBits()
        }
        val r = Math.fma(Double.fromBits(a), Double.fromBits(c), if (subtract) -Double.fromBits(b) else Double.fromBits(b))
        if (r.isNaN()) return firstNan(false, order)
        return (if (negate) -r else r).toRawBits()
    }

    fun sqrt(single: Boolean, b: Long): Long {
        val x = Double.fromBits(b)
        val r = if (single) Math.sqrt(x.toFloat().toDouble()).toFloat().toDouble() else Math.sqrt(x)
        return if (r.isNaN()) firstNan(single, listOf(b)) else r.toRawBits()
    }

    fun sel(a: Long, c: Long, b: Long): Long = if (Double.fromBits(a) >= 0.0) c else b

    fun rsp(b: Long): Long = if (nan(b)) firstNan(true, listOf(b)) else Double.fromBits(b).toFloat().toDouble().toRawBits()

    /** Integer conversion with saturation, via exact decimal arithmetic. */
    private fun toInteger(b: Long, trunc: Boolean, lo: BigInteger, hi: BigInteger): BigInteger {
        val x = Double.fromBits(b)
        if (x.isNaN()) return lo
        if (x.isInfinite()) return if (x > 0) hi else lo
        val r = BigDecimal(x).setScale(0, if (trunc) RoundingMode.DOWN else RoundingMode.HALF_EVEN).toBigInteger()
        return r.max(lo).min(hi)
    }

    fun ctiw(b: Long, trunc: Boolean): Long {
        val v = toInteger(b, trunc, BigInteger.valueOf(Int.MIN_VALUE.toLong()), BigInteger.valueOf(Int.MAX_VALUE.toLong())).toLong()
        return (0xFFF8_0000L shl 32) or (v and 0xFFFF_FFFFL)
    }

    fun ctid(b: Long, trunc: Boolean): Long =
        toInteger(b, trunc, BigInteger.valueOf(Long.MIN_VALUE), BigInteger.valueOf(Long.MAX_VALUE)).toLong()

    /** long -> double with round-to-nearest-even, done on the integer bits. */
    fun cfid(v: Long): Long {
        if (v == 0L) return 0L
        val m = BigInteger.valueOf(v).abs()
        val bl = m.bitLength()
        val magnitude: Double = if (bl <= 53) m.toLong().toDouble() else {
            val shift = bl - 53
            var q = m.shiftRight(shift)
            val rem = m.subtract(q.shiftLeft(shift))
            val half = BigInteger.ONE.shiftLeft(shift - 1)
            val cmp = rem.compareTo(half)
            if (cmp > 0 || (cmp == 0 && q.testBit(0))) q = q.add(BigInteger.ONE)
            Math.scalb(q.toLong().toDouble(), shift)
        }
        return (if (v < 0) -magnitude else magnitude).toRawBits()
    }

    fun neg(b: Long) = b xor SIGN_BIT
    fun abs(b: Long) = b and SIGN_BIT.inv()
    fun nabs(b: Long) = b or SIGN_BIT

    /** CR nibble: LT=8, GT=4, EQ=2, UN=1. Exact comparison through decimal values; infinities are ranked outside the finite range. */
    fun compare(a: Long, b: Long): Int {
        if (nan(a) || nan(b)) return 1
        val da = Double.fromBits(a); val db = Double.fromBits(b)
        fun rank(d: Double) = if (d == Double.POSITIVE_INFINITY) 1 else if (d == Double.NEGATIVE_INFINITY) -1 else 0
        val ra = rank(da); val rb = rank(db)
        val c = if (ra != 0 || rb != 0) ra.compareTo(rb) else BigDecimal(da).compareTo(BigDecimal(db))
        return if (c < 0) 8 else if (c > 0) 4 else 2
    }

    fun loadSingle(w: Long): Long {
        val sign = (w ushr 31) and 1; val exp = (w ushr 23) and 0xFF; val frac = w and 0x7FFFFF
        if (exp == 0xFFL && frac != 0L) return (sign shl 63) or (0x7FFL shl 52) or (frac shl 29)
        return java.lang.Float.intBitsToFloat(w.toInt()).toDouble().toRawBits()
    }

    fun storeSingle(b: Long): Long {
        if (nan(b)) {
            val f = (b and 0xF_FFFF_FFFF_FFFFL) ushr 29
            val frac = if (f == 0L) 0x400000L else f
            return (((b ushr 63) and 1L) shl 31) or 0x7F80_0000L or frac
        }
        return java.lang.Float.floatToRawIntBits(Double.fromBits(b).toFloat()).toLong() and 0xFFFF_FFFFL
    }
}
