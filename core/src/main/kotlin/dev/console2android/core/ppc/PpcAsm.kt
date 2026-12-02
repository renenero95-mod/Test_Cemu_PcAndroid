package dev.console2android.core.ppc

/** Minimal encoder for the documented subset. Used by the sample-fixture generator and by tests. */
object PpcAsm {
    private fun reg(r: Int): Int { require(r in 0..31) { "register out of range" }; return r }
    private fun d(op: Int, rt: Int, ra: Int, imm: Int): Int {
        require(imm in -32768..65535) { "immediate out of 16-bit range" }
        return (op shl 26) or (reg(rt) shl 21) or (reg(ra) shl 16) or (imm and 0xFFFF)
    }
    private fun x(rt: Int, ra: Int, rb: Int, xo: Int, rc: Boolean) =
        (31 shl 26) or (reg(rt) shl 21) or (reg(ra) shl 16) or (reg(rb) shl 11) or (xo shl 1) or (if (rc) 1 else 0)
    private fun sprEnc(spr: Int) = ((spr and 0x1F) shl 5) or (spr ushr 5)

    fun addi(rd: Int, ra: Int, simm: Int) = d(14, rd, ra, simm).also { require(simm in -32768..32767) }
    fun li(rd: Int, simm: Int) = addi(rd, 0, simm)
    fun addis(rd: Int, ra: Int, simm: Int) = d(15, rd, ra, simm).also { require(simm in -32768..32767) }
    fun lis(rd: Int, simm: Int) = addis(rd, 0, simm)
    fun ori(ra: Int, rs: Int, uimm: Int) = d(24, rs, ra, uimm).also { require(uimm in 0..65535) }
    fun mulli(rd: Int, ra: Int, simm: Int) = d(7, rd, ra, simm).also { require(simm in -32768..32767) }
    fun oris(ra: Int, rs: Int, uimm: Int) = d(25, rs, ra, uimm).also { require(uimm in 0..65535) }
    fun xori(ra: Int, rs: Int, uimm: Int) = d(26, rs, ra, uimm).also { require(uimm in 0..65535) }
    fun xoris(ra: Int, rs: Int, uimm: Int) = d(27, rs, ra, uimm).also { require(uimm in 0..65535) }
    fun andiDot(ra: Int, rs: Int, uimm: Int) = d(28, rs, ra, uimm).also { require(uimm in 0..65535) }
    fun andisDot(ra: Int, rs: Int, uimm: Int) = d(29, rs, ra, uimm).also { require(uimm in 0..65535) }
    fun xor(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 316, rc)
    fun mullw(rd: Int, ra: Int, rb: Int, rc: Boolean = false) = x(rd, ra, rb, 235, rc)
    fun mulld(rd: Int, ra: Int, rb: Int, rc: Boolean = false) = x(rd, ra, rb, 233, rc)
    fun neg(rd: Int, ra: Int, rc: Boolean = false) = x(rd, ra, 0, 104, rc)
    fun extsb(ra: Int, rs: Int, rc: Boolean = false) = x(rs, ra, 0, 954, rc)
    fun extsh(ra: Int, rs: Int, rc: Boolean = false) = x(rs, ra, 0, 922, rc)
    fun cntlzw(ra: Int, rs: Int, rc: Boolean = false) = x(rs, ra, 0, 26, rc)
    fun slw(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 24, rc)
    fun srw(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 536, rc)
    fun rlwinm(ra: Int, rs: Int, sh: Int, mb: Int, me: Int, rc: Boolean = false): Int {
        require(sh in 0..31 && mb in 0..31 && me in 0..31) { "rlwinm field out of range" }
        return (21 shl 26) or (reg(rs) shl 21) or (reg(ra) shl 16) or (sh shl 11) or (mb shl 6) or (me shl 1) or (if (rc) 1 else 0)
    }
    fun slwi(ra: Int, rs: Int, n: Int) = rlwinm(ra, rs, n, 0, 31 - n)
    fun srwi(ra: Int, rs: Int, n: Int) = rlwinm(ra, rs, 32 - n, n, 31)
    fun lbz(rd: Int, disp: Int, ra: Int) = d(34, rd, ra, disp).also { require(disp in -32768..32767) }
    fun lhz(rd: Int, disp: Int, ra: Int) = d(40, rd, ra, disp).also { require(disp in -32768..32767) }
    fun lha(rd: Int, disp: Int, ra: Int) = d(42, rd, ra, disp).also { require(disp in -32768..32767) }
    fun stb(rs: Int, disp: Int, ra: Int) = d(38, rs, ra, disp).also { require(disp in -32768..32767) }
    fun sth(rs: Int, disp: Int, ra: Int) = d(44, rs, ra, disp).also { require(disp in -32768..32767) }
    fun lwzx(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 23, false)
    fun lbzx(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 87, false)
    fun lhzx(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 279, false)
    fun lhax(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 343, false)
    fun stwx(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 151, false)
    fun stbx(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 215, false)
    fun sthx(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 407, false)
    fun lwzu(rd: Int, disp: Int, ra: Int) = d(33, rd, ra, disp).also { require(disp in -32768..32767) }
    fun lbzu(rd: Int, disp: Int, ra: Int) = d(35, rd, ra, disp).also { require(disp in -32768..32767) }
    fun lhzu(rd: Int, disp: Int, ra: Int) = d(41, rd, ra, disp).also { require(disp in -32768..32767) }
    fun lhau(rd: Int, disp: Int, ra: Int) = d(43, rd, ra, disp).also { require(disp in -32768..32767) }
    fun stwu(rs: Int, disp: Int, ra: Int) = d(37, rs, ra, disp).also { require(disp in -32768..32767) }
    fun stbu(rs: Int, disp: Int, ra: Int) = d(39, rs, ra, disp).also { require(disp in -32768..32767) }
    fun sthu(rs: Int, disp: Int, ra: Int) = d(45, rs, ra, disp).also { require(disp in -32768..32767) }
    fun lwzux(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 55, false)
    fun lbzux(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 119, false)
    fun lhzux(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 311, false)
    fun lhaux(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 375, false)
    fun stwux(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 183, false)
    fun stbux(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 247, false)
    fun sthux(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 439, false)
    fun divw(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 491, false)
    fun divwu(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 459, false)
    fun addic(rd: Int, ra: Int, simm: Int) = d(12, rd, ra, simm).also { require(simm in -32768..32767) }
    fun addicDot(rd: Int, ra: Int, simm: Int) = d(13, rd, ra, simm).also { require(simm in -32768..32767) }
    fun subfic(rd: Int, ra: Int, simm: Int) = d(8, rd, ra, simm).also { require(simm in -32768..32767) }
    fun addc(rd: Int, ra: Int, rb: Int, rc: Boolean = false) = x(rd, ra, rb, 10, rc)
    fun adde(rd: Int, ra: Int, rb: Int, rc: Boolean = false) = x(rd, ra, rb, 138, rc)
    fun addze(rd: Int, ra: Int, rc: Boolean = false) = x(rd, ra, 0, 202, rc)
    fun subfc(rd: Int, ra: Int, rb: Int, rc: Boolean = false) = x(rd, ra, rb, 8, rc)
    fun subfe(rd: Int, ra: Int, rb: Int, rc: Boolean = false) = x(rd, ra, rb, 136, rc)
    fun sraw(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 792, rc)
    fun srawi(ra: Int, rs: Int, sh: Int, rc: Boolean = false) = x(rs, ra, sh.also { require(it in 0..31) }, 824, rc)
    fun nor(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 124, rc)
    fun nand(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 476, rc)
    fun andc(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 60, rc)
    fun orc(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 412, rc)
    fun eqv(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 284, rc)
    fun mulhw(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 75, false)
    fun mulhwu(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 11, false)
    fun extsw(ra: Int, rs: Int, rc: Boolean = false) = x(rs, ra, 0, 986, rc)
    fun rlwnm(ra: Int, rs: Int, rb: Int, mb: Int, me: Int, rc: Boolean = false): Int {
        require(mb in 0..31 && me in 0..31) { "rlwnm field out of range" }
        return (23 shl 26) or (reg(rs) shl 21) or (reg(ra) shl 16) or (reg(rb) shl 11) or (mb shl 6) or (me shl 1) or (if (rc) 1 else 0)
    }
    fun rlwimi(ra: Int, rs: Int, sh: Int, mb: Int, me: Int, rc: Boolean = false): Int {
        require(sh in 0..31 && mb in 0..31 && me in 0..31) { "rlwimi field out of range" }
        return (20 shl 26) or (reg(rs) shl 21) or (reg(ra) shl 16) or (sh shl 11) or (mb shl 6) or (me shl 1) or (if (rc) 1 else 0)
    }
    private fun ds(op: Int, rt: Int, ra: Int, disp: Int, xo: Int): Int {
        require(disp in -32768..32764 && disp % 4 == 0) { "DS-form displacement must be a multiple of 4" }
        return (op shl 26) or (reg(rt) shl 21) or (reg(ra) shl 16) or (disp and 0xFFFC) or xo
    }
    fun ld(rd: Int, disp: Int, ra: Int) = ds(58, rd, ra, disp, 0)
    fun ldu(rd: Int, disp: Int, ra: Int) = ds(58, rd, ra, disp, 1)
    fun lwa(rd: Int, disp: Int, ra: Int) = ds(58, rd, ra, disp, 2)
    fun std(rs: Int, disp: Int, ra: Int) = ds(62, rs, ra, disp, 0)
    fun stdu(rs: Int, disp: Int, ra: Int) = ds(62, rs, ra, disp, 1)
    fun ldx(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 21, false)
    fun ldux(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 53, false)
    fun lwax(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 341, false)
    fun lwaux(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 373, false)
    fun stdx(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 149, false)
    fun stdux(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 181, false)
    fun cmpdi(crf: Int, ra: Int, simm: Int) = cmpwi(crf, ra, simm) or (1 shl 21)
    fun cmpldi(crf: Int, ra: Int, uimm: Int) = cmplwi(crf, ra, uimm) or (1 shl 21)
    fun cmpd(crf: Int, ra: Int, rb: Int) = cmpw(crf, ra, rb) or (1 shl 21)
    fun cmpld(crf: Int, ra: Int, rb: Int) = cmplw(crf, ra, rb) or (1 shl 21)
    private fun mdField(m: Int): Int { require(m in 0..63) { "mask field out of range" }; return (((m and 31) shl 1) or (m ushr 5)) shl 5 }
    private fun md(xo: Int, ra: Int, rs: Int, sh: Int, m: Int, rc: Boolean): Int {
        require(sh in 0..63) { "shift out of range" }
        return (30 shl 26) or (reg(rs) shl 21) or (reg(ra) shl 16) or ((sh and 31) shl 11) or mdField(m) or (xo shl 2) or ((sh ushr 5) shl 1) or (if (rc) 1 else 0)
    }
    fun rldicl(ra: Int, rs: Int, sh: Int, mb: Int, rc: Boolean = false) = md(0, ra, rs, sh, mb, rc)
    fun rldicr(ra: Int, rs: Int, sh: Int, me: Int, rc: Boolean = false) = md(1, ra, rs, sh, me, rc)
    fun rldic(ra: Int, rs: Int, sh: Int, mb: Int, rc: Boolean = false) = md(2, ra, rs, sh, mb, rc)
    fun rldimi(ra: Int, rs: Int, sh: Int, mb: Int, rc: Boolean = false) = md(3, ra, rs, sh, mb, rc)
    fun rldcl(ra: Int, rs: Int, rb: Int, mb: Int, rc: Boolean = false) =
        (30 shl 26) or (reg(rs) shl 21) or (reg(ra) shl 16) or (reg(rb) shl 11) or mdField(mb) or (8 shl 1) or (if (rc) 1 else 0)
    fun rldcr(ra: Int, rs: Int, rb: Int, me: Int, rc: Boolean = false) =
        (30 shl 26) or (reg(rs) shl 21) or (reg(ra) shl 16) or (reg(rb) shl 11) or mdField(me) or (9 shl 1) or (if (rc) 1 else 0)
    fun clrldi(ra: Int, rs: Int, n: Int) = rldicl(ra, rs, 0, n)
    fun sldi(ra: Int, rs: Int, n: Int) = rldicr(ra, rs, n, 63 - n)
    fun srdi(ra: Int, rs: Int, n: Int) = rldicl(ra, rs, 64 - n, n)
    fun sld(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 27, rc)
    fun srd(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 539, rc)
    fun srad(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 794, rc)
    fun sradi(ra: Int, rs: Int, sh: Int, rc: Boolean = false): Int {
        require(sh in 0..63) { "shift out of range" }
        return (31 shl 26) or (reg(rs) shl 21) or (reg(ra) shl 16) or ((sh and 31) shl 11) or (413 shl 2) or ((sh ushr 5) shl 1) or (if (rc) 1 else 0)
    }
    fun cntlzd(ra: Int, rs: Int, rc: Boolean = false) = x(rs, ra, 0, 58, rc)
    fun divd(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 489, false)
    fun divdu(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 457, false)
    fun mulhd(rd: Int, ra: Int, rb: Int, rc: Boolean = false) = x(rd, ra, rb, 73, rc)
    fun mulhdu(rd: Int, ra: Int, rb: Int, rc: Boolean = false) = x(rd, ra, rb, 9, rc)
    fun lmw(rd: Int, disp: Int, ra: Int) = d(46, rd, ra, disp).also { require(disp in -32768..32767) }
    fun stmw(rs: Int, disp: Int, ra: Int) = d(47, rs, ra, disp).also { require(disp in -32768..32767) }
    private fun fx(op: Int, frt: Int, fra: Int, frb: Int, xo: Int) = (op shl 26) or (reg(frt) shl 21) or (reg(fra) shl 16) or (reg(frb) shl 11) or (xo shl 1)
    private fun fa(op: Int, frt: Int, fra: Int, frb: Int, frc: Int, xo: Int) = (op shl 26) or (reg(frt) shl 21) or (reg(fra) shl 16) or (reg(frb) shl 11) or (reg(frc) shl 6) or (xo shl 1)
    fun lfs(frd: Int, disp: Int, ra: Int) = d(48, frd, ra, disp).also { require(disp in -32768..32767) }
    fun lfsu(frd: Int, disp: Int, ra: Int) = d(49, frd, ra, disp).also { require(disp in -32768..32767) }
    fun lfd(frd: Int, disp: Int, ra: Int) = d(50, frd, ra, disp).also { require(disp in -32768..32767) }
    fun lfdu(frd: Int, disp: Int, ra: Int) = d(51, frd, ra, disp).also { require(disp in -32768..32767) }
    fun stfs(frs: Int, disp: Int, ra: Int) = d(52, frs, ra, disp).also { require(disp in -32768..32767) }
    fun stfsu(frs: Int, disp: Int, ra: Int) = d(53, frs, ra, disp).also { require(disp in -32768..32767) }
    fun stfd(frs: Int, disp: Int, ra: Int) = d(54, frs, ra, disp).also { require(disp in -32768..32767) }
    fun stfdu(frs: Int, disp: Int, ra: Int) = d(55, frs, ra, disp).also { require(disp in -32768..32767) }
    fun lfsx(frd: Int, ra: Int, rb: Int) = x(frd, ra, rb, 535, false)
    fun lfsux(frd: Int, ra: Int, rb: Int) = x(frd, ra, rb, 567, false)
    fun lfdx(frd: Int, ra: Int, rb: Int) = x(frd, ra, rb, 599, false)
    fun lfdux(frd: Int, ra: Int, rb: Int) = x(frd, ra, rb, 631, false)
    fun stfsx(frs: Int, ra: Int, rb: Int) = x(frs, ra, rb, 663, false)
    fun stfsux(frs: Int, ra: Int, rb: Int) = x(frs, ra, rb, 695, false)
    fun stfdx(frs: Int, ra: Int, rb: Int) = x(frs, ra, rb, 727, false)
    fun stfdux(frs: Int, ra: Int, rb: Int) = x(frs, ra, rb, 759, false)
    fun fadd(frt: Int, fra: Int, frb: Int) = fa(63, frt, fra, frb, 0, 21)
    fun fsub(frt: Int, fra: Int, frb: Int) = fa(63, frt, fra, frb, 0, 20)
    fun fmul(frt: Int, fra: Int, frc: Int) = fa(63, frt, fra, 0, frc, 25)
    fun fdiv(frt: Int, fra: Int, frb: Int) = fa(63, frt, fra, frb, 0, 18)
    fun fsqrt(frt: Int, frb: Int) = fa(63, frt, 0, frb, 0, 22)
    fun fadds(frt: Int, fra: Int, frb: Int) = fa(59, frt, fra, frb, 0, 21)
    fun fsubs(frt: Int, fra: Int, frb: Int) = fa(59, frt, fra, frb, 0, 20)
    fun fmuls(frt: Int, fra: Int, frc: Int) = fa(59, frt, fra, 0, frc, 25)
    fun fdivs(frt: Int, fra: Int, frb: Int) = fa(59, frt, fra, frb, 0, 18)
    fun fsqrts(frt: Int, frb: Int) = fa(59, frt, 0, frb, 0, 22)
    fun fmadd(frt: Int, fra: Int, frc: Int, frb: Int, single: Boolean = false) = fa(if (single) 59 else 63, frt, fra, frb, frc, 29)
    fun fmsub(frt: Int, fra: Int, frc: Int, frb: Int, single: Boolean = false) = fa(if (single) 59 else 63, frt, fra, frb, frc, 28)
    fun fnmadd(frt: Int, fra: Int, frc: Int, frb: Int, single: Boolean = false) = fa(if (single) 59 else 63, frt, fra, frb, frc, 31)
    fun fnmsub(frt: Int, fra: Int, frc: Int, frb: Int, single: Boolean = false) = fa(if (single) 59 else 63, frt, fra, frb, frc, 30)
    fun fsel(frt: Int, fra: Int, frc: Int, frb: Int) = fa(63, frt, fra, frb, frc, 23)
    fun fmr(frt: Int, frb: Int) = fx(63, frt, 0, frb, 72)
    fun fneg(frt: Int, frb: Int) = fx(63, frt, 0, frb, 40)
    fun fabs(frt: Int, frb: Int) = fx(63, frt, 0, frb, 264)
    fun fnabs(frt: Int, frb: Int) = fx(63, frt, 0, frb, 136)
    fun frsp(frt: Int, frb: Int) = fx(63, frt, 0, frb, 12)
    fun fctiw(frt: Int, frb: Int) = fx(63, frt, 0, frb, 14)
    fun fctiwz(frt: Int, frb: Int) = fx(63, frt, 0, frb, 15)
    fun fctid(frt: Int, frb: Int) = fx(63, frt, 0, frb, 814)
    fun fctidz(frt: Int, frb: Int) = fx(63, frt, 0, frb, 815)
    fun fcfid(frt: Int, frb: Int) = fx(63, frt, 0, frb, 846)
    fun fcmpu(crf: Int, fra: Int, frb: Int) = fx(63, crf shl 2, fra, frb, 0)
    fun fcmpo(crf: Int, fra: Int, frb: Int) = fx(63, crf shl 2, fra, frb, 32)
    private fun xl(rt: Int, ra: Int, rb: Int, xo: Int) = (19 shl 26) or (rt shl 21) or (ra shl 16) or (rb shl 11) or (xo shl 1)
    fun crand(d: Int, a: Int, b: Int) = xl(d, a, b, 257)
    fun crandc(d: Int, a: Int, b: Int) = xl(d, a, b, 129)
    fun creqv(d: Int, a: Int, b: Int) = xl(d, a, b, 289)
    fun crnand(d: Int, a: Int, b: Int) = xl(d, a, b, 225)
    fun crnor(d: Int, a: Int, b: Int) = xl(d, a, b, 33)
    fun cror(d: Int, a: Int, b: Int) = xl(d, a, b, 449)
    fun crorc(d: Int, a: Int, b: Int) = xl(d, a, b, 417)
    fun crxor(d: Int, a: Int, b: Int) = xl(d, a, b, 193)
    fun mcrf(d: Int, s: Int) = xl(d shl 2, s shl 2, 0, 0)
    fun isync() = xl(0, 0, 0, 150)
    fun mfcr(rd: Int) = x(rd, 0, 0, 19, false)
    fun mtcrf(mask: Int, rs: Int): Int { require(mask in 0..255); return (31 shl 26) or (reg(rs) shl 21) or (mask shl 12) or (144 shl 1) }
    fun mfxer(rd: Int) = mfspr(rd, Spr.XER)
    fun sync() = x(0, 0, 0, 598, false)
    fun eieio() = x(0, 0, 0, 854, false)
    fun dcbt(ra: Int, rb: Int) = x(0, ra, rb, 278, false)
    fun dcbf(ra: Int, rb: Int) = x(0, ra, rb, 86, false)
    fun dcbst(ra: Int, rb: Int) = x(0, ra, rb, 54, false)
    fun dcbtst(ra: Int, rb: Int) = x(0, ra, rb, 246, false)
    fun icbi(ra: Int, rb: Int) = x(0, ra, rb, 982, false)
    fun lwbrx(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 534, false)
    fun lhbrx(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 790, false)
    fun ldbrx(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 532, false)
    fun stwbrx(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 662, false)
    fun sthbrx(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 918, false)
    fun stdbrx(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 660, false)
    fun lwarx(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 20, false)
    fun ldarx(rd: Int, ra: Int, rb: Int) = x(rd, ra, rb, 84, false)
    fun stwcx(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 150, true)
    fun stdcx(rs: Int, ra: Int, rb: Int) = x(rs, ra, rb, 214, true)
    fun mffs(frt: Int, rc: Boolean = false) = (63 shl 26) or (frt shl 21) or (583 shl 1) or (if (rc) 1 else 0)
    fun mtfsf(mask: Int, frb: Int, rc: Boolean = false) = (63 shl 26) or (mask shl 17) or (frb shl 11) or (711 shl 1) or (if (rc) 1 else 0)
    fun mtfsfi(field: Int, imm: Int, rc: Boolean = false) = (63 shl 26) or (field shl 23) or (imm shl 12) or (134 shl 1) or (if (rc) 1 else 0)
    fun mtfsb0(bit: Int, rc: Boolean = false) = (63 shl 26) or (bit shl 21) or (70 shl 1) or (if (rc) 1 else 0)
    fun mtfsb1(bit: Int, rc: Boolean = false) = (63 shl 26) or (bit shl 21) or (38 shl 1) or (if (rc) 1 else 0)
    fun nop() = ori(0, 0, 0)
    fun add(rd: Int, ra: Int, rb: Int, rc: Boolean = false) = x(rd, ra, rb, 266, rc)
    fun subf(rd: Int, ra: Int, rb: Int, rc: Boolean = false) = x(rd, ra, rb, 40, rc)
    fun and(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 28, rc)
    fun or(ra: Int, rs: Int, rb: Int, rc: Boolean = false) = x(rs, ra, rb, 444, rc)
    fun mr(ra: Int, rs: Int) = or(ra, rs, rs)
    fun lwz(rd: Int, disp: Int, ra: Int) = d(32, rd, ra, disp).also { require(disp in -32768..32767) }
    fun stw(rs: Int, disp: Int, ra: Int) = d(36, rs, ra, disp).also { require(disp in -32768..32767) }
    fun cmpwi(crf: Int, ra: Int, simm: Int) = d(11, crf shl 2, ra, simm).also { require(crf in 0..7 && simm in -32768..32767) }
    fun cmplwi(crf: Int, ra: Int, uimm: Int) = d(10, crf shl 2, ra, uimm).also { require(crf in 0..7 && uimm in 0..65535) }
    fun cmpw(crf: Int, ra: Int, rb: Int) = x(crf shl 2, ra, rb, 0, false).also { require(crf in 0..7) }
    fun cmplw(crf: Int, ra: Int, rb: Int) = x(crf shl 2, ra, rb, 32, false).also { require(crf in 0..7) }

    fun b(offset: Int, link: Boolean = false): Int {
        require(offset % 4 == 0 && offset in -(1 shl 25)..((1 shl 25) - 4)) { "bad branch offset" }
        return (18 shl 26) or (offset and 0x03FFFFFC) or (if (link) 1 else 0)
    }
    fun bl(offset: Int) = b(offset, true)
    fun bc(bo: Int, bi: Int, offset: Int, link: Boolean = false): Int {
        require(bo in 0..31 && bi in 0..31 && offset % 4 == 0 && offset in -32768..32764) { "bad bc operands" }
        return (16 shl 26) or (bo shl 21) or (bi shl 16) or (offset and 0xFFFC) or (if (link) 1 else 0)
    }
    fun beq(crf: Int, offset: Int) = bc(12, crf * 4 + 2, offset)
    fun bne(crf: Int, offset: Int) = bc(4, crf * 4 + 2, offset)
    fun blt(crf: Int, offset: Int) = bc(12, crf * 4, offset)
    fun bge(crf: Int, offset: Int) = bc(4, crf * 4, offset)
    fun bgt(crf: Int, offset: Int) = bc(12, crf * 4 + 1, offset)
    fun ble(crf: Int, offset: Int) = bc(4, crf * 4 + 1, offset)
    fun bdnz(offset: Int) = bc(16, 0, offset)
    fun bclr(bo: Int, bi: Int, link: Boolean = false) =
        (19 shl 26) or (bo shl 21) or (bi shl 16) or (16 shl 1) or (if (link) 1 else 0)
    fun bcctr(bo: Int, bi: Int, link: Boolean = false) =
        (19 shl 26) or (bo shl 21) or (bi shl 16) or (528 shl 1) or (if (link) 1 else 0)
    fun bctr() = bcctr(20, 0)
    fun bctrl() = bcctr(20, 0, true)
    fun blr() = bclr(20, 0)
    fun mfspr(rd: Int, spr: Int) = (31 shl 26) or (reg(rd) shl 21) or (sprEnc(spr) shl 11) or (339 shl 1)
    fun mtspr(spr: Int, rs: Int) = (31 shl 26) or (reg(rs) shl 21) or (sprEnc(spr) shl 11) or (467 shl 1)
    fun mflr(rd: Int) = mfspr(rd, Spr.LR)
    fun mtlr(rs: Int) = mtspr(Spr.LR, rs)
    fun mtctr(rs: Int) = mtspr(Spr.CTR, rs)
    fun sc() = 0x44000002

    /** Big-endian bytes of the given instruction words. */
    fun assemble(vararg words: Int): ByteArray {
        val out = ByteArray(words.size * 4)
        words.forEachIndexed { i, w ->
            out[i * 4] = (w ushr 24).toByte(); out[i * 4 + 1] = (w ushr 16).toByte()
            out[i * 4 + 2] = (w ushr 8).toByte(); out[i * 4 + 3] = w.toByte()
        }
        return out
    }
}
