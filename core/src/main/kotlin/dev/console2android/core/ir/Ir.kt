package dev.console2android.core.ir

/**
 * C2A-IR v1: a small, explicit intermediate representation of translated guest code (register-transfer form over
 * the 32 guest GPRs). One [IrStep] = exactly one guest instruction, so step counts, faults and `pc` are comparable
 * 1:1 with the reference interpreter. Control flow is carried by block [Terminator]s.
 */
sealed interface Operand
data class Reg(val n: Int) : Operand
data class Imm(val v: Long) : Operand

enum class BinOp { ADD, SUB, AND, OR, XOR, MULW, MULD, NOR, NAND, ANDC, ORC, EQV, MULHW, MULHWU, MULHD, MULHDU }
enum class UnOp { NEG, EXTSB, EXTSH, CNTLZW, EXTSW, CNTLZD }

sealed interface IrOp
data class AluOp(val op: BinOp, val dst: Int, val a: Operand, val b: Operand) : IrOp
data class UnaryOp(val op: UnOp, val dst: Int, val src: Operand) : IrOp
/** Word shift of the low 32 bits by the low 6 bits of [amt] (>= 32 gives 0); result zero-extended. */
data class ShiftOp(val left: Boolean, val dst: Int, val src: Operand, val amt: Operand) : IrOp
/** `rlwinm`: rotate the low word left by [sh] (duplicated into both halves) and AND with MASK(mb+32, me+32). */
data class RotMask(val dst: Int, val src: Operand, val sh: Int, val mb: Int, val me: Int) : IrOp
/** 64-bit rotate left by the low 6 bits of [amt], AND [mask]; with [insert] the bits outside the mask keep the old value of [dst] (rldimi). */
data class Rot64(val dst: Int, val src: Operand, val amt: Operand, val mask: Long, val insert: Boolean) : IrOp
enum class Shift64Kind { SLD, SRD, SRAD }
/** 64-bit shifts by the low 7 bits of [amt] (>= 64 gives 0, or the sign fill for SRAD); SRAD writes CA. */
data class Shift64Op(val kind: Shift64Kind, val dst: Int, val src: Operand, val amt: Operand) : IrOp
enum class CrBitKind { AND, ANDC, EQV, NAND, NOR, OR, ORC, XOR }
data class CrBitOp(val kind: CrBitKind, val d: Int, val a: Int, val b: Int) : IrOp
data class McrfOp(val d: Int, val s: Int) : IrOp
data class MfCrOp(val dst: Int) : IrOp
data class MtCrfOp(val src: Int, val mask: Int) : IrOp
/** FPSCR access; [rc] copies FPSCR field 0 into CR1. MtFpscr: [mask] selects 4-bit fields (0x80 = field 0) taken from the low word of FPR[src]. */
data class MfFpscr(val dst: Int, val rc: Boolean) : IrOp
data class MtFpscr(val src: Int, val mask: Int, val rc: Boolean) : IrOp
data class MtFpscrI(val field: Int, val imm: Int, val rc: Boolean) : IrOp
data class MtFpscrB(val bit: Int, val set: Boolean, val rc: Boolean) : IrOp
/** Barrier/cache hint: no effect (kept as an op so that every step has at least one). */
data object HintOp : IrOp
/** Byte-reversed access of [bytes] bytes. */
data class LoadRev(val dst: Int, val base: Operand, val index: Operand, val bytes: Int) : IrOp
data class StoreRev(val src: Int, val base: Operand, val index: Operand, val bytes: Int) : IrOp
/** Load-reserve / store-conditional (reservation lives in the guest state; the store-conditional sets CR0[EQ] to its success). */
data class LoadRes(val dst: Int, val base: Operand, val index: Operand, val bytes: Int) : IrOp
data class StoreCnd(val src: Int, val base: Operand, val index: Operand, val bytes: Int) : IrOp
/** Floating-point memory access (FPR values are raw 64-bit patterns). [update] >= 0 names the GPR that receives the effective address after the access. */
data class FLoad(val dst: Int, val base: Operand, val index: Operand, val single: Boolean, val update: Int = -1) : IrOp
data class FStore(val src: Int, val base: Operand, val index: Operand, val single: Boolean, val update: Int = -1) : IrOp
enum class FBinKind { ADD, SUB, MUL, DIV }
data class FBin(val kind: FBinKind, val single: Boolean, val dst: Int, val a: Int, val b: Int) : IrOp
/** `a * c (+|-) b`, optionally negated, with a single rounding. */
enum class FFmaKind { MADD, MSUB, NMADD, NMSUB }
data class FFma(val kind: FFmaKind, val single: Boolean, val dst: Int, val a: Int, val c: Int, val b: Int) : IrOp
enum class FUnKind { MR, NEG, ABS, NABS, RSP, SQRT, SQRTS, CTIW, CTIWZ, CTID, CTIDZ, CFID }
data class FUn(val kind: FUnKind, val dst: Int, val src: Int) : IrOp
data class FSel(val dst: Int, val a: Int, val c: Int, val b: Int) : IrOp
data class FCmpOp(val crf: Int, val a: Int, val b: Int) : IrOp
/** `rlwnm`: like [RotMask] with the rotate amount taken from the low 5 bits of [amt]. */
data class RotMaskVar(val dst: Int, val src: Operand, val amt: Operand, val mb: Int, val me: Int) : IrOp
/** `rlwimi`: `dst = (rot(src, sh) & MASK) | (dst & ~MASK)`. */
data class RotInsert(val dst: Int, val src: Operand, val sh: Int, val mb: Int, val me: Int) : IrOp
/** 64-bit compare of [a] and [b] into CR field [crf]. */
data class Cmp64(val crf: Int, val signed: Boolean, val a: Operand, val b: Operand) : IrOp
/** Load/store of 1, 2, 4 or 8 bytes at `base + index`, natural alignment required; loads zero- or sign-extend. */
data class LoadX(val dst: Int, val base: Operand, val index: Operand, val bytes: Int, val signed: Boolean) : IrOp
data class StoreX(val src: Int, val base: Operand, val index: Operand, val bytes: Int) : IrOp
/** Carry-family arithmetic on 64-bit values; all write CA. ADD: a+b; ADDE: a+b+CA; SUBF: b-a (= ~a+b+1); SUBFE: ~a+b+CA. */
enum class CarryOpKind { ADD, ADDE, SUBF, SUBFE }
data class CarryOp(val op: CarryOpKind, val dst: Int, val a: Operand, val b: Operand) : IrOp
/** Arithmetic right shift of the low word by the low 6 bits of [amt] (>= 32 gives the sign fill); result sign-extended; writes CA. */
data class SraOp(val dst: Int, val src: Operand, val amt: Operand) : IrOp
/** 32-bit division of the low words; a zero divisor (or INT_MIN / -1 when signed) raises GuestFault ARITHMETIC. */
data class DivOp(val signed: Boolean, val dst: Int, val a: Operand, val b: Operand, val wide: Boolean = false) : IrOp
/** Update-form access: EA = gpr[base] + index; access; then gpr[base] = EA (not updated when the access faults). */
data class LoadU(val dst: Int, val base: Int, val index: Operand, val bytes: Int, val signed: Boolean) : IrOp
data class StoreU(val src: Int, val base: Int, val index: Operand, val bytes: Int) : IrOp
data class Load32(val dst: Int, val base: Operand, val disp: Long) : IrOp
data class Store32(val src: Int, val base: Operand, val disp: Long) : IrOp
/** Sets CR field [crf] from comparing the low 32 bits of [a] and [b]. */
data class Cmp32(val crf: Int, val signed: Boolean, val a: Operand, val b: Operand) : IrOp
/** Record form: CR0 from the signed 64-bit value of GPR [src] compared with zero. */
data class SetCr0(val src: Int) : IrOp
data class GetSpr(val dst: Int, val spr: Int) : IrOp
data class SetSpr(val spr: Int, val src: Int) : IrOp
data object HostCall : IrOp

/** One guest instruction at [pc] lowered to one or more ops. */
data class IrStep(val pc: Long, val ops: List<IrOp>)

/** [link] = value to store in LR when the branch instruction has LK=1 (always the address after it). */
sealed interface Terminator
/** Unconditional direct branch (a guest instruction at [pc]). */
data class Jump(val pc: Long, val target: Long, val link: Long?) : Terminator
data class CondBranch(val pc: Long, val bo: Int, val bi: Int, val target: Long, val fallthrough: Long, val link: Long?) : Terminator
/** Branch to LR (`bclr`); the target is read from LR at run time. */
data class ReturnLr(val pc: Long, val bo: Int, val bi: Int, val fallthrough: Long, val link: Long?) : Terminator
/** Branch to CTR (`bcctr`); the target is read from CTR at run time. */
data class ReturnCtr(val pc: Long, val bo: Int, val bi: Int, val fallthrough: Long, val link: Long?) : Terminator
/** Block ends because the next address is another block's start; not a guest instruction. */
data class FallThrough(val target: Long) : Terminator
/** Guest instruction that is not modelled: execution stops with UNSUPPORTED when reached. */
data class Trap(val pc: Long, val word: Int, val reason: String) : Terminator

data class IrBlock(val start: Long, val steps: List<IrStep>, val terminator: Terminator)

/** [codeBase]/[codeSize] describe the guest code range the program was translated from. */
class IrProgram(val entry: Long, val codeBase: Long, val codeSize: Int, blocks: List<IrBlock>) {
    val blocks: Map<Long, IrBlock> = blocks.associateBy { it.start }.also { require(it.size == blocks.size) { "duplicate block start" } }
    val orderedBlocks: List<IrBlock> get() = blocks.values.sortedBy { it.start }
}

/** `bo` encodes "branch always" (ignores CTR and condition) when bits 0x14 are both set. */
fun isUnconditionalBo(bo: Int): Boolean = (bo and 0x14) == 0x14
