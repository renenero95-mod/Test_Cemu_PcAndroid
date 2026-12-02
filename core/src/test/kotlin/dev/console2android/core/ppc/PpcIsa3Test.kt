package dev.console2android.core.ppc

import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1Image
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.console2android.core.ppc.PpcAsm as A

/** Hand-computed expectations for the ISA-3 additions: carry family, srawi/sraw, divw/divwu, update forms. */
class PpcIsa3Test {
    private val data = ByteArray(64) { it.toByte() }
    private fun run(vararg words: Int, setup: (PpcState) -> Unit = {}): RunResult {
        val img = Fx1Image(0, A.assemble(*words), data.copyOf())
        val st = Fx1.initialState(img); setup(st)
        return PpcInterpreter(Fx1.newMemory(img)).run(st, 10_000)
    }
    private val exit = intArrayOf(A.li(0, 2), A.sc())
    private fun with(vararg v: Pair<Int, Long>): (PpcState) -> Unit = { s -> for ((i, x) in v) s.gpr[i] = x }
    private fun g(r: RunResult, i: Int) = r.state.gpr[i]
    private fun cr0(r: RunResult) = (r.state.cr ushr 28) and 0xF

    @Test fun addicSetsCarryOutOfBit0() {
        val a = run(A.addic(5, 3, 1), *exit, setup = with(3 to -1L))
        assertEquals(0L, g(a, 5)); assertTrue(a.state.ca)
        val b = run(A.addic(5, 3, 1), *exit, setup = with(3 to 5L))
        assertEquals(6L, g(b, 5)); assertFalse(b.state.ca)
        // 64-bit mode: a carry out of bit 32 is NOT a carry
        val c = run(A.addic(5, 3, 1), *exit, setup = with(3 to 0xFFFF_FFFFL))
        assertEquals(0x1_0000_0000L, g(c, 5)); assertFalse(c.state.ca)
        // negative immediate is sign-extended: 5 + (-1) carries
        val d = run(A.addic(5, 3, -1), *exit, setup = with(3 to 5L))
        assertEquals(4L, g(d, 5)); assertTrue(d.state.ca)
    }

    @Test fun addicRaIsARegisterEvenWhenZero() {
        val r = run(A.addic(5, 0, 7), *exit, setup = with(0 to 100L)) // r0 is overwritten by the exit sequence only after
        assertEquals(107L, g(r, 5))
    }

    @Test fun addicDotRecordsCr0() {
        val r = run(A.addicDot(5, 3, -1), *exit, setup = with(3 to 1L))
        assertEquals(0L, g(r, 5)); assertEquals(0b0010, cr0(r)); assertTrue(r.state.ca)
    }

    @Test fun subficCarryMeansNoBorrow() {
        val a = run(A.subfic(5, 3, 10), *exit, setup = with(3 to 3L))
        assertEquals(7L, g(a, 5)); assertTrue(a.state.ca)
        val b = run(A.subfic(5, 3, 10), *exit, setup = with(3 to 11L))
        assertEquals(-1L, g(b, 5)); assertFalse(b.state.ca)
        val c = run(A.subfic(5, 3, 0), *exit, setup = with(3 to 0L)) // 0 - 0: no borrow
        assertEquals(0L, g(c, 5)); assertTrue(c.state.ca)
    }

    @Test fun multiWordAdditionWithAddcAndAdde() {
        // (r5:r3) + (r6:r4) with r3 = 2^64-1, r4 = 1, r5 = 5, r6 = 6  => low 0, high 12
        val r = run(A.addc(7, 3, 4), A.adde(8, 5, 6), *exit, setup = with(3 to -1L, 4 to 1L, 5 to 5L, 6 to 6L))
        assertEquals(0L, g(r, 7)); assertEquals(12L, g(r, 8)); assertFalse(r.state.ca)
    }

    @Test fun multiWordSubtractionWithSubfcAndSubfe() {
        // (5:0) - (0:1): low = 0 - 1 = -1 with borrow (CA=0); high = 5 - 0 - 1 = 4
        val r = run(A.subfc(7, 4, 3), A.subfe(8, 6, 5), *exit, setup = with(3 to 0L, 4 to 1L, 5 to 5L, 6 to 0L))
        assertEquals(-1L, g(r, 7)); assertEquals(4L, g(r, 8)); assertTrue(r.state.ca)
        val s = run(A.subfc(7, 4, 3), *exit, setup = with(3 to 1L, 4 to 1L)) // 1 - 1 = 0, no borrow
        assertEquals(0L, g(s, 7)); assertTrue(s.state.ca)
    }

    @Test fun addzeAddsTheCarry() {
        val r = run(A.addic(6, 4, 1), A.addze(5, 3), *exit, setup = with(3 to 7L, 4 to -1L)) // addic carries; addze = 7 + 1
        assertEquals(8L, g(r, 5)); assertFalse(r.state.ca)
        val z = run(A.addze(5, 3), *exit, setup = with(3 to -1L)) // CA starts clear: -1 + 0, no carry
        assertEquals(-1L, g(z, 5)); assertFalse(z.state.ca)
        val w = run(A.addic(6, 4, 1), A.addze(5, 3, true), *exit, setup = with(3 to -1L, 4 to -1L)) // -1 + 1 = 0 and carries again
        assertEquals(0L, g(w, 5)); assertTrue(w.state.ca); assertEquals(0b0010, cr0(w))
    }

    @Test fun srawiResultAndCarry() {
        val a = run(A.srawi(5, 3, 2), *exit, setup = with(3 to -8L))
        assertEquals(-2L, g(a, 5)); assertFalse(a.state.ca)         // only zero bits shifted out
        val b = run(A.srawi(5, 3, 1), *exit, setup = with(3 to -5L))
        assertEquals(-3L, g(b, 5)); assertTrue(b.state.ca)          // a 1 bit shifted out of a negative value
        val c = run(A.srawi(5, 3, 31), *exit, setup = with(3 to 0x1_8000_0000L)) // low word 0x80000000, upper word ignored
        assertEquals(-1L, g(c, 5)); assertFalse(c.state.ca)
        val d = run(A.srawi(5, 3, 4), *exit, setup = with(3 to 0x7FFF_FFFFL))
        assertEquals(0x07FF_FFFFL, g(d, 5)); assertFalse(d.state.ca) // positive: CA is always 0
        val e = run(A.srawi(5, 3, 0), *exit, setup = with(3 to 0x8000_0000L))
        assertEquals(-0x8000_0000L, g(e, 5)); assertFalse(e.state.ca) // shift by 0 sign-extends the word
        val f = run(A.srawi(5, 3, 3, true), *exit, setup = with(3 to -64L))
        assertEquals(-8L, g(f, 5)); assertEquals(0b1000, cr0(f))
    }

    @Test fun srawUsesLowSixBitsOfTheAmount() {
        assertEquals(-1L, g(run(A.sraw(5, 3, 4), *exit, setup = with(3 to 0x8000_0000L, 4 to 32L)), 5))
        val a = run(A.sraw(5, 3, 4), *exit, setup = with(3 to 0x8000_0000L, 4 to 32L)); assertTrue(a.state.ca)
        val b = run(A.sraw(5, 3, 4), *exit, setup = with(3 to 5L, 4 to 40L)); assertEquals(0L, g(b, 5)); assertFalse(b.state.ca)
        val c = run(A.sraw(5, 3, 4), *exit, setup = with(3 to -16L, 4 to 0x43L)) // 0x43 & 0x3F = 3
        assertEquals(-2L, g(c, 5)); assertFalse(c.state.ca)
        val d = run(A.sraw(5, 3, 4), *exit, setup = with(3 to -17L, 4 to 4L))
        assertEquals(-2L, g(d, 5)); assertTrue(d.state.ca)           // -17 >> 4 = -2 (floor), 1 bits lost
    }

    @Test fun divwAndDivwu() {
        val r = run(A.divw(5, 3, 4), A.divwu(6, 3, 4), *exit, setup = with(3 to -7L, 4 to 2L))
        assertEquals(-3L, g(r, 5)) // truncates toward zero
        assertEquals(0xFFFF_FFF9L / 2, g(r, 6))
        val u = run(A.divwu(5, 3, 4), *exit, setup = with(3 to 0x8000_0000L, 4 to 0xFFFF_FFFFL))
        assertEquals(0L, g(u, 5))
        val w = run(A.divw(5, 3, 4), A.divwu(6, 3, 4), *exit, setup = with(3 to 0x1_0000_0006L, 4 to 0x5_0000_0003L)) // upper words ignored
        assertEquals(2L, g(w, 5)); assertEquals(2L, g(w, 6))
        val n = run(A.divw(5, 3, 4), *exit, setup = with(3 to Int.MIN_VALUE.toLong(), 4 to 2L))
        assertEquals(-0x4000_0000L, g(n, 5))
    }

    @Test fun divisionFaultsAreExplicit() {
        for (w in listOf(A.divw(5, 3, 4), A.divwu(5, 3, 4))) {
            val r = run(w, *exit, setup = with(3 to 10L, 4 to 0L, 5 to 99L))
            assertEquals(StopKind.FAULT, r.stop); assertTrue(r.detail!!.startsWith("ARITHMETIC")); assertEquals(99L, g(r, 5))
        }
        val o = run(A.divw(5, 3, 4), *exit, setup = with(3 to Int.MIN_VALUE.toLong(), 4 to -1L))
        assertEquals(StopKind.FAULT, o.stop)
        val ok = run(A.divwu(5, 3, 4), *exit, setup = with(3 to 0x8000_0000L, 4 to 1L)) // unsigned: no overflow case
        assertEquals(StopKind.EXIT, ok.stop); assertEquals(0x8000_0000L, g(ok, 5))
    }

    @Test fun updateFormLoadsAndStores() {
        val base = 0x2000_0000L
        val a = run(A.stbu(3, 1, 11), A.lbzu(4, 0, 11), A.lhzu(5, 1, 11), A.lwzu(6, 2, 11), *exit, setup = with(11 to base, 3 to 0x155L))
        // stbu stores 0x55 at +1, r11 = base+1; lbzu reads it, r11 unchanged; lhzu EA=base+2 -> bytes 02 03; lwzu EA=base+4 -> 04050607
        assertEquals(0x55L, g(a, 4)); assertEquals(0x0203L, g(a, 5)); assertEquals(0x0405_0607L, g(a, 6)); assertEquals(base + 4, g(a, 11))
        val b = run(A.lhau(5, 2, 11), A.sthu(3, 2, 11), A.lhz(6, 0, 11), *exit, setup = with(11 to base + 0x1E, 3 to 0xBEEFL)) // 0x20..: bytes 0x20,0x21
        assertEquals(0x2021L, g(b, 5)); assertEquals(0xBEEFL, g(b, 6)); assertEquals(base + 0x22, g(b, 11))
        val neg = run(A.lhau(5, 0, 11), *exit, setup = with(11 to base + 0, 3 to 0L).let { f -> { s: PpcState -> f(s); s.gpr[11] = base } })
        assertEquals(0x0001L, g(neg, 5))
    }

    @Test fun updateIndexedUsesTheIndexBeforeTheLoadOverwritesIt() {
        val base = 0x2000_0000L
        val r = run(A.lwzux(4, 11, 4), *exit, setup = with(11 to base, 4 to 8L)) // rB == rD
        assertEquals(0x0809_0A0BL, g(r, 4)); assertEquals(base + 8, g(r, 11))
        val s = run(A.stwux(3, 11, 4), A.lwz(5, 0, 11), *exit, setup = with(11 to base, 4 to 16L, 3 to 0x1234_5678L))
        assertEquals(0x1234_5678L, g(s, 5)); assertEquals(base + 16, g(s, 11))
        val t = run(A.stwu(11, 8, 11), A.lwz(5, 0, 11), *exit, setup = with(11 to base)) // rS == rA stores the OLD value
        assertEquals(base, g(t, 5)); assertEquals(base + 8, g(t, 11))
        val u = run(A.lbzux(5, 11, 4), A.lhaux(6, 11, 3), A.stbux(7, 11, 3), A.sthux(7, 11, 3), *exit, setup = with(11 to base, 4 to 2L, 3 to 4L, 7 to 0xABCDL))
        assertEquals(2L, g(u, 5)); assertEquals(0x0607L, g(u, 6)); assertEquals(base + 2 + 4 + 4 + 4, g(u, 11))
    }

    @Test fun faultingUpdateAccessDoesNotUpdateTheBaseRegister() {
        val base = 0x2000_0000L
        for (w in listOf(A.lwzu(4, 2, 11), A.stwu(3, 2, 11), A.lhzu(4, 1, 11), A.lwzu(4, 0x7FFF, 11))) {
            val r = run(w, *exit, setup = with(11 to base, 4 to 77L, 3 to 5L))
            assertEquals(StopKind.FAULT, r.stop); assertEquals(base, g(r, 11)); assertEquals(77L, g(r, 4))
        }
    }

    @Test fun decoderMapsTheNewForms() {
        val cases = listOf(
            A.addic(1, 2, -5) to CarryImm(false, 1, 2, -5, false), A.addicDot(1, 2, 5) to CarryImm(false, 1, 2, 5, true),
            A.subfic(1, 2, 9) to CarryImm(true, 1, 2, 9, false),
            A.addc(1, 2, 3) to CarryAlu(CarryKind.ADDC, 1, 2, 3, false), A.adde(1, 2, 3, true) to CarryAlu(CarryKind.ADDE, 1, 2, 3, true),
            A.addze(1, 2) to CarryAlu(CarryKind.ADDZE, 1, 2, 0, false),
            A.subfc(1, 2, 3) to CarryAlu(CarryKind.SUBFC, 1, 2, 3, false), A.subfe(1, 2, 3) to CarryAlu(CarryKind.SUBFE, 1, 2, 3, false),
            A.srawi(1, 2, 7) to Srawi(1, 2, 7, false), A.sraw(1, 2, 3, true) to Sraw(1, 2, 3, true),
            A.divw(1, 2, 3) to Divw(true, 1, 2, 3), A.divwu(1, 2, 3) to Divw(false, 1, 2, 3),
            A.lwzu(1, -4, 2) to LoadUpd(1, 2, -4, 4, false), A.lbzu(1, 4, 2) to LoadUpd(1, 2, 4, 1, false),
            A.lhzu(1, 4, 2) to LoadUpd(1, 2, 4, 2, false), A.lhau(1, 4, 2) to LoadUpd(1, 2, 4, 2, true),
            A.stwu(1, -8, 1) to StoreUpd(1, 1, -8, 4), A.stbu(1, 4, 2) to StoreUpd(1, 2, 4, 1), A.sthu(1, 4, 2) to StoreUpd(1, 2, 4, 2),
            A.lwzux(1, 2, 3) to LoadUpdIdx(1, 2, 3, 4, false), A.lbzux(1, 2, 3) to LoadUpdIdx(1, 2, 3, 1, false),
            A.lhzux(1, 2, 3) to LoadUpdIdx(1, 2, 3, 2, false), A.lhaux(1, 2, 3) to LoadUpdIdx(1, 2, 3, 2, true),
            A.stwux(1, 2, 3) to StoreUpdIdx(1, 2, 3, 4), A.stbux(1, 2, 3) to StoreUpdIdx(1, 2, 3, 1), A.sthux(1, 2, 3) to StoreUpdIdx(1, 2, 3, 2),
        )
        for ((w, expected) in cases) assertEquals("0x${"%08x".format(w)}", expected, PpcDecoder.decode(w))
    }
}
