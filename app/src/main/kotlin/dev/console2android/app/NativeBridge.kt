package dev.console2android.app

import dev.console2android.core.arm64.NativeBackend
import dev.console2android.core.arm64.NativeExit
import dev.console2android.core.arm64.NativeLayout
import dev.console2android.core.arm64.NativeProgram
import dev.console2android.core.arm64.NativeSegment
import dev.console2android.core.ppc.GuestFault
import dev.console2android.core.ppc.GuestMemory
import dev.console2android.core.ppc.PpcState

/**
 * JNI entry points of `libc2a_native.so` (app/src/main/cpp). The library is only built with `-Pc2a.native=true`; without it [available] is false and the app keeps
 * using the IR runtime. NOT verified on Android hardware yet: the first on-device run is the verification (the "Run ARM64 (device)" button compares the result with the
 * reference interpreter).
 */
object NativeBridge {
    @Volatile var loadError: String? = null; private set

    val available: Boolean by lazy {
        try { System.loadLibrary("c2a_native"); true } catch (t: Throwable) { loadError = t.message ?: t.javaClass.simpleName; false }
    }

    @JvmStatic external fun nativeLoad(code: ByteArray, error: Array<String?>): Long
    @JvmStatic external fun nativeFree(handle: Long)
    @JvmStatic external fun nativeRun(handle: Long, offset: Int, state: LongArray, regions: Array<ByteArray>, bases: LongArray, writable: BooleanArray, addr32: Boolean): Int
}

/** Runs segments in generated AArch64 code on this device through [NativeBridge]. */
class JniNativeBackend private constructor(private val handle: Long, mem: GuestMemory, private val addr32: Boolean) : NativeBackend, AutoCloseable {
    companion object {
        /** Returns the backend or the reason why it cannot be used (library missing, executable anonymous memory refused, ...). */
        fun create(program: NativeProgram, mem: GuestMemory): Result<JniNativeBackend> {
            if (!NativeBridge.available) return Result.failure(IllegalStateException("native library not available: ${NativeBridge.loadError}"))
            val err = arrayOfNulls<String>(1)
            val h = NativeBridge.nativeLoad(program.code, err)
            if (h == 0L) return Result.failure(IllegalStateException(err[0] ?: "native load failed"))
            return Result.success(JniNativeBackend(h, mem, program.addr32))
        }
    }

    private val regions = mem.regionList
    private val data = Array(regions.size) { regions[it].bytes }
    private val bases = LongArray(regions.size) { regions[it].base }
    private val writable = BooleanArray(regions.size) { regions[it].writable }
    private val state = LongArray(NativeLayout.SIZE / 8)

    override fun run(seg: NativeSegment, s: PpcState): NativeExit {
        NativeLayout.pack(s) { off, _, v -> state[off / 8] = v }
        val status = NativeBridge.nativeRun(handle, seg.codeOffset, state, data, bases, writable, addr32)
        check(status >= 0) { "native call rejected" }
        NativeLayout.unpack(s) { state[it / 8] }
        return if (status == 0) NativeExit(state[NativeLayout.NEXT_PC / 8], null, -1)
        else NativeExit(0, GuestFault(NativeLayout.faultKind(state[NativeLayout.FAULT_KIND / 8].toInt()), state[NativeLayout.FAULT_ADDR / 8]), state[NativeLayout.FAULT_STEP / 8].toInt())
    }

    override fun close() { NativeBridge.nativeFree(handle) }
}
