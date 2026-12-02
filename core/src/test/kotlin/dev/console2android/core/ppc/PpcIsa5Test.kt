package dev.console2android.core.ppc

import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1Image
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.console2android.core.ppc.PpcAsm as A

/** Hand-computed expectations for the ISA-5 additions (64-bit rotates/shifts, divd, mulhd, cntlzd, lmw/stmw). */
class PpcIsa5Test {
    private val data = ByteArray(64) { (it + 1).toByte() }
    private fun run(vararg words: Int, setup: (PpcState) -> Unit = {}): RunResult {
        val img = Fx1Image(0, A.assemble(*words), data.copyOf())
        val st = Fx1.initialState(img); setup(st)
        return PpcInterpreter(Fx1.newMemory(img)).run(st, 10_000)
    }
    private val exit = intArrayOf(A.li(0, 2), A.sc())
    private fun with(vararg v: Pair<Int, Long>): (PpcState) -> Unit = { s -> for ((i, x) in v) s.gpr[i] = x }
    private fun g(r: RunResult, i: Int) = r.state.gpr[i]
    private fun cr0(r: RunResult) = (r.state.cr ushr 28) and 0xF
    private val v = 0x1234_5678_9ABC_DEF0L
    private val base = 0x2000_0000L

    @Test fun immediateRotateForms() {
        val r = run(A.clrldi(5, 3, 32), A.srdi(6, 3, 8), A.rldicl(7, 3, 8, 0), A.sldi(8, 3, 8), A.rldic(9, 3, 4, 28), *exit, setup = with(3 to v))
        assertEquals(0x9ABC_DEF0L, g(r, 5)); assertEquals(0x0012_3456_789A_BCDEL, g(r, 6)); assertEquals(0x3456_789A_BCDE_F012L, g(r, 7))
        assertEquals(0x3456_789A_BCDE_F000L, g(r, 8)); assertEquals(0x9_ABCD_EF00L, g(r, 9))
    }

    @Test fun rldimiInsertsUnderTheMask() {
        val r = run(A.rldimi(5, 3, 8, 48), *exit, setup = with(3 to v, 5 to -1L))
        assertEquals(-1L and 0xFF00L.inv() or 0xF000L, g(r, 5)) // 0xFFFF_FFFF_FFFF_F0FF
    }

    @Test fun registerRotateForms() {
        val r = run(A.rldcl(5, 3, 4, 32), A.rldcr(6, 3, 4, 3), *exit, setup = with(3 to v, 4 to 0x44L)) // 0x44 & 63 = 4
        assertEquals(0xABCD_EF01L, g(r, 5)); assertEquals(0x2000_0000_0000_0000L, g(r, 6))
    }

    @Test fun rotateRecordSetsCr0() {
        assertEquals(0b0010, cr0(run(A.rldicl(5, 3, 0, 60, true), *exit, setup = with(3 to 0x10L))))
        assertEquals(0b0100, cr0(run(A.rldicl(5, 3, 0, 60, true), *exit, setup = with(3 to 0x11L))))
        assertEquals(0b1000, cr0(run(A.rldicl(5, 3, 0, 0, true), *exit, setup = with(3 to -2L))))
    }

    @Test fun sldSrdUseSevenBitAmounts() {
        val r = run(A.sld(5, 3, 4), A.sld(6, 3, 8), A.sld(7, 3, 9), A.srd(10, 11, 4), A.srd(12, 11, 8), *exit, setup = with(3 to 1L, 4 to 63L, 8 to 64L, 9 to 128L, 11 to Long.MIN_VALUE))
        assertEquals(Long.MIN_VALUE, g(r, 5)); assertEquals(0L, g(r, 6)); assertEquals(1L, g(r, 7)) // 128 & 0x7F = 0
        assertEquals(1L, g(r, 10)); assertEquals(0L, g(r, 12))
    }

    @Test fun sradAndSradiWithCarry() {
        val a = run(A.srad(5, 3, 4), *exit, setup = with(3 to -16L, 4 to 2L)); assertEquals(-4L, g(a, 5)); assertFalse(a.state.ca)
        val b = run(A.srad(5, 3, 4), *exit, setup = with(3 to -17L, 4 to 4L)); assertEquals(-2L, g(b, 5)); assertTrue(b.state.ca)
        val c = run(A.srad(5, 3, 4), *exit, setup = with(3 to -17L, 4 to 64L)); assertEquals(-1L, g(c, 5)); assertTrue(c.state.ca)
        val d = run(A.srad(5, 3, 4), *exit, setup = with(3 to 17L, 4 to 70L)); assertEquals(0L, g(d, 5)); assertFalse(d.state.ca)
        val e = run(A.sradi(5, 3, 3), *exit, setup = with(3 to -9L)); assertEquals(-2L, g(e, 5)); assertTrue(e.state.ca)
        val f = run(A.sradi(5, 3, 63), *exit, setup = with(3 to Long.MIN_VALUE)); assertEquals(-1L, g(f, 5)); assertFalse(f.state.ca)
        val h = run(A.sradi(5, 3, 40, true), *exit, setup = with(3 to -(1L shl 45))); assertEquals(-32L, g(h, 5)); assertEquals(0b1000, cr0(h))
        val z = run(A.sradi(5, 3, 0), *exit, setup = with(3 to -5L, 5 to 9L)); assertEquals(-5L, g(z, 5)); assertFalse(z.state.ca)
    }

    @Test fun cntlzd() {
        val r = run(A.cntlzd(5, 3), A.cntlzd(6, 4), A.cntlzd(7, 8), A.cntlzd(9, 10), *exit, setup = with(3 to 0L, 4 to 1L, 8 to 0x1_0000_0000L, 10 to Long.MIN_VALUE))
        assertEquals(64L, g(r, 5)); assertEquals(63L, g(r, 6)); assertEquals(31L, g(r, 7)); assertEquals(0L, g(r, 9))
    }

    @Test fun divdAndDivdu() {
        val r = run(A.divd(5, 3, 4), A.divdu(6, 3, 4), *exit, setup = with(3 to -7L, 4 to 2L))
        assertEquals(-3L, g(r, 5)); assertEquals(0x7FFF_FFFF_FFFF_FFFCL, g(r, 6)) // (2^64 - 7) / 2
        val u = run(A.divdu(5, 3, 4), *exit, setup = with(3 to Long.MIN_VALUE, 4 to -1L)); assertEquals(0L, g(u, 5))
        for (w in listOf(A.divd(5, 3, 4), A.divdu(5, 3, 4))) {
            val z = run(w, *exit, setup = with(3 to 9L, 4 to 0L, 5 to 77L))
            assertEquals(StopKind.FAULT, z.stop); assertEquals(77L, g(z, 5)); assertTrue(z.detail!!.startsWith("ARITHMETIC"))
        }
        assertEquals(StopKind.FAULT, run(A.divd(5, 3, 4), *exit, setup = with(3 to Long.MIN_VALUE, 4 to -1L)).stop)
    }

    @Test fun mulhdAndMulhdu() {
        assertEquals(1L, g(run(A.mulhd(5, 3, 4), *exit, setup = with(3 to (1L shl 62), 4 to 4L)), 5))
        assertEquals(0L, g(run(A.mulhd(5, 3, 4), *exit, setup = with(3 to -1L, 4 to -1L)), 5))
        assertEquals(-1L, g(run(A.mulhd(5, 3, 4), *exit, setup = with(3 to -1L, 4 to 1L)), 5))
        assertEquals(-2L, g(run(A.mulhdu(5, 3, 4), *exit, setup = with(3 to -1L, 4 to -1L)), 5)) // 0xFFFF_FFFF_FFFF_FFFE
        assertEquals(1L, g(run(A.mulhdu(5, 3, 4), *exit, setup = with(3 to -1L, 4 to 2L)), 5))
        assertEquals(0b0100, cr0(run(A.mulhd(5, 3, 4, true), *exit, setup = with(3 to (1L shl 62), 4 to 4L))))
    }

    @Test fun lmwAndStmw() {
        val r = run(A.lmw(30, 0, 11), *exit, setup = with(11 to base))
        assertEquals(0x0102_0304L, g(r, 30)); assertEquals(0x0506_0708L, g(r, 31))
        val s = run(A.stmw(29, 4, 11), A.lwz(5, 4, 11), A.lwz(6, 12, 11), *exit, setup = with(11 to base, 29 to 0x1111_1111L, 30 to 0x2222_2222L, 31 to 0x3333_3333L))
        assertEquals(0x1111_1111L, g(s, 5)); assertEquals(0x3333_3333L, g(s, 6))
    }

    @Test fun lmwFaultsKeepEarlierRegistersUpdatedExactlyLikeSequentialLoads() {
        val a = run(A.lmw(30, 2, 11), *exit, setup = with(11 to base, 30 to 5L)) // first word misaligned
        assertEquals(StopKind.FAULT, a.stop); assertEquals(5L, g(a, 30))
        val b = run(A.lmw(30, 60, 11), *exit, setup = with(11 to base, 31 to 9L)) // second word is beyond the 64-byte data region
        assertEquals(StopKind.FAULT, b.stop); assertEquals(0x3D3E_3F40L, g(b, 30)); assertEquals(9L, g(b, 31))
    }

    @Test fun invalidAndReservedFormsAreUnsupported() {
        fun why(w: Int) = (PpcDecoder.decode(w) as Unsupported).reason
        assertTrue(why(A.lmw(5, 0, 5)).contains("rA"))
        assertTrue(why(A.lmw(5, 0, 31)).contains("rA"))
        assertTrue(why(A.divd(1, 2, 3) or 1).contains("Rc=1"))
        assertTrue(why(A.divd(1, 2, 3) or (1 shl 10)).contains("OE"))
        assertTrue(why(A.cntlzd(1, 2) or (3 shl 11)).contains("reserved"))
        assertTrue(why((30 shl 26) or (5 shl 2)).contains("opcode 30"))
    }

    @Test fun decoderMapsTheNewForms() {
        val cases = listOf(
            A.rldicl(1, 2, 40, 33, true) to Rld(RldKind.ICL, 1, 2, 40, -1, 33, true), A.rldicr(1, 2, 7, 60) to Rld(RldKind.ICR, 1, 2, 7, -1, 60, false),
            A.rldic(1, 2, 63, 5) to Rld(RldKind.IC, 1, 2, 63, -1, 5, false), A.rldimi(1, 2, 32, 32) to Rld(RldKind.IMI, 1, 2, 32, -1, 32, false),
            A.rldcl(1, 2, 3, 63) to Rld(RldKind.CL, 1, 2, 0, 3, 63, false), A.rldcr(1, 2, 3, 0, true) to Rld(RldKind.CR, 1, 2, 0, 3, 0, true),
            A.sld(1, 2, 3) to ShiftD(ShiftDKind.SLD, 1, 2, 3, false), A.srd(1, 2, 3, true) to ShiftD(ShiftDKind.SRD, 1, 2, 3, true), A.srad(1, 2, 3) to ShiftD(ShiftDKind.SRAD, 1, 2, 3, false),
            A.sradi(1, 2, 0) to Sradi(1, 2, 0, false), A.sradi(1, 2, 63, true) to Sradi(1, 2, 63, true), A.sradi(1, 2, 32) to Sradi(1, 2, 32, false),
            A.cntlzd(1, 2) to Unary(UnaryKind.CNTLZD, 1, 2, false), A.divd(1, 2, 3) to Divd(true, 1, 2, 3), A.divdu(1, 2, 3) to Divd(false, 1, 2, 3),
            A.mulhd(1, 2, 3) to Alu(AluOp.MULHD, 1, 2, 3, false), A.mulhdu(1, 2, 3, true) to Alu(AluOp.MULHDU, 1, 2, 3, true),
            A.lmw(5, -8, 1) to Lmw(5, 1, -8), A.stmw(5, 8, 1) to Stmw(5, 1, 8),
        )
        for ((w, expected) in cases) assertEquals("0x${"%08x".format(w)}", expected, PpcDecoder.decode(w))
        assertEquals(0x78830020, A.clrldi(3, 4, 32)) // matches the well-known encoding of `clrldi r3,r4,32`
    }
}
