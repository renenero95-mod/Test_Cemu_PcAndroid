package dev.console2android.core.arm64

import dev.console2android.core.ppc.FaultKind
import dev.console2android.core.ppc.PpcState

/**
 * ABI between generated ARM64 code and its host (the JVM simulator backend today, the C++/JNI runtime on device later).
 *
 * Every segment is a position-independent AArch64 function `u64 seg(State* x0, Helpers* x1)` following AAPCS64 (callee-saved x19..x22
 * and x29/x30 are preserved). It returns 0 on normal completion (next guest pc in [NativeLayout.NEXT_PC]) or 1 on a guest fault
 * ([NativeLayout.FAULT_KIND] = `FaultKind.ordinal + 1`, [NativeLayout.FAULT_ADDR], [NativeLayout.FAULT_STEP] = 0-based step index in the segment).
 * Helpers follow the C calling convention so they can be plain C/C++ functions: `struct R { u64 value; u64 status; } load(u64 ea)` and `struct R store(u64 ea, u64 value)`
 * (returned in x0/x1); on a fault a helper stores the fault address into the state block's FAULT_ADDR slot itself (it reaches the state through its own context).
 * Guest memory is never touched directly: loads/stores call the helper table entries (see [NativeLayout.HELPER_LOAD]/[NativeLayout.HELPER_STORE]),
 * which apply the guest memory model (address truncation, alignment, region permissions, big-endian layout) and report faults as status in x1.
 */
object NativeLayout {
    const val GPR = 0            // 32 x u64
    const val LR = 256
    const val CTR = 264
    const val CR = 272           // u32 (low half of the slot)
    const val CA = 280           // 0 or 1
    const val RESV_ADDR = 288
    const val RESV_VALID = 296   // 0 or 1
    const val NEXT_PC = 312
    const val FAULT_KIND = 320
    const val FAULT_ADDR = 328
    const val FAULT_STEP = 336
    const val SIZE = 384         // FPR/FPSCR are not touched by native code yet (such steps run in the interpreter fallback)

    /** Helper table slots (each an 8-byte code address). Loads: x0 = guest ea in, x0 = zero-extended value out. Stores: x0 = ea, x1 = value. Both return x1 = 0 or `FaultKind.ordinal + 1` (fault address: see above). */
    const val HELPER_LOAD = 0    // + log2(bytes)
    const val HELPER_STORE = 4   // + log2(bytes)
    const val HELPER_COUNT = 8

    fun helperSlot(bytes: Int, store: Boolean): Int = (if (store) HELPER_STORE else HELPER_LOAD) + when (bytes) { 1 -> 0; 2 -> 1; 4 -> 2; 8 -> 3; else -> error("access width $bytes") }
    fun faultCode(k: FaultKind) = k.ordinal + 1
    fun faultKind(code: Int): FaultKind = FaultKind.values()[code - 1]

    fun pack(s: PpcState, out: (offset: Int, size: Int, value: Long) -> Unit) {
        for (i in 0..31) out(GPR + 8 * i, 8, s.gpr[i])
        out(LR, 8, s.lr); out(CTR, 8, s.ctr); out(CR, 8, s.cr.toLong() and 0xFFFF_FFFFL); out(CA, 8, if (s.ca) 1 else 0)
        out(RESV_ADDR, 8, s.resvAddr); out(RESV_VALID, 8, if (s.resvValid) 1 else 0)
    }

    fun unpack(s: PpcState, read: (offset: Int) -> Long) {
        for (i in 0..31) s.gpr[i] = read(GPR + 8 * i)
        s.lr = read(LR); s.ctr = read(CTR); s.cr = read(CR).toInt(); s.ca = read(CA) != 0L
        s.resvAddr = read(RESV_ADDR); s.resvValid = read(RESV_VALID) != 0L
    }
}

/**
 * One native function covering guest steps [stepPcs] (0..n instructions of one IR block, plus its terminator when [terminator] is set; the terminator counts as the last
 * step). [steps] = number of guest instructions it executes when it completes normally (equals `stepPcs.size`).
 */
class NativeSegment(val startPc: Long, val stepPcs: LongArray, val terminator: Boolean, val codeOffset: Int, val codeSize: Int) {
    val steps: Int get() = stepPcs.size
}

/** Reasons why guest steps were not compiled (they run in the interpreter fallback), for the diagnostics report. */
class NativeCoverage(val totalSteps: Int, val nativeSteps: Int, val notNative: Map<String, Int>)

class NativeProgram(val addr32: Boolean, val code: ByteArray, val segments: List<NativeSegment>, val coverage: NativeCoverage) {
    val byStart: Map<Long, NativeSegment> = segments.associateBy { it.startPc }.also { require(it.size == segments.size) { "duplicate segment start" } }
}
