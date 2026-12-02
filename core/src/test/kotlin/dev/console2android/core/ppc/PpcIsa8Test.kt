package dev.console2android.core.ppc

import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1Image
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.console2android.core.ppc.PpcAsm as A

/** Hand-computed expectations for ISA 8: mtspr XER (CA only) and the minimal FPSCR model. */
class PpcIsa8Test {
    private val exit = intArrayOf(A.li(0, 2), A.sc())

    private fun run(vararg words: Int, setup: (PpcState) -> Unit = {}): RunResult {
        val img = Fx1Image(0, A.assemble(*words), ByteArray(16))
        val st = Fx1.initialState(img); setup(st)
        return PpcInterpreter(Fx1.newMemory(img)).run(st, 10_000)
    }
    private fun why(w: Int) = (PpcDecoder.decode(w) as Unsupported).reason

    @Test fun mtsprXerTakesOnlyBit29() {
        val set = run(A.lis(3, 0x2000), A.mtspr(Spr.XER, 3), A.mfxer(4), A.li(6, 10), A.addze(7, 6), *exit)
        assertEquals(0x20000000L, set.state.gpr[4]); assertEquals(11L, set.state.gpr[7])
        val cleared = run(A.mtspr(Spr.XER, 3), A.mfxer(4), A.addze(7, 6), *exit, setup = { it.ca = true; it.gpr[6] = 10; it.gpr[3] = 0xFFFFFFFF_DFFFFFFFuL.toLong() })
        assertEquals(0L, cleared.state.gpr[4]); assertEquals(10L, cleared.state.gpr[7])
    }

    @Test fun mffsReadsWhatMtfsfiWrote() {
        val r = run(A.mtfsfi(2, 0xA), A.mffs(1), *exit)
        assertEquals(0xA00000, r.state.fpscr)
        assertEquals(0xFFF80000_00A00000uL.toLong(), r.state.fpr[1])
    }

    @Test fun mtfsfCopiesSelectedFieldsAndDropsDerivedBits() {
        val r = run(A.mtfsf(0xC0, 2), A.mffs(1), *exit, setup = { it.fpr[2] = 0x12345678 })
        assertEquals(0x12000000, r.state.fpscr)                       // fields 0 and 1 only
        val derived = run(A.mtfsf(0x80, 2), *exit, setup = { it.fpr[2] = 0x70000000 })
        assertEquals(0x10000000, derived.state.fpscr)                 // FEX (bit 1) and VX (bit 2) are never stored
    }

    @Test fun mtfsbSetsAndClearsSingleBits() {
        val r = run(A.mtfsb1(10), A.mffs(1), A.mtfsb1(20), A.mtfsb0(10), A.mffs(2), *exit)
        assertEquals(0xFFF80000_00200000uL.toLong(), r.state.fpr[1])
        assertEquals(0xFFF80000_00000800uL.toLong(), r.state.fpr[2])  // bit 20 = 0x800
        assertEquals(0, run(A.mtfsb1(1), *exit).state.fpscr)           // FEX ignored
    }

    @Test fun recordFormCopiesFieldZeroToCr1() {
        val r = run(A.mtfsfi(0, 9, rc = true), *exit)
        assertEquals(0x09000000, r.state.cr)
        assertEquals(0x90000000.toInt(), r.state.fpscr)
        assertEquals(0x03000000, run(A.mffs(1, rc = true), *exit, setup = { it.fpscr = 0x30000000; it.cr = 0x0F000000 }).state.cr)
    }

    @Test fun unmodelledModesFaultAndLeaveFpscrUntouched() {
        for (w in listOf(A.mtfsb1(31), A.mtfsb1(30), A.mtfsb1(29), A.mtfsb1(24), A.mtfsb1(28), A.mtfsfi(7, 1), A.mtfsfi(7, 4))) {
            val r = run(w, *exit, setup = { it.fpscr = 0x00100000 })
            assertEquals("w=%08x".format(w), StopKind.FAULT, r.stop)
            assertTrue(r.detail, r.detail!!.contains("UNSUPPORTED_FP_MODE"))
            assertEquals(0x00100000, r.state.fpscr)
        }
        // writing through mtfsf with a mask that does not touch the low field is fine even if the value has low bits set
        val wide = run(A.mtfsf(0xFC, 2), *exit, setup = { it.fpr[2] = 0xFFFFFFFFL })
        assertEquals(StopKind.EXIT, wide.stop); assertEquals(0x9FFFFF00.toInt(), wide.state.fpscr)
        // ... but touching field 7 with RN != 0 faults; mtfsb0 of a bit that is already zero is a no-op
        assertEquals(StopKind.FAULT, run(A.mtfsf(0x01, 2), *exit, setup = { it.fpr[2] = 0x3 }).stop)
        assertEquals(StopKind.EXIT, run(A.mtfsb0(31), *exit).stop)
    }

    @Test fun reservedAndUnmodelledFormsAreUnsupported() {
        assertTrue(why(A.mffs(1) or (1 shl 16)).contains("mffs"))
        assertTrue(why(A.mtfsf(0x80, 2) or (1 shl 25)).contains("mtfsf"))      // L bit
        assertTrue(why(A.mtfsf(0x80, 2) or (1 shl 16)).contains("mtfsf"))      // W bit
        assertTrue(why(A.mtfsfi(1, 2) or (1 shl 16)).contains("mtfsfi"))
        assertTrue(why(A.mtfsb0(3) or (1 shl 11)).contains("mtfsb0"))
        assertTrue(why(A.fadd(1, 2, 3) or 1).contains("Rc=1"))                   // arithmetic Rc=1 still unsupported
        assertTrue(why(0xFC000080.toInt()).contains("opcode 63"))                // mcrfs not modelled
    }
}
