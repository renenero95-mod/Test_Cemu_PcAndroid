package dev.console2android.core.arm64

import dev.console2android.core.ppc.FaultKind
import dev.console2android.core.ppc.GuestFault
import dev.console2android.core.ppc.GuestMemory
import dev.console2android.core.ppc.HostEnv
import dev.console2android.core.ppc.PpcInterpreter
import dev.console2android.core.ppc.PpcState
import dev.console2android.core.ppc.RunMessages
import dev.console2android.core.ppc.RunResult
import dev.console2android.core.ppc.StopKind
import dev.console2android.core.ppc.UnsupportedHostCall
import dev.console2android.core.ppc.UnsupportedInsn

/** Result of running one native segment: [fault] != null means a guest fault at step [faultStep] of the segment (0-based), otherwise [nextPc] is the next guest pc. */
class NativeExit(val nextPc: Long, val fault: GuestFault?, val faultStep: Int)

/** Something that can execute a [NativeSegment] on guest state [s] (registers are updated in place). The JVM simulator is the only implementation verified offline. */
interface NativeBackend {
    fun run(seg: NativeSegment, s: PpcState): NativeExit
}

/**
 * Executes generated AArch64 code in [A64Sim]. The code blob, a state block, the helper table and a stack are mapped at fixed fake host addresses; the memory
 * helpers are Kotlin stubs over [GuestMemory], so faults/alignment/permissions are the guest memory model's own.
 */
class A64SimBackend(private val program: NativeProgram, private val mem: GuestMemory) : NativeBackend {
    private companion object {
        const val CODE = 0x1000_0000L; const val STATE = 0x2000_0000L; const val HELPERS = 0x3000_0000L; const val STACK = 0x4000_0000L
        const val STUB = 0x5000_0000L; const val STACK_SIZE = 4096
    }
    private val stateBytes = ByteArray(NativeLayout.SIZE)
    private val sim: A64Sim

    init {
        val sm = SimMemory()
        sm.map(CODE, program.code.copyOf(maxOf(program.code.size, 4)))
        sm.map(STATE, stateBytes)
        val table = ByteArray(8 * NativeLayout.HELPER_COUNT)
        sm.map(HELPERS, table)
        sm.map(STACK, ByteArray(STACK_SIZE))
        sim = A64Sim(sm)
        for (slot in 0 until NativeLayout.HELPER_COUNT) {
            val addr = STUB + 16L * slot
            sm.write(HELPERS + 8L * slot, 8, addr)
            val store = slot >= NativeLayout.HELPER_STORE
            val bytes = 1 shl (slot % 4)
            sim.stubs[addr] = { m ->
                try {
                    if (store) mem.store(m.x[0], m.x[1], bytes) else m.x[0] = mem.load(m.x[0], bytes)
                    m.x[1] = 0
                } catch (f: GuestFault) {
                    m.x[1] = NativeLayout.faultCode(f.kind).toLong(); wr(NativeLayout.FAULT_ADDR, f.address)
                }
            }
        }
    }

    private fun wr(off: Int, v: Long) { sim.mem.write(STATE + off, 8, v) }
    private fun rd(off: Int) = sim.mem.read(STATE + off, 8)

    override fun run(seg: NativeSegment, s: PpcState): NativeExit {
        NativeLayout.pack(s) { off, _, v -> wr(off, v) }
        val status = sim.call(CODE + seg.codeOffset, longArrayOf(STATE, HELPERS), STACK + STACK_SIZE)
        NativeLayout.unpack(s) { rd(it) }
        return if (status == 0L) NativeExit(rd(NativeLayout.NEXT_PC), null, -1)
        else NativeExit(0, GuestFault(NativeLayout.faultKind(rd(NativeLayout.FAULT_KIND).toInt()), rd(NativeLayout.FAULT_ADDR)), rd(NativeLayout.FAULT_STEP).toInt())
    }
}

data class NativeOutcome(val run: RunResult, val nativeSteps: Long, val nativeCalls: Long, val fallbackSteps: Long, val fallbackPcs: List<Long>)

/**
 * Runtime dispatcher: native segment when one starts at the current pc and the remaining step budget covers it, otherwise exactly one instruction in the reference
 * interpreter (explicit, counted fallback). Observable results (stop, detail, steps, registers, memory, output) are identical to [dev.console2android.core.ir.IrExecutor].
 */
class NativeExecutor(private val program: NativeProgram, private val mem: GuestMemory, private val host: HostEnv = HostEnv(), backend: NativeBackend? = null) {
    private val backend: NativeBackend = backend ?: A64SimBackend(program, mem)
    private val fallback = PpcInterpreter(mem, host)

    fun run(s: PpcState, maxSteps: Long = PpcInterpreter.DEFAULT_MAX_STEPS): NativeOutcome {
        var nativeSteps = 0L; var calls = 0L
        val fbPcs = ArrayList<Long>()
        fun total() = nativeSteps + fallback.steps
        fun end(stop: StopKind, code: Int? = null, detail: String? = null) = NativeOutcome(
            RunResult(stop, code, detail, total(), s.snapshot(), host.output.toList(), mem.writableDigest()), nativeSteps, calls, fallback.steps, fbPcs)
        try {
            while (true) {
                val seg = program.byStart[s.pc]
                if (seg != null && total() + seg.steps <= maxSteps) {
                    val exit = backend.run(seg, s); calls++
                    if (exit.fault != null) {
                        nativeSteps += exit.faultStep + 1
                        s.pc = seg.stepPcs[exit.faultStep]
                        return end(StopKind.FAULT, detail = RunMessages.fault(exit.fault, s.pc))
                    }
                    nativeSteps += seg.steps; s.pc = exit.nextPc
                    continue
                }
                if (total() >= maxSteps) return end(StopKind.STEP_LIMIT, detail = RunMessages.stepLimit(maxSteps))
                fbPcs.add(s.pc)
                val code = fallback.step(s)
                if (code != null) return end(StopKind.EXIT, code = code)
            }
        } catch (f: GuestFault) {
            return end(StopKind.FAULT, detail = RunMessages.fault(f, s.pc))
        } catch (u: UnsupportedInsn) {
            return end(StopKind.UNSUPPORTED, detail = RunMessages.unsupported(u.pc, u.word, u.reason))
        } catch (h: UnsupportedHostCall) {
            return end(StopKind.UNSUPPORTED, detail = RunMessages.hostCall(s.pc, h.number))
        }
    }
}
