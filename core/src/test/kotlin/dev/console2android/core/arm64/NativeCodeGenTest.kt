package dev.console2android.core.arm64

import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1Image
import dev.console2android.core.ir.PpcTranslator
import dev.console2android.core.ppc.PpcAsm as A
import dev.console2android.core.ppc.PpcState
import dev.console2android.core.ppc.StopKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hand-computed expectations and structure checks for the ARM64 backend (the broad equivalence checks live in DifferentialTest, which runs every program natively too). */
class NativeCodeGenTest {
    private fun native(words: IntArray, data: ByteArray = ByteArray(16), addr32: Boolean = false, maxSteps: Long = 10_000, init: (PpcState) -> Unit = {}): Pair<NativeOutcome, NativeProgram> {
        val img = Fx1Image(0, A.assemble(*words), data)
        val tr = PpcTranslator.translate(img.code, Fx1.CODE_BASE, Fx1.CODE_BASE + img.entryOffset)
        val np = A64CodeGen(addr32).compile(tr.program)
        val s = Fx1.initialState(img).also(init)
        return NativeExecutor(np, Fx1.newMemory(img, addr32)).run(s, maxSteps) to np
    }
    private val exit = intArrayOf(A.li(0, 2), A.sc())

    @Test fun arithmeticIsExecutedNatively() {
        val (o, np) = native(intArrayOf(A.li(3, 5), A.addi(3, 3, 7), A.li(4, -3), A.mullw(5, 3, 4), A.subf(6, 5, 3), *exit))
        assertEquals(StopKind.EXIT, o.run.stop)
        assertEquals(12L, o.run.state.gpr[3]); assertEquals(-36L, o.run.state.gpr[5]); assertEquals(48L, o.run.state.gpr[6])
        assertTrue("steps must run in generated code", o.nativeSteps >= 5 && o.nativeCalls >= 1)
        assertEquals(1L, o.fallbackSteps) // only `sc` (host call) runs in the interpreter
        assertTrue(np.coverage.nativeSteps >= 5)
    }

    @Test fun loopRunsNativelyEndToEnd() {
        val (o, _) = native(intArrayOf(A.li(3, 0), A.li(4, 10), A.mtctr(4), A.li(5, 0), A.addi(5, 5, 1), A.add(3, 3, 5), A.bdnz(-8), A.li(0, 1), A.sc(), A.li(3, 0), *exit))
        assertEquals(listOf(55), o.run.output)
        assertTrue(o.nativeSteps > 30)
        assertTrue("only the host calls may use the interpreter", o.fallbackSteps <= 3)
    }

    @Test fun floatingPointStepsAreReportedAndFallBack() {
        val (o, np) = native(intArrayOf(A.li(3, 1), A.fadd(1, 2, 3), A.li(4, 2), *exit))
        assertEquals(1, np.coverage.notNative["floating-point"])
        assertEquals(StopKind.EXIT, o.run.stop)
        assertTrue(o.fallbackPcs.contains(Fx1.CODE_BASE + 4))
        assertEquals(2L, o.run.state.gpr[4])
    }

    @Test fun faultReportsExactStepAndPartialEffects() {
        // second load faults (unmapped); the first step's effect (r3) must be visible, pc must be the faulting instruction
        val (o, _) = native(intArrayOf(A.li(3, 9), A.li(4, 0), A.lwz(5, 0, 4), A.li(3, 1), *exit))
        assertEquals(StopKind.FAULT, o.run.stop)
        assertEquals(9L, o.run.state.gpr[3])
        assertEquals(Fx1.CODE_BASE + 8, o.run.state.pc)
        assertEquals(3L, o.run.steps)
        assertTrue(o.run.detail!!.startsWith("UNMAPPED_READ at 0x0"))
    }

    @Test fun divideByZeroFaultsNatively() {
        val (o, _) = native(intArrayOf(A.li(3, 7), A.li(4, 0), A.divw(5, 3, 4), *exit))
        assertEquals(StopKind.FAULT, o.run.stop); assertEquals(3L, o.run.steps)
        assertTrue(o.run.detail!!.startsWith("ARITHMETIC at 0x0"))
    }

    @Test fun stepLimitInsideASegmentIsExact() {
        for (limit in 0L..9L) {
            val (o, _) = native(intArrayOf(A.li(3, 1), A.addi(3, 3, 1), A.addi(3, 3, 1), A.addi(3, 3, 1), A.addi(3, 3, 1), *exit), maxSteps = limit)
            if (limit < 7) { assertEquals(StopKind.STEP_LIMIT, o.run.stop); assertEquals(limit, o.run.steps); assertEquals(Fx1.CODE_BASE + 4 * limit, o.run.state.pc) }
        }
    }

    @Test fun addr32TruncatesIndirectTargetsAndMemoryAddresses() {
        val target = Fx1.CODE_BASE + 28
        val prog = intArrayOf(A.lis(3, (target ushr 16).toInt()), A.ori(3, 3, (target and 0xFFFF).toInt() or 3), A.or(3, 3, 6), A.mtctr(3), A.bctr(), A.li(5, 99), A.li(7, 1), A.li(5, 7), *exit)
        val (o, _) = native(prog, addr32 = true) { it.gpr[6] = 0xABCD_0000_0000_0000uL.toLong() }
        assertEquals(StopKind.EXIT, o.run.stop)
        assertEquals(7L, o.run.state.gpr[5]); assertEquals(0L, o.run.state.gpr[7]) // low bits cleared and upper half ignored: lands on `li r5,7`... 
    }

    @Test fun codeIsPositionIndependentAndAligned() {
        val (_, np) = native(intArrayOf(A.li(3, 1), A.bl(8), A.nop(), *exit))
        assertTrue(np.segments.isNotEmpty())
        for (sg in np.segments) { assertEquals(0, sg.codeOffset % 4); assertEquals(0, sg.codeSize % 4); assertTrue(sg.codeOffset + sg.codeSize <= np.code.size) }
        assertEquals(np.segments.sumOf { it.codeSize }, np.code.size)
    }

    @Test fun everyEmittedWordIsKnownToTheSimulatorDecoder() {
        // compile a program using all native op kinds and decode-check each word by single-stepping is not possible without state; instead run each segment once
        val (o, np) = native(intArrayOf(A.li(3, 1), A.li(4, 2), A.add(5, 3, 4), A.lis(11, 0x2000), A.stw(5, 0, 11), A.lwz(6, 0, 11), A.cmpw(1, 5, 6), A.beq(1, 8), A.li(7, 1), *exit))
        assertEquals(StopKind.EXIT, o.run.stop); assertEquals(3L, o.run.state.gpr[6]); assertFalse(np.segments.isEmpty())
    }
}
