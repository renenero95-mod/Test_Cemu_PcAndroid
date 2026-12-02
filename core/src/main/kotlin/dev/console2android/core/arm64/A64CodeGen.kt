package dev.console2android.core.arm64

import dev.console2android.core.ir.*
import dev.console2android.core.ppc.FaultKind
import dev.console2android.core.ppc.Spr

/**
 * Ahead-of-time lowering of C2A-IR to AArch64 machine code. Only integer/branch/memory-helper steps are compiled; every step containing an op that is not
 * lowered yet (floating point, FPSCR, host calls) and every unmodelled terminator stays in the counted interpreter fallback, so the result is always exactly
 * equivalent to [IrExecutor] (checked by the differential tests through [A64Sim]). Nothing here has been executed on real ARM64 hardware.
 *
 * Code shape: guest registers live in the state block ([NativeLayout], base in x19); each op loads its operands into scratch registers x0..x9, computes and stores the
 * result back. Guest memory goes through helper calls (x20 = helper table, x21 holds an effective address across a call). Faults are reported by out-of-line stubs.
 */
class A64CodeGen(private val addr32: Boolean) {
    companion object {
        const val VERSION = "c2a-a64/2"
        private const val X_STATE = 19
        private const val X_HELP = 20
        private const val X_EA = 21
        private const val FRAME = 48

        /** Null when [op] has a native lowering, otherwise the name used in the coverage report. */
        fun notNativeReason(op: IrOp): String? = when (op) {
            is FLoad, is FStore, is FBin, is FFma, is FUn, is FSel, is FCmpOp -> "floating-point"
            is MfFpscr, is MtFpscr, is MtFpscrI, is MtFpscrB -> "fpscr"
            HostCall -> "host-call"
            else -> null
        }
        fun stepNotNativeReason(step: IrStep): String? = step.ops.firstNotNullOfOrNull { notNativeReason(it) }
        private fun terminatorNative(t: Terminator) = t !is Trap

        /** MASK(mb+32, me+32) of the 64-bit rotate-and-mask instructions (wraps when mb > me). */
        fun maskOf(mb: Int, me: Int): Long {
            val b = mb + 32; val e = me + 32
            var m = 0L
            for (i in 0..63) if (if (b <= e) (i in b..e) else (i <= e || i >= b)) m = m or (1L shl (63 - i))
            return m
        }
    }

    fun compile(program: IrProgram): NativeProgram {
        val code = java.io.ByteArrayOutputStream()
        val segments = ArrayList<NativeSegment>()
        var total = 0; var native = 0
        val reasons = sortedMapOf<String, Int>()
        for (block in program.orderedBlocks) {
            total += block.steps.size
            var i = 0
            while (i < block.steps.size) {
                val why = stepNotNativeReason(block.steps[i])
                if (why != null) { reasons.merge(why, 1, Int::plus); i++; continue }
                var j = i
                while (j < block.steps.size && stepNotNativeReason(block.steps[j]) == null) j++
                val withTerm = j == block.steps.size && terminatorNative(block.terminator)
                add(segments, code, block.steps.subList(i, j), if (withTerm) block.terminator else null, block.steps[i].pc)
                native += j - i
                i = j
            }
            val t = block.terminator
            if (block.steps.isEmpty() && terminatorNative(t)) {
                val start = if (t is FallThrough) block.start else terminatorPc(t)
                add(segments, code, emptyList(), t, start)
            }
            if (!terminatorNative(t)) reasons.merge("unsupported-instruction", 1, Int::plus)
        }
        return NativeProgram(addr32, code.toByteArray(), segments, NativeCoverage(total, native, reasons))
    }

    private fun terminatorPc(t: Terminator): Long = when (t) {
        is Jump -> t.pc; is CondBranch -> t.pc; is ReturnLr -> t.pc; is ReturnCtr -> t.pc; is Trap -> t.pc; is FallThrough -> t.target
    }

    private fun add(out: MutableList<NativeSegment>, code: java.io.ByteArrayOutputStream, steps: List<IrStep>, term: Terminator?, start: Long) {
        val pcs = ArrayList<Long>(steps.map { it.pc })
        if (term != null && term !is FallThrough) pcs += terminatorPc(term)
        val words = SegmentEmitter(addr32).emit(steps, term)
        val offset = code.size()
        for (w in words) { code.write(w); code.write(w ushr 8); code.write(w ushr 16); code.write(w ushr 24) }
        out += NativeSegment(start, pcs.toLongArray(), term != null, offset, words.size * 4)
    }

    private class SegmentEmitter(val addr32: Boolean) {
        val a = A64Asm()
        val epilogue = a.newLabel()
        val common = a.newLabel()
        val helperFault = LinkedHashMap<Int, A64Asm.Label>()
        val arithFault = LinkedHashMap<Int, A64Asm.Label>()
        var stepIdx = 0

        fun e(w: Int) = a.emit(w)
        fun all(ws: List<Int>) = a.emitAll(ws)
        fun ldG(rd: Int, n: Int) = e(A64.ldrX(rd, X_STATE, NativeLayout.GPR + 8 * n))
        fun stG(rs: Int, n: Int) = e(A64.strX(rs, X_STATE, NativeLayout.GPR + 8 * n))
        fun ldS(rd: Int, off: Int) = e(A64.ldrX(rd, X_STATE, off))
        fun stS(rs: Int, off: Int) = e(A64.strX(rs, X_STATE, off))
        fun imm(rd: Int, v: Long) = all(A64.movImm64(rd, v))
        /** Register holding the operand: XZR for the constant 0, otherwise [tmp]. */
        fun opnd(o: Operand, tmp: Int): Int = when (o) {
            is Reg -> { ldG(tmp, o.n); tmp }
            is Imm -> if (o.v == 0L) A64.XZR else { imm(tmp, o.v); tmp }
        }

        fun emit(steps: List<IrStep>, term: Terminator?): IntArray {
            e(A64.stpPre(29, 30, A64.SP, -FRAME)); e(A64.stpOff(X_STATE, X_HELP, A64.SP, 16)); e(A64.stpOff(X_EA, 22, A64.SP, 32))
            e(A64.mov(X_STATE, 0)); e(A64.mov(X_HELP, 1))
            for ((i, s) in steps.withIndex()) { stepIdx = i; for (op in s.ops) op(op) }
            if (term != null) { stepIdx = steps.size; terminator(term) }
            else imm(0, steps.last().pc + 4).also { stS(0, NativeLayout.NEXT_PC) }
            e(A64.movz(0, 0))
            a.bind(epilogue)
            e(A64.ldpOff(X_EA, 22, A64.SP, 32)); e(A64.ldpOff(X_STATE, X_HELP, A64.SP, 16)); e(A64.ldpPost(29, 30, A64.SP, FRAME)); e(A64.ret())
            for ((idx, l) in helperFault) { a.bind(l); e(A64.movz(3, idx)); a.b(common) }
            for ((idx, l) in arithFault) {
                a.bind(l); e(A64.movz(1, NativeLayout.faultCode(FaultKind.ARITHMETIC))); stS(A64.XZR, NativeLayout.FAULT_ADDR); e(A64.movz(3, idx)); a.b(common)
            }
            a.bind(common)
            stS(1, NativeLayout.FAULT_KIND); stS(3, NativeLayout.FAULT_STEP) // FAULT_ADDR was written by the helper (or by the arithmetic stub)
            e(A64.movz(0, 1)); a.b(epilogue)
            return a.finish()
        }

        // ---------------- helpers ----------------
        fun callHelper(slot: Int) { e(A64.ldrX(16, X_HELP, 8 * slot)); e(A64.blr(16)) }
        fun checkMem() { a.cbnz(1, helperFault.getOrPut(stepIdx) { a.newLabel() }) }
        fun faultArith(l: A64Asm.Label = arithFault.getOrPut(stepIdx) { a.newLabel() }) = l
        /** x0 = base + index. */
        fun ea(base: Operand, index: Operand) { val rb = opnd(base, 0); val ri = opnd(index, 1); e(A64.add(0, rb, ri)) }
        fun eaDisp(base: Operand, disp: Long) { val rb = opnd(base, 0); if (disp == 0L) e(A64.mov(0, rb)) else { imm(1, disp); e(A64.add(0, rb, 1)) } }
        fun load(bytes: Int) { callHelper(NativeLayout.helperSlot(bytes, false)); checkMem() }
        fun store(bytes: Int) { callHelper(NativeLayout.helperSlot(bytes, true)); checkMem() }
        fun extend(reg: Int, bytes: Int, signed: Boolean) { if (!signed) return; when (bytes) { 1 -> e(A64.sxtb(reg, reg)); 2 -> e(A64.sxth(reg, reg)); 4 -> e(A64.sxtw(reg, reg)); else -> {} } }

        // CR helpers (CR is a 32-bit value in the low half of its slot)
        fun crFromFlags(crf: Int, lt: Int, gt: Int, eq: Int) {
            e(A64.cset(2, lt)); e(A64.cset(3, gt)); e(A64.cset(4, eq))
            e(A64.lslImm(2, 2, 3)); e(A64.orrLsl(2, 2, 3, 2)); e(A64.orrLsl(2, 2, 4, 1))
            e(A64.ldrW(6, X_STATE, NativeLayout.CR)); e(A64.bfi(6, 2, 28 - 4 * crf, 4)); e(A64.strW(6, X_STATE, NativeLayout.CR))
        }

        fun op(op: IrOp) {
            when (op) {
                is AluOp -> {
                    val ra = opnd(op.a, 0); val rb = opnd(op.b, 1)
                    when (op.op) {
                        BinOp.ADD -> e(A64.add(2, ra, rb)); BinOp.SUB -> e(A64.sub(2, ra, rb))
                        BinOp.AND -> e(A64.and(2, ra, rb)); BinOp.OR -> e(A64.orr(2, ra, rb)); BinOp.XOR -> e(A64.eor(2, ra, rb))
                        BinOp.MULW -> e(A64.smull(2, ra, rb)); BinOp.MULD -> e(A64.mul(2, ra, rb))
                        BinOp.NOR -> { e(A64.orr(2, ra, rb)); e(A64.mvn(2, 2)) }
                        BinOp.NAND -> { e(A64.and(2, ra, rb)); e(A64.mvn(2, 2)) }
                        BinOp.ANDC -> e(A64.bic(2, ra, rb)); BinOp.ORC -> e(A64.orn(2, ra, rb)); BinOp.EQV -> e(A64.eon(2, ra, rb))
                        BinOp.MULHW -> { e(A64.smull(2, ra, rb)); e(A64.asrImm(2, 2, 32)) }
                        BinOp.MULHWU -> { e(A64.umull(2, ra, rb)); e(A64.lsrImm(2, 2, 32)) }
                        BinOp.MULHD -> e(A64.smulh(2, ra, rb)); BinOp.MULHDU -> e(A64.umulh(2, ra, rb))
                    }
                    stG(2, op.dst)
                }
                is UnaryOp -> {
                    val r = opnd(op.src, 0)
                    when (op.op) {
                        UnOp.NEG -> e(A64.neg(2, r)); UnOp.EXTSB -> e(A64.sxtb(2, r)); UnOp.EXTSH -> e(A64.sxth(2, r)); UnOp.EXTSW -> e(A64.sxtw(2, r))
                        UnOp.CNTLZW -> e(A64.clz(2, r, true)); UnOp.CNTLZD -> e(A64.clz(2, r))
                    }
                    stG(2, op.dst)
                }
                is ShiftOp -> {
                    val rs = opnd(op.src, 0); val rn = opnd(op.amt, 1)
                    e(A64.uxtw(0, rs)); e(A64.ubfx(1, rn, 0, 6))
                    if (op.left) { e(A64.lslv(2, 0, 1)); e(A64.uxtw(2, 2)) } else e(A64.lsrv(2, 0, 1))
                    stG(2, op.dst)
                }
                is RotMask -> { rotDup(op.src, op.sh); maskInto(2, 0, maskOf(op.mb, op.me)); stG(2, op.dst) }
                is RotMaskVar -> {
                    val rs = opnd(op.src, 0); val ra = opnd(op.amt, 1)
                    e(A64.uxtw(0, rs)); e(A64.orrLsl(0, 0, 0, 32)); e(A64.ubfx(1, ra, 0, 5)); e(A64.neg(1, 1)); e(A64.rorv(0, 0, 1))
                    maskInto(2, 0, maskOf(op.mb, op.me)); stG(2, op.dst)
                }
                is RotInsert -> {
                    rotDup(op.src, op.sh); val m = maskOf(op.mb, op.me)
                    ldG(3, op.dst); imm(4, m); e(A64.and(2, 0, 4)); e(A64.bic(3, 3, 4)); e(A64.orr(2, 2, 3)); stG(2, op.dst)
                }
                is Rot64 -> {
                    val rs = opnd(op.src, 0); val ra = opnd(op.amt, 1)
                    e(A64.ubfx(1, ra, 0, 6)); e(A64.neg(1, 1)); e(A64.rorv(2, rs, 1))
                    if (op.insert) { ldG(3, op.dst); imm(4, op.mask); e(A64.and(2, 2, 4)); e(A64.bic(3, 3, 4)); e(A64.orr(2, 2, 3)) }
                    else if (op.mask != -1L) { imm(4, op.mask); e(A64.and(2, 2, 4)) }
                    stG(2, op.dst)
                }
                is Shift64Op -> shift64(op)
                is CrBitOp -> {
                    e(A64.ldrW(6, X_STATE, NativeLayout.CR)); e(A64.ubfx(0, 6, 31 - op.a, 1)); e(A64.ubfx(1, 6, 31 - op.b, 1))
                    when (op.kind) {
                        CrBitKind.AND -> e(A64.and(2, 0, 1)); CrBitKind.ANDC -> e(A64.bic(2, 0, 1)); CrBitKind.EQV -> e(A64.eon(2, 0, 1))
                        CrBitKind.NAND -> { e(A64.and(2, 0, 1)); e(A64.mvn(2, 2)) }; CrBitKind.NOR -> { e(A64.orr(2, 0, 1)); e(A64.mvn(2, 2)) }
                        CrBitKind.OR -> e(A64.orr(2, 0, 1)); CrBitKind.ORC -> e(A64.orn(2, 0, 1)); CrBitKind.XOR -> e(A64.eor(2, 0, 1))
                    }
                    e(A64.bfi(6, 2, 31 - op.d, 1)); e(A64.strW(6, X_STATE, NativeLayout.CR))
                }
                is McrfOp -> {
                    e(A64.ldrW(6, X_STATE, NativeLayout.CR)); e(A64.ubfx(0, 6, 4 * (7 - op.s), 4)); e(A64.bfi(6, 0, 4 * (7 - op.d), 4)); e(A64.strW(6, X_STATE, NativeLayout.CR))
                }
                is MfCrOp -> { e(A64.ldrW(0, X_STATE, NativeLayout.CR)); stG(0, op.dst) }
                is MtCrfOp -> {
                    e(A64.ldrW(0, X_STATE, NativeLayout.GPR + 8 * op.src)); e(A64.ldrW(6, X_STATE, NativeLayout.CR))
                    for (f in 0..7) if ((op.mask shr (7 - f)) and 1 == 1) { e(A64.ubfx(1, 0, 4 * (7 - f), 4)); e(A64.bfi(6, 1, 4 * (7 - f), 4)) }
                    e(A64.strW(6, X_STATE, NativeLayout.CR))
                }
                HintOp -> {}
                is Cmp64 -> { val ra = opnd(op.a, 0); val rb = opnd(op.b, 1); e(A64.cmp(ra, rb)); crCond(op.crf, op.signed) }
                is Cmp32 -> { val ra = opnd(op.a, 0); val rb = opnd(op.b, 1); e(A64.cmp(ra, rb, true)); crCond(op.crf, op.signed) }
                is SetCr0 -> { ldG(0, op.src); e(A64.cmpImm(0, 0)); crFromFlags(0, A64.Cond.LT, A64.Cond.GT, A64.Cond.EQ) }
                is GetSpr -> {
                    when (op.spr) {
                        Spr.LR -> ldS(0, NativeLayout.LR); Spr.CTR -> ldS(0, NativeLayout.CTR)
                        else -> { ldS(0, NativeLayout.CA); e(A64.lslImm(0, 0, 29)) }
                    }
                    stG(0, op.dst)
                }
                is SetSpr -> {
                    ldG(0, op.src)
                    when (op.spr) {
                        Spr.LR -> stS(0, NativeLayout.LR); Spr.CTR -> stS(0, NativeLayout.CTR)
                        else -> { e(A64.ubfx(0, 0, 29, 1)); stS(0, NativeLayout.CA) }
                    }
                }
                is CarryOp -> {
                    val ra = opnd(op.a, 0); val rb = opnd(op.b, 1)
                    when (op.op) {
                        CarryOpKind.ADD -> e(A64.adds(2, ra, rb))
                        CarryOpKind.ADDE -> { ldS(3, NativeLayout.CA); e(A64.cmpImm(3, 1)); e(A64.adcs(2, ra, rb)) }
                        CarryOpKind.SUBF -> e(A64.subs(2, rb, ra))
                        CarryOpKind.SUBFE -> { ldS(3, NativeLayout.CA); e(A64.cmpImm(3, 1)); e(A64.sbcs(2, rb, ra)) }
                    }
                    e(A64.cset(3, A64.Cond.HS)); stS(3, NativeLayout.CA); stG(2, op.dst)
                }
                is SraOp -> {
                    val rs = opnd(op.src, 0); val ra = opnd(op.amt, 1)
                    e(A64.sxtw(0, rs)); e(A64.ubfx(1, ra, 0, 6)); e(A64.asrv(2, 0, 1)); e(A64.lslv(3, 2, 1)); e(A64.cmp(3, 0)); e(A64.cset(3, A64.Cond.NE))
                    e(A64.lsrImm(4, 0, 63)); e(A64.and(3, 3, 4)); stS(3, NativeLayout.CA); stG(2, op.dst)
                }
                is DivOp -> div(op)
                is LoadX -> { ea(op.base, op.index); load(op.bytes); extend(0, op.bytes, op.signed); stG(0, op.dst) }
                is StoreX -> { ea(op.base, op.index); ldG(1, op.src); store(op.bytes) }
                is Load32 -> { eaDisp(op.base, op.disp); load(4); stG(0, op.dst) }
                is Store32 -> { eaDisp(op.base, op.disp); ldG(1, op.src); store(4) }
                is LoadU -> {
                    ldG(0, op.base); val ri = opnd(op.index, 1); e(A64.add(0, 0, ri)); e(A64.mov(X_EA, 0))
                    load(op.bytes); extend(0, op.bytes, op.signed); stG(0, op.dst); stG(X_EA, op.base)
                }
                is StoreU -> {
                    ldG(0, op.base); val ri = opnd(op.index, 1); e(A64.add(0, 0, ri)); e(A64.mov(X_EA, 0))
                    ldG(1, op.src); store(op.bytes); stG(X_EA, op.base)
                }
                is LoadRev -> {
                    ea(op.base, op.index); load(op.bytes)
                    when (op.bytes) { 8 -> e(A64.rev(0, 0)); 4 -> e(A64.rev(0, 0, true)); 2 -> e(A64.rev16(0, 0, true)); else -> {} }
                    stG(0, op.dst)
                }
                is StoreRev -> {
                    ea(op.base, op.index); ldG(1, op.src)
                    when (op.bytes) { 8 -> e(A64.rev(1, 1)); 4 -> e(A64.rev(1, 1, true)); 2 -> e(A64.rev16(1, 1, true)); else -> {} } // the store helper writes only the low `bytes` bytes
                    store(op.bytes)
                }
                is LoadRes -> {
                    ea(op.base, op.index); e(A64.mov(X_EA, 0)); load(op.bytes); stG(0, op.dst)
                    stS(X_EA, NativeLayout.RESV_ADDR); e(A64.movz(3, 1)); stS(3, NativeLayout.RESV_VALID)
                }
                is StoreCnd -> storeCnd(op)
                is FLoad, is FStore, is FBin, is FFma, is FUn, is FSel, is FCmpOp, is MfFpscr, is MtFpscr, is MtFpscrI, is MtFpscrB, HostCall ->
                    error("op $op has no native lowering (filtered by notNativeReason)")
            }
        }

        fun crCond(crf: Int, signed: Boolean) =
            if (signed) crFromFlags(crf, A64.Cond.LT, A64.Cond.GT, A64.Cond.EQ) else crFromFlags(crf, A64.Cond.LO, A64.Cond.HI, A64.Cond.EQ)

        /** x0 = low word of [src] duplicated into both halves, rotated left by [sh]. */
        fun rotDup(src: Operand, sh: Int) {
            val r = opnd(src, 0); e(A64.uxtw(0, r)); e(A64.orrLsl(0, 0, 0, 32)); if (sh != 0) e(A64.rorImm(0, 0, 64 - sh))
        }
        /** dst = src & mask (scratch x1). */
        fun maskInto(dst: Int, src: Int, mask: Long) { if (mask == -1L) { if (dst != src) e(A64.mov(dst, src)) } else { imm(1, mask); e(A64.and(dst, src, 1)) } }

        fun shift64(op: Shift64Op) {
            val rv = opnd(op.src, 0); val ra = opnd(op.amt, 1)
            e(A64.mov(0, rv)); e(A64.ubfx(1, ra, 0, 7))
            when (op.kind) {
                Shift64Kind.SLD, Shift64Kind.SRD -> {
                    e(if (op.kind == Shift64Kind.SLD) A64.lslv(2, 0, 1) else A64.lsrv(2, 0, 1))
                    e(A64.cmpImm(1, 64)); e(A64.csel(2, 2, A64.XZR, A64.Cond.LO))
                    stG(2, op.dst)
                }
                Shift64Kind.SRAD -> {
                    e(A64.movz(5, 63)); e(A64.cmpImm(1, 63)); e(A64.csel(6, 1, 5, A64.Cond.LS))   // x6 = min(n, 63)
                    e(A64.asrv(2, 0, 6)); e(A64.lslv(3, 2, 6)); e(A64.cmp(3, 0)); e(A64.cset(7, A64.Cond.NE))
                    e(A64.cmpImm(1, 63)); e(A64.cset(8, A64.Cond.HI)); e(A64.orr(7, 7, 8))
                    e(A64.lsrImm(8, 0, 63)); e(A64.and(7, 7, 8)); stS(7, NativeLayout.CA); stG(2, op.dst)
                }
            }
        }

        fun div(op: DivOp) {
            val ra = opnd(op.a, 0); val rb = opnd(op.b, 1)
            val w32 = !op.wide
            val fault = arithFault.getOrPut(stepIdx) { a.newLabel() }
            a.cbz(rb, fault, w32)
            if (op.signed) {
                val ok = a.newLabel()
                e(A64.cmnImm(rb, 1, w32)); a.bCond(A64.Cond.NE, ok)
                if (w32) e(A64.movz(3, 0x8000, 1, true)) else e(A64.movz(3, 0x8000, 3))
                e(A64.cmp(ra, 3, w32)); a.bCond(A64.Cond.EQ, fault)
                a.bind(ok)
                e(A64.sdiv(2, ra, rb, w32)); if (w32) e(A64.sxtw(2, 2))
            } else e(A64.udiv(2, ra, rb, w32))
            stG(2, op.dst)
        }

        fun storeCnd(op: StoreCnd) {
            val fail = a.newLabel(); val join = a.newLabel()
            ea(op.base, op.index)
            ldS(3, NativeLayout.RESV_VALID); ldS(4, NativeLayout.RESV_ADDR)
            a.cbz(3, fail); e(A64.cmp(4, 0)); a.bCond(A64.Cond.NE, fail)
            ldG(1, op.src); store(op.bytes); e(A64.movz(5, 1)); a.b(join)
            a.bind(fail); e(A64.movz(5, 0))
            a.bind(join)
            stS(A64.XZR, NativeLayout.RESV_VALID)
            e(A64.ldrW(6, X_STATE, NativeLayout.CR)); e(A64.ubfx(6, 6, 0, 28)); e(A64.orrLsl(6, 6, 5, 29)); e(A64.strW(6, X_STATE, NativeLayout.CR))
        }

        // ---------------- terminators ----------------
        fun setNext(pc: Long) { imm(0, pc); stS(0, NativeLayout.NEXT_PC) }
        fun setLr(link: Long?) { if (link != null) { imm(4, link); stS(4, NativeLayout.LR) } }

        /** Evaluates BO/BI exactly like the reference (CTR is decremented and stored even when the branch is not taken); jumps to [notTaken] when the condition fails. */
        fun branchCondition(bo: Int, bi: Int, notTaken: A64Asm.Label) {
            if (bo and 4 == 0) {
                ldS(2, NativeLayout.CTR); e(A64.subImm(2, 2, 1)); stS(2, NativeLayout.CTR)
                if (bo and 2 != 0) a.cbnz(2, notTaken) else a.cbz(2, notTaken)
            }
            if (bo and 16 == 0) {
                e(A64.ldrW(3, X_STATE, NativeLayout.CR)); e(A64.ubfx(3, 3, 31 - bi, 1))
                if (bo and 8 != 0) a.cbz(3, notTaken) else a.cbnz(3, notTaken)
            }
        }

        fun terminator(t: Terminator) {
            when (t) {
                is Jump -> { setLr(t.link); setNext(t.target) }
                is CondBranch -> {
                    val fall = a.newLabel(); val end = a.newLabel()
                    branchCondition(t.bo, t.bi, fall)
                    setLr(t.link); setNext(t.target); a.b(end)
                    a.bind(fall); setLr(t.link); setNext(t.fallthrough)
                    a.bind(end)
                }
                is ReturnLr, is ReturnCtr -> {
                    val (bo, bi, fallthrough, link) = when (t) { is ReturnLr -> Quad(t.bo, t.bi, t.fallthrough, t.link); is ReturnCtr -> Quad(t.bo, t.bi, t.fallthrough, t.link); else -> error("unreachable") }
                    ldS(0, if (t is ReturnLr) NativeLayout.LR else NativeLayout.CTR)
                    e(A64.movz(1, 3)); e(A64.bic(0, 0, 1)); if (addr32) e(A64.uxtw(0, 0))    // targetOf(): clear the two low bits, truncate in 32-bit mode
                    val fall = a.newLabel(); val end = a.newLabel()
                    branchCondition(bo, bi, fall)
                    setLr(link); stS(0, NativeLayout.NEXT_PC); a.b(end)
                    a.bind(fall); setLr(link); setNext(fallthrough)
                    a.bind(end)
                }
                is FallThrough -> setNext(t.target)
                is Trap -> error("Trap has no native lowering")
            }
        }
        private data class Quad(val bo: Int, val bi: Int, val fallthrough: Long, val link: Long?)
    }
}
