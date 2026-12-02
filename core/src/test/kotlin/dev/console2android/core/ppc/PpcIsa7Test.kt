package dev.console2android.core.ppc

import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1Image
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.console2android.core.ppc.PpcAsm as A

/** Hand-computed expectations for ISA 7: CR logic, mcrf/mfcr/mtcrf, mfxer, hints, byte-reversed accesses, reservations. */
class PpcIsa7Test {
    private val exit = intArrayOf(A.li(0, 2), A.sc())
    private val base = 0x2000_0000L

    private fun data(): ByteArray = ByteArray(64).also {
        for (k in 0 until 8) it[k] = (k + 1).toByte()          // 01 02 .. 08
        it[8] = 0xFF.toByte(); it[11] = 0x80.toByte()           // FF 00 00 80
    }

    private fun run(vararg words: Int, setup: (PpcState) -> Unit = {}): RunResult {
        val img = Fx1Image(0, A.assemble(*words), data())
        val st = Fx1.initialState(img); st.gpr[11] = base; setup(st)
        return PpcInterpreter(Fx1.newMemory(img)).run(st, 10_000)
    }

    private fun why(w: Int) = (PpcDecoder.decode(w) as Unsupported).reason

    // ---- condition register ----
    @Test fun crLogicOnIndividualBits() {
        val r = run(
            A.crand(4, 0, 2), A.cror(5, 1, 2), A.crxor(6, 0, 2), A.crnor(7, 1, 3),
            A.creqv(8, 0, 2), A.crnand(9, 0, 2), A.crandc(10, 0, 1), A.crorc(11, 1, 0), *exit,
            setup = { it.cr = 0xA0000000.toInt() }, // bits 0 and 2 set
        )
        assertEquals(0xADA00000.toInt(), r.state.cr)
    }

    @Test fun crSetAndClearIdioms() {
        val r = run(A.crxor(0, 0, 0), A.creqv(3, 3, 3), *exit, setup = { it.cr = 0x80000000.toInt() })
        assertEquals(0x10000000, r.state.cr)
    }

    @Test fun mcrfCopiesOneField() {
        assertEquals(0xA0A00000.toInt(), run(A.mcrf(2, 0), *exit, setup = { it.cr = 0xA0000000.toInt() }).state.cr)
        assertEquals(0x50000005, run(A.mcrf(0, 7), *exit, setup = { it.cr = 0x00000005 }).state.cr)
    }

    @Test fun mfcrIsZeroExtended() {
        assertEquals(0x80000001L, run(A.mfcr(3), *exit, setup = { it.cr = 0x80000001.toInt() }).state.gpr[3])
    }

    @Test fun mtcrfTakesTheSelectedFieldsFromTheLowWord() {
        val r = run(A.mtcrf(0x81, 3), *exit, setup = { it.cr = 0x0F0F0F0F; it.gpr[3] = 0xFFFFFFFF_12345678uL.toLong() })
        assertEquals(0x1F0F0F08, r.state.cr)
        assertEquals(0x0F0F0F0F, run(A.mtcrf(0, 3), *exit, setup = { it.cr = 0x0F0F0F0F; it.gpr[3] = -1 }).state.cr)
    }

    @Test fun mfxerExposesOnlyCarry() {
        assertEquals(0x20000000L, run(A.li(4, -1), A.addic(5, 4, 1), A.mfxer(3), *exit).state.gpr[3])
        assertEquals(0L, run(A.li(4, 1), A.addic(5, 4, 1), A.mfxer(3), *exit).state.gpr[3])
    }

    // ---- hints ----
    @Test fun hintsDoNothingAndNeverTouchMemory() {
        val r = run(A.li(3, 5), A.sync(), A.eieio(), A.isync(), A.dcbt(0, 3), A.icbi(3, 3), *exit)
        assertEquals(StopKind.EXIT, r.stop)
        assertEquals(5L, r.state.gpr[3])
        assertEquals(8L, r.steps)
    }

    // ---- byte reversal ----
    @Test fun byteReversedLoads() {
        val r = run(A.lwbrx(3, 0, 11), A.lhbrx(4, 0, 11), A.ldbrx(5, 0, 11), A.li(7, 8), A.lwbrx(6, 11, 7), *exit)
        assertEquals(0x04030201L, r.state.gpr[3])
        assertEquals(0x0201L, r.state.gpr[4])
        assertEquals(0x0807060504030201L, r.state.gpr[5])
        assertEquals(0x800000FFL, r.state.gpr[6]) // zero-extended, not sign-extended
    }

    @Test fun byteReversedStores() {
        val r = run(A.stwbrx(3, 0, 12), A.lwz(5, 16, 11), A.sthbrx(4, 0, 13), A.lhz(6, 24, 11), A.stdbrx(7, 0, 14), A.ld(8, 32, 11), *exit,
            setup = { it.gpr[3] = 0x11223344; it.gpr[4] = 0xAABB; it.gpr[7] = 0x0102030405060708; it.gpr[12] = base + 16; it.gpr[13] = base + 24; it.gpr[14] = base + 32 })
        assertEquals(0x44332211L, r.state.gpr[5])
        assertEquals(0xBBAAL, r.state.gpr[6])
        assertEquals(0x0807060504030201L, r.state.gpr[8])
    }

    @Test fun byteReversedAccessesStillRequireAlignment() {
        assertEquals(StopKind.FAULT, run(A.lwbrx(3, 11, 4), *exit, setup = { it.gpr[4] = 2 }).stop)
        assertEquals(StopKind.FAULT, run(A.stdbrx(3, 11, 4), *exit, setup = { it.gpr[4] = 4 }).stop)
    }

    // ---- reservations ----
    @Test fun storeConditionalSucceedsOnceThenFails() {
        val r = run(A.lwarx(3, 0, 11), A.stwcx(4, 0, 11), A.mfcr(5), A.stwcx(6, 0, 11), A.mfcr(7), A.lwz(8, 0, 11), *exit,
            setup = { it.gpr[4] = 0x7777; it.gpr[6] = 0x9999 })
        assertEquals(0x01020304L, r.state.gpr[3])
        assertEquals(0x20000000L, r.state.gpr[5])   // CR0 = EQ
        assertEquals(0L, r.state.gpr[7])            // reservation consumed: second one fails, CR0 = 0
        assertEquals(0x7777L, r.state.gpr[8])
        assertNull(r.state.resv)
    }

    @Test fun storeConditionalFailsWithoutMatchingReservation() {
        val none = run(A.stwcx(4, 0, 11), A.mfcr(5), A.lwz(8, 0, 11), *exit, setup = { it.gpr[4] = 0x7777 })
        assertEquals(0L, none.state.gpr[5]); assertEquals(0x01020304L, none.state.gpr[8])
        val other = run(A.lwarx(3, 0, 11), A.addi(12, 11, 4), A.stwcx(4, 0, 12), A.mfcr(5), A.lwz(8, 4, 11), *exit, setup = { it.gpr[4] = 0x7777 })
        assertEquals(0L, other.state.gpr[5]); assertEquals(0x05060708L, other.state.gpr[8])
        val replaced = run(A.addi(12, 11, 4), A.lwarx(3, 0, 11), A.lwarx(6, 0, 12), A.stwcx(4, 0, 11), A.mfcr(5), *exit, setup = { it.gpr[4] = 0x7777 })
        assertEquals(0L, replaced.state.gpr[5])
    }

    @Test fun doublewordReservation() {
        val r = run(A.ldarx(3, 0, 11), A.stdcx(4, 0, 11), A.mfcr(5), A.ld(6, 0, 11), *exit, setup = { it.gpr[4] = 0x1122334455667788 })
        assertEquals(0x0102030405060708L, r.state.gpr[3]); assertEquals(0x20000000L, r.state.gpr[5]); assertEquals(0x1122334455667788, r.state.gpr[6])
    }

    @Test fun reservationIsVisibleInTheSnapshotWhileHeld() {
        assertEquals(base, run(A.lwarx(3, 0, 11), *exit).state.resv)
    }

    @Test fun misalignedLoadReserveFaults() {
        assertEquals(StopKind.FAULT, run(A.lwarx(3, 11, 4), *exit, setup = { it.gpr[4] = 1 }).stop)
    }

    // ---- unsupported / reserved forms stay explicit ----
    @Test fun reservedFormsAreUnsupported() {
        assertTrue(why(A.crand(1, 2, 3) or 1).contains("reserved"))
        assertTrue(why(A.mcrf(1, 2) or (1 shl 21)).contains("mcrf"))
        assertTrue(why(A.isync() or (1 shl 11)).contains("isync"))
        assertTrue(why(A.mfcr(3) or (1 shl 20)).contains("mfocrf"))
        assertTrue(why(A.mtcrf(0x10, 3) or (1 shl 20)).contains("mtocrf"))
        assertTrue(why(A.stwcx(1, 0, 2) and 1.inv()).contains("Rc=1"))
        assertTrue(why(A.lwarx(1, 0, 2) or 1).contains("reserved"))
        assertTrue(why(A.lwbrx(1, 0, 2) or 1).contains("reserved"))
        assertTrue(why(A.sync() or 1).contains("reserved"))
        assertTrue(why((31 shl 26) or (1014 shl 1)).contains("opcode 31")) // dcbz
    }
}
