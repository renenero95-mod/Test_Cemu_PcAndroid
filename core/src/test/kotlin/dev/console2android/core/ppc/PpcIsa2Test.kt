package dev.console2android.core.ppc

import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1Image
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.console2android.core.ppc.PpcAsm as A

/** Hand-computed expectations for the ISA-2 additions (reference interpreter). */
class PpcIsa2Test {
    private fun run(vararg words: Int, data: ByteArray = ByteArray(0), setup: (PpcState) -> Unit = {}): RunResult {
        val img = Fx1Image(0, A.assemble(*words), data)
        val st = Fx1.initialState(img); setup(st)
        return PpcInterpreter(Fx1.newMemory(img)).run(st, 10_000)
    }
    private val exit = intArrayOf(A.li(0, 2), A.sc())
    private fun with(vararg v: Pair<Int, Long>): (PpcState) -> Unit = { s -> for ((i, x) in v) s.gpr[i] = x }
    private fun g(r: RunResult, i: Int) = r.state.gpr[i]
    private fun cr0(r: RunResult) = (r.state.cr ushr 28) and 0xF

    @Test fun mulliMullwMulld() {
        val r = run(A.mulli(5, 3, 6), A.mullw(6, 4, 4), A.mulld(7, 4, 4), A.mullw(8, 3, 3), *exit, setup = with(3 to -7L, 4 to 0x10000L))
        assertEquals(-42L, g(r, 5))
        assertEquals(1L shl 32, g(r, 6)) // full signed 64-bit product of the low words
        assertEquals(1L shl 32, g(r, 7))
        assertEquals(49L, g(r, 8))
    }

    @Test fun mullwUsesOnlyTheLowWordsAsSigned() {
        val r = run(A.mullw(5, 3, 4), *exit, setup = with(3 to 0x1_FFFF_FFFFL, 4 to 3L)) // low word of r3 is -1
        assertEquals(-3L, g(r, 5))
    }

    @Test fun logicalImmediates() {
        val r = run(
            A.andiDot(5, 3, 0xFF), A.andisDot(6, 3, 0x1234), A.xori(7, 3, 0xFFFF), A.xoris(8, 3, 0x1), A.oris(9, 3, 0x8000), A.xor(10, 3, 4),
            *exit, setup = with(3 to 0x1234_5678L, 4 to 0xFFL),
        )
        assertEquals(0x78L, g(r, 5)); assertEquals(0x1234_0000L, g(r, 6))
        assertEquals(0x1234_A987L, g(r, 7)); assertEquals(0x1235_5678L, g(r, 8))
        assertEquals(0x9234_5678L, g(r, 9)) // oris zero-extends: no sign extension into the upper word
        assertEquals(0x1234_5687L, g(r, 10))
    }

    @Test fun andiDotAlwaysRecordsCr0() {
        assertEquals(0b0100, cr0(run(A.andiDot(5, 3, 0xFF), *exit, setup = with(3 to 0x1234L)))) // GT
        assertEquals(0b0010, cr0(run(A.andiDot(5, 3, 0xFF), *exit, setup = with(3 to 0x100L))))  // EQ
    }

    @Test fun negExtendAndCountLeadingZeros() {
        val r = run(
            A.neg(5, 3), A.neg(6, 4), A.extsb(7, 3), A.extsb(8, 8), A.extsh(9, 3), A.cntlzw(10, 11), A.cntlzw(12, 13), A.cntlzw(14, 15), A.cntlzw(16, 17),
            *exit, setup = with(3 to 0x1_8080L, 4 to Long.MIN_VALUE, 8 to 0x17FL, 11 to 0L, 13 to 1L, 15 to 0x8000_0000L, 17 to 0x1_0000_0001L),
        )
        assertEquals(-0x1_8080L, g(r, 5)); assertEquals(Long.MIN_VALUE, g(r, 6)) // neg of MIN stays (OE not modelled)
        assertEquals(-128L, g(r, 7)); assertEquals(0x7FL, g(r, 8)); assertEquals(-32640L, g(r, 9))
        assertEquals(32L, g(r, 10)); assertEquals(31L, g(r, 12)); assertEquals(0L, g(r, 14)); assertEquals(31L, g(r, 16)) // upper word ignored
    }

    @Test fun recordFormsOfNewOpsSetCr0FromTheFull64BitResult() {
        assertEquals(0b1000, cr0(run(A.neg(5, 3, true), *exit, setup = with(3 to 5L))))        // -5 -> LT
        assertEquals(0b0010, cr0(run(A.extsb(5, 3, true), *exit, setup = with(3 to 0x100L)))) // 0 -> EQ
        assertEquals(0b0100, cr0(run(A.cntlzw(5, 3, true), *exit, setup = with(3 to 1L))))     // 31 -> GT
    }

    @Test fun wordShiftsUseSixBitAmountAndZeroExtend() {
        val r = run(
            A.slw(5, 3, 4), A.slw(6, 3, 7), A.slw(8, 3, 9), A.slw(10, 3, 11),
            A.srw(12, 13, 14), A.srw(15, 13, 7), A.srw(16, 17, 18),
            *exit,
            setup = with(3 to 0xFFFFFFFF80000001uL.toLong(), 4 to 1L, 7 to 32L, 9 to 33L, 11 to 65L, 13 to 0x8000_0000L, 14 to 31L, 17 to 0xFFFFFFFF80000000uL.toLong(), 18 to 4L),
        )
        assertEquals(2L, g(r, 5)); assertEquals(0L, g(r, 6)); assertEquals(0L, g(r, 8))
        assertEquals(2L, g(r, 10)) // 65 & 63 = 1: bit 6 of the amount is ignored
        assertEquals(1L, g(r, 12)); assertEquals(0L, g(r, 15)); assertEquals(0x0800_0000L, g(r, 16))
    }

    @Test fun rlwinmCommonForms() {
        val r = run(
            A.slwi(5, 3, 2), A.srwi(6, 4, 4), A.rlwinm(7, 3, 8, 24, 31), A.rlwinm(8, 3, 0, 28, 3), A.rlwinm(9, 3, 16, 0, 31, true),
            *exit, setup = with(3 to 0x1234_5678L, 4 to 0xF000_0000L),
        )
        assertEquals(0x48D1_59E0L, g(r, 5))   // 0x12345678 << 2
        assertEquals(0x0F00_0000L, g(r, 6))
        assertEquals(0x12L, g(r, 7))          // rotate left 8, keep low byte = top byte
        // wrap-around mask (MB > ME) also selects the upper word of the 64-bit rotated value
        assertEquals(0x1234_5678_1000_0008L, g(r, 8))
        assertEquals(0x5678_1234L, g(r, 9)); assertEquals(0b0100, cr0(run(A.rlwinm(9, 3, 16, 0, 31, true), *exit, setup = with(3 to 0x1234_5678L))))
    }

    private val data = byteArrayOf(0x80.toByte(), 0x01, 0xFF.toByte(), 0xFE.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)

    @Test fun byteAndHalfwordLoadsExtendCorrectly() {
        val r = run(
            A.lis(11, 0x2000), A.lbz(3, 0, 11), A.lhz(4, 0, 11), A.lha(5, 0, 11), A.lbz(6, 3, 11), A.lha(7, 2, 11), A.lhz(8, 2, 11),
            *exit, data = data,
        )
        assertEquals(0x80L, g(r, 3)); assertEquals(0x8001L, g(r, 4)); assertEquals(-32767L, g(r, 5))
        assertEquals(0xFEL, g(r, 6)); assertEquals(-2L, g(r, 7)); assertEquals(0xFFFEL, g(r, 8))
    }

    @Test fun byteAndHalfwordStoresWriteBigEndianLowBits() {
        val r = run(
            A.lis(11, 0x2000), A.stb(3, 5, 11), A.sth(4, 6, 11), A.lwz(5, 4, 11), *exit,
            data = ByteArray(12), setup = with(3 to 0x1AB, 4 to 0x12345),
        )
        assertEquals(0x00AB_2345L, g(r, 5)) // bytes 4..7 = 00 AB 23 45
    }

    @Test fun indexedAccessAndRaZero() {
        val r = run(
            A.lis(11, 0x2000), A.li(12, 4), A.stwx(3, 11, 12), A.lwzx(5, 11, 12), A.lbzx(6, 11, 12), A.lhax(7, 11, 12), A.lis(8, 0x2000), A.lwzx(9, 0, 8),
            *exit, data = data.copyOf(), setup = with(3 to 0xFFFF_8001L),
        )
        assertEquals(0xFFFF_8001L, g(r, 5)); assertEquals(0xFFL, g(r, 6)); assertEquals(-1L, g(r, 7))
        assertEquals(0x8001_FFFEL, g(r, 9)) // ra = 0 means literal zero: address = rB only
    }

    @Test fun halfwordAccessesRequireNaturalAlignment() {
        val r = run(A.lis(11, 0x2000), A.lhz(3, 1, 11), *exit, data = data)
        assertEquals(StopKind.FAULT, r.stop); assertTrue(r.detail!!.startsWith("UNALIGNED"))
        val w = run(A.lis(11, 0x2000), A.sth(3, 3, 11), *exit, data = data)
        assertEquals(StopKind.FAULT, w.stop)
        val ro = run(A.lis(11, 0x1000), A.stb(3, 0, 11), *exit) // code region is read-only
        assertTrue(ro.detail!!.startsWith("WRITE_TO_READ_ONLY"))
    }

    @Test fun bctrJumpsToCtrAndBctrlLinks() {
        val target = Fx1.CODE_BASE + 4 * 7
        val r = run(
            A.lis(3, (target ushr 16).toInt()), A.ori(3, 3, (target and 0xFFFF).toInt()), A.mtctr(3), A.bctrl(), A.li(4, 99), A.li(0, 2), A.sc(),
            /*7*/ A.li(4, 7), A.mflr(5), A.li(3, 0), A.li(0, 2), A.sc(),
        )
        assertEquals(StopKind.EXIT, r.stop)
        assertEquals(7L, g(r, 4))                       // the instruction after bctrl was skipped
        assertEquals(Fx1.CODE_BASE + 16, g(r, 5))       // LR = address after bctrl
    }

    @Test fun conditionalBcctrFallsThroughWhenConditionFails() {
        val r = run(A.li(3, 1), A.cmpwi(0, 3, 5), A.bcctr(12, 2), A.li(4, 5), *exit, setup = with()) // beqctr with CR0[EQ]=0
        assertEquals(5L, g(r, 4))
    }
}
