package dev.console2android.core.ppc

import java.security.MessageDigest

/** Architectural state of the modelled subset. CR is kept as one 32-bit value, bit 0 (MSB) = CR0[LT]. [ca] = XER[CA] (carry); the rest of XER is not modelled. */
class PpcState {
    val gpr = LongArray(32)
    var lr = 0L
    var ctr = 0L
    var cr = 0
    var pc = 0L
    var ca = false
    /** Floating-point registers as raw 64-bit patterns (FPSCR is not modelled). */
    val fpr = LongArray(32)
    /** Load-reserve reservation (single processor: it is only ever lost by stwcx./stdcx. or replaced by another lwarx/ldarx). */
    /** FPSCR as a plain 32-bit register: only explicit writes (mtfsf/mtfsfi/mtfsb0/1) change it, arithmetic never sets status/sticky bits (documented model choice). Bit 0 = 0x80000000. */
    var fpscr = 0
    var resvAddr = 0L
    var resvValid = false

    fun copy(): PpcState = PpcState().also {
        gpr.copyInto(it.gpr); it.lr = lr; it.ctr = ctr; it.cr = cr; it.pc = pc; it.ca = ca; fpr.copyInto(it.fpr); it.fpscr = fpscr; it.resvAddr = resvAddr; it.resvValid = resvValid
    }

    fun snapshot(): StateSnapshot = StateSnapshot(gpr.toList(), lr, ctr, cr, pc, ca, fpr.toList(), if (resvValid) resvAddr else null, fpscr)
}

data class StateSnapshot(val gpr: List<Long>, val lr: Long, val ctr: Long, val cr: Int, val pc: Long, val ca: Boolean = false, val fpr: List<Long> = emptyList(), val resv: Long? = null, val fpscr: Int = 0)

class GuestRegion(val base: Long, val bytes: ByteArray, val writable: Boolean, val executable: Boolean) {
    val end: Long get() = base + bytes.size
}

enum class FaultKind { UNMAPPED_READ, UNMAPPED_WRITE, WRITE_TO_READ_ONLY, UNALIGNED, BAD_FETCH,
    /** divw/divwu by zero or INT_MIN / -1: architecturally undefined, modelled as an explicit fault (never a guessed value). */
    ARITHMETIC,
    /** A write to FPSCR that would enable exceptions, select a rounding mode other than nearest, or set non-IEEE mode: those behaviours are not modelled, so the write faults instead of being silently ignored. */
    UNSUPPORTED_FP_MODE }

class GuestFault(val kind: FaultKind, val address: Long) : RuntimeException(null, null, false, false)

/**
 * Flat, big-endian guest memory made of non-overlapping regions. Natural alignment is required (documented, strict).
 * [addr32]: model of a 64-bit PowerPC running in 32-bit mode (MSR[SF]=0): only the low 32 bits of an effective address are used,
 * registers stay 64-bit. The console CPU is reported to run in this mode (secondary source, unconfirmed); it is opt-in, the synthetic
 * C2A-FX1 container keeps full 64-bit addresses. Both engines share this class, so they agree by construction; indirect-branch targets
 * are truncated by the engines through [targetOf]. Reservation addresses are compared untruncated (aliased addresses are not modelled).
 */
class GuestMemory(regions: List<GuestRegion>, val addr32: Boolean = false) {
    /** Effective address as used for storage access / instruction fetch. */
    fun ea(a: Long): Long = if (addr32) a and 0xFFFF_FFFFL else a
    /** Indirect branch target (LR/CTR with the two low bits cleared). */
    fun targetOf(reg: Long): Long = ea(reg and 3L.inv())

    private val regions: List<GuestRegion> = regions.sortedBy { it.base }
    /** Regions sorted by base address (read-only view for native backends that need to map them). */
    val regionList: List<GuestRegion> get() = regions

    init {
        for (i in 1 until this.regions.size) require(this.regions[i - 1].end <= this.regions[i].base) { "overlapping regions" }
    }

    /** Region containing [addr, addr+len). Unsigned arithmetic: `addr + len <= end` wraps for addresses within `len` of 2^63 and used to select a wrong region (found by the native runtime tests). */
    private fun find(addr: Long, len: Int): GuestRegion? = regions.firstOrNull {
        val off = addr - it.base
        len.toLong() <= it.bytes.size && java.lang.Long.compareUnsigned(off, it.bytes.size.toLong() - len) <= 0
    }

    fun fetch(a: Long): Int {
        val addr = ea(a)
        if (addr and 3L != 0L) throw GuestFault(FaultKind.UNALIGNED, addr)
        val r = find(addr, 4)?.takeIf { it.executable } ?: throw GuestFault(FaultKind.BAD_FETCH, addr)
        return get32(r, addr)
    }

    fun load32(a: Long): Long {
        val addr = ea(a)
        if (addr and 3L != 0L) throw GuestFault(FaultKind.UNALIGNED, addr)
        val r = find(addr, 4) ?: throw GuestFault(FaultKind.UNMAPPED_READ, addr)
        return get32(r, addr).toLong() and 0xFFFFFFFFL
    }

    fun store32(a: Long, value: Long) {
        val addr = ea(a)
        if (addr and 3L != 0L) throw GuestFault(FaultKind.UNALIGNED, addr)
        val r = find(addr, 4) ?: throw GuestFault(FaultKind.UNMAPPED_WRITE, addr)
        if (!r.writable) throw GuestFault(FaultKind.WRITE_TO_READ_ONLY, addr)
        val o = (addr - r.base).toInt()
        r.bytes[o] = (value ushr 24).toByte(); r.bytes[o + 1] = (value ushr 16).toByte()
        r.bytes[o + 2] = (value ushr 8).toByte(); r.bytes[o + 3] = value.toByte()
    }

    /** Zero-extended load of [bytes] (1, 2, 4 or 8) bytes; natural alignment required. */
    fun load(a: Long, bytes: Int): Long {
        val addr = ea(a)
        if (bytes == 4) return load32(addr)
        if (bytes == 8) {
            if (addr and 7L != 0L) throw GuestFault(FaultKind.UNALIGNED, addr)
            val r = find(addr, 8) ?: throw GuestFault(FaultKind.UNMAPPED_READ, addr)
            val o = (addr - r.base).toInt()
            var v = 0L
            for (k in 0 until 8) v = (v shl 8) or (r.bytes[o + k].toLong() and 0xFF)
            return v
        }
        require(bytes == 1 || bytes == 2) { "unsupported access width" }
        if (addr and (bytes - 1).toLong() != 0L) throw GuestFault(FaultKind.UNALIGNED, addr)
        val r = find(addr, bytes) ?: throw GuestFault(FaultKind.UNMAPPED_READ, addr)
        val o = (addr - r.base).toInt()
        return if (bytes == 1) (r.bytes[o].toLong() and 0xFF) else (((r.bytes[o].toLong() and 0xFF) shl 8) or (r.bytes[o + 1].toLong() and 0xFF))
    }

    /** Stores the low [bytes] (1, 2, 4 or 8) bytes of [value]; natural alignment required. */
    fun store(a: Long, value: Long, bytes: Int) {
        val addr = ea(a)
        if (bytes == 4) { store32(addr, value); return }
        if (bytes == 8) {
            if (addr and 7L != 0L) throw GuestFault(FaultKind.UNALIGNED, addr)
            val r = find(addr, 8) ?: throw GuestFault(FaultKind.UNMAPPED_WRITE, addr)
            if (!r.writable) throw GuestFault(FaultKind.WRITE_TO_READ_ONLY, addr)
            val o = (addr - r.base).toInt()
            for (k in 0 until 8) r.bytes[o + k] = (value ushr (56 - 8 * k)).toByte()
            return
        }
        require(bytes == 1 || bytes == 2) { "unsupported access width" }
        if (addr and (bytes - 1).toLong() != 0L) throw GuestFault(FaultKind.UNALIGNED, addr)
        val r = find(addr, bytes) ?: throw GuestFault(FaultKind.UNMAPPED_WRITE, addr)
        if (!r.writable) throw GuestFault(FaultKind.WRITE_TO_READ_ONLY, addr)
        val o = (addr - r.base).toInt()
        if (bytes == 1) r.bytes[o] = value.toByte() else { r.bytes[o] = (value ushr 8).toByte(); r.bytes[o + 1] = value.toByte() }
    }

    private fun get32(r: GuestRegion, addr: Long): Int {
        val o = (addr - r.base).toInt()
        return ((r.bytes[o].toInt() and 0xFF) shl 24) or ((r.bytes[o + 1].toInt() and 0xFF) shl 16) or
            ((r.bytes[o + 2].toInt() and 0xFF) shl 8) or (r.bytes[o + 3].toInt() and 0xFF)
    }

    /** SHA-256 over all writable regions (base + content), for state-equivalence checks. */
    fun writableDigest(): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (r in regions.filter { it.writable }) {
            md.update(r.base.toString().toByteArray()); md.update(r.bytes)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun isExecutable(a: Long): Boolean = find(ea(a), 4)?.executable == true
}

/** Host-call surface (`sc`): r0=1 print r3 as signed 32-bit integer; r0=2 exit with r3 as signed 32-bit code. */
class HostEnv {
    val output = ArrayList<Int>()
}

enum class StopKind { EXIT, FAULT, UNSUPPORTED, STEP_LIMIT }

/** Why execution stopped. Never a silent success: only EXIT with a code is a normal end. */
data class RunResult(
    val stop: StopKind,
    val exitCode: Int?,
    val detail: String?,
    val steps: Long,
    val state: StateSnapshot,
    val output: List<Int>,
    val memoryDigest: String,
)

object HostCalls {
    const val PRINT_INT = 1L
    const val EXIT = 2L

    /** Returns exit code when the program exits, `null` to continue, throws [UnsupportedHostCall] otherwise. */
    fun handle(r0: Long, r3: Long, host: HostEnv): Int? = when (r0) {
        PRINT_INT -> { host.output.add(r3.toInt()); null }
        EXIT -> r3.toInt()
        else -> throw UnsupportedHostCall(r0)
    }
}

class UnsupportedHostCall(val number: Long) : RuntimeException(null, null, false, false)

class UnsupportedInsn(val pc: Long, val word: Int, val reason: String) : RuntimeException(null, null, false, false)

/** Single source of the stop-reason texts, so that every execution engine reports identical details. */
object RunMessages {
    private fun hex(v: Long) = "0x" + v.toString(16)
    fun stepLimit(max: Long) = "step limit $max reached"
    fun fault(f: GuestFault, pc: Long) = "${f.kind} at ${hex(f.address)} (pc=${hex(pc)})"
    fun unsupported(pc: Long, word: Int, reason: String) = "pc=${hex(pc)} word=0x${"%08x".format(word)}: $reason"
    fun hostCall(pc: Long, n: Long) = "pc=${hex(pc)}: host call $n is not supported"
}
