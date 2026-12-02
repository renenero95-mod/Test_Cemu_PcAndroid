package dev.console2android.core.ir

import dev.console2android.core.ppc.FaultKind
import dev.console2android.core.ppc.GuestFault
import dev.console2android.core.ppc.GuestMemory
import dev.console2android.core.ppc.HostCalls
import dev.console2android.core.ppc.HostEnv
import dev.console2android.core.ppc.PpcInterpreter
import dev.console2android.core.ppc.PpcState
import dev.console2android.core.ppc.RunMessages
import dev.console2android.core.ppc.RunResult
import dev.console2android.core.ppc.Spr
import dev.console2android.core.ppc.StopKind
import dev.console2android.core.ppc.UnsupportedHostCall
import dev.console2android.core.ppc.UnsupportedInsn

/** [fallbackSteps] = guest instructions that had no translated block and ran in the reference interpreter. */
data class ExecutionOutcome(val run: RunResult, val translatedSteps: Long, val fallbackSteps: Long, val fallbackPcs: List<Long>)

/**
 * Runs an [IrProgram]. Independent of the reference interpreter's instruction semantics (it only shares memory, host
 * calls and message texts), so differential tests are meaningful. When control reaches an address with no translated
 * block, exactly one instruction is executed by the interpreter (explicit, counted fallback; never silent).
 */
class IrExecutor(private val program: IrProgram, private val mem: GuestMemory, private val host: HostEnv = HostEnv()) {
    private val fallback = PpcInterpreter(mem, host)

    fun run(s: PpcState, maxSteps: Long = PpcInterpreter.DEFAULT_MAX_STEPS): ExecutionOutcome {
        var irSteps = 0L
        val fbPcs = ArrayList<Long>()
        fun total() = irSteps + fallback.steps
        fun end(stop: StopKind, code: Int? = null, detail: String? = null) = ExecutionOutcome(
            RunResult(stop, code, detail, total(), s.snapshot(), host.output.toList(), mem.writableDigest()),
            irSteps, fallback.steps, fbPcs,
        )
        try {
            while (true) {
                val block = program.blocks[s.pc]
                if (block == null) {
                    if (total() >= maxSteps) return end(StopKind.STEP_LIMIT, detail = RunMessages.stepLimit(maxSteps))
                    fbPcs.add(s.pc)
                    val exit = fallback.step(s) // may throw the same typed exceptions as the interpreter
                    if (exit != null) return end(StopKind.EXIT, code = exit)
                    continue
                }
                for (step in block.steps) {
                    if (total() >= maxSteps) { return end(StopKind.STEP_LIMIT, detail = RunMessages.stepLimit(maxSteps)) }
                    s.pc = step.pc
                    irSteps++
                    for (op in step.ops) {
                        if (op === HostCall) {
                            val code = HostCalls.handle(s.gpr[0], s.gpr[3], host)
                            if (code != null) { s.pc = step.pc + 4; return end(StopKind.EXIT, code = code) }
                        } else exec(op, s)
                    }
                    s.pc = step.pc + 4
                }
                val t = block.terminator
                if (t is FallThrough) { s.pc = t.target; continue }
                if (total() >= maxSteps) return end(StopKind.STEP_LIMIT, detail = RunMessages.stepLimit(maxSteps))
                when (t) {
                    is Trap -> { s.pc = t.pc; throw UnsupportedInsn(t.pc, t.word, t.reason) }
                    is Jump -> { s.pc = t.pc; irSteps++; if (t.link != null) s.lr = t.link; s.pc = t.target }
                    is CondBranch -> {
                        s.pc = t.pc; irSteps++
                        val taken = taken(s, t.bo, t.bi)
                        if (t.link != null) s.lr = t.link
                        s.pc = if (taken) t.target else t.fallthrough
                    }
                    is ReturnLr -> {
                        s.pc = t.pc; irSteps++
                        val target = mem.targetOf(s.lr)
                        val taken = taken(s, t.bo, t.bi)
                        if (t.link != null) s.lr = t.link
                        s.pc = if (taken) target else t.fallthrough
                    }
                    is ReturnCtr -> {
                        s.pc = t.pc; irSteps++
                        val target = mem.targetOf(s.ctr)
                        val taken = taken(s, t.bo, t.bi)
                        if (t.link != null) s.lr = t.link
                        s.pc = if (taken) target else t.fallthrough
                    }
                    is FallThrough -> error("handled above")
                }
            }
        } catch (f: GuestFault) {
            return end(StopKind.FAULT, detail = RunMessages.fault(f, s.pc))
        } catch (u: UnsupportedInsn) {
            return end(StopKind.UNSUPPORTED, detail = RunMessages.unsupported(u.pc, u.word, u.reason))
        } catch (h: UnsupportedHostCall) {
            return end(StopKind.UNSUPPORTED, detail = RunMessages.hostCall(s.pc, h.number))
        }
    }

    /** Low word duplicated into both halves, rotated left by [n] (0..31). */
    private fun rotDup(v: Long, n: Int): Long {
        val w = v and 0xFFFFFFFFL
        val d = (w shl 32) or w
        return if (n == 0) d else (d shl n) or (d ushr (64 - n))
    }

    /** MASK(mb+32, me+32) with wrap-around, built bit by bit. */
    private fun maskOf(mb: Int, me: Int): Long {
        val b = mb + 32; val e = me + 32
        var m = 0L
        for (i in 0..63) {
            val inMask = if (b <= e) (i in b..e) else (i <= e || i >= b)
            if (inMask) m = m or (1L shl (63 - i))
        }
        return m
    }

    private fun unsigned(v: Long): java.math.BigInteger =
        java.math.BigInteger.valueOf(v).let { if (v < 0) it.add(java.math.BigInteger.ONE.shiftLeft(64)) else it }

    /** FPSCR write written independently of the interpreter: FEX (bit 1) and VX (bit 2) are derived, so they are masked out; any of the low 8 bits set (RN, NI, enables) is unmodelled. */
    private fun fpscrWrite(s: PpcState, m: Int, v: Int) {
        var n = (s.fpscr and m.inv()) or (v and m)
        n = n and (1 shl 30).inv(); n = n and (1 shl 29).inv()
        if (n and 0xFF != 0) throw GuestFault(FaultKind.UNSUPPORTED_FP_MODE, 0L)
        s.fpscr = n
    }
    private fun cr1(s: PpcState, rc: Boolean) {
        if (!rc) return
        val top = (s.fpscr shr 28) and 0xF
        s.cr = (s.cr and 0xF0FF_FFFF.toInt()) or (top shl 24)
    }

    private fun value(o: Operand, s: PpcState): Long = when (o) { is Reg -> s.gpr[o.n]; is Imm -> o.v }

    private fun setCr(s: PpcState, field: Int, lt: Boolean, gt: Boolean, eq: Boolean) {
        val nib = (if (lt) 8 else 0) or (if (gt) 4 else 0) or (if (eq) 2 else 0)
        val sh = 28 - 4 * field
        s.cr = (s.cr and (0xF shl sh).inv()) or (nib shl sh)
    }

    private fun exec(op: IrOp, s: PpcState) {
        when (op) {
            is AluOp -> {
                val a = value(op.a, s); val b = value(op.b, s)
                s.gpr[op.dst] = when (op.op) {
                    BinOp.ADD -> a + b; BinOp.SUB -> a - b; BinOp.AND -> a and b; BinOp.OR -> a or b; BinOp.XOR -> a xor b
                    BinOp.MULW -> Math.multiplyFull(a.toInt(), b.toInt())
                    BinOp.MULD -> a * b
                    BinOp.NOR -> (a or b).inv(); BinOp.NAND -> (a and b).inv(); BinOp.ANDC -> a and b.inv(); BinOp.ORC -> a or b.inv()
                    BinOp.EQV -> (a xor b).inv()
                    BinOp.MULHW -> java.math.BigInteger.valueOf(a.toInt().toLong()).multiply(java.math.BigInteger.valueOf(b.toInt().toLong())).shiftRight(32).toLong()
                    BinOp.MULHD -> java.math.BigInteger.valueOf(a).multiply(java.math.BigInteger.valueOf(b)).shiftRight(64).toLong()
                    BinOp.MULHDU -> unsigned(a).multiply(unsigned(b)).shiftRight(64).toLong()
                    BinOp.MULHWU -> unsigned(a and 0xFFFFFFFFL).multiply(unsigned(b and 0xFFFFFFFFL)).shiftRight(32).toLong()
                }
            }
            is UnaryOp -> {
                val v = value(op.src, s)
                s.gpr[op.dst] = when (op.op) {
                    UnOp.NEG -> 0L - v
                    UnOp.EXTSB -> ((v and 0xFF) xor 0x80) - 0x80
                    UnOp.EXTSH -> ((v and 0xFFFF) xor 0x8000) - 0x8000
                    UnOp.CNTLZD -> {
                        var n = 0L
                        while (n < 64 && ((v ushr (63 - n.toInt())) and 1L) == 0L) n++
                        n
                    }
                    UnOp.EXTSW -> ((v and 0xFFFFFFFFL) xor 0x80000000L) - 0x80000000L
                    UnOp.CNTLZW -> {
                        val w = v and 0xFFFFFFFFL
                        var n = 0L
                        while (n < 32 && ((w ushr (31 - n.toInt())) and 1L) == 0L) n++
                        n
                    }
                }
            }
            is ShiftOp -> {
                val w = value(op.src, s) and 0xFFFFFFFFL
                val n = value(op.amt, s) and 0x3F
                s.gpr[op.dst] = when {
                    n >= 32 -> 0L
                    op.left -> (w * (1L shl n.toInt())) and 0xFFFFFFFFL
                    else -> w / (1L shl n.toInt())
                }
            }
            is RotMask -> s.gpr[op.dst] = rotDup(value(op.src, s), op.sh) and maskOf(op.mb, op.me)
            is CrBitOp -> {
                val a = (s.cr ushr (31 - op.a)) and 1; val b = (s.cr ushr (31 - op.b)) and 1
                val bit = when (op.kind) {
                    CrBitKind.AND -> a and b
                    CrBitKind.ANDC -> a and (b xor 1)
                    CrBitKind.EQV -> (a xor b) xor 1
                    CrBitKind.NAND -> (a and b) xor 1
                    CrBitKind.NOR -> (a or b) xor 1
                    CrBitKind.OR -> a or b
                    CrBitKind.ORC -> a or (b xor 1)
                    CrBitKind.XOR -> a xor b
                }
                val pos = 31 - op.d
                s.cr = (s.cr and (1 shl pos).inv()) or (bit shl pos)
            }
            is McrfOp -> {
                val nib = (s.cr shr (4 * (7 - op.s))) and 0xF
                s.cr = (s.cr and (0xF shl (4 * (7 - op.d))).inv()) or (nib shl (4 * (7 - op.d)))
            }
            is MfCrOp -> s.gpr[op.dst] = s.cr.toLong() and 0xFFFF_FFFFL
            is MtCrfOp -> {
                val v = s.gpr[op.src].toInt()
                var cr = s.cr
                for (f in 0..7) if ((op.mask shr (7 - f)) and 1 == 1) {
                    val sh = 4 * (7 - f); cr = (cr and (0xF shl sh).inv()) or (v and (0xF shl sh))
                }
                s.cr = cr
            }
            is HintOp -> {}
            is LoadRev -> {
                val raw = mem.load(value(op.base, s) + value(op.index, s), op.bytes)
                var out = 0L
                for (k in 0 until op.bytes) out = (out shl 8) or ((raw ushr (8 * k)) and 0xFF)
                s.gpr[op.dst] = out
            }
            is StoreRev -> {
                val v = s.gpr[op.src]
                var out = 0L
                for (k in 0 until op.bytes) out = (out shl 8) or ((v ushr (8 * k)) and 0xFF)
                mem.store(value(op.base, s) + value(op.index, s), out, op.bytes)
            }
            is LoadRes -> {
                val ea = value(op.base, s) + value(op.index, s)
                val v = mem.load(ea, op.bytes)
                s.gpr[op.dst] = v; s.resvAddr = ea; s.resvValid = true
            }
            is StoreCnd -> {
                val ea = value(op.base, s) + value(op.index, s)
                val success = s.resvValid && s.resvAddr == ea
                if (success) mem.store(ea, s.gpr[op.src], op.bytes)
                s.resvValid = false
                s.cr = (s.cr and 0x0FFF_FFFF) or (if (success) 0x2000_0000 else 0)
            }
            is FLoad -> {
                val ea = value(op.base, s) + value(op.index, s)
                s.fpr[op.dst] = if (op.single) FpIr.loadSingle(mem.load(ea, 4)) else mem.load(ea, 8)
                if (op.update >= 0) s.gpr[op.update] = ea
            }
            is FStore -> {
                val ea = value(op.base, s) + value(op.index, s)
                if (op.single) mem.store(ea, FpIr.storeSingle(s.fpr[op.src]), 4) else mem.store(ea, s.fpr[op.src], 8)
                if (op.update >= 0) s.gpr[op.update] = ea
            }
            is FBin -> s.fpr[op.dst] = FpIr.bin(op.kind, op.single, s.fpr[op.a], s.fpr[op.b])
            is FFma -> s.fpr[op.dst] = FpIr.fma(op.kind, op.single, s.fpr[op.a], s.fpr[op.c], s.fpr[op.b])
            is FSel -> s.fpr[op.dst] = FpIr.sel(s.fpr[op.a], s.fpr[op.c], s.fpr[op.b])
            is FUn -> {
                val v = s.fpr[op.src]
                s.fpr[op.dst] = when (op.kind) {
                    FUnKind.MR -> v; FUnKind.NEG -> FpIr.neg(v); FUnKind.ABS -> FpIr.abs(v); FUnKind.NABS -> FpIr.nabs(v); FUnKind.RSP -> FpIr.rsp(v)
                    FUnKind.SQRT -> FpIr.sqrt(false, v); FUnKind.SQRTS -> FpIr.sqrt(true, v)
                    FUnKind.CTIW -> FpIr.ctiw(v, false); FUnKind.CTIWZ -> FpIr.ctiw(v, true)
                    FUnKind.CTID -> FpIr.ctid(v, false); FUnKind.CTIDZ -> FpIr.ctid(v, true)
                    FUnKind.CFID -> FpIr.cfid(v)
                }
            }
            is FCmpOp -> {
                val sh = 28 - 4 * op.crf
                s.cr = (s.cr and (0xF shl sh).inv()) or (FpIr.compare(s.fpr[op.a], s.fpr[op.b]) shl sh)
            }
            is Rot64 -> {
                val n = (value(op.amt, s) and 0x3F).toInt()
                val v = value(op.src, s)
                val rot = if (n == 0) v else (v shl n) or (v ushr (64 - n))
                s.gpr[op.dst] = if (op.insert) (rot and op.mask) or (s.gpr[op.dst] and op.mask.inv()) else rot and op.mask
            }
            is Shift64Op -> {
                val v = value(op.src, s); val n = (value(op.amt, s) and 0x7F).toInt()
                when (op.kind) {
                    Shift64Kind.SLD -> s.gpr[op.dst] = if (n >= 64) 0L else java.math.BigInteger.valueOf(v).shiftLeft(n).toLong()
                    Shift64Kind.SRD -> s.gpr[op.dst] = if (n >= 64) 0L else unsigned(v).shiftRight(n).toLong()
                    Shift64Kind.SRAD -> {
                        val neg = v < 0
                        if (n >= 64) { s.gpr[op.dst] = if (neg) -1L else 0L; s.ca = neg }
                        else {
                            val q = java.math.BigInteger.valueOf(v).shiftRight(n)
                            val back = q.shiftLeft(n)
                            s.gpr[op.dst] = q.toLong(); s.ca = neg && back != java.math.BigInteger.valueOf(v)
                        }
                    }
                }
            }
            is RotMaskVar -> s.gpr[op.dst] = rotDup(value(op.src, s), (value(op.amt, s) and 0x1F).toInt()) and maskOf(op.mb, op.me)
            is RotInsert -> { val m = maskOf(op.mb, op.me); s.gpr[op.dst] = (rotDup(value(op.src, s), op.sh) and m) or (s.gpr[op.dst] and m.inv()) }
            is Cmp64 -> {
                val x = value(op.a, s); val y = value(op.b, s)
                if (op.signed) setCr(s, op.crf, (x < y), (x > y), (x == y))
                else { val ux = unsigned(x); val uy = unsigned(y); val c = ux.compareTo(uy); setCr(s, op.crf, c < 0, c > 0, c == 0) }
            }
            is LoadX -> {
                val raw = mem.load(value(op.base, s) + value(op.index, s), op.bytes)
                s.gpr[op.dst] = if (!op.signed) raw else {
                    val signBit = 1L shl (op.bytes * 8 - 1)
                    (raw xor signBit) - signBit
                }
            }
            is StoreX -> mem.store(value(op.base, s) + value(op.index, s), s.gpr[op.src], op.bytes)
            is CarryOp -> {
                val a = value(op.a, s); val b = value(op.b, s)
                val cin = if (s.ca) 1L else 0L
                val (x, y, c) = when (op.op) {
                    CarryOpKind.ADD -> Triple(a, b, 0L)
                    CarryOpKind.ADDE -> Triple(a, b, cin)
                    CarryOpKind.SUBF -> Triple(a.inv(), b, 1L)
                    CarryOpKind.SUBFE -> Triple(a.inv(), b, cin)
                }
                // independent carry computation via arbitrary-precision unsigned arithmetic
                val total = unsigned(x).add(unsigned(y)).add(java.math.BigInteger.valueOf(c))
                s.ca = total.testBit(64)
                s.gpr[op.dst] = total.toLong()
            }
            is SraOp -> {
                val w = value(op.src, s).toInt()
                val n = (value(op.amt, s) and 0x3F).toInt()
                val neg = w < 0
                if (n >= 32) { s.gpr[op.dst] = if (neg) -1L else 0L; s.ca = neg }
                else {
                    // floor division by 2^n equals an arithmetic shift; the remainder tells whether 1 bits were shifted out
                    val q = Math.floorDiv(w.toLong(), 1L shl n)
                    val rem = Math.floorMod(w.toLong(), 1L shl n)
                    s.gpr[op.dst] = q; s.ca = neg && rem != 0L
                }
            }
            is DivOp -> {
                if (op.wide) {
                    val x = value(op.a, s); val y = value(op.b, s)
                    if (y == 0L || (op.signed && x == Long.MIN_VALUE && y == -1L)) throw GuestFault(FaultKind.ARITHMETIC, 0L)
                    s.gpr[op.dst] = if (op.signed) java.math.BigInteger.valueOf(x).divide(java.math.BigInteger.valueOf(y)).toLong()
                    else unsigned(x).divide(unsigned(y)).toLong()
                    return
                }
                val a = value(op.a, s).toInt(); val b = value(op.b, s).toInt()
                if (op.signed) {
                    if (b == 0 || (a == Int.MIN_VALUE && b == -1)) throw GuestFault(FaultKind.ARITHMETIC, 0L)
                    s.gpr[op.dst] = a.toLong() / b.toLong()
                } else {
                    if (b == 0) throw GuestFault(FaultKind.ARITHMETIC, 0L)
                    s.gpr[op.dst] = (a.toLong() and 0xFFFFFFFFL) / (b.toLong() and 0xFFFFFFFFL)
                }
            }
            is LoadU -> {
                val ea = s.gpr[op.base] + value(op.index, s)
                val raw = mem.load(ea, op.bytes)
                val v = if (!op.signed) raw else { val sb = 1L shl (op.bytes * 8 - 1); (raw xor sb) - sb }
                s.gpr[op.dst] = v; s.gpr[op.base] = ea
            }
            is StoreU -> {
                val ea = s.gpr[op.base] + value(op.index, s)
                mem.store(ea, s.gpr[op.src], op.bytes)
                s.gpr[op.base] = ea
            }
            is Load32 -> s.gpr[op.dst] = mem.load32(value(op.base, s) + op.disp)
            is Store32 -> mem.store32(value(op.base, s) + op.disp, s.gpr[op.src])
            is Cmp32 -> {
                val x = value(op.a, s).toInt(); val y = value(op.b, s).toInt()
                if (op.signed) setCr(s, op.crf, (x < y), (x > y), (x == y))
                else {
                    val ux = x.toLong() and 0xFFFFFFFFL; val uy = y.toLong() and 0xFFFFFFFFL
                    setCr(s, op.crf, (ux < uy), (ux > uy), (ux == uy))
                }
            }
            is SetCr0 -> { val v = s.gpr[op.src]; setCr(s, 0, (v < 0L), (v > 0L), (v == 0L)) }
            is GetSpr -> s.gpr[op.dst] = when (op.spr) { Spr.LR -> s.lr; Spr.CTR -> s.ctr; else -> if (s.ca) 0x2000_0000L else 0L }
            is SetSpr -> { val v = s.gpr[op.src]; when (op.spr) { Spr.LR -> s.lr = v; Spr.CTR -> s.ctr = v; else -> s.ca = (v and 0x2000_0000L) != 0L } }
            is MfFpscr -> { s.fpr[op.dst] = 0xFFF8_0000_0000_0000uL.toLong() or (s.fpscr.toLong() and 0xFFFF_FFFFL); cr1(s, op.rc) }
            is MtFpscr -> {
                var m = 0
                for (f in 0..7) if ((op.mask shr (7 - f)) and 1 == 1) m = m or (0xF shl (4 * (7 - f)))
                fpscrWrite(s, m, s.fpr[op.src].toInt()); cr1(s, op.rc)
            }
            is MtFpscrI -> { fpscrWrite(s, 0xF shl (4 * (7 - op.field)), op.imm shl (4 * (7 - op.field))); cr1(s, op.rc) }
            is MtFpscrB -> { val m = Integer.MIN_VALUE ushr op.bit; fpscrWrite(s, m, if (op.set) m else 0); cr1(s, op.rc) }
            HostCall -> error("handled by the caller")
        }
    }

    /** BO/BI evaluation, written from the architecture description (not copied from the interpreter). */
    private fun taken(s: PpcState, bo: Int, bi: Int): Boolean {
        val testCr = (bo and 16) == 0
        val crWanted = (bo and 8) != 0
        val decrement = (bo and 4) == 0
        val ctrZeroWanted = (bo and 2) != 0
        var ok = true
        if (decrement) {
            s.ctr -= 1
            val ctrIsZero = s.ctr == 0L
            ok = ok && (ctrIsZero == ctrZeroWanted)
        }
        if (testCr) {
            val bitSet = ((s.cr ushr (31 - bi)) and 1) == 1
            ok = ok && (bitSet == crWanted)
        }
        return ok
    }
}
