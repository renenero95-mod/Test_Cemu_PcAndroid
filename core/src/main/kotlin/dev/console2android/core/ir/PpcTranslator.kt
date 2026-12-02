package dev.console2android.core.ir

import dev.console2android.core.diag.DiagnosticEvent
import dev.console2android.core.diag.FailureDomain
import dev.console2android.core.diag.RecoveryRoute
import dev.console2android.core.diag.Severity
import dev.console2android.core.ppc.Addi
import dev.console2android.core.ppc.Addis
import dev.console2android.core.ppc.Alu
import dev.console2android.core.ppc.Branch
import dev.console2android.core.ppc.BranchCond
import dev.console2android.core.ppc.BranchCtr
import dev.console2android.core.ppc.LoadD
import dev.console2android.core.ppc.LoadIdx
import dev.console2android.core.ppc.LogImm
import dev.console2android.core.ppc.LogOp
import dev.console2android.core.ppc.Mulli
import dev.console2android.core.ppc.CrLogic
import dev.console2android.core.ppc.CrLogicKind
import dev.console2android.core.ppc.Divd
import dev.console2android.core.ppc.Hint
import dev.console2android.core.ppc.LoadRev
import dev.console2android.core.ppc.LoadReserve
import dev.console2android.core.ppc.Mcrf
import dev.console2android.core.ppc.Mfcr
import dev.console2android.core.ppc.Mffs
import dev.console2android.core.ppc.Mtfsb
import dev.console2android.core.ppc.Mtfsf
import dev.console2android.core.ppc.Mtfsfi
import dev.console2android.core.ppc.Mtcrf
import dev.console2android.core.ppc.StoreCond
import dev.console2android.core.ppc.StoreRev
import dev.console2android.core.ppc.FpArith
import dev.console2android.core.ppc.FpCmp
import dev.console2android.core.ppc.FpKind
import dev.console2android.core.ppc.FpLoadD
import dev.console2android.core.ppc.FpLoadX
import dev.console2android.core.ppc.FpStoreD
import dev.console2android.core.ppc.FpStoreX
import dev.console2android.core.ppc.FpUnKind
import dev.console2android.core.ppc.FpUnary
import dev.console2android.core.ppc.Lmw
import dev.console2android.core.ppc.Rld
import dev.console2android.core.ppc.RldKind
import dev.console2android.core.ppc.ShiftD
import dev.console2android.core.ppc.ShiftDKind
import dev.console2android.core.ppc.Sradi
import dev.console2android.core.ppc.Stmw
import dev.console2android.core.ppc.Rlwimi
import dev.console2android.core.ppc.Rlwnm
import dev.console2android.core.ppc.CarryAlu
import dev.console2android.core.ppc.CarryImm
import dev.console2android.core.ppc.CarryKind
import dev.console2android.core.ppc.Divw
import dev.console2android.core.ppc.LoadUpd
import dev.console2android.core.ppc.LoadUpdIdx
import dev.console2android.core.ppc.Sraw
import dev.console2android.core.ppc.Srawi
import dev.console2android.core.ppc.StoreUpd
import dev.console2android.core.ppc.StoreUpdIdx
import dev.console2android.core.ppc.Rlwinm
import dev.console2android.core.ppc.ShiftW
import dev.console2android.core.ppc.StoreD
import dev.console2android.core.ppc.StoreIdx
import dev.console2android.core.ppc.Unary
import dev.console2android.core.ppc.UnaryKind
import dev.console2android.core.ppc.BranchLr
import dev.console2android.core.ppc.CmpImm
import dev.console2android.core.ppc.CmpReg
import dev.console2android.core.ppc.Insn
import dev.console2android.core.ppc.Lwz
import dev.console2android.core.ppc.Mfspr
import dev.console2android.core.ppc.Mtspr
import dev.console2android.core.ppc.Ori
import dev.console2android.core.ppc.PpcDecoder
import dev.console2android.core.ppc.Sc
import dev.console2android.core.ppc.Stw
import dev.console2android.core.ppc.Unsupported
import dev.console2android.core.ppc.AluOp as PAluOp

/** Translation outcome. [unsupported] lists every reachable un-modelled instruction (each becomes a [Trap]). */
class TranslationResult(
    val program: IrProgram,
    val events: List<DiagnosticEvent>,
    val instructionCount: Int,
    val unsupported: List<Trap>,
    /** Statically visible direct branch targets outside the translated code range (resolved at run time or fault). */
    val externalTargets: Set<Long>,
)

/**
 * Ahead-of-time translation of the *reachable* code (static control-flow discovery from the entry point through direct
 * branches) of the documented PowerPC subset into C2A-IR. Unreachable words are not translated. Indirect targets
 * (`blr` to a computed LR) that were not discovered are handled at run time by the explicit interpreter fallback.
 */
object PpcTranslator {
    private const val MODULE = "ppc-translator"
    private const val STAGE = "translate"

    fun translate(code: ByteArray, codeBase: Long, entry: Long): TranslationResult {
        require(code.size % 4 == 0) { "code size must be a multiple of 4" }
        val end = codeBase + code.size
        fun inRange(a: Long) = a >= codeBase && a < end && (a and 3L) == 0L
        fun word(a: Long): Int {
            val o = (a - codeBase).toInt()
            return ((code[o].toInt() and 0xFF) shl 24) or ((code[o + 1].toInt() and 0xFF) shl 16) or
                ((code[o + 2].toInt() and 0xFF) shl 8) or (code[o + 3].toInt() and 0xFF)
        }

        // Pass 1: discover reachable instructions and block leaders.
        val leaders = sortedSetOf<Long>()
        val reachable = sortedMapOf<Long, Insn>()
        val external = sortedSetOf<Long>()
        val work = ArrayDeque<Long>()
        fun lead(a: Long) { if (inRange(a)) { if (leaders.add(a)) work.addLast(a) } else external.add(a) }
        lead(entry)
        while (work.isNotEmpty()) {
            var pc = work.removeFirst()
            while (inRange(pc) && pc !in reachable) {
                val insn = PpcDecoder.decode(word(pc))
                reachable[pc] = insn
                when (insn) {
                    is Branch -> { lead(pc + insn.offset); if (insn.link) lead(pc + 4); break }
                    is BranchCond -> { lead(pc + insn.offset); if (insn.link || !isUnconditionalBo(insn.bo)) lead(pc + 4); break }
                    is BranchCtr -> { if (insn.link || !isUnconditionalBo(insn.bo)) lead(pc + 4); break }
                    is BranchLr -> { if (insn.link || !isUnconditionalBo(insn.bo)) lead(pc + 4); break }
                    is Unsupported -> break
                    else -> pc += 4
                }
            }
        }

        // Pass 2: build blocks.
        val blocks = ArrayList<IrBlock>()
        val traps = ArrayList<Trap>()
        for (start in leaders) {
            val steps = ArrayList<IrStep>()
            var pc = start
            var term: Terminator? = null
            while (term == null) {
                val insn = reachable[pc]
                if (insn == null) { term = FallThrough(pc); break } // ran past the code range: resolves to a run-time fetch fault
                when (insn) {
                    is Branch -> term = Jump(pc, pc + insn.offset, if (insn.link) pc + 4 else null)
                    is BranchCond -> term = CondBranch(pc, insn.bo, insn.bi, pc + insn.offset, pc + 4, if (insn.link) pc + 4 else null)
                    is BranchCtr -> term = ReturnCtr(pc, insn.bo, insn.bi, pc + 4, if (insn.link) pc + 4 else null)
                    is BranchLr -> term = ReturnLr(pc, insn.bo, insn.bi, pc + 4, if (insn.link) pc + 4 else null)
                    is Unsupported -> term = Trap(pc, insn.word, insn.reason).also { traps += it }
                    else -> {
                        steps += IrStep(pc, lower(insn))
                        pc += 4
                        if (pc in leaders) term = FallThrough(pc)
                    }
                }
            }
            blocks += IrBlock(start, steps, checkNotNull(term))
        }

        val events = ArrayList<DiagnosticEvent>()
        for (t in traps) {
            events += DiagnosticEvent(
                "PPC-UNSUPPORTED-INSN", Severity.ERROR, FailureDomain.CPU_SEMANTICS, MODULE, STAGE,
                "0x${t.pc.toString(16)}: ${t.reason}", RecoveryRoute.UNSUPPORTED, subject = "0x%08x".format(t.word),
            )
        }
        for (a in external) {
            events += DiagnosticEvent(
                "PPC-EXTERNAL-TARGET", Severity.WARNING, FailureDomain.MEMORY_MODEL, MODULE, STAGE,
                "Direct branch target 0x${a.toString(16)} lies outside the translated code range.", subject = "0x${a.toString(16)}",
            )
        }
        return TranslationResult(IrProgram(entry, codeBase, code.size, blocks), events, reachable.size, traps, external)
    }

    private fun base(ra: Int): Operand = if (ra == 0) Imm(0) else Reg(ra)

    private fun lower(i: Insn): List<IrOp> = when (i) {
        is Addi -> listOf(AluOp(BinOp.ADD, i.rd, base(i.ra), Imm(i.simm.toLong())))
        is Addis -> listOf(AluOp(BinOp.ADD, i.rd, base(i.ra), Imm(i.simm.toLong() shl 16)))
        is Ori -> listOf(AluOp(BinOp.OR, i.ra, Reg(i.rs), Imm(i.uimm.toLong())))
        is Alu -> {
            val main = when (i.op) {
                PAluOp.ADD -> AluOp(BinOp.ADD, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.SUBF -> AluOp(BinOp.SUB, i.dst, Reg(i.b), Reg(i.a))
                PAluOp.AND -> AluOp(BinOp.AND, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.OR -> AluOp(BinOp.OR, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.XOR -> AluOp(BinOp.XOR, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.MULLW -> AluOp(BinOp.MULW, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.MULLD -> AluOp(BinOp.MULD, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.NOR -> AluOp(BinOp.NOR, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.NAND -> AluOp(BinOp.NAND, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.ANDC -> AluOp(BinOp.ANDC, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.ORC -> AluOp(BinOp.ORC, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.EQV -> AluOp(BinOp.EQV, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.MULHW -> AluOp(BinOp.MULHW, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.MULHWU -> AluOp(BinOp.MULHWU, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.MULHD -> AluOp(BinOp.MULHD, i.dst, Reg(i.a), Reg(i.b))
                PAluOp.MULHDU -> AluOp(BinOp.MULHDU, i.dst, Reg(i.a), Reg(i.b))
            }
            if (i.rc) listOf(main, SetCr0(i.dst)) else listOf(main)
        }
        is CarryAlu -> {
            val a = Reg(i.a); val b = Reg(i.b)
            val main = when (i.kind) {
                CarryKind.ADDC -> CarryOp(CarryOpKind.ADD, i.dst, a, b)
                CarryKind.ADDE -> CarryOp(CarryOpKind.ADDE, i.dst, a, b)
                CarryKind.ADDZE -> CarryOp(CarryOpKind.ADDE, i.dst, a, Imm(0))
                CarryKind.SUBFC -> CarryOp(CarryOpKind.SUBF, i.dst, a, b)
                CarryKind.SUBFE -> CarryOp(CarryOpKind.SUBFE, i.dst, a, b)
            }
            if (i.rc) listOf(main, SetCr0(i.dst)) else listOf(main)
        }
        is CarryImm -> {
            val main = CarryOp(if (i.subtract) CarryOpKind.SUBF else CarryOpKind.ADD, i.dst, Reg(i.ra), Imm(i.simm.toLong()))
            // subfic: simm - ra  => SUBF(a=ra, b=simm); addic: ra + simm
            if (i.rc) listOf(main, SetCr0(i.dst)) else listOf(main)
        }
        is Srawi -> { val main = SraOp(i.dst, Reg(i.src), Imm(i.sh.toLong())); if (i.rc) listOf(main, SetCr0(i.dst)) else listOf(main) }
        is Sraw -> { val main = SraOp(i.dst, Reg(i.src), Reg(i.amt)); if (i.rc) listOf(main, SetCr0(i.dst)) else listOf(main) }
        is Divw -> listOf(DivOp(i.signed, i.rd, Reg(i.ra), Reg(i.rb)))
        is LoadUpd -> listOf(LoadU(i.rd, i.ra, Imm(i.disp.toLong()), i.bytes, i.signed))
        is LoadUpdIdx -> listOf(LoadU(i.rd, i.ra, Reg(i.rb), i.bytes, i.signed))
        is StoreUpd -> listOf(StoreU(i.rs, i.ra, Imm(i.disp.toLong()), i.bytes))
        is StoreUpdIdx -> listOf(StoreU(i.rs, i.ra, Reg(i.rb), i.bytes))
        is Mulli -> listOf(AluOp(BinOp.MULD, i.rd, Reg(i.ra), Imm(i.simm.toLong())))
        is LogImm -> {
            val op = when (i.op) { LogOp.AND -> BinOp.AND; LogOp.XOR -> BinOp.XOR; LogOp.OR -> BinOp.OR }
            val main = AluOp(op, i.ra, Reg(i.rs), Imm(i.imm))
            if (i.rc) listOf(main, SetCr0(i.ra)) else listOf(main)
        }
        is Unary -> {
            val op = when (i.kind) { UnaryKind.NEG -> UnOp.NEG; UnaryKind.EXTSB -> UnOp.EXTSB; UnaryKind.EXTSH -> UnOp.EXTSH; UnaryKind.CNTLZW -> UnOp.CNTLZW; UnaryKind.EXTSW -> UnOp.EXTSW; UnaryKind.CNTLZD -> UnOp.CNTLZD }
            val main = UnaryOp(op, i.dst, Reg(i.src))
            if (i.rc) listOf(main, SetCr0(i.dst)) else listOf(main)
        }
        is ShiftW -> {
            val main = ShiftOp(i.left, i.dst, Reg(i.src), Reg(i.amt))
            if (i.rc) listOf(main, SetCr0(i.dst)) else listOf(main)
        }
        is Rlwinm -> {
            val main = RotMask(i.ra, Reg(i.rs), i.sh, i.mb, i.me)
            if (i.rc) listOf(main, SetCr0(i.ra)) else listOf(main)
        }
        is CrLogic -> listOf(
            CrBitOp(
                when (i.kind) {
                    CrLogicKind.AND -> CrBitKind.AND; CrLogicKind.ANDC -> CrBitKind.ANDC; CrLogicKind.EQV -> CrBitKind.EQV; CrLogicKind.NAND -> CrBitKind.NAND
                    CrLogicKind.NOR -> CrBitKind.NOR; CrLogicKind.OR -> CrBitKind.OR; CrLogicKind.ORC -> CrBitKind.ORC; CrLogicKind.XOR -> CrBitKind.XOR
                },
                i.d, i.a, i.b,
            ),
        )
        is Mcrf -> listOf(McrfOp(i.d, i.s))
        is Mfcr -> listOf(MfCrOp(i.rd))
        is Mtcrf -> listOf(MtCrfOp(i.rs, i.mask))
        is Hint -> listOf(HintOp)
        is Mffs -> listOf(MfFpscr(i.frt, i.rc))
        is Mtfsf -> listOf(MtFpscr(i.frb, i.mask, i.rc))
        is Mtfsfi -> listOf(MtFpscrI(i.field, i.imm, i.rc))
        is Mtfsb -> listOf(MtFpscrB(i.bit, i.set, i.rc))
        is LoadRev -> listOf(LoadRev(i.rd, base(i.ra), Reg(i.rb), i.bytes))
        is StoreRev -> listOf(StoreRev(i.rs, base(i.ra), Reg(i.rb), i.bytes))
        is LoadReserve -> listOf(LoadRes(i.rd, base(i.ra), Reg(i.rb), i.bytes))
        is StoreCond -> listOf(StoreCnd(i.rs, base(i.ra), Reg(i.rb), i.bytes))
        is FpLoadD -> listOf(FLoad(i.frd, base(i.ra), Imm(i.disp.toLong()), i.single, if (i.update) i.ra else -1))
        is FpLoadX -> listOf(FLoad(i.frd, base(i.ra), Reg(i.rb), i.single, if (i.update) i.ra else -1))
        is FpStoreD -> listOf(FStore(i.frs, base(i.ra), Imm(i.disp.toLong()), i.single, if (i.update) i.ra else -1))
        is FpStoreX -> listOf(FStore(i.frs, base(i.ra), Reg(i.rb), i.single, if (i.update) i.ra else -1))
        is FpArith -> listOf(
            when (i.kind) {
                FpKind.ADD -> FBin(FBinKind.ADD, i.single, i.frd, i.fra, i.frb)
                FpKind.SUB -> FBin(FBinKind.SUB, i.single, i.frd, i.fra, i.frb)
                FpKind.DIV -> FBin(FBinKind.DIV, i.single, i.frd, i.fra, i.frb)
                FpKind.MUL -> FBin(FBinKind.MUL, i.single, i.frd, i.fra, i.frc)
                FpKind.SQRT -> FUn(if (i.single) FUnKind.SQRTS else FUnKind.SQRT, i.frd, i.frb)
                FpKind.MADD -> FFma(FFmaKind.MADD, i.single, i.frd, i.fra, i.frc, i.frb)
                FpKind.MSUB -> FFma(FFmaKind.MSUB, i.single, i.frd, i.fra, i.frc, i.frb)
                FpKind.NMADD -> FFma(FFmaKind.NMADD, i.single, i.frd, i.fra, i.frc, i.frb)
                FpKind.NMSUB -> FFma(FFmaKind.NMSUB, i.single, i.frd, i.fra, i.frc, i.frb)
                FpKind.SEL -> FSel(i.frd, i.fra, i.frc, i.frb)
            },
        )
        is FpUnary -> listOf(
            FUn(
                when (i.kind) {
                    FpUnKind.MR -> FUnKind.MR; FpUnKind.NEG -> FUnKind.NEG; FpUnKind.ABS -> FUnKind.ABS; FpUnKind.NABS -> FUnKind.NABS
                    FpUnKind.RSP -> FUnKind.RSP; FpUnKind.CTIW -> FUnKind.CTIW; FpUnKind.CTIWZ -> FUnKind.CTIWZ
                    FpUnKind.CTID -> FUnKind.CTID; FpUnKind.CTIDZ -> FUnKind.CTIDZ; FpUnKind.CFID -> FUnKind.CFID
                },
                i.frd, i.frb,
            ),
        )
        is FpCmp -> listOf(FCmpOp(i.crf, i.fra, i.frb))
        is Rld -> {
            // mask built bit by bit (independent of the interpreter's shift-based construction)
            fun bits(b: Int, e: Int): Long {
                var m = 0L
                for (k in 0..63) { val inM = if (b <= e) (k in b..e) else (k <= e || k >= b); if (inM) m = m or (1L shl (63 - k)) }
                return m
            }
            val amt: Operand = if (i.rb >= 0) Reg(i.rb) else Imm(i.sh.toLong())
            val mask = when (i.kind) {
                RldKind.ICL, RldKind.CL -> bits(i.m, 63)
                RldKind.ICR, RldKind.CR -> bits(0, i.m)
                RldKind.IC, RldKind.IMI -> bits(i.m, 63 - i.sh)
            }
            val main = Rot64(i.ra, Reg(i.rs), amt, mask, i.kind == RldKind.IMI)
            if (i.rc) listOf(main, SetCr0(i.ra)) else listOf(main)
        }
        is ShiftD -> {
            val k = when (i.kind) { ShiftDKind.SLD -> Shift64Kind.SLD; ShiftDKind.SRD -> Shift64Kind.SRD; ShiftDKind.SRAD -> Shift64Kind.SRAD }
            val main = Shift64Op(k, i.dst, Reg(i.src), Reg(i.amt)); if (i.rc) listOf(main, SetCr0(i.dst)) else listOf(main)
        }
        is Sradi -> { val main = Shift64Op(Shift64Kind.SRAD, i.dst, Reg(i.src), Imm(i.sh.toLong())); if (i.rc) listOf(main, SetCr0(i.dst)) else listOf(main) }
        is Divd -> listOf(DivOp(i.signed, i.rd, Reg(i.ra), Reg(i.rb), wide = true))
        is Lmw -> (i.rd..31).map { r -> LoadX(r, base(i.ra), Imm(i.disp.toLong() + 4L * (r - i.rd)), 4, false) }
        is Stmw -> (i.rs..31).map { r -> StoreX(r, base(i.ra), Imm(i.disp.toLong() + 4L * (r - i.rs)), 4) }
        is Rlwnm -> { val main = RotMaskVar(i.ra, Reg(i.rs), Reg(i.rb), i.mb, i.me); if (i.rc) listOf(main, SetCr0(i.ra)) else listOf(main) }
        is Rlwimi -> { val main = RotInsert(i.ra, Reg(i.rs), i.sh, i.mb, i.me); if (i.rc) listOf(main, SetCr0(i.ra)) else listOf(main) }
        is LoadD -> listOf(LoadX(i.rd, base(i.ra), Imm(i.disp.toLong()), i.bytes, i.signed))
        is StoreD -> listOf(StoreX(i.rs, base(i.ra), Imm(i.disp.toLong()), i.bytes))
        is LoadIdx -> listOf(LoadX(i.rd, base(i.ra), Reg(i.rb), i.bytes, i.signed))
        is StoreIdx -> listOf(StoreX(i.rs, base(i.ra), Reg(i.rb), i.bytes))
        is Lwz -> listOf(Load32(i.rd, base(i.ra), i.disp.toLong()))
        is Stw -> listOf(Store32(i.rs, base(i.ra), i.disp.toLong()))
        is CmpImm -> listOf((if (i.wide) Cmp64(i.crf, i.signed, Reg(i.ra), Imm(i.imm.toLong())) else Cmp32(i.crf, i.signed, Reg(i.ra), Imm(i.imm.toLong()))))
        is CmpReg -> listOf((if (i.wide) Cmp64(i.crf, i.signed, Reg(i.ra), Reg(i.rb)) else Cmp32(i.crf, i.signed, Reg(i.ra), Reg(i.rb))))
        is Mfspr -> listOf(GetSpr(i.rd, i.spr))
        is Mtspr -> listOf(SetSpr(i.spr, i.rs))
        Sc -> listOf(HostCall)
        is Branch, is BranchCond, is BranchLr, is BranchCtr, is Unsupported -> error("terminators are lowered by the block builder")
    }
}
