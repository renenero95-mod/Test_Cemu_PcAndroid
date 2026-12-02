package dev.console2android.core.ppc

/**
 * Reference interpreter for the documented subset. It is the semantic oracle that translated code is compared against.
 * Unsupported instructions, faults and host calls stop execution with a typed [RunResult]; nothing is approximated.
 */
class PpcInterpreter(private val mem: GuestMemory, private val host: HostEnv = HostEnv()) {

    /** Instructions executed (incremented before execution, like a retired-instruction counter that includes faulting ones). */
    var steps = 0L
        private set

    /** Executes one instruction. Returns an exit code if the program exited. Throws [GuestFault], [UnsupportedInsn], [UnsupportedHostCall]. */
    fun step(state: PpcState): Int? {
        val insn = PpcDecoder.decode(mem.fetch(state.pc))
        if (insn is Unsupported) throw UnsupportedInsn(state.pc, insn.word, insn.reason)
        steps++
        return execute(insn, state)
    }

    fun run(state: PpcState, maxSteps: Long = DEFAULT_MAX_STEPS): RunResult {
        steps = 0L
        fun end(stop: StopKind, code: Int? = null, detail: String? = null) =
            RunResult(stop, code, detail, steps, state.snapshot(), host.output.toList(), mem.writableDigest())
        try {
            while (true) {
                if (steps >= maxSteps) return end(StopKind.STEP_LIMIT, detail = RunMessages.stepLimit(maxSteps))
                val exit = step(state)
                if (exit != null) return end(StopKind.EXIT, code = exit)
            }
        } catch (f: GuestFault) {
            return end(StopKind.FAULT, detail = RunMessages.fault(f, state.pc))
        } catch (u: UnsupportedInsn) {
            return end(StopKind.UNSUPPORTED, detail = RunMessages.unsupported(u.pc, u.word, u.reason))
        } catch (h: UnsupportedHostCall) {
            return end(StopKind.UNSUPPORTED, detail = RunMessages.hostCall(state.pc, h.number))
        }
    }

    private fun widen(v: Long, bytes: Int, signed: Boolean): Long =
        if (!signed) v else when (bytes) { 1 -> v.toByte().toLong(); 2 -> v.toShort().toLong(); 4 -> v.toInt().toLong(); else -> v }

    private fun maskMbMe(mb: Int, me: Int): Long {
        val b = mb + 32; val e = me + 32
        val hi = -1L ushr b; val lo = -1L shl (63 - e)
        return if (b <= e) (hi and lo) else (hi or lo)
    }

    private fun fpLoad(ea: Long, single: Boolean): Long = if (single) FpRef.loadSingle(mem.load(ea, 4)) else mem.load(ea, 8)
    private fun fpStore(ea: Long, bits: Long, single: Boolean) { if (single) mem.store(ea, FpRef.storeSingle(bits), 4) else mem.store(ea, bits, 8) }

    /** FPSCR write: bits in [m] take their value from [v]; FEX/VX (derived bits) are never stored; unmodelled modes (RN, NI, exception enables = low byte) fault without changing anything. */
    private fun writeFpscr(s: PpcState, m: Int, v: Int) {
        val n = ((s.fpscr and m.inv()) or (v and m)) and 0x6000_0000.inv()
        if ((n and 0xFF) != 0) throw GuestFault(FaultKind.UNSUPPORTED_FP_MODE, 0L)
        s.fpscr = n
    }
    private fun fpscrCr1(s: PpcState, rc: Boolean) { if (rc) s.cr = (s.cr and (0xF shl 24).inv()) or ((s.fpscr ushr 28) shl 24) }

    /** Reverses the low [bytes] bytes of [v]; the upper bytes of the result are zero. */
    private fun swapBytes(v: Long, bytes: Int): Long = java.lang.Long.reverseBytes(v) ushr (64 - 8 * bytes)

    private fun mask64(b: Int, e: Int): Long { val hi = -1L ushr b; val lo = -1L shl (63 - e); return if (b <= e) (hi and lo) else (hi or lo) }

    /** 64-bit arithmetic shift right; CA = negative and any 1 bit shifted out. */
    private fun sraD(s: PpcState, x: Long, n: Int): Long {
        if (n >= 64) { s.ca = x < 0; return if (x < 0) -1L else 0L }
        s.ca = x < 0 && n > 0 && (x and ((1L shl n) - 1)) != 0L
        return x shr n
    }

    private fun rotWord(x: Long, n: Int): Long { val w = x and 0xFFFFFFFFL; return java.lang.Long.rotateLeft((w shl 32) or w, n) }

    /** Arithmetic shift of the low word; CA = (negative) and (any 1 bit shifted out). Amounts >= 32 fill with the sign. */
    private fun sra(s: PpcState, rs: Long, n: Int): Long {
        val x = rs.toInt()
        val sh = if (n >= 32) 31 else n
        val r = (x shr sh).toLong()
        val lost = if (n >= 32) x != 0 else (n > 0 && (x and ((1 shl n) - 1)) != 0)
        s.ca = x < 0 && lost
        return if (n >= 32) (if (x < 0) -1L else 0L) else r
    }

    private fun base(s: PpcState, ra: Int): Long = if (ra == 0) 0L else s.gpr[ra]

    private fun setCrField(s: PpcState, crf: Int, lt: Boolean, gt: Boolean, eq: Boolean) {
        val nibble = (if (lt) 8 else 0) or (if (gt) 4 else 0) or (if (eq) 2 else 0) // SO = 0 (XER not modelled)
        val shift = 28 - 4 * crf
        s.cr = (s.cr and (0xF shl shift).inv()) or (nibble shl shift)
    }

    /** a + b + c (c = 0 or 1) in 64 bits; carry out of bit 0 is stored in [PpcState.ca]. */
    private fun addCarry(s: PpcState, a: Long, b: Long, c: Long): Long {
        val r = a + b + c
        s.ca = if (c == 1L) java.lang.Long.compareUnsigned(r, a) <= 0 else java.lang.Long.compareUnsigned(r, a) < 0
        return r
    }

    private fun rec0(s: PpcState, r: Long) = setCrField(s, 0, (r < 0), (r > 0), (r == 0L))

    private fun crBit(s: PpcState, i: Int): Int = (s.cr ushr (31 - i)) and 1

    /** Evaluates BO/BI; decrements CTR when required. */
    private fun branchTaken(s: PpcState, bo: Int, bi: Int): Boolean {
        var ctrOk = true
        if (bo and 4 == 0) {
            s.ctr -= 1
            ctrOk = (s.ctr != 0L) != (bo and 2 != 0)
        }
        val condOk = (bo and 16 != 0) || crBit(s, bi) == ((bo ushr 3) and 1)
        return ctrOk && condOk
    }

    /** Executes one instruction; returns an exit code if the program exited. */
    private fun execute(i: Insn, s: PpcState): Int? {
        val next = s.pc + 4
        when (i) {
            is Addi -> { s.gpr[i.rd] = base(s, i.ra) + i.simm.toLong(); s.pc = next }
            is Addis -> { s.gpr[i.rd] = base(s, i.ra) + (i.simm.toLong() shl 16); s.pc = next }
            is Ori -> { s.gpr[i.ra] = s.gpr[i.rs] or i.uimm.toLong(); s.pc = next }
            is Alu -> {
                val a = s.gpr[i.a]; val b = s.gpr[i.b]
                val r = when (i.op) {
                    AluOp.ADD -> a + b; AluOp.SUBF -> b - a; AluOp.AND -> a and b; AluOp.OR -> a or b; AluOp.XOR -> a xor b
                    AluOp.MULLW -> a.toInt().toLong() * b.toInt().toLong() // signed 32x32 -> 64-bit product
                    AluOp.MULLD -> a * b
                    AluOp.NOR -> (a or b).inv(); AluOp.NAND -> (a and b).inv(); AluOp.ANDC -> a and b.inv(); AluOp.ORC -> a or b.inv()
                    AluOp.EQV -> (a xor b).inv()
                    AluOp.MULHW -> (a.toInt().toLong() * b.toInt().toLong()) shr 32
                    AluOp.MULHD -> Math.multiplyHigh(a, b)
                    AluOp.MULHDU -> Math.multiplyHigh(a, b) + ((a shr 63) and b) + ((b shr 63) and a)
                    AluOp.MULHWU -> ((a and 0xFFFFFFFFL) * (b and 0xFFFFFFFFL)) ushr 32
                }
                s.gpr[i.dst] = r
                if (i.rc) setCrField(s, 0, (r < 0), (r > 0), (r == 0L))
                s.pc = next
            }
            is CarryAlu -> {
                val a = s.gpr[i.a]; val b = s.gpr[i.b]; val c = if (s.ca) 1L else 0L
                val r = when (i.kind) {
                    CarryKind.ADDC -> addCarry(s, a, b, 0L)
                    CarryKind.ADDE -> addCarry(s, a, b, c)
                    CarryKind.ADDZE -> addCarry(s, a, 0L, c)
                    CarryKind.SUBFC -> addCarry(s, a.inv(), b, 1L)
                    CarryKind.SUBFE -> addCarry(s, a.inv(), b, c)
                }
                s.gpr[i.dst] = r
                if (i.rc) rec0(s, r)
                s.pc = next
            }
            is CarryImm -> {
                val a = s.gpr[i.ra]; val k = i.simm.toLong()
                val r = if (i.subtract) addCarry(s, a.inv(), k, 1L) else addCarry(s, a, k, 0L)
                s.gpr[i.dst] = r
                if (i.rc) rec0(s, r)
                s.pc = next
            }
            is Srawi -> { s.gpr[i.dst] = sra(s, s.gpr[i.src], i.sh); if (i.rc) rec0(s, s.gpr[i.dst]); s.pc = next }
            is Sraw -> { s.gpr[i.dst] = sra(s, s.gpr[i.src], (s.gpr[i.amt] and 0x3F).toInt()); if (i.rc) rec0(s, s.gpr[i.dst]); s.pc = next }
            is Divw -> {
                val a = s.gpr[i.ra].toInt(); val b = s.gpr[i.rb].toInt()
                val r = if (i.signed) {
                    if (b == 0 || (a == Int.MIN_VALUE && b == -1)) throw GuestFault(FaultKind.ARITHMETIC, 0L)
                    (a / b).toLong()
                } else {
                    if (b == 0) throw GuestFault(FaultKind.ARITHMETIC, 0L)
                    Integer.divideUnsigned(a, b).toLong() and 0xFFFFFFFFL
                }
                s.gpr[i.rd] = r
                s.pc = next
            }
            is LoadUpd -> {
                val ea = s.gpr[i.ra] + i.disp
                val v = widen(mem.load(ea, i.bytes), i.bytes, i.signed)
                s.gpr[i.rd] = v; s.gpr[i.ra] = ea; s.pc = next
            }
            is LoadUpdIdx -> {
                val ea = s.gpr[i.ra] + s.gpr[i.rb]
                val v = widen(mem.load(ea, i.bytes), i.bytes, i.signed)
                s.gpr[i.rd] = v; s.gpr[i.ra] = ea; s.pc = next
            }
            is StoreUpd -> { val ea = s.gpr[i.ra] + i.disp; mem.store(ea, s.gpr[i.rs], i.bytes); s.gpr[i.ra] = ea; s.pc = next }
            is StoreUpdIdx -> { val ea = s.gpr[i.ra] + s.gpr[i.rb]; mem.store(ea, s.gpr[i.rs], i.bytes); s.gpr[i.ra] = ea; s.pc = next }
            is Mulli -> { s.gpr[i.rd] = s.gpr[i.ra] * i.simm.toLong(); s.pc = next }
            is LogImm -> {
                val a = s.gpr[i.rs]
                val r = when (i.op) { LogOp.AND -> a and i.imm; LogOp.XOR -> a xor i.imm; LogOp.OR -> a or i.imm }
                s.gpr[i.ra] = r
                if (i.rc) setCrField(s, 0, (r < 0), (r > 0), (r == 0L))
                s.pc = next
            }
            is Unary -> {
                val a = s.gpr[i.src]
                val r = when (i.kind) {
                    UnaryKind.NEG -> -a
                    UnaryKind.EXTSB -> a.toByte().toLong()
                    UnaryKind.EXTSH -> a.toShort().toLong()
                    UnaryKind.CNTLZW -> Integer.numberOfLeadingZeros(a.toInt()).toLong()
                    UnaryKind.EXTSW -> a.toInt().toLong()
                    UnaryKind.CNTLZD -> java.lang.Long.numberOfLeadingZeros(a).toLong()
                }
                s.gpr[i.dst] = r
                if (i.rc) setCrField(s, 0, (r < 0), (r > 0), (r == 0L))
                s.pc = next
            }
            is ShiftW -> {
                val x = s.gpr[i.src] and 0xFFFFFFFFL
                val n = (s.gpr[i.amt] and 0x3F).toInt()
                val r = if (n >= 32) 0L else if (i.left) (x shl n) and 0xFFFFFFFFL else x ushr n
                s.gpr[i.dst] = r
                if (i.rc) setCrField(s, 0, (r < 0), (r > 0), (r == 0L))
                s.pc = next
            }
            is CrLogic -> {
                val a = crBit(s, i.a) != 0; val b = crBit(s, i.b) != 0
                val r = when (i.kind) {
                    CrLogicKind.AND -> a && b; CrLogicKind.ANDC -> a && !b; CrLogicKind.EQV -> a == b; CrLogicKind.NAND -> !(a && b)
                    CrLogicKind.NOR -> !(a || b); CrLogicKind.OR -> a || b; CrLogicKind.ORC -> a || !b; CrLogicKind.XOR -> a != b
                }
                val m = 1 shl (31 - i.d)
                s.cr = if (r) s.cr or m else s.cr and m.inv(); s.pc = next
            }
            is Mcrf -> {
                val nib = (s.cr ushr (28 - 4 * i.s)) and 0xF
                s.cr = (s.cr and (0xF shl (28 - 4 * i.d)).inv()) or (nib shl (28 - 4 * i.d)); s.pc = next
            }
            is Mfcr -> { s.gpr[i.rd] = s.cr.toLong() and 0xFFFFFFFFL; s.pc = next }
            is Mtcrf -> {
                var cr = s.cr; val v = s.gpr[i.rs].toInt()
                for (f in 0..7) if ((i.mask and (0x80 ushr f)) != 0) { val sh = 28 - 4 * f; cr = (cr and (0xF shl sh).inv()) or (v and (0xF shl sh)) }
                s.cr = cr; s.pc = next
            }
            is Hint -> s.pc = next
            is LoadRev -> { val v = mem.load(base(s, i.ra) + s.gpr[i.rb], i.bytes); s.gpr[i.rd] = swapBytes(v, i.bytes); s.pc = next }
            is StoreRev -> { mem.store(base(s, i.ra) + s.gpr[i.rb], swapBytes(s.gpr[i.rs], i.bytes), i.bytes); s.pc = next }
            is LoadReserve -> {
                val ea = base(s, i.ra) + s.gpr[i.rb]
                s.gpr[i.rd] = mem.load(ea, i.bytes); s.resvAddr = ea; s.resvValid = true; s.pc = next
            }
            is StoreCond -> {
                val ea = base(s, i.ra) + s.gpr[i.rb]
                val ok = s.resvValid && s.resvAddr == ea
                if (ok) mem.store(ea, s.gpr[i.rs], i.bytes)
                s.resvValid = false
                s.cr = (s.cr and (0xF shl 28).inv()) or ((if (ok) 2 else 0) shl 28); s.pc = next
            }
            is FpLoadD -> { val ea = base(s, i.ra) + i.disp; s.fpr[i.frd] = fpLoad(ea, i.single); if (i.update) s.gpr[i.ra] = ea; s.pc = next }
            is FpLoadX -> { val ea = base(s, i.ra) + s.gpr[i.rb]; s.fpr[i.frd] = fpLoad(ea, i.single); if (i.update) s.gpr[i.ra] = ea; s.pc = next }
            is FpStoreD -> { val ea = base(s, i.ra) + i.disp; fpStore(ea, s.fpr[i.frs], i.single); if (i.update) s.gpr[i.ra] = ea; s.pc = next }
            is FpStoreX -> { val ea = base(s, i.ra) + s.gpr[i.rb]; fpStore(ea, s.fpr[i.frs], i.single); if (i.update) s.gpr[i.ra] = ea; s.pc = next }
            is FpArith -> { s.fpr[i.frd] = FpRef.arith(i.kind, i.single, s.fpr[i.fra], s.fpr[i.frb], s.fpr[i.frc]); s.pc = next }
            is FpUnary -> { s.fpr[i.frd] = FpRef.unary(i.kind, s.fpr[i.frb]); s.pc = next }
            is FpCmp -> {
                val sh = 28 - 4 * i.crf
                s.cr = (s.cr and (0xF shl sh).inv()) or (FpRef.compare(s.fpr[i.fra], s.fpr[i.frb]) shl sh)
                s.pc = next
            }
            is Rld -> {
                val n = if (i.rb >= 0) (s.gpr[i.rb] and 63).toInt() else i.sh
                val rot = java.lang.Long.rotateLeft(s.gpr[i.rs], n)
                val mask = when (i.kind) {
                    RldKind.ICL, RldKind.CL -> mask64(i.m, 63)
                    RldKind.ICR, RldKind.CR -> mask64(0, i.m)
                    RldKind.IC, RldKind.IMI -> mask64(i.m, 63 - n)
                }
                val r = if (i.kind == RldKind.IMI) (rot and mask) or (s.gpr[i.ra] and mask.inv()) else rot and mask
                s.gpr[i.ra] = r; if (i.rc) rec0(s, r); s.pc = next
            }
            is ShiftD -> {
                val x = s.gpr[i.src]; val n = (s.gpr[i.amt] and 0x7F).toInt()
                val r = when (i.kind) {
                    ShiftDKind.SLD -> if (n >= 64) 0L else x shl n
                    ShiftDKind.SRD -> if (n >= 64) 0L else x ushr n
                    ShiftDKind.SRAD -> sraD(s, x, n)
                }
                s.gpr[i.dst] = r; if (i.rc) rec0(s, r); s.pc = next
            }
            is Sradi -> { val r = sraD(s, s.gpr[i.src], i.sh); s.gpr[i.dst] = r; if (i.rc) rec0(s, r); s.pc = next }
            is Divd -> {
                val a = s.gpr[i.ra]; val b = s.gpr[i.rb]
                val r = if (i.signed) {
                    if (b == 0L || (a == Long.MIN_VALUE && b == -1L)) throw GuestFault(FaultKind.ARITHMETIC, 0L)
                    a / b
                } else {
                    if (b == 0L) throw GuestFault(FaultKind.ARITHMETIC, 0L)
                    java.lang.Long.divideUnsigned(a, b)
                }
                s.gpr[i.rd] = r; s.pc = next
            }
            is Lmw -> { val ea = base(s, i.ra) + i.disp; for (r in i.rd..31) s.gpr[r] = mem.load(ea + 4L * (r - i.rd), 4); s.pc = next }
            is Stmw -> { val ea = base(s, i.ra) + i.disp; for (r in i.rs..31) mem.store(ea + 4L * (r - i.rs), s.gpr[r], 4); s.pc = next }
            is Rlwnm -> {
                val r = rotWord(s.gpr[i.rs], (s.gpr[i.rb] and 0x1F).toInt()) and maskMbMe(i.mb, i.me)
                s.gpr[i.ra] = r; if (i.rc) rec0(s, r); s.pc = next
            }
            is Rlwimi -> {
                val m = maskMbMe(i.mb, i.me)
                val r = (rotWord(s.gpr[i.rs], i.sh) and m) or (s.gpr[i.ra] and m.inv())
                s.gpr[i.ra] = r; if (i.rc) rec0(s, r); s.pc = next
            }
            is Rlwinm -> {
                val x = s.gpr[i.rs] and 0xFFFFFFFFL
                val rot = java.lang.Long.rotateLeft((x shl 32) or x, i.sh)
                val b = i.mb + 32; val e = i.me + 32
                val hi = -1L ushr b; val lo = -1L shl (63 - e)
                val mask = if (b <= e) (hi and lo) else (hi or lo)
                val r = rot and mask
                s.gpr[i.ra] = r
                if (i.rc) setCrField(s, 0, (r < 0), (r > 0), (r == 0L))
                s.pc = next
            }
            is LoadD -> { s.gpr[i.rd] = widen(mem.load(base(s, i.ra) + i.disp, i.bytes), i.bytes, i.signed); s.pc = next }
            is StoreD -> { mem.store(base(s, i.ra) + i.disp, s.gpr[i.rs], i.bytes); s.pc = next }
            is LoadIdx -> { s.gpr[i.rd] = widen(mem.load(base(s, i.ra) + s.gpr[i.rb], i.bytes), i.bytes, i.signed); s.pc = next }
            is StoreIdx -> { mem.store(base(s, i.ra) + s.gpr[i.rb], s.gpr[i.rs], i.bytes); s.pc = next }
            is BranchCtr -> {
                val target = mem.targetOf(s.ctr)
                val taken = branchTaken(s, i.bo, i.bi)
                if (i.link) s.lr = next
                s.pc = if (taken) target else next
            }
            is Lwz -> { s.gpr[i.rd] = mem.load32(base(s, i.ra) + i.disp); s.pc = next }
            is Stw -> { mem.store32(base(s, i.ra) + i.disp, s.gpr[i.rs]); s.pc = next }
            is CmpImm -> {
                if (i.wide) {
                    val a = s.gpr[i.ra]; val k = i.imm.toLong()
                    if (i.signed) setCrField(s, i.crf, (a < k), (a > k), (a == k))
                    else { val c = java.lang.Long.compareUnsigned(a, k); setCrField(s, i.crf, c < 0, c > 0, c == 0) }
                    s.pc = next
                    return null
                }
                val a = s.gpr[i.ra].toInt()
                if (i.signed) setCrField(s, i.crf, (a < i.imm), (a > i.imm), (a == i.imm))
                else {
                    val ua = a.toLong() and 0xFFFFFFFFL; val ub = i.imm.toLong()
                    setCrField(s, i.crf, (ua < ub), (ua > ub), (ua == ub))
                }
                s.pc = next
            }
            is CmpReg -> {
                if (i.wide) {
                    val a = s.gpr[i.ra]; val b = s.gpr[i.rb]
                    if (i.signed) setCrField(s, i.crf, (a < b), (a > b), (a == b))
                    else { val c = java.lang.Long.compareUnsigned(a, b); setCrField(s, i.crf, c < 0, c > 0, c == 0) }
                    s.pc = next
                    return null
                }
                val a = s.gpr[i.ra].toInt(); val b = s.gpr[i.rb].toInt()
                if (i.signed) setCrField(s, i.crf, (a < b), (a > b), (a == b))
                else {
                    val ua = a.toLong() and 0xFFFFFFFFL; val ub = b.toLong() and 0xFFFFFFFFL
                    setCrField(s, i.crf, (ua < ub), (ua > ub), (ua == ub))
                }
                s.pc = next
            }
            is Branch -> { if (i.link) s.lr = next; s.pc = s.pc + i.offset }
            is BranchCond -> {
                val target = s.pc + i.offset
                val taken = branchTaken(s, i.bo, i.bi)
                if (i.link) s.lr = next
                s.pc = if (taken) target else next
            }
            is BranchLr -> {
                val target = mem.targetOf(s.lr)
                val taken = branchTaken(s, i.bo, i.bi)
                if (i.link) s.lr = next
                s.pc = if (taken) target else next
            }
            is Mfspr -> { s.gpr[i.rd] = when (i.spr) { Spr.LR -> s.lr; Spr.CTR -> s.ctr; else -> if (s.ca) (1L shl 29) else 0L }; s.pc = next }
            is Mtspr -> {
                when (i.spr) { Spr.LR -> s.lr = s.gpr[i.rs]; Spr.CTR -> s.ctr = s.gpr[i.rs]; else -> s.ca = (s.gpr[i.rs] ushr 29) and 1L == 1L }
                s.pc = next
            }
            is Mffs -> { s.fpr[i.frt] = (0xFFF80000L shl 32) or (s.fpscr.toLong() and 0xFFFFFFFFL); fpscrCr1(s, i.rc); s.pc = next }
            is Mtfsf -> {
                var m = 0
                for (f in 0..7) if ((i.mask and (0x80 ushr f)) != 0) m = m or (0xF shl (28 - 4 * f))
                writeFpscr(s, m, s.fpr[i.frb].toInt()); fpscrCr1(s, i.rc); s.pc = next
            }
            is Mtfsfi -> { writeFpscr(s, 0xF shl (28 - 4 * i.field), i.imm shl (28 - 4 * i.field)); fpscrCr1(s, i.rc); s.pc = next }
            is Mtfsb -> { val m = 1 shl (31 - i.bit); writeFpscr(s, m, if (i.set) m else 0); fpscrCr1(s, i.rc); s.pc = next }
            Sc -> {
                val code = HostCalls.handle(s.gpr[0], s.gpr[3], host)
                s.pc = next
                return code
            }
            is Unsupported -> error("unreachable: filtered before execute")
        }
        return null
    }

    companion object { const val DEFAULT_MAX_STEPS = 1_000_000L }
}
