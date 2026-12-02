package dev.console2android.core.ppc

import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1Image
import org.junit.Assert.assertEquals
import org.junit.Test
import dev.console2android.core.ppc.PpcAsm as A

/** Hand-computed expectations for the ISA-4 additions. */
class PpcIsa4Test {
    private val data = ByteArray(64) { (it + 1).toByte() } // data[0] = 1 ... so that 8-byte words are distinctive
    private fun run(vararg words: Int, setup: (PpcState) -> Unit = {}): RunResult {
        val img = Fx1Image(0, A.assemble(*words), data.copyOf())
        val st = Fx1.initialState(img); setup(st)
        return PpcInterpreter(Fx1.newMemory(img)).run(st, 10_000)
    }
    private val exit = intArrayOf(A.li(0, 2), A.sc())
    private fun with(vararg v: Pair<Int, Long>): (PpcState) -> Unit = { s -> for ((i, x) in v) s.gpr[i] = x }
    private fun g(r: RunResult, i: Int) = r.state.gpr[i]
    private fun cr(r: RunResult, f: Int) = (r.state.cr ushr (28 - 4 * f)) and 0xF
    private val base = 0x2000_0000L

    @Test fun complementedLogicals() {
        val r = run(A.nor(5, 3, 4), A.nand(6, 3, 4), A.andc(7, 3, 4), A.orc(8, 3, 4), A.eqv(9, 3, 4), *exit, setup = with(3 to 0xF0F0L, 4 to 0xFF00L))
        assertEquals((0xFFF0L).inv(), g(r, 5)); assertEquals((0xF000L).inv(), g(r, 6)); assertEquals(0x00F0L, g(r, 7))
        assertEquals(0xF0F0L or 0xFF00L.inv(), g(r, 8)); assertEquals((0xF0F0L xor 0xFF00L).inv(), g(r, 9))
        val n = run(A.nor(5, 3, 3, true), *exit, setup = with(3 to 0L)) // not 0 = -1 -> LT
        assertEquals(-1L, g(n, 5)); assertEquals(0b1000, cr(n, 0))
        val m = run(A.or(5, 3, 3), *exit, setup = with(3 to 7L))         // plain mr still fine
        assertEquals(7L, g(m, 5))
    }

    @Test fun mulhwAndMulhwu() {
        val r = run(A.mulhw(5, 3, 4), A.mulhwu(6, 3, 4), *exit, setup = with(3 to 0xFFFF_FFFFL, 4 to 0xFFFF_FFFFL)) // -1*-1 = 1 ; (2^32-1)^2 >> 32 = 0xFFFFFFFE
        assertEquals(0L, g(r, 5)); assertEquals(0xFFFF_FFFEL, g(r, 6))
        val n = run(A.mulhw(5, 3, 4), *exit, setup = with(3 to 0x4000_0000L, 4 to -4L)) // -2^32 >> 32 = -1
        assertEquals(-1L, g(n, 5))
        val h = run(A.mulhw(5, 3, 4), *exit, setup = with(3 to 0x7FFF_FFFFL, 4 to 0x7FFF_FFFFL)) // (2^31-1)^2 >> 32 = 0x3FFFFFFF
        assertEquals(0x3FFF_FFFFL, g(h, 5))
        val u = run(A.mulhwu(5, 3, 4), *exit, setup = with(3 to 0x1_8000_0000L, 4 to 4L)) // upper words ignored: 0x80000000*4 >> 32 = 2
        assertEquals(2L, g(u, 5))
    }

    @Test fun extswSignExtendsTheLowWord() {
        val r = run(A.extsw(5, 3), A.extsw(6, 4), *exit, setup = with(3 to 0x1_8000_0000L, 4 to 0x7FFF_FFFFL))
        assertEquals(-0x8000_0000L, g(r, 5)); assertEquals(0x7FFF_FFFFL, g(r, 6))
    }

    @Test fun rlwnmUsesTheLowFiveBitsOfRb() {
        val r = run(A.rlwnm(5, 3, 4, 0, 31), A.rlwnm(6, 3, 4, 24, 31), *exit, setup = with(3 to 0x1234_5678L, 4 to 0x24L)) // 0x24 & 0x1F = 4
        assertEquals(0x2345_6781L, g(r, 5)); assertEquals(0x81L, g(r, 6))
    }

    @Test fun rlwimiInsertsUnderTheMask() {
        // insert the low byte of r3 into bits 8..15 (IBM numbering of the word: mb=16..me=23) of r5, rotate left by 8
        val r = run(A.rlwimi(5, 3, 8, 16, 23), *exit, setup = with(3 to 0x1234_56ABL, 5 to 0xFFFF_FFFFL))
        assertEquals(0xFFFF_ABFFL, g(r, 5))
        // wrap mask (mb=28, me=3) in 64-bit mode covers the whole upper word, bits 32..35 and 60..63
        val w = run(A.rlwimi(5, 3, 0, 28, 3), *exit, setup = with(3 to 0xA000_000BL, 5 to 0x1234_5678L))
        assertEquals(0xA000_000BL shl 32 or 0xA234_567BL, g(w, 5))
    }

    @Test fun sixtyFourBitCompares() {
        val r = run(A.cmpd(0, 3, 4), A.cmpld(1, 3, 4), A.cmpw(2, 3, 4), A.cmpdi(3, 3, -1), A.cmpldi(4, 4, 5), A.cmpd(5, 6, 4), A.cmpld(6, 6, 4),
            *exit, setup = with(3 to 0x1_0000_0000L, 4 to 1L, 6 to -1L))
        assertEquals(0b0100, cr(r, 0)) // signed 64: 2^32 > 1
        assertEquals(0b0100, cr(r, 1)) // unsigned 64: GT
        assertEquals(0b1000, cr(r, 2)) // 32-bit compare of the low words 0 and 1: LT
        assertEquals(0b0100, cr(r, 3)) // 2^32 > -1 signed
        assertEquals(0b1000, cr(r, 4)) // 1 < 5 unsigned
        assertEquals(0b1000, cr(r, 5)) // -1 < 1 signed
        assertEquals(0b0100, cr(r, 6)) // 0xFFFF...F > 1 unsigned
    }

    @Test fun doublewordAccesses() {
        val r = run(A.ld(5, 8, 11), A.lwa(6, 0, 11), A.ldx(7, 11, 4), *exit, setup = with(11 to base, 4 to 16L))
        assertEquals(0x090A_0B0C_0D0E_0F10L, g(r, 5)); assertEquals(0x0102_0304L, g(r, 6)); assertEquals(0x1112_1314_1516_1718L, g(r, 7))
        val s = run(A.std(3, 0, 11), A.ld(5, 0, 11), A.stdx(3, 11, 4), A.ldx(6, 11, 4), A.lwz(7, 0, 11), *exit, setup = with(11 to base, 4 to 24L, 3 to -0x1122_3344_5566_7788L))
        assertEquals(-0x1122_3344_5566_7788L, g(s, 5)); assertEquals(g(s, 5), g(s, 6)); assertEquals(0xEEDD_CCBBL, g(s, 7)) // big-endian layout
    }

    @Test fun lwaSignExtends() {
        val neg = ByteArray(64) { 0x80.toByte() }
        val img = Fx1Image(0, A.assemble(A.lwa(5, 4, 11), A.lwax(6, 11, 4), *exit), neg)
        val st = Fx1.initialState(img); st.gpr[11] = base; st.gpr[4] = 8L
        val r = PpcInterpreter(Fx1.newMemory(img)).run(st, 100)
        assertEquals(-0x7F7F_7F80L, g(r, 5)); assertEquals(-0x7F7F_7F80L, g(r, 6)) // 0x80808080 as signed 32-bit
    }

    @Test fun doublewordUpdateForms() {
        val r = run(A.ldu(5, 8, 11), A.stdu(5, 8, 11), A.ldux(6, 11, 4), A.stdux(6, 11, 4), A.lwaux(7, 11, 4), *exit, setup = with(11 to base, 4 to 8L))
        assertEquals(0x090A_0B0C_0D0E_0F10L, g(r, 5)); assertEquals(base + 8 + 8 + 8 + 8 + 8, g(r, 11))
    }

    @Test fun misalignedAndFaultingDoublewordAccessesAreExplicit() {
        val a = run(A.ld(5, 4, 11), *exit, setup = with(11 to base)) // 4 is not 8-aligned
        assertEquals(StopKind.FAULT, a.stop)
        val b = run(A.std(5, 0, 11), *exit, setup = with(11 to 0L))
        assertEquals(StopKind.FAULT, b.stop)
        val c = run(A.ldu(5, 4, 11), *exit, setup = with(11 to base, 5 to 9L))
        assertEquals(StopKind.FAULT, c.stop); assertEquals(base, g(c, 11)); assertEquals(9L, g(c, 5))
    }

    @Test fun decoderMapsTheNewForms() {
        val cases = listOf(
            A.nor(1, 2, 3) to Alu(AluOp.NOR, 1, 2, 3, false), A.nand(1, 2, 3, true) to Alu(AluOp.NAND, 1, 2, 3, true), A.andc(1, 2, 3) to Alu(AluOp.ANDC, 1, 2, 3, false),
            A.orc(1, 2, 3) to Alu(AluOp.ORC, 1, 2, 3, false), A.eqv(1, 2, 3) to Alu(AluOp.EQV, 1, 2, 3, false),
            A.mulhw(1, 2, 3) to Alu(AluOp.MULHW, 1, 2, 3, false), A.mulhwu(1, 2, 3) to Alu(AluOp.MULHWU, 1, 2, 3, false),
            A.extsw(1, 2) to Unary(UnaryKind.EXTSW, 1, 2, false),
            A.rlwnm(1, 2, 3, 4, 5, true) to Rlwnm(1, 2, 3, 4, 5, true), A.rlwimi(1, 2, 3, 4, 5) to Rlwimi(1, 2, 3, 4, 5, false),
            A.cmpdi(2, 3, -1) to CmpImm(2, true, 3, -1, true), A.cmpldi(2, 3, 9) to CmpImm(2, false, 3, 9, true),
            A.cmpd(1, 2, 3) to CmpReg(1, true, 2, 3, true), A.cmpld(1, 2, 3) to CmpReg(1, false, 2, 3, true),
            A.ld(1, -8, 2) to LoadD(1, 2, -8, 8, false), A.lwa(1, 4, 2) to LoadD(1, 2, 4, 4, true), A.ldu(1, 8, 2) to LoadUpd(1, 2, 8, 8, false),
            A.std(1, 8, 2) to StoreD(1, 2, 8, 8), A.stdu(1, -16, 1) to StoreUpd(1, 1, -16, 8),
            A.ldx(1, 2, 3) to LoadIdx(1, 2, 3, 8, false), A.lwax(1, 2, 3) to LoadIdx(1, 2, 3, 4, true), A.stdx(1, 2, 3) to StoreIdx(1, 2, 3, 8),
            A.ldux(1, 2, 3) to LoadUpdIdx(1, 2, 3, 8, false), A.lwaux(1, 2, 3) to LoadUpdIdx(1, 2, 3, 4, true), A.stdux(1, 2, 3) to StoreUpdIdx(1, 2, 3, 8),
        )
        for ((w, expected) in cases) assertEquals("0x${"%08x".format(w)}", expected, PpcDecoder.decode(w))
    }
}
