package dev.console2android.core.ppc

/**
 * Documented guest instruction subset (big-endian 32-bit words, 64-bit GPRs, "64-bit mode" semantics):
 *
 * `addi addis ori add subf and or lwz stw cmpwi cmplwi cmpw cmplw b bl bc bclr(blr) mfspr/mtspr(LR,CTR) sc`
 * plus (ISA 2): `mulli xori xoris oris andi. andis. xor mullw mulld neg extsb extsh cntlzw slw srw rlwinm lbz lhz lha stb sth
 * lwzx lbzx lhzx lhax stwx stbx sthx bcctr(bctr)`,
 * plus (ISA 3): update-form loads/stores (`lwzu lbzu lhzu lhau stwu stbu sthu` and the indexed `...ux` forms; invalid forms rA=0 / load rA=rD are Unsupported),
 * `divw divwu` (zero divisor or INT_MIN/-1 is a GuestFault ARITHMETIC; Rc=1 unsupported), and the XER[CA] family
 * `addic addic. subfic addc adde addze subfc subfe srawi sraw` (CA = carry out of bit 0 in 64-bit mode; for sraw/srawi the 32-bit shifted-out rule),
 * plus (ISA 4): `nor nand andc orc eqv extsw rlwnm rlwimi mulhw mulhwu`, 64-bit compares (`cmpd cmpld cmpdi cmpldi`, L=1) and doubleword/word-algebraic
 * accesses `ld ldu lwa std stdu ldx ldux lwax lwaux stdx stdux` (natural alignment; mulhw/mulhwu Rc=1 unsupported; high word of mulhw[u] sign/zero-extended = model choice).
 * plus (ISA 7): condition-register ops (`crand crandc creqv crnand crnor cror crorc crxor mcrf mfcr mtcrf`), `mfspr/mtspr XER` (only CA, bit 29, is modelled; the rest reads as 0 and is ignored on write); FPSCR access (`mffs mtfsf mtfsfi mtfsb0 mtfsb1`, see GuestMachine.fpscr),
 * barriers/cache hints as no-ops, byte-reversed accesses, `lwarx ldarx stwcx. stdcx.` (`dcbz`, `mfocrf/mtocrf`, `mftb` unsupported).
 * plus (ISA 6, floating point; FPSCR not modelled, Rc=1 unsupported): `lfs lfsu lfd lfdu stfs stfsu stfd stfdu` (+indexed), `fadd fsub fmul fdiv fsqrt fmadd fmsub fnmadd fnmsub fsel`
 * (double and single), `fmr fneg fabs fnabs frsp fctiw fctiwz fctid fctidz fcfid fcmpu fcmpo`. Details: see FpRef.
 * plus (ISA 5): `rldicl rldicr rldic rldimi rldcl rldcr sld srd srad sradi cntlzd divd divdu mulhd mulhdu lmw stmw` (divd/divdu Rc=1 unsupported; lmw with rA in the loaded range is an invalid form).
 *
 * Memory accesses require natural alignment (documented, strict). Not modelled (decoded as [Unsupported], never approximated): OE=1 forms (XER overflow), absolute branches (AA=1),
 * 64-bit compares (L=1), reserved BO encodings, all other opcodes and SPRs, and `sc` forms other than 0x44000002.
 */
sealed interface Insn

enum class AluOp { ADD, SUBF, AND, OR, XOR, MULLW, MULLD, NOR, NAND, ANDC, ORC, EQV, MULHW, MULHWU, MULHD, MULHDU }

/** `dst = a OP b` (SUBF: `b - a`, matching `subf rD,rA,rB`). For and/or, dst is the rA field and a is rS. */
data class Alu(val op: AluOp, val dst: Int, val a: Int, val b: Int, val rc: Boolean) : Insn
data class Addi(val rd: Int, val ra: Int, val simm: Int) : Insn // ra == 0 => li
data class Addis(val rd: Int, val ra: Int, val simm: Int) : Insn // ra == 0 => lis
data class Ori(val ra: Int, val rs: Int, val uimm: Int) : Insn
data class Lwz(val rd: Int, val ra: Int, val disp: Int) : Insn
data class Stw(val rs: Int, val ra: Int, val disp: Int) : Insn
/** 32-bit compare against immediate; for signed [imm] is sign-extended, for unsigned zero-extended (0..65535). */
data class CmpImm(val crf: Int, val signed: Boolean, val ra: Int, val imm: Int, val wide: Boolean = false) : Insn
data class CmpReg(val crf: Int, val signed: Boolean, val ra: Int, val rb: Int, val wide: Boolean = false) : Insn
data class Branch(val offset: Int, val link: Boolean) : Insn
data class BranchCond(val bo: Int, val bi: Int, val offset: Int, val link: Boolean) : Insn
data class BranchLr(val bo: Int, val bi: Int, val link: Boolean) : Insn
data class Mfspr(val rd: Int, val spr: Int) : Insn
data class Mtspr(val spr: Int, val rs: Int) : Insn
/** `rd = ra * simm` (64-bit low product; rA is a register here, even when 0). */
data class Mulli(val rd: Int, val ra: Int, val simm: Int) : Insn
enum class LogOp { AND, XOR, OR }
/** `ra = rs OP imm` where [imm] is already zero-extended and shifted. `andi.`/`andis.` always have rc = true. */
data class LogImm(val op: LogOp, val ra: Int, val rs: Int, val imm: Long, val rc: Boolean) : Insn
enum class UnaryKind { NEG, EXTSB, EXTSH, CNTLZW, EXTSW, CNTLZD }
/** neg: `dst = -src` (dst = rD, src = rA); extsb/extsh/cntlzw: dst = rA, src = rS. */
data class Unary(val kind: UnaryKind, val dst: Int, val src: Int, val rc: Boolean) : Insn
/** slw/srw: shift of the low 32 bits by rB[58:63] (amounts >= 32 give 0); result zero-extended. dst = rA, src = rS. */
data class ShiftW(val left: Boolean, val dst: Int, val src: Int, val amt: Int, val rc: Boolean) : Insn
/** rlwnm: like rlwinm with the rotate amount taken from rB[59:63]. */
data class Rlwnm(val ra: Int, val rs: Int, val rb: Int, val mb: Int, val me: Int, val rc: Boolean) : Insn
/** rlwimi: `ra = (rotated & MASK) | (ra & ~MASK)`. */
data class Rlwimi(val ra: Int, val rs: Int, val sh: Int, val mb: Int, val me: Int, val rc: Boolean) : Insn
data class Rlwinm(val ra: Int, val rs: Int, val sh: Int, val mb: Int, val me: Int, val rc: Boolean) : Insn
/** D-form byte/halfword loads (lwz keeps its own [Lwz]); `ra == 0` means literal 0. */
data class LoadD(val rd: Int, val ra: Int, val disp: Int, val bytes: Int, val signed: Boolean) : Insn
data class StoreD(val rs: Int, val ra: Int, val disp: Int, val bytes: Int) : Insn
data class LoadIdx(val rd: Int, val ra: Int, val rb: Int, val bytes: Int, val signed: Boolean) : Insn
data class StoreIdx(val rs: Int, val ra: Int, val rb: Int, val bytes: Int) : Insn
/** bcctr/bctr: branch to CTR (BO must not decrement CTR). */
data class BranchCtr(val bo: Int, val bi: Int, val link: Boolean) : Insn
enum class CarryKind { ADDC, ADDE, SUBFC, SUBFE, ADDZE }
/** XER[CA] family, register forms. addze ignores [b]. ADDE/SUBFE/ADDZE read CA; all write CA. */
data class CarryAlu(val kind: CarryKind, val dst: Int, val a: Int, val b: Int, val rc: Boolean) : Insn
/** addic / addic. / subfic: [subtract] => `dst = simm - ra`; rA is a plain register (even when 0). Writes CA. */
data class CarryImm(val subtract: Boolean, val dst: Int, val ra: Int, val simm: Int, val rc: Boolean) : Insn
/** sraw (amount = rB low 6 bits) / srawi (amount = [sh], 0..31): arithmetic shift of the low word, result sign-extended, writes CA. */
data class Sraw(val dst: Int, val src: Int, val amt: Int, val rc: Boolean) : Insn
data class Srawi(val dst: Int, val src: Int, val sh: Int, val rc: Boolean) : Insn
/** divw/divwu on the low words; quotient sign-extended (divw) or zero-extended (divwu): a model choice for architecturally undefined upper bits. */
data class Divw(val signed: Boolean, val rd: Int, val ra: Int, val rb: Int) : Insn
/** Update forms: EA = rA + (disp | rB); rA = EA after the access. rA is never 0 here. */
data class LoadUpd(val rd: Int, val ra: Int, val disp: Int, val bytes: Int, val signed: Boolean) : Insn
data class StoreUpd(val rs: Int, val ra: Int, val disp: Int, val bytes: Int) : Insn
data class LoadUpdIdx(val rd: Int, val ra: Int, val rb: Int, val bytes: Int, val signed: Boolean) : Insn
data class StoreUpdIdx(val rs: Int, val ra: Int, val rb: Int, val bytes: Int) : Insn
enum class CrLogicKind { AND, ANDC, EQV, NAND, NOR, OR, ORC, XOR }
/** Condition-register bit operation: CR bit d = op(CR bit a, CR bit b); bit 0 is CR0[LT]. */
data class CrLogic(val kind: CrLogicKind, val d: Int, val a: Int, val b: Int) : Insn
data class Mcrf(val d: Int, val s: Int) : Insn
/** mfcr: whole CR zero-extended to 64 bits. mtcrf: fields selected by [mask] (bit 0x80 = CR0) are taken from the low word of rS. */
data class Mfcr(val rd: Int) : Insn
data class Mtcrf(val rs: Int, val mask: Int) : Insn
/** sync/lwsync/eieio/isync/dcbf/dcbst/dcbt/dcbtst/icbi: no architectural effect on a single processor, never fault. */
data class Hint(val name: String) : Insn
/** Byte-reversed accesses (lhbrx/lwbrx/ldbrx/sthbrx/stwbrx/stdbrx); no alignment relaxation. */
data class LoadRev(val rd: Int, val ra: Int, val rb: Int, val bytes: Int) : Insn
data class StoreRev(val rs: Int, val ra: Int, val rb: Int, val bytes: Int) : Insn
/** lwarx/ldarx and stwcx./stdcx.: reservation modelled for one processor; a store-conditional to another address (or without reservation) fails with CR0[EQ]=0 and does not store. */
data class LoadReserve(val rd: Int, val ra: Int, val rb: Int, val bytes: Int) : Insn
data class StoreCond(val rs: Int, val ra: Int, val rb: Int, val bytes: Int) : Insn
/** FPSCR access (op 63). Mffs: FPR[frt] = 0xFFF80000_<fpscr>. Mtfsf: fields of [mask] (0x80 = field 0) from the low word of FPR[frb]. Mtfsfi: field [field] = [imm]. Mtfsb: bit [bit] (0 = MSB) cleared/set. rc: copy FPSCR field 0 to CR1. */
data class Mffs(val frt: Int, val rc: Boolean) : Insn
data class Mtfsf(val mask: Int, val frb: Int, val rc: Boolean) : Insn
data class Mtfsfi(val field: Int, val imm: Int, val rc: Boolean) : Insn
data class Mtfsb(val bit: Int, val set: Boolean, val rc: Boolean) : Insn
enum class FpKind { ADD, SUB, MUL, DIV, SQRT, MADD, MSUB, NMADD, NMSUB, SEL }
enum class FpUnKind { MR, NEG, ABS, NABS, RSP, CTIW, CTIWZ, CTID, CTIDZ, CFID }
/** Floating-point memory forms. [single] = lfs/stfs (32-bit, converted), else lfd/stfd. Update forms never have rA=0. */
data class FpLoadD(val frd: Int, val ra: Int, val disp: Int, val single: Boolean, val update: Boolean) : Insn
data class FpStoreD(val frs: Int, val ra: Int, val disp: Int, val single: Boolean, val update: Boolean) : Insn
data class FpLoadX(val frd: Int, val ra: Int, val rb: Int, val single: Boolean, val update: Boolean) : Insn
data class FpStoreX(val frs: Int, val ra: Int, val rb: Int, val single: Boolean, val update: Boolean) : Insn
/** A-form arithmetic; [single] = opcode 59. [frc] is used by MUL/MADD family/SEL, [frb] by the others. */
data class FpArith(val kind: FpKind, val single: Boolean, val frd: Int, val fra: Int, val frb: Int, val frc: Int) : Insn
data class FpUnary(val kind: FpUnKind, val frd: Int, val frb: Int) : Insn
/** fcmpu/fcmpo into CR field [crf]: LT/GT/EQ/UN. FPSCR is not modelled. */
data class FpCmp(val crf: Int, val fra: Int, val frb: Int) : Insn
enum class RldKind { ICL, ICR, IC, IMI, CL, CR }
/**
 * 64-bit rotate-and-mask family. Immediate forms (rldicl/rldicr/rldic/rldimi) use [sh] and have [rb] = -1; register forms (rldcl/rldcr) use rB[58:63].
 * [m] is `mb` for ICL/IC/IMI/CL and `me` for ICR/CR.
 */
data class Rld(val kind: RldKind, val ra: Int, val rs: Int, val sh: Int, val rb: Int, val m: Int, val rc: Boolean) : Insn
enum class ShiftDKind { SLD, SRD, SRAD }
/** sld/srd/srad: amount = rB[57:63] (>= 64 gives 0, or the sign fill for srad); srad writes CA. */
data class ShiftD(val kind: ShiftDKind, val dst: Int, val src: Int, val amt: Int, val rc: Boolean) : Insn
/** sradi: arithmetic shift by 0..63, writes CA. */
data class Sradi(val dst: Int, val src: Int, val sh: Int, val rc: Boolean) : Insn
/** divd/divdu: zero divisor (or MIN/-1 for divd) is a GuestFault ARITHMETIC. Rc=1 unsupported. */
data class Divd(val signed: Boolean, val rd: Int, val ra: Int, val rb: Int) : Insn
/** lmw/stmw: words rt..31 from/to consecutive addresses starting at (rA|0)+disp. */
data class Lmw(val rd: Int, val ra: Int, val disp: Int) : Insn
data class Stmw(val rs: Int, val ra: Int, val disp: Int) : Insn
data object Sc : Insn
data class Unsupported(val word: Int, val reason: String) : Insn

object Spr { const val XER = 1; const val LR = 8; const val CTR = 9 }

object PpcDecoder {
    /** PowerPC bit numbering: bit 0 is the most significant. Inclusive range. */
    private fun f(w: Int, from: Int, to: Int): Int = (w ushr (31 - to)) and ((1 shl (to - from + 1)) - 1)
    private fun bit(w: Int, n: Int): Boolean = ((w ushr (31 - n)) and 1) != 0
    private fun sext(v: Int, bits: Int): Int = (v shl (32 - bits)) shr (32 - bits)

    private fun bad(w: Int, why: String) = Unsupported(w, why)

    private fun decodeFp(w: Int, op: Int): Insn {
        val frt = f(w, 6, 10); val fra = f(w, 11, 15); val frb = f(w, 16, 20); val frc = f(w, 21, 25)
        if (op == 63) {
            val rcb = bit(w, 31)
            when ((w ushr 1) and 0x3FF) {
                583 -> return if (fra != 0 || frb != 0) bad(w, "mffs: reserved field set") else Mffs(frt, rcb)
                711 -> return if (bit(w, 6) || bit(w, 15)) bad(w, "mtfsf: L/W forms are not modelled") else Mtfsf(f(w, 7, 14), frb, rcb)
                134 -> return if (f(w, 9, 15) != 0 || bit(w, 20)) bad(w, "mtfsfi: reserved/W field set") else Mtfsfi(f(w, 6, 8), f(w, 16, 19), rcb)
                70 -> return if (fra != 0 || frb != 0) bad(w, "mtfsb0: reserved field set") else Mtfsb(frt, false, rcb)
                38 -> return if (fra != 0 || frb != 0) bad(w, "mtfsb1: reserved field set") else Mtfsb(frt, true, rcb)
            }
        }
        if (bit(w, 31)) return bad(w, "opcode $op: Rc=1 on floating-point arithmetic needs FPSCR status updates (not modelled)")
        val single = op == 59
        val kind = when ((w ushr 1) and 0x1F) {
            18 -> FpKind.DIV; 20 -> FpKind.SUB; 21 -> FpKind.ADD; 22 -> FpKind.SQRT; 25 -> FpKind.MUL
            23 -> if (op == 63) FpKind.SEL else null
            28 -> FpKind.MSUB; 29 -> FpKind.MADD; 30 -> FpKind.NMSUB; 31 -> FpKind.NMADD
            else -> null
        }
        if (kind != null) {
            val reserved = when (kind) {
                FpKind.ADD, FpKind.SUB, FpKind.DIV -> frc != 0
                FpKind.SQRT -> fra != 0 || frc != 0
                FpKind.MUL -> frb != 0
                else -> false
            }
            return if (reserved) bad(w, "opcode $op: reserved field set in floating-point arithmetic") else FpArith(kind, single, frt, fra, frb, frc)
        }
        if (single) return bad(w, "opcode 59 extended op ${(w ushr 1) and 0x1F}")
        val xo10 = (w ushr 1) and 0x3FF
        if (xo10 == 0 || xo10 == 32) return if (bit(w, 9) || bit(w, 10)) bad(w, "opcode 63: reserved bits set in fcmp") else FpCmp(f(w, 6, 8), fra, frb)
        val un = when (xo10) {
            12 -> FpUnKind.RSP; 14 -> FpUnKind.CTIW; 15 -> FpUnKind.CTIWZ; 72 -> FpUnKind.MR; 40 -> FpUnKind.NEG; 264 -> FpUnKind.ABS
            136 -> FpUnKind.NABS; 814 -> FpUnKind.CTID; 815 -> FpUnKind.CTIDZ; 846 -> FpUnKind.CFID
            else -> return bad(w, "opcode 63 extended op $xo10")
        }
        return if (fra != 0) bad(w, "opcode 63: reserved field set in floating-point move/convert") else FpUnary(un, frt, frb)
    }

    /** BO encodings with set reserved ("z") bits are invalid. Hint bit is ignored. */
    private fun boValid(bo: Int): Boolean = !((bo and 16 != 0 && bo and 8 != 0) || (bo and 4 != 0 && bo and 2 != 0))

    fun decode(w: Int): Insn {
        val rt = f(w, 6, 10)
        val ra = f(w, 11, 15)
        return when (val op = w ushr 26) {
            14 -> Addi(rt, ra, w.toShort().toInt())
            15 -> Addis(rt, ra, w.toShort().toInt())
            24 -> Ori(ra = ra, rs = rt, uimm = w and 0xFFFF)
            32 -> Lwz(rt, ra, w.toShort().toInt())
            36 -> Stw(rt, ra, w.toShort().toInt())
            7 -> Mulli(rt, ra, w.toShort().toInt())
            25 -> LogImm(LogOp.OR, ra, rt, (w and 0xFFFF).toLong() shl 16, false)
            26 -> LogImm(LogOp.XOR, ra, rt, (w and 0xFFFF).toLong(), false)
            27 -> LogImm(LogOp.XOR, ra, rt, (w and 0xFFFF).toLong() shl 16, false)
            28 -> LogImm(LogOp.AND, ra, rt, (w and 0xFFFF).toLong(), true)
            29 -> LogImm(LogOp.AND, ra, rt, (w and 0xFFFF).toLong() shl 16, true)
            21 -> Rlwinm(ra, rt, f(w, 16, 20), f(w, 21, 25), f(w, 26, 30), bit(w, 31))
            20 -> Rlwimi(ra, rt, f(w, 16, 20), f(w, 21, 25), f(w, 26, 30), bit(w, 31))
            23 -> Rlwnm(ra, rt, f(w, 16, 20), f(w, 21, 25), f(w, 26, 30), bit(w, 31))
            48, 49, 50, 51 -> if (op % 2 == 1 && ra == 0) bad(w, "invalid form: update floating load with rA=0")
            else FpLoadD(rt, ra, w.toShort().toInt(), op < 50, op % 2 == 1)
            52, 53, 54, 55 -> if (op % 2 == 1 && ra == 0) bad(w, "invalid form: update floating store with rA=0")
            else FpStoreD(rt, ra, w.toShort().toInt(), op < 54, op % 2 == 1)
            59, 63 -> decodeFp(w, op)
            30 -> {
                val v = f(w, 21, 26); val m = ((v and 1) shl 5) or (v ushr 1)
                val sh = (f(w, 16, 20)) or (f(w, 30, 30) shl 5)
                val rc = bit(w, 31)
                when ((w ushr 2) and 7) {
                    0 -> Rld(RldKind.ICL, ra, rt, sh, -1, m, rc)
                    1 -> Rld(RldKind.ICR, ra, rt, sh, -1, m, rc)
                    2 -> Rld(RldKind.IC, ra, rt, sh, -1, m, rc)
                    3 -> Rld(RldKind.IMI, ra, rt, sh, -1, m, rc)
                    4 -> Rld(if (bit(w, 30)) RldKind.CR else RldKind.CL, ra, rt, 0, f(w, 16, 20), m, rc)
                    else -> bad(w, "opcode 30 extended op ${(w ushr 2) and 7}")
                }
            }
            46 -> if (ra != 0 && ra >= rt) bad(w, "invalid form: lmw with rA in the loaded range") else Lmw(rt, ra, w.toShort().toInt())
            47 -> Stmw(rt, ra, w.toShort().toInt())
            58 -> when (w and 3) {
                0 -> LoadD(rt, ra, (w and 0xFFFC).toShort().toInt(), 8, false)
                1 -> if (ra == 0) bad(w, "invalid form: update load with rA=0") else if (ra == rt) bad(w, "invalid form: update load with rA=rD")
                else LoadUpd(rt, ra, (w and 0xFFFC).toShort().toInt(), 8, false)
                2 -> LoadD(rt, ra, (w and 0xFFFC).toShort().toInt(), 4, true)
                else -> bad(w, "opcode 58 extended op 3")
            }
            62 -> when (w and 3) {
                0 -> StoreD(rt, ra, (w and 0xFFFC).toShort().toInt(), 8)
                1 -> if (ra == 0) bad(w, "invalid form: update store with rA=0") else StoreUpd(rt, ra, (w and 0xFFFC).toShort().toInt(), 8)
                else -> bad(w, "opcode 62 extended op ${w and 3}")
            }
            12, 13 -> CarryImm(false, rt, ra, w.toShort().toInt(), op == 13)
            8 -> CarryImm(true, rt, ra, w.toShort().toInt(), false)
            33, 35, 41, 43 -> if (ra == 0) bad(w, "invalid form: update load with rA=0") else if (ra == rt) bad(w, "invalid form: update load with rA=rD")
            else LoadUpd(rt, ra, w.toShort().toInt(), if (op == 33) 4 else if (op == 35) 1 else 2, op == 43)
            37, 39, 45 -> if (ra == 0) bad(w, "invalid form: update store with rA=0")
            else StoreUpd(rt, ra, w.toShort().toInt(), if (op == 37) 4 else if (op == 39) 1 else 2)
            34 -> LoadD(rt, ra, w.toShort().toInt(), 1, false)
            40 -> LoadD(rt, ra, w.toShort().toInt(), 2, false)
            42 -> LoadD(rt, ra, w.toShort().toInt(), 2, true)
            38 -> StoreD(rt, ra, w.toShort().toInt(), 1)
            44 -> StoreD(rt, ra, w.toShort().toInt(), 2)
            10, 11 -> {
                if (bit(w, 9)) bad(w, "reserved bit set in compare-immediate")
                else if (op == 11) CmpImm(f(w, 6, 8), true, ra, w.toShort().toInt(), bit(w, 10))
                else CmpImm(f(w, 6, 8), false, ra, w and 0xFFFF, bit(w, 10))
            }
            18 -> if (bit(w, 30)) bad(w, "absolute branch (AA=1) is not modelled")
            else Branch(sext(f(w, 6, 29), 24) shl 2, bit(w, 31))
            16 -> if (bit(w, 30)) bad(w, "absolute branch (AA=1) is not modelled")
            else if (!boValid(rt)) bad(w, "reserved BO encoding")
            else BranchCond(rt, ra, sext(f(w, 16, 29), 14) shl 2, bit(w, 31))
            17 -> if (w == 0x44000002) Sc else bad(w, "sc with non-zero reserved fields")
            19 -> if (f(w, 21, 30) == 16) {
                if (!boValid(rt)) bad(w, "reserved BO encoding") else BranchLr(rt, ra, bit(w, 31))
            } else if (f(w, 21, 30) == 528) {
                if (!boValid(rt)) bad(w, "reserved BO encoding")
                else if (rt and 4 == 0) bad(w, "bcctr with CTR decrement is invalid")
                else BranchCtr(rt, ra, bit(w, 31))
            } else if (f(w, 21, 30) == 150) {
                if (rt != 0 || ra != 0 || rb0(w) != 0 || bit(w, 31)) bad(w, "reserved field set in isync") else Hint("isync")
            } else if (f(w, 21, 30) == 0) {
                if (bit(w, 31) || bit(w, 9) || bit(w, 10) || bit(w, 14) || bit(w, 15) || rb0(w) != 0) bad(w, "reserved field set in mcrf") else Mcrf(f(w, 6, 8), f(w, 11, 13))
            } else if (f(w, 21, 30) in crXo) {
                if (bit(w, 31)) bad(w, "reserved bit set in condition-register op") else CrLogic(crXo.getValue(f(w, 21, 30)), rt, ra, rb0(w))
            } else bad(w, "opcode 19 extended op ${f(w, 21, 30)}")
            31 -> decode31(w, rt, ra)
            else -> bad(w, "opcode $op")
        }
    }

    private fun rb0(w: Int) = f(w, 16, 20)
    private val crXo = mapOf(257 to CrLogicKind.AND, 129 to CrLogicKind.ANDC, 289 to CrLogicKind.EQV, 225 to CrLogicKind.NAND, 33 to CrLogicKind.NOR, 449 to CrLogicKind.OR, 417 to CrLogicKind.ORC, 193 to CrLogicKind.XOR)

    private fun carryAlu(rt: Int, ra: Int, rb: Int, rc: Boolean, xo: Int): Insn = CarryAlu(
        when (xo) { 10 -> CarryKind.ADDC; 8 -> CarryKind.SUBFC; 138 -> CarryKind.ADDE; else -> CarryKind.SUBFE }, rt, ra, rb, rc,
    )

    private fun decode31(w: Int, rt: Int, ra: Int): Insn {
        val rb = f(w, 16, 20)
        val xo10 = f(w, 21, 30)
        val rc = bit(w, 31)
        return when (xo10) {
            0, 32 -> when {
                bit(w, 9) || rc -> bad(w, "reserved bits set in compare")
                else -> CmpReg(f(w, 6, 8), xo10 == 0, ra, rb, bit(w, 10))
            }
            28 -> Alu(AluOp.AND, dst = ra, a = rt, b = rb, rc = rc)
            444 -> Alu(AluOp.OR, dst = ra, a = rt, b = rb, rc = rc)
            316 -> Alu(AluOp.XOR, dst = ra, a = rt, b = rb, rc = rc)
            235 -> Alu(AluOp.MULLW, dst = rt, a = ra, b = rb, rc = rc)
            233 -> Alu(AluOp.MULLD, dst = rt, a = ra, b = rb, rc = rc)
            535, 567, 599, 631, 663, 695, 727, 759 -> if (rc) bad(w, "reserved bit set in floating-point indexed access")
            else if (xo10 in intArrayOf(567, 631, 695, 759) && ra == 0) bad(w, "invalid form: update floating access with rA=0")
            else {
                val single = xo10 == 535 || xo10 == 567 || xo10 == 663 || xo10 == 695
                val update = xo10 in intArrayOf(567, 631, 695, 759)
                if (xo10 < 660) FpLoadX(rt, ra, rb, single, update) else FpStoreX(rt, ra, rb, single, update)
            }
            19 -> if (rc || bit(w, 11)) bad(w, "mfcr: Rc/mfocrf form is not modelled") else if (rb != 0 || (ra != 0 && !bit(w, 11))) bad(w, "mfcr: reserved field set") else Mfcr(rt)
            144 -> if (rc || bit(w, 11) || bit(w, 20)) bad(w, "mtcrf: reserved/mtocrf form is not modelled") else Mtcrf(rt, f(w, 12, 19))
            598, 854, 86, 54, 278, 246, 982 -> if (rc) bad(w, "reserved bit set in barrier/hint") else Hint(
                when (xo10) { 598 -> "sync"; 854 -> "eieio"; 86 -> "dcbf"; 54 -> "dcbst"; 278 -> "dcbt"; 246 -> "dcbtst"; else -> "icbi" },
            )
            534, 790, 532 -> if (rc) bad(w, "reserved bit set in byte-reversed load") else LoadRev(rt, ra, rb, when (xo10) { 534 -> 4; 790 -> 2; else -> 8 })
            662, 918, 660 -> if (rc) bad(w, "reserved bit set in byte-reversed store") else StoreRev(rt, ra, rb, when (xo10) { 662 -> 4; 918 -> 2; else -> 8 })
            20, 84 -> if (rc) bad(w, "reserved bit (EH) set in load-reserve") else LoadReserve(rt, ra, rb, if (xo10 == 20) 4 else 8)
            150, 214 -> if (!rc) bad(w, "store-conditional requires Rc=1") else StoreCond(rt, ra, rb, if (xo10 == 150) 4 else 8)
            27 -> ShiftD(ShiftDKind.SLD, ra, rt, rb, rc)
            539 -> ShiftD(ShiftDKind.SRD, ra, rt, rb, rc)
            794 -> ShiftD(ShiftDKind.SRAD, ra, rt, rb, rc)
            826, 827 -> Sradi(ra, rt, rb or ((xo10 and 1) shl 5), rc)
            58 -> if (rb != 0) bad(w, "reserved field set in cntlzd") else Unary(UnaryKind.CNTLZD, ra, rt, rc)
            489, 457 -> if (rc) bad(w, "Rc=1 on divd/divdu is not modelled") else Divd(xo10 == 489, rt, ra, rb)
            73 -> Alu(AluOp.MULHD, dst = rt, a = ra, b = rb, rc = rc)
            9 -> Alu(AluOp.MULHDU, dst = rt, a = ra, b = rb, rc = rc)
            124 -> Alu(AluOp.NOR, dst = ra, a = rt, b = rb, rc = rc)
            476 -> Alu(AluOp.NAND, dst = ra, a = rt, b = rb, rc = rc)
            60 -> Alu(AluOp.ANDC, dst = ra, a = rt, b = rb, rc = rc)
            412 -> Alu(AluOp.ORC, dst = ra, a = rt, b = rb, rc = rc)
            284 -> Alu(AluOp.EQV, dst = ra, a = rt, b = rb, rc = rc)
            75, 11 -> if (rc) bad(w, "Rc=1 on mulhw/mulhwu is not modelled") else Alu(if (xo10 == 75) AluOp.MULHW else AluOp.MULHWU, dst = rt, a = ra, b = rb, rc = false)
            986 -> if (rb != 0) bad(w, "reserved field set in extsw") else Unary(UnaryKind.EXTSW, ra, rt, rc)
            21, 53, 341, 373, 149, 181 -> if (rc) bad(w, "reserved bit set in doubleword/lwa indexed access") else when (xo10) {
                21 -> LoadIdx(rt, ra, rb, 8, false)
                341 -> LoadIdx(rt, ra, rb, 4, true)
                149 -> StoreIdx(rt, ra, rb, 8)
                else -> if (ra == 0) bad(w, "invalid form: update access with rA=0")
                else if (xo10 != 181 && ra == rt) bad(w, "invalid form: update load with rA=rD")
                else when (xo10) { 53 -> LoadUpdIdx(rt, ra, rb, 8, false); 373 -> LoadUpdIdx(rt, ra, rb, 4, true); else -> StoreUpdIdx(rt, ra, rb, 8) }
            }
            104 -> if (rb != 0) bad(w, "reserved field set in neg") else Unary(UnaryKind.NEG, rt, ra, rc)
            954 -> if (rb != 0) bad(w, "reserved field set in extsb") else Unary(UnaryKind.EXTSB, ra, rt, rc)
            922 -> if (rb != 0) bad(w, "reserved field set in extsh") else Unary(UnaryKind.EXTSH, ra, rt, rc)
            26 -> if (rb != 0) bad(w, "reserved field set in cntlzw") else Unary(UnaryKind.CNTLZW, ra, rt, rc)
            24 -> ShiftW(true, ra, rt, rb, rc)
            536 -> ShiftW(false, ra, rt, rb, rc)
            23, 87, 279, 343, 151, 215, 407 -> if (rc) bad(w, "reserved bit set in indexed load/store") else when (xo10) {
                23 -> LoadIdx(rt, ra, rb, 4, false)
                87 -> LoadIdx(rt, ra, rb, 1, false)
                279 -> LoadIdx(rt, ra, rb, 2, false)
                343 -> LoadIdx(rt, ra, rb, 2, true)
                151 -> StoreIdx(rt, ra, rb, 4)
                215 -> StoreIdx(rt, ra, rb, 1)
                else -> StoreIdx(rt, ra, rb, 2)
            }
            10, 8, 138, 136 -> carryAlu(rt, ra, rb, rc, xo10)
            202 -> if (rb != 0) bad(w, "reserved field set in addze") else CarryAlu(CarryKind.ADDZE, rt, ra, 0, rc)
            491, 459 -> if (rc) bad(w, "Rc=1 on divw/divwu is not modelled") else Divw(xo10 == 491, rt, ra, rb)
            792 -> Sraw(ra, rt, rb, rc)
            824 -> Srawi(ra, rt, rb, rc)
            55, 119, 311, 375, 183, 247, 439 -> if (rc) bad(w, "reserved bit set in update-form indexed access")
            else if (ra == 0) bad(w, "invalid form: update access with rA=0")
            else if (xo10 in intArrayOf(55, 119, 311, 375) && ra == rt) bad(w, "invalid form: update load with rA=rD")
            else when (xo10) {
                55 -> LoadUpdIdx(rt, ra, rb, 4, false)
                119 -> LoadUpdIdx(rt, ra, rb, 1, false)
                311 -> LoadUpdIdx(rt, ra, rb, 2, false)
                375 -> LoadUpdIdx(rt, ra, rb, 2, true)
                183 -> StoreUpdIdx(rt, ra, rb, 4)
                247 -> StoreUpdIdx(rt, ra, rb, 1)
                else -> StoreUpdIdx(rt, ra, rb, 2)
            }
            266 -> Alu(AluOp.ADD, dst = rt, a = ra, b = rb, rc = rc)
            40 -> Alu(AluOp.SUBF, dst = rt, a = ra, b = rb, rc = rc)
            339, 467 -> {
                val spr = (f(w, 16, 20) shl 5) or f(w, 11, 15) // the two 5-bit halves are swapped in the encoding
                when {
                    rc -> bad(w, "reserved bit set in mfspr/mtspr")
                    spr != Spr.LR && spr != Spr.CTR && spr != Spr.XER -> bad(w, "SPR $spr is not modelled")
                    xo10 == 339 -> Mfspr(rt, spr)
                    else -> Mtspr(spr, rt)
                }
            }
            else -> if ((xo10 and 0x1FF) in intArrayOf(266, 40, 235, 233, 104, 10, 8, 138, 136, 202, 491, 459, 75, 11, 489, 457, 73, 9)) bad(w, "OE=1 (XER overflow) is not modelled")
            else bad(w, "opcode 31 extended op $xo10")
        }
    }
}
