package dev.console2android.core.arm64

/**
 * AArch64 instruction encoder for exactly the subset the C2A code generator emits (64-bit unless a `w` flag says otherwise).
 * Register numbers are 0..30; 31 means XZR/WZR or SP depending on the instruction (documented per function). Every function returns the
 * 32-bit instruction word. The encodings are checked against the LLVM assembler (`llvm-mc`) through the golden file in the tests
 * (`tools/gen_a64_golden.py` regenerates it); nothing here has been executed on real ARM64 hardware by this project's offline tests.
 */
object A64 {
    const val XZR = 31
    const val SP = 31

    object Cond { const val EQ = 0; const val NE = 1; const val HS = 2; const val LO = 3; const val MI = 4; const val PL = 5; const val HI = 8; const val LS = 9; const val GE = 10; const val LT = 11; const val GT = 12; const val LE = 13
        fun invert(c: Int) = c xor 1 }

    private fun r(n: Int): Int { require(n in 0..31) { "register $n" }; return n }
    private fun sf(w: Boolean) = if (w) 0 else 1 shl 31 // w = true means the 32-bit variant

    // ---- move wide ----
    private fun movWide(opc: Int, rd: Int, imm16: Int, hw: Int, w32: Boolean): Int {
        require(imm16 in 0..0xFFFF && hw in 0..(if (w32) 1 else 3))
        return sf(w32) or (opc shl 29) or (0b100101 shl 23) or (hw shl 21) or (imm16 shl 5) or r(rd)
    }
    fun movz(rd: Int, imm16: Int, hw: Int = 0, w32: Boolean = false) = movWide(0b10, rd, imm16, hw, w32)
    fun movk(rd: Int, imm16: Int, hw: Int = 0, w32: Boolean = false) = movWide(0b11, rd, imm16, hw, w32)
    fun movn(rd: Int, imm16: Int, hw: Int = 0, w32: Boolean = false) = movWide(0b00, rd, imm16, hw, w32)

    /** Shortest MOVZ/MOVN + MOVK sequence that materialises [v] in a 64-bit register. */
    fun movImm64(rd: Int, v: Long): List<Int> {
        fun part(i: Int) = ((v ushr (16 * i)) and 0xFFFF).toInt()
        val zeros = (0..3).count { part(it) == 0 }; val ones = (0..3).count { part(it) == 0xFFFF }
        val out = ArrayList<Int>()
        if (ones > zeros) {
            val first = (0..3).firstOrNull { part(it) != 0xFFFF } ?: return listOf(movn(rd, 0, 0))
            out += movn(rd, part(first).inv() and 0xFFFF, first)
            for (i in 0..3) if (i != first && part(i) != 0xFFFF) out += movk(rd, part(i), i)
        } else {
            val first = (0..3).firstOrNull { part(it) != 0 } ?: return listOf(movz(rd, 0, 0))
            out += movz(rd, part(first), first)
            for (i in 0..3) if (i != first && part(i) != 0) out += movk(rd, part(i), i)
        }
        return out
    }

    // ---- add/sub ----
    private fun addSubReg(op: Int, s: Int, rd: Int, rn: Int, rm: Int, w32: Boolean, shift: Int = 0, amt: Int = 0): Int {
        require(shift in 0..2 && amt in 0..(if (w32) 31 else 63))
        return sf(w32) or (op shl 30) or (s shl 29) or (0b01011 shl 24) or (shift shl 22) or (r(rm) shl 16) or (amt shl 10) or (r(rn) shl 5) or r(rd)
    }
    fun add(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = addSubReg(0, 0, rd, rn, rm, w32)
    fun adds(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = addSubReg(0, 1, rd, rn, rm, w32)
    fun sub(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = addSubReg(1, 0, rd, rn, rm, w32)
    fun subs(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = addSubReg(1, 1, rd, rn, rm, w32)
    fun cmp(rn: Int, rm: Int, w32: Boolean = false) = subs(XZR, rn, rm, w32)
    fun cmn(rn: Int, rm: Int, w32: Boolean = false) = adds(XZR, rn, rm, w32)
    fun neg(rd: Int, rm: Int, w32: Boolean = false) = sub(rd, XZR, rm, w32)

    private fun addSubImm(op: Int, s: Int, rd: Int, rn: Int, imm12: Int, w32: Boolean): Int {
        require(imm12 in 0..0xFFF)
        return sf(w32) or (op shl 30) or (s shl 29) or (0b100010 shl 23) or (imm12 shl 10) or (r(rn) shl 5) or r(rd)
    }
    /** rd/rn may be SP (31) here. */
    fun addImm(rd: Int, rn: Int, imm12: Int, w32: Boolean = false) = addSubImm(0, 0, rd, rn, imm12, w32)
    fun subImm(rd: Int, rn: Int, imm12: Int, w32: Boolean = false) = addSubImm(1, 0, rd, rn, imm12, w32)
    fun cmpImm(rn: Int, imm12: Int, w32: Boolean = false) = addSubImm(1, 1, XZR, rn, imm12, w32)
    fun cmnImm(rn: Int, imm12: Int, w32: Boolean = false) = addSubImm(0, 1, XZR, rn, imm12, w32)
    fun subsImm(rd: Int, rn: Int, imm12: Int, w32: Boolean = false) = addSubImm(1, 1, rd, rn, imm12, w32)

    fun adc(rd: Int, rn: Int, rm: Int) = carry(0, 0, rd, rn, rm)
    fun adcs(rd: Int, rn: Int, rm: Int) = carry(0, 1, rd, rn, rm)
    fun sbc(rd: Int, rn: Int, rm: Int) = carry(1, 0, rd, rn, rm)
    fun sbcs(rd: Int, rn: Int, rm: Int) = carry(1, 1, rd, rn, rm)
    private fun carry(op: Int, s: Int, rd: Int, rn: Int, rm: Int) = (1 shl 31) or (op shl 30) or (s shl 29) or (0b11010000 shl 21) or (r(rm) shl 16) or (r(rn) shl 5) or r(rd)

    // ---- logical (shifted register, no shift) ----
    private fun logical(opc: Int, n: Int, rd: Int, rn: Int, rm: Int, w32: Boolean, shift: Int = 0, amt: Int = 0): Int {
        require(shift in 0..3 && amt in 0..(if (w32) 31 else 63))
        return sf(w32) or (opc shl 29) or (0b01010 shl 24) or (shift shl 22) or (n shl 21) or (r(rm) shl 16) or (amt shl 10) or (r(rn) shl 5) or r(rd)
    }
    fun and(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = logical(0, 0, rd, rn, rm, w32)
    fun ands(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = logical(3, 0, rd, rn, rm, w32)
    fun orr(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = logical(1, 0, rd, rn, rm, w32)
    fun eor(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = logical(2, 0, rd, rn, rm, w32)
    fun bic(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = logical(0, 1, rd, rn, rm, w32)
    fun orn(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = logical(1, 1, rd, rn, rm, w32)
    fun eon(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = logical(2, 1, rd, rn, rm, w32)
    fun mov(rd: Int, rm: Int, w32: Boolean = false) = orr(rd, XZR, rm, w32)
    fun mvn(rd: Int, rm: Int, w32: Boolean = false) = orn(rd, XZR, rm, w32)
    fun tst(rn: Int, rm: Int, w32: Boolean = false) = ands(XZR, rn, rm, w32)
    /** rd = rn | (rm << amt) */
    fun orrLsl(rd: Int, rn: Int, rm: Int, amt: Int) = logical(1, 0, rd, rn, rm, false, 0, amt)

    // ---- bitfield / extract ----
    private fun bitfield(opc: Int, rd: Int, rn: Int, immr: Int, imms: Int, w32: Boolean): Int {
        val max = if (w32) 31 else 63
        require(immr in 0..max && imms in 0..max)
        return sf(w32) or (opc shl 29) or (0b100110 shl 23) or ((if (w32) 0 else 1) shl 22) or (immr shl 16) or (imms shl 10) or (r(rn) shl 5) or r(rd)
    }
    fun sbfm(rd: Int, rn: Int, immr: Int, imms: Int, w32: Boolean = false) = bitfield(0, rd, rn, immr, imms, w32)
    fun bfm(rd: Int, rn: Int, immr: Int, imms: Int, w32: Boolean = false) = bitfield(1, rd, rn, immr, imms, w32)
    fun ubfm(rd: Int, rn: Int, immr: Int, imms: Int, w32: Boolean = false) = bitfield(2, rd, rn, immr, imms, w32)
    fun lslImm(rd: Int, rn: Int, n: Int, w32: Boolean = false): Int { val b = if (w32) 32 else 64; require(n in 1 until b); return ubfm(rd, rn, (b - n) % b, b - 1 - n, w32) }
    fun lsrImm(rd: Int, rn: Int, n: Int, w32: Boolean = false) = ubfm(rd, rn, n, if (w32) 31 else 63, w32)
    fun asrImm(rd: Int, rn: Int, n: Int, w32: Boolean = false) = sbfm(rd, rn, n, if (w32) 31 else 63, w32)
    fun ubfx(rd: Int, rn: Int, lsb: Int, width: Int, w32: Boolean = false) = ubfm(rd, rn, lsb, lsb + width - 1, w32)
    fun sbfx(rd: Int, rn: Int, lsb: Int, width: Int, w32: Boolean = false) = sbfm(rd, rn, lsb, lsb + width - 1, w32)
    /** Insert the low [width] bits of rn at bit [lsb] of rd (other bits of rd kept). */
    fun bfi(rd: Int, rn: Int, lsb: Int, width: Int, w32: Boolean = false): Int { val b = if (w32) 32 else 64; return bfm(rd, rn, (b - lsb) % b, width - 1, w32) }
    fun sxtb(rd: Int, rn: Int) = sbfm(rd, rn, 0, 7)
    fun sxth(rd: Int, rn: Int) = sbfm(rd, rn, 0, 15)
    fun sxtw(rd: Int, rn: Int) = sbfm(rd, rn, 0, 31)
    /** 32-bit move: zero-extends into the 64-bit register. */
    fun uxtw(rd: Int, rn: Int) = mov(rd, rn, true)
    fun extr(rd: Int, rn: Int, rm: Int, lsb: Int, w32: Boolean = false): Int {
        require(lsb in 0..(if (w32) 31 else 63))
        return sf(w32) or (0b100111 shl 23) or ((if (w32) 0 else 1) shl 22) or (r(rm) shl 16) or (lsb shl 10) or (r(rn) shl 5) or r(rd)
    }
    fun rorImm(rd: Int, rn: Int, n: Int, w32: Boolean = false) = extr(rd, rn, rn, n, w32)

    // ---- data processing (2 source) ----
    private fun dp2(opcode: Int, rd: Int, rn: Int, rm: Int, w32: Boolean) = sf(w32) or (0b11010110 shl 21) or (r(rm) shl 16) or (opcode shl 10) or (r(rn) shl 5) or r(rd)
    fun udiv(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = dp2(0b000010, rd, rn, rm, w32)
    fun sdiv(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = dp2(0b000011, rd, rn, rm, w32)
    fun lslv(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = dp2(0b001000, rd, rn, rm, w32)
    fun lsrv(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = dp2(0b001001, rd, rn, rm, w32)
    fun asrv(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = dp2(0b001010, rd, rn, rm, w32)
    fun rorv(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = dp2(0b001011, rd, rn, rm, w32)

    // ---- data processing (3 source) ----
    private fun dp3(op31: Int, o0: Int, rd: Int, rn: Int, rm: Int, ra: Int, w32: Boolean = false) =
        sf(w32) or (0b11011 shl 24) or (op31 shl 21) or (r(rm) shl 16) or (o0 shl 15) or (r(ra) shl 10) or (r(rn) shl 5) or r(rd)
    fun mul(rd: Int, rn: Int, rm: Int, w32: Boolean = false) = dp3(0, 0, rd, rn, rm, XZR, w32)
    fun madd(rd: Int, rn: Int, rm: Int, ra: Int) = dp3(0, 0, rd, rn, rm, ra)
    fun msub(rd: Int, rn: Int, rm: Int, ra: Int) = dp3(0, 1, rd, rn, rm, ra)
    fun smull(rd: Int, rn: Int, rm: Int) = dp3(0b001, 0, rd, rn, rm, XZR)
    fun umull(rd: Int, rn: Int, rm: Int) = dp3(0b101, 0, rd, rn, rm, XZR)
    fun smulh(rd: Int, rn: Int, rm: Int) = dp3(0b010, 0, rd, rn, rm, XZR)
    fun umulh(rd: Int, rn: Int, rm: Int) = dp3(0b110, 0, rd, rn, rm, XZR)

    // ---- data processing (1 source) ----
    private fun dp1(opcode: Int, rd: Int, rn: Int, w32: Boolean) = sf(w32) or (1 shl 30) or (0b11010110 shl 21) or (opcode shl 10) or (r(rn) shl 5) or r(rd)
    fun clz(rd: Int, rn: Int, w32: Boolean = false) = dp1(0b000100, rd, rn, w32)
    /** Byte-reverse the whole register (REV). */
    fun rev(rd: Int, rn: Int, w32: Boolean = false) = dp1(if (w32) 0b000010 else 0b000011, rd, rn, w32)
    /** Byte-reverse each halfword (REV16). */
    fun rev16(rd: Int, rn: Int, w32: Boolean = false) = dp1(0b000001, rd, rn, w32)

    // ---- conditional select ----
    private fun csel4(op: Int, op2: Int, rd: Int, rn: Int, rm: Int, cond: Int, w32: Boolean) =
        sf(w32) or (op shl 30) or (0b11010100 shl 21) or (r(rm) shl 16) or (cond shl 12) or (op2 shl 10) or (r(rn) shl 5) or r(rd)
    fun csel(rd: Int, rn: Int, rm: Int, cond: Int, w32: Boolean = false) = csel4(0, 0, rd, rn, rm, cond, w32)
    fun csinc(rd: Int, rn: Int, rm: Int, cond: Int, w32: Boolean = false) = csel4(0, 1, rd, rn, rm, cond, w32)
    /** rd = cond ? 1 : 0 */
    fun cset(rd: Int, cond: Int, w32: Boolean = false) = csinc(rd, XZR, XZR, Cond.invert(cond), w32)

    // ---- loads / stores (unsigned scaled immediate; [offset] in bytes, multiple of the access size) ----
    private fun ldst(size: Int, opc: Int, rt: Int, rn: Int, offset: Int): Int {
        val scale = 1 shl size
        require(offset >= 0 && offset % scale == 0 && offset / scale <= 0xFFF) { "bad offset $offset" }
        return (size shl 30) or (0b111 shl 27) or (0b01 shl 24) or (opc shl 22) or ((offset / scale) shl 10) or (r(rn) shl 5) or r(rt)
    }
    fun ldrX(rt: Int, rn: Int, off: Int) = ldst(3, 1, rt, rn, off)
    fun strX(rt: Int, rn: Int, off: Int) = ldst(3, 0, rt, rn, off)
    fun ldrW(rt: Int, rn: Int, off: Int) = ldst(2, 1, rt, rn, off)
    fun strW(rt: Int, rn: Int, off: Int) = ldst(2, 0, rt, rn, off)
    fun ldrH(rt: Int, rn: Int, off: Int) = ldst(1, 1, rt, rn, off)
    fun ldrB(rt: Int, rn: Int, off: Int) = ldst(0, 1, rt, rn, off)

    /** STP/LDP of 64-bit registers. [mode]: 1 = post-index, 2 = signed offset, 3 = pre-index. [off] bytes, multiple of 8 in -512..504. */
    private fun pair(load: Boolean, mode: Int, rt: Int, rt2: Int, rn: Int, off: Int): Int {
        require(off % 8 == 0 && off / 8 in -64..63)
        return (0b10 shl 30) or (0b101 shl 27) or (mode shl 23) or ((if (load) 1 else 0) shl 22) or (((off / 8) and 0x7F) shl 15) or (r(rt2) shl 10) or (r(rn) shl 5) or r(rt)
    }
    fun stpPre(rt: Int, rt2: Int, rn: Int, off: Int) = pair(false, 3, rt, rt2, rn, off)
    fun ldpPost(rt: Int, rt2: Int, rn: Int, off: Int) = pair(true, 1, rt, rt2, rn, off)
    fun stpOff(rt: Int, rt2: Int, rn: Int, off: Int) = pair(false, 2, rt, rt2, rn, off)
    fun ldpOff(rt: Int, rt2: Int, rn: Int, off: Int) = pair(true, 2, rt, rt2, rn, off)

    // ---- branches (offsets in bytes relative to the branch instruction) ----
    fun b(offBytes: Int): Int { require(offBytes % 4 == 0 && offBytes / 4 in -(1 shl 25) until (1 shl 25)); return (0b000101 shl 26) or ((offBytes / 4) and 0x3FFFFFF) }
    fun bl(offBytes: Int): Int { require(offBytes % 4 == 0 && offBytes / 4 in -(1 shl 25) until (1 shl 25)); return (0b100101 shl 26) or ((offBytes / 4) and 0x3FFFFFF) }
    fun bCond(cond: Int, offBytes: Int): Int { require(offBytes % 4 == 0 && offBytes / 4 in -(1 shl 18) until (1 shl 18)); return 0x54000000 or (((offBytes / 4) and 0x7FFFF) shl 5) or cond }
    fun cbz(rt: Int, offBytes: Int, w32: Boolean = false) = cb(0, rt, offBytes, w32)
    fun cbnz(rt: Int, offBytes: Int, w32: Boolean = false) = cb(1, rt, offBytes, w32)
    private fun cb(nz: Int, rt: Int, offBytes: Int, w32: Boolean): Int {
        require(offBytes % 4 == 0 && offBytes / 4 in -(1 shl 18) until (1 shl 18))
        return sf(w32) or (0b011010 shl 25) or (nz shl 24) or (((offBytes / 4) and 0x7FFFF) shl 5) or r(rt)
    }
    fun br(rn: Int) = 0xD61F0000.toInt() or (r(rn) shl 5)
    fun blr(rn: Int) = 0xD63F0000.toInt() or (r(rn) shl 5)
    fun ret(rn: Int = 30) = 0xD65F0000.toInt() or (r(rn) shl 5)
    fun nop() = 0xD503201F.toInt()
}
