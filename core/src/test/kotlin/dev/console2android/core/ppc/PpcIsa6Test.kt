package dev.console2android.core.ppc

import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1Image
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.console2android.core.ppc.PpcAsm as A

/** Hand-computed expectations for the floating-point subset (ISA 6). */
class PpcIsa6Test {
    private fun b(d: Double) = d.toRawBits()
    private fun dbl(l: Long) = Double.fromBits(l)
    private val base = 0x2000_0000L
    private val exit = intArrayOf(A.li(0, 2), A.sc())

    private fun data(): ByteArray {
        val d = ByteArray(64)
        fun put(o: Int, v: Long, n: Int) { for (k in 0 until n) d[o + k] = (v ushr (8 * (n - 1 - k))).toByte() }
        put(0, b(1.5), 8); put(8, b(-2.25), 8); put(16, 0x40200000L, 4) /* 2.5f */; put(20, 0x7FC00001L, 4) /* quiet NaN, payload 1 */
        return d
    }

    private fun run(vararg words: Int, setup: (PpcState) -> Unit = {}): RunResult {
        val img = Fx1Image(0, A.assemble(*words), data())
        val st = Fx1.initialState(img); st.gpr[11] = base; setup(st)
        return PpcInterpreter(Fx1.newMemory(img)).run(st, 10_000)
    }
    private fun f(r: RunResult, i: Int) = r.state.fpr[i]
    private fun fv(vararg v: Pair<Int, Long>): (PpcState) -> Unit = { s -> for ((i, x) in v) s.fpr[i] = x }
    private fun cr(r: RunResult, f: Int) = (r.state.cr ushr (28 - 4 * f)) and 0xF

    @Test fun loadsAndStores() {
        val r = run(A.lfd(1, 0, 11), A.lfd(2, 8, 11), A.lfs(3, 16, 11), A.stfd(1, 32, 11), A.stfs(3, 40, 11), A.lfd(4, 32, 11), A.lwz(5, 40, 11), *exit)
        assertEquals(b(1.5), f(r, 1)); assertEquals(b(-2.25), f(r, 2)); assertEquals(b(2.5), f(r, 3)); assertEquals(b(1.5), f(r, 4))
        assertEquals(0x40200000L, r.state.gpr[5])
    }

    @Test fun singleNanLoadKeepsThePayloadBits() {
        val r = run(A.lfs(1, 20, 11), A.stfs(1, 24, 11), A.lwz(5, 24, 11), *exit)
        assertEquals(0x7FF8_0000_2000_0000L, f(r, 1)) // fraction 0x400001 moved to the top of the double fraction
        assertEquals(0x7FC00001L, r.state.gpr[5])
    }

    @Test fun storingASignallingNanWhosePayloadIsOnlyInTheLowBitsKeepsItAsNanNotInfinity() {
        val r = run(A.stfs(1, 24, 11), A.lwz(5, 24, 11), *exit, setup = fv(1 to 0x7FF0_0000_0000_0001L))
        assertEquals(0x7FC0_0000L, r.state.gpr[5]) // exponent all ones, quiet bit set: never 0x7F800000 (infinity)
    }

    @Test fun updateAndIndexedForms() {
        val a = run(A.lfdu(1, 8, 11), A.lfdux(2, 11, 4), A.stfdux(1, 11, 4), A.stfsu(1, 4, 11), *exit, setup = { it.gpr[4] = 8 })
        assertEquals(b(-2.25), f(a, 1)); assertEquals(base + 8 + 8 + 8 + 4, a.state.gpr[11])
        val x = run(A.lfdx(1, 11, 4), A.lfsx(2, 11, 5), A.stfdx(1, 11, 6), A.lfd(3, 40, 11), *exit, setup = { it.gpr[4] = 8; it.gpr[5] = 16; it.gpr[6] = 40 })
        assertEquals(b(-2.25), f(x, 1)); assertEquals(b(2.5), f(x, 2)); assertEquals(b(-2.25), f(x, 3))
        val s = run(A.lfsux(1, 11, 5), A.stfsx(1, 11, 6), A.lwz(7, 24, 11), *exit, setup = { it.gpr[5] = 16; it.gpr[6] = 24 })
        assertEquals(b(2.5), f(s, 1)); assertEquals(0x40200000L, s.state.gpr[7] and 0xFFFF_FFFFL); assertEquals(base + 16, s.state.gpr[11])
    }

    @Test fun faultingAccessesDoNotUpdateTheBase() {
        for (w in listOf(A.lfdu(1, 4, 11), A.lfsu(1, 2, 11), A.stfdu(1, 4, 11), A.lfdu(1, 64, 11))) {
            val r = run(w, *exit)
            assertEquals(StopKind.FAULT, r.stop); assertEquals(base, r.state.gpr[11])
        }
    }

    @Test fun basicArithmetic() {
        val v = fv(1 to b(1.5), 2 to b(2.25), 3 to b(4.0), 4 to b(2.25))
        val r = run(A.fadd(5, 1, 2), A.fsub(6, 1, 2), A.fmul(7, 1, 3), A.fdiv(8, 3, 1), A.fsqrt(9, 4), *exit, setup = v)
        assertEquals(b(3.75), f(r, 5)); assertEquals(b(-0.75), f(r, 6)); assertEquals(b(6.0), f(r, 7)); assertEquals(b(4.0 / 1.5), f(r, 8)); assertEquals(b(1.5), f(r, 9))
        val z = run(A.fdiv(5, 1, 2), A.fdiv(6, 3, 2), *exit, setup = fv(1 to b(1.0), 2 to b(0.0), 3 to b(-1.0)))
        assertEquals(b(Double.POSITIVE_INFINITY), f(z, 5)); assertEquals(b(Double.NEGATIVE_INFINITY), f(z, 6)) // no trap, FPSCR not modelled
    }

    @Test fun fusedMultiplyAddFamily() {
        val v = fv(1 to b(2.0), 2 to b(1.0), 3 to b(3.0))   // fra=1 (2.0), frb=2 (1.0), frc=3 (3.0)
        val r = run(A.fmadd(5, 1, 3, 2), A.fmsub(6, 1, 3, 2), A.fnmadd(7, 1, 3, 2), A.fnmsub(8, 1, 3, 2), *exit, setup = v)
        assertEquals(b(7.0), f(r, 5)); assertEquals(b(5.0), f(r, 6)); assertEquals(b(-7.0), f(r, 7)); assertEquals(b(-5.0), f(r, 8))
        val e = Math.ulp(1.0)
        val fused = run(A.fmadd(5, 1, 3, 2), *exit, setup = fv(1 to b(1.0 + e), 3 to b(1.0 - e / 2), 2 to b(-1.0))) // (1+2^-52)(1-2^-53) - 1 : single rounding
        assertEquals(b(Math.fma(1.0 + e, 1.0 - e / 2, -1.0)), f(fused, 5)); assertTrue(dbl(f(fused, 5)) != 0.0)
    }

    @Test fun singlePrecisionOpsRoundToSingle() {
        val v = fv(1 to b(0.1f.toDouble()), 2 to b(0.2f.toDouble()), 3 to b(3.0))
        val r = run(A.fadds(5, 1, 2), A.fmuls(6, 1, 3), A.fdivs(7, 1, 2), A.fsqrts(8, 3), A.fmadd(9, 1, 3, 2, single = true), *exit, setup = v)
        assertEquals(b((0.1f + 0.2f).toDouble()), f(r, 5)); assertEquals(b((0.1f * 3.0f).toDouble()), f(r, 6)); assertEquals(b((0.1f / 0.2f).toDouble()), f(r, 7))
        assertEquals(b(Math.sqrt(3.0).toFloat().toDouble()), f(r, 8)); assertEquals(b(Math.fma(0.1f, 3.0f, 0.2f).toDouble()), f(r, 9))
    }

    @Test fun selectMoveAndSignOps() {
        val r = run(A.fsel(5, 1, 3, 4), A.fsel(6, 2, 3, 4), A.fsel(7, 6, 3, 4), A.fsel(8, 8, 3, 4), A.fmr(9, 3), A.fneg(10, 3), A.fabs(11, 12), A.fnabs(13, 3), *exit,
            setup = fv(1 to b(-1.0), 2 to b(-0.0), 6 to b(0.0), 8 to 0x7FF8_0000_0000_0000L, 3 to b(10.0), 4 to b(20.0), 12 to b(-7.5)))
        assertEquals(b(20.0), f(r, 5)) // fra < 0 -> frb
        assertEquals(b(10.0), f(r, 6)) // -0.0 >= 0 -> frc
        assertEquals(b(10.0), f(r, 7)) // 0.0 -> frc
        assertEquals(b(20.0), f(r, 8)) // NaN -> frb
        assertEquals(b(10.0), f(r, 9)); assertEquals(b(-10.0), f(r, 10)); assertEquals(b(7.5), f(r, 11)); assertEquals(b(-10.0), f(r, 13))
    }

    @Test fun roundToSingle() {
        val r = run(A.frsp(5, 1), A.frsp(6, 2), *exit, setup = fv(1 to b(0.1), 2 to b(1e300)))
        assertEquals(b(0.1f.toDouble()), f(r, 5)); assertEquals(b(Double.POSITIVE_INFINITY), f(r, 6))
    }

    @Test fun integerConversions() {
        val r = run(A.fctiwz(5, 1), A.fctiwz(6, 2), A.fctiwz(7, 3), A.fctiwz(8, 4), A.fctiw(9, 25), A.fctiw(10, 26), A.fctiw(11, 27), *exit,
            setup = fv(1 to b(3.9), 2 to b(-3.9), 3 to b(1e10), 4 to 0x7FF8_0000_0000_0000L, 25 to b(2.5), 26 to b(3.5), 27 to b(-2.5)))
        val up = 0xFFF8_0000L shl 32
        assertEquals(up or 3L, f(r, 5)); assertEquals(up or (-3L and 0xFFFF_FFFFL), f(r, 6)); assertEquals(up or 0x7FFF_FFFFL, f(r, 7)); assertEquals(up or 0x8000_0000L, f(r, 8))
        assertEquals(up or 2L, f(r, 9)); assertEquals(up or 4L, f(r, 10)); assertEquals(up or (-2L and 0xFFFF_FFFFL), f(r, 11))
        val d = run(A.fctidz(5, 1), A.fctidz(6, 2), A.fctidz(7, 3), A.fctid(8, 4), A.fctid(9, 25), A.fctid(10, 26), *exit,
            setup = fv(1 to b(-3.9), 2 to b(1e30), 3 to b(-1e30), 4 to 0x7FF8_0000_0000_0000L, 25 to b(2.5), 26 to b(Double.POSITIVE_INFINITY)))
        assertEquals(-3L, f(d, 5)); assertEquals(Long.MAX_VALUE, f(d, 6)); assertEquals(Long.MIN_VALUE, f(d, 7)); assertEquals(Long.MIN_VALUE, f(d, 8)); assertEquals(2L, f(d, 9)); assertEquals(Long.MAX_VALUE, f(d, 10))
        val c = run(A.fcfid(5, 1), A.fcfid(6, 2), A.fcfid(7, 3), *exit, setup = fv(1 to (1L shl 53) + 1, 2 to -5L, 3 to (1L shl 53) + 3))
        assertEquals(b(9007199254740992.0), f(c, 5)); assertEquals(b(-5.0), f(c, 6)); assertEquals(b(9007199254740996.0), f(c, 7)) // ties to even both ways
    }

    @Test fun comparisons() {
        val r = run(A.fcmpu(1, 1, 2), A.fcmpu(2, 2, 1), A.fcmpo(3, 1, 1), A.fcmpu(4, 1, 5), A.fcmpu(5, 6, 6), A.fcmpu(6, 6, 7), *exit,
            setup = fv(1 to b(1.0), 2 to b(2.0), 5 to 0x7FF8_0000_0000_0000L, 6 to b(-0.0), 7 to b(0.0)))
        assertEquals(0b1000, cr(r, 1)); assertEquals(0b0100, cr(r, 2)); assertEquals(0b0010, cr(r, 3)); assertEquals(0b0001, cr(r, 4)); assertEquals(0b0010, cr(r, 5)); assertEquals(0b0010, cr(r, 6)) // -0.0 == +0.0
    }

    @Test fun nanResultsAreHostIndependent() {
        val inf = b(Double.POSITIVE_INFINITY)
        val r = run(A.fmul(5, 1, 2), A.fsub(6, 3, 3), A.fadd(7, 4, 1), A.fadd(8, 1, 4), A.fnmadd(9, 4, 1, 1), A.fadds(10, 4, 1), *exit,
            setup = fv(1 to b(1.0), 2 to inf, 3 to inf, 4 to 0x7FF4_0000_0000_0001L /* signalling NaN */))
        // 1 * inf = inf; make a zero for 0 * inf
        assertEquals(inf, f(r, 5))
        assertEquals(0x7FF8_0000_0000_0000L, f(r, 6))   // inf - inf: default NaN
        assertEquals(0x7FFC_0000_0000_0001L, f(r, 7))   // sNaN operand -> quieted, payload kept
        assertEquals(0x7FFC_0000_0000_0001L, f(r, 8))
        assertEquals(0x7FFC_0000_0000_0001L, f(r, 9))   // negated forms never flip a NaN
        assertEquals(0x7FFC_0000_0000_0000L, f(r, 10))  // single: payload truncated to 23 bits
        val z = run(A.fmul(5, 1, 2), *exit, setup = fv(1 to b(0.0), 2 to inf))
        assertEquals(0x7FF8_0000_0000_0000L, f(z, 5))
    }

    @Test fun invalidAndUnmodelledFormsAreUnsupported() {
        fun why(w: Int) = (PpcDecoder.decode(w) as Unsupported).reason
        assertTrue(why(A.lfdu(1, 0, 0)).contains("rA=0")); assertTrue(why(A.stfsu(1, 0, 0)).contains("rA=0")); assertTrue(why(A.lfdux(1, 0, 2)).contains("rA=0"))
        assertTrue(why(A.fadd(1, 2, 3) or 1).contains("Rc=1"))
        assertTrue(why(A.fadd(1, 2, 3) or (4 shl 6)).contains("reserved"))      // frc must be 0
        assertTrue(why(A.fmul(1, 2, 3) or (4 shl 11)).contains("reserved"))     // frb must be 0
        assertTrue(why(A.fsqrt(1, 2) or (4 shl 16)).contains("reserved"))
        assertTrue(why(A.fmr(1, 2) or (4 shl 16)).contains("reserved"))
        assertTrue(why(A.fcmpu(1, 2, 3) or (1 shl 21)).contains("reserved"))
        assertTrue(why(0xFC000034.toInt()).contains("opcode 63"))               // frsqrte
        assertTrue(why(0xEC000030.toInt()).contains("opcode 59"))               // fres
        assertTrue(why(0xEC00002E.toInt()).contains("opcode 59") || why(0xEC00002E.toInt()).isNotEmpty())
        assertTrue(why(A.lfsx(1, 2, 3) or 1).contains("reserved"))
    }

    @Test fun decoderMapsTheNewForms() {
        val cases = listOf(
            A.lfs(1, 8, 2) to FpLoadD(1, 2, 8, true, false), A.lfsu(1, 8, 2) to FpLoadD(1, 2, 8, true, true), A.lfd(1, -8, 2) to FpLoadD(1, 2, -8, false, false),
            A.lfdu(1, 8, 2) to FpLoadD(1, 2, 8, false, true), A.stfs(1, 8, 2) to FpStoreD(1, 2, 8, true, false), A.stfsu(1, 8, 2) to FpStoreD(1, 2, 8, true, true),
            A.stfd(1, 8, 2) to FpStoreD(1, 2, 8, false, false), A.stfdu(1, 8, 2) to FpStoreD(1, 2, 8, false, true),
            A.lfsx(1, 2, 3) to FpLoadX(1, 2, 3, true, false), A.lfsux(1, 2, 3) to FpLoadX(1, 2, 3, true, true), A.lfdx(1, 2, 3) to FpLoadX(1, 2, 3, false, false),
            A.lfdux(1, 2, 3) to FpLoadX(1, 2, 3, false, true), A.stfsx(1, 2, 3) to FpStoreX(1, 2, 3, true, false), A.stfsux(1, 2, 3) to FpStoreX(1, 2, 3, true, true),
            A.stfdx(1, 2, 3) to FpStoreX(1, 2, 3, false, false), A.stfdux(1, 2, 3) to FpStoreX(1, 2, 3, false, true),
            A.fadd(1, 2, 3) to FpArith(FpKind.ADD, false, 1, 2, 3, 0), A.fsub(1, 2, 3) to FpArith(FpKind.SUB, false, 1, 2, 3, 0), A.fmul(1, 2, 4) to FpArith(FpKind.MUL, false, 1, 2, 0, 4),
            A.fdiv(1, 2, 3) to FpArith(FpKind.DIV, false, 1, 2, 3, 0), A.fsqrt(1, 3) to FpArith(FpKind.SQRT, false, 1, 0, 3, 0), A.fadds(1, 2, 3) to FpArith(FpKind.ADD, true, 1, 2, 3, 0),
            A.fsqrts(1, 3) to FpArith(FpKind.SQRT, true, 1, 0, 3, 0),
            A.fmadd(1, 2, 4, 3) to FpArith(FpKind.MADD, false, 1, 2, 3, 4), A.fmsub(1, 2, 4, 3, single = true) to FpArith(FpKind.MSUB, true, 1, 2, 3, 4),
            A.fnmadd(1, 2, 4, 3) to FpArith(FpKind.NMADD, false, 1, 2, 3, 4), A.fnmsub(1, 2, 4, 3) to FpArith(FpKind.NMSUB, false, 1, 2, 3, 4), A.fsel(1, 2, 4, 3) to FpArith(FpKind.SEL, false, 1, 2, 3, 4),
            A.fmr(1, 3) to FpUnary(FpUnKind.MR, 1, 3), A.fneg(1, 3) to FpUnary(FpUnKind.NEG, 1, 3), A.fabs(1, 3) to FpUnary(FpUnKind.ABS, 1, 3), A.fnabs(1, 3) to FpUnary(FpUnKind.NABS, 1, 3),
            A.frsp(1, 3) to FpUnary(FpUnKind.RSP, 1, 3), A.fctiw(1, 3) to FpUnary(FpUnKind.CTIW, 1, 3), A.fctiwz(1, 3) to FpUnary(FpUnKind.CTIWZ, 1, 3),
            A.fctid(1, 3) to FpUnary(FpUnKind.CTID, 1, 3), A.fctidz(1, 3) to FpUnary(FpUnKind.CTIDZ, 1, 3), A.fcfid(1, 3) to FpUnary(FpUnKind.CFID, 1, 3),
            A.fcmpu(5, 2, 3) to FpCmp(5, 2, 3), A.fcmpo(6, 2, 3) to FpCmp(6, 2, 3),
        )
        for ((w, expected) in cases) assertEquals("0x${"%08x".format(w)}", expected, PpcDecoder.decode(w))
    }
}
