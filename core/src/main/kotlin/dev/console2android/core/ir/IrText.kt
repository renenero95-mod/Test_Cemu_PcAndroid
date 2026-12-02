package dev.console2android.core.ir

sealed interface IrParseResult {
    data class Success(val program: IrProgram) : IrParseResult
    data class Failure(val line: Int, val message: String) : IrParseResult
}

/**
 * Canonical text form of C2A-IR v1 (deterministic: blocks sorted by address). The SHA-256 of this text identifies the
 * translated output. The parser is strict: any unknown token, out-of-range field or structural problem is a [IrParseResult.Failure]
 * naming the line (never the offending content beyond the token kind), so a corrupted package cannot be half-loaded.
 */
object IrText {
    const val HEADER = "C2AIR 8"
    const val MAX_LINES = 400_000

    fun write(p: IrProgram): String = buildString {
        append(HEADER).append('\n')
        append("entry ").append(hex(p.entry)).append('\n')
        append("code ").append(hex(p.codeBase)).append(' ').append(p.codeSize).append('\n')
        for (b in p.orderedBlocks) {
            append("block ").append(hex(b.start)).append('\n')
            for (s in b.steps) append("s ").append(hex(s.pc)).append(' ').append(s.ops.joinToString(" ; ") { op(it) }).append('\n')
            append("t ").append(term(b.terminator)).append('\n')
        }
        append("end\n")
    }

    private fun hex(v: Long) = v.toString(16)
    private fun opd(o: Operand) = when (o) { is Reg -> "r${o.n}"; is Imm -> "#${o.v}" }
    private fun lnk(l: Long?) = l?.let { hex(it) } ?: "-"

    private fun op(o: IrOp): String = when (o) {
        is AluOp -> "alu ${o.op.name.lowercase()} ${o.dst} ${opd(o.a)} ${opd(o.b)}"
        is UnaryOp -> "un ${o.op.name.lowercase()} ${o.dst} ${opd(o.src)}"
        is ShiftOp -> "shw ${if (o.left) "l" else "r"} ${o.dst} ${opd(o.src)} ${opd(o.amt)}"
        is RotMask -> "rlw ${o.dst} ${opd(o.src)} ${o.sh} ${o.mb} ${o.me}"
        is RotMaskVar -> "rlwn ${o.dst} ${opd(o.src)} ${opd(o.amt)} ${o.mb} ${o.me}"
        is RotInsert -> "rlwi ${o.dst} ${opd(o.src)} ${o.sh} ${o.mb} ${o.me}"
        is Cmp64 -> "cmp64 ${o.crf} ${if (o.signed) "s" else "u"} ${opd(o.a)} ${opd(o.b)}"
        is LoadX -> "ldx ${o.dst} ${opd(o.base)} ${opd(o.index)} ${o.bytes} ${if (o.signed) "s" else "u"}"
        is StoreX -> "stx ${o.src} ${opd(o.base)} ${opd(o.index)} ${o.bytes}"
        is CarryOp -> "cry ${o.op.name.lowercase()} ${o.dst} ${opd(o.a)} ${opd(o.b)}"
        is SraOp -> "sra ${o.dst} ${opd(o.src)} ${opd(o.amt)}"
        is DivOp -> "${if (o.wide) "div64" else "div"} ${if (o.signed) "s" else "u"} ${o.dst} ${opd(o.a)} ${opd(o.b)}"
        is CrBitOp -> "crop ${o.kind.name.lowercase()} ${o.d} ${o.a} ${o.b}"
        is McrfOp -> "mcrf ${o.d} ${o.s}"
        is MfCrOp -> "mfcr ${o.dst}"
        is MtCrfOp -> "mtcrf ${o.src} ${o.mask}"
        is HintOp -> "hint"
        is MfFpscr -> "mffs ${o.dst} ${if (o.rc) 1 else 0}"
        is MtFpscr -> "mtfsf ${o.src} ${o.mask} ${if (o.rc) 1 else 0}"
        is MtFpscrI -> "mtfsfi ${o.field} ${o.imm} ${if (o.rc) 1 else 0}"
        is MtFpscrB -> "mtfsb ${o.bit} ${if (o.set) 1 else 0} ${if (o.rc) 1 else 0}"
        is LoadRev -> "ldr ${o.dst} ${opd(o.base)} ${opd(o.index)} ${o.bytes}"
        is StoreRev -> "str ${o.src} ${opd(o.base)} ${opd(o.index)} ${o.bytes}"
        is LoadRes -> "lar ${o.dst} ${opd(o.base)} ${opd(o.index)} ${o.bytes}"
        is StoreCnd -> "scx ${o.src} ${opd(o.base)} ${opd(o.index)} ${o.bytes}"
        is FLoad -> "fld ${o.dst} ${opd(o.base)} ${opd(o.index)} ${if (o.single) "s" else "d"} ${if (o.update >= 0) o.update.toString() else "-"}"
        is FStore -> "fst ${o.src} ${opd(o.base)} ${opd(o.index)} ${if (o.single) "s" else "d"} ${if (o.update >= 0) o.update.toString() else "-"}"
        is FBin -> "fbin ${o.kind.name.lowercase()} ${if (o.single) "s" else "d"} ${o.dst} ${o.a} ${o.b}"
        is FFma -> "ffma ${o.kind.name.lowercase()} ${if (o.single) "s" else "d"} ${o.dst} ${o.a} ${o.c} ${o.b}"
        is FUn -> "fun ${o.kind.name.lowercase()} ${o.dst} ${o.src}"
        is FSel -> "fsel ${o.dst} ${o.a} ${o.c} ${o.b}"
        is FCmpOp -> "fcmp ${o.crf} ${o.a} ${o.b}"
        is Rot64 -> "rot64 ${o.dst} ${opd(o.src)} ${opd(o.amt)} ${java.lang.Long.toHexString(o.mask)} ${if (o.insert) "i" else "m"}"
        is Shift64Op -> "sh64 ${o.kind.name.lowercase()} ${o.dst} ${opd(o.src)} ${opd(o.amt)}"
        is LoadU -> "ldu ${o.dst} ${o.base} ${opd(o.index)} ${o.bytes} ${if (o.signed) "s" else "u"}"
        is StoreU -> "stu ${o.src} ${o.base} ${opd(o.index)} ${o.bytes}"
        is Load32 -> "ld ${o.dst} ${opd(o.base)} ${o.disp}"
        is Store32 -> "st ${o.src} ${opd(o.base)} ${o.disp}"
        is Cmp32 -> "cmp ${o.crf} ${if (o.signed) "s" else "u"} ${opd(o.a)} ${opd(o.b)}"
        is SetCr0 -> "rec ${o.src}"
        is GetSpr -> "mfspr ${o.dst} ${o.spr}"
        is SetSpr -> "mtspr ${o.spr} ${o.src}"
        HostCall -> "host"
    }

    private fun term(t: Terminator): String = when (t) {
        is Jump -> "jump ${hex(t.pc)} ${hex(t.target)} ${lnk(t.link)}"
        is CondBranch -> "cond ${hex(t.pc)} ${t.bo} ${t.bi} ${hex(t.target)} ${hex(t.fallthrough)} ${lnk(t.link)}"
        is ReturnLr -> "ret ${hex(t.pc)} ${t.bo} ${t.bi} ${hex(t.fallthrough)} ${lnk(t.link)}"
        is ReturnCtr -> "ctr ${hex(t.pc)} ${t.bo} ${t.bi} ${hex(t.fallthrough)} ${lnk(t.link)}"
        is FallThrough -> "fall ${hex(t.target)}"
        is Trap -> "trap ${hex(t.pc)} ${"%08x".format(t.word)} ${t.reason}"
    }

    private class Bad(val msg: String) : RuntimeException(null, null, false, false)

    fun parse(text: String): IrParseResult {
        val lines = text.split('\n')
        if (lines.size > MAX_LINES) return IrParseResult.Failure(1, "too many lines")
        var lineNo = 0
        try {
            fun bad(m: String): Nothing = throw Bad(m)
            fun long16(s: String): Long = s.toLongOrNull(16) ?: bad("bad hex number")
            fun int10(s: String, lo: Int, hi: Int): Int = s.toIntOrNull()?.takeIf { it in lo..hi } ?: bad("number out of range")
            fun addr(s: String): Long = long16(s).also { if (it < 0) bad("negative address") }
            fun operand(s: String): Operand = when {
                s.startsWith("r") -> Reg(int10(s.substring(1), 0, 31))
                s.startsWith("#") -> Imm(s.substring(1).toLongOrNull() ?: bad("bad immediate"))
                else -> bad("bad operand")
            }
            fun width(s: String): Int = s.toIntOrNull()?.takeIf { it == 1 || it == 2 || it == 4 || it == 8 } ?: bad("bad access width")
            fun link(s: String): Long? = if (s == "-") null else addr(s)

            fun parseOp(t: String): IrOp {
                val a = t.trim().split(' ')
                return when (a[0]) {
                    "alu" -> if (a.size != 5) bad("alu arity") else AluOp(
                        BinOp.entries.firstOrNull { it.name.lowercase() == a[1] } ?: bad("bad alu op"), int10(a[2], 0, 31), operand(a[3]), operand(a[4]),
                    )
                    "un" -> if (a.size != 4) bad("un arity") else UnaryOp(
                        UnOp.entries.firstOrNull { it.name.lowercase() == a[1] } ?: bad("bad unary op"), int10(a[2], 0, 31), operand(a[3]),
                    )
                    "shw" -> if (a.size != 5 || (a[1] != "l" && a[1] != "r")) bad("shw form") else ShiftOp(a[1] == "l", int10(a[2], 0, 31), operand(a[3]), operand(a[4]))
                    "rlw" -> if (a.size != 6) bad("rlw arity") else RotMask(int10(a[1], 0, 31), operand(a[2]), int10(a[3], 0, 31), int10(a[4], 0, 31), int10(a[5], 0, 31))
                    "rlwn" -> if (a.size != 6) bad("rlwn arity") else RotMaskVar(int10(a[1], 0, 31), operand(a[2]), operand(a[3]), int10(a[4], 0, 31), int10(a[5], 0, 31))
                    "rlwi" -> if (a.size != 6) bad("rlwi arity") else RotInsert(int10(a[1], 0, 31), operand(a[2]), int10(a[3], 0, 31), int10(a[4], 0, 31), int10(a[5], 0, 31))
                    "cmp64" -> if (a.size != 5 || (a[2] != "s" && a[2] != "u")) bad("cmp64 form") else Cmp64(int10(a[1], 0, 7), a[2] == "s", operand(a[3]), operand(a[4]))
                    "ldx" -> if (a.size != 6 || (a[5] != "s" && a[5] != "u")) bad("ldx form") else LoadX(
                        int10(a[1], 0, 31), operand(a[2]), operand(a[3]), width(a[4]), a[5] == "s",
                    )
                    "stx" -> if (a.size != 5) bad("stx arity") else StoreX(int10(a[1], 0, 31), operand(a[2]), operand(a[3]), width(a[4]))
                    "cry" -> if (a.size != 5) bad("cry arity") else CarryOp(
                        CarryOpKind.entries.firstOrNull { it.name.lowercase() == a[1] } ?: bad("bad cry op"), int10(a[2], 0, 31), operand(a[3]), operand(a[4]),
                    )
                    "sra" -> if (a.size != 4) bad("sra arity") else SraOp(int10(a[1], 0, 31), operand(a[2]), operand(a[3]))
                    "div", "div64" -> if (a.size != 5 || (a[1] != "s" && a[1] != "u")) bad("div form") else DivOp(a[1] == "s", int10(a[2], 0, 31), operand(a[3]), operand(a[4]), a[0] == "div64")
                    "crop" -> if (a.size != 5) bad("crop arity") else CrBitOp(
                        CrBitKind.entries.firstOrNull { it.name.lowercase() == a[1] } ?: bad("bad crop kind"), int10(a[2], 0, 31), int10(a[3], 0, 31), int10(a[4], 0, 31),
                    )
                    "mcrf" -> if (a.size != 3) bad("mcrf arity") else McrfOp(int10(a[1], 0, 7), int10(a[2], 0, 7))
                    "mfcr" -> if (a.size != 2) bad("mfcr arity") else MfCrOp(int10(a[1], 0, 31))
                    "mtcrf" -> if (a.size != 3) bad("mtcrf arity") else MtCrfOp(int10(a[1], 0, 31), int10(a[2], 0, 255))
                    "mffs" -> if (a.size != 3) bad("mffs arity") else MfFpscr(int10(a[1], 0, 31), int10(a[2], 0, 1) == 1)
                    "mtfsf" -> if (a.size != 4) bad("mtfsf arity") else MtFpscr(int10(a[1], 0, 31), int10(a[2], 0, 255), int10(a[3], 0, 1) == 1)
                    "mtfsfi" -> if (a.size != 4) bad("mtfsfi arity") else MtFpscrI(int10(a[1], 0, 7), int10(a[2], 0, 15), int10(a[3], 0, 1) == 1)
                    "mtfsb" -> if (a.size != 4) bad("mtfsb arity") else MtFpscrB(int10(a[1], 0, 31), int10(a[2], 0, 1) == 1, int10(a[3], 0, 1) == 1)
                    "hint" -> if (a.size != 1) bad("hint arity") else HintOp
                    "ldr", "str", "lar", "scx" -> if (a.size != 5) bad("${a[0]} arity") else {
                        val r0 = int10(a[1], 0, 31); val b0 = operand(a[2]); val i0 = operand(a[3]); val w0 = width(a[4]).also { w -> if (w == 1 || (w == 2 && (a[0] == "lar" || a[0] == "scx"))) bad("${a[0]}: unsupported width $w") }
                        when (a[0]) { "ldr" -> LoadRev(r0, b0, i0, w0); "str" -> StoreRev(r0, b0, i0, w0); "lar" -> LoadRes(r0, b0, i0, w0); else -> StoreCnd(r0, b0, i0, w0) }
                    }
                    "fld", "fst" -> if (a.size != 6 || (a[4] != "s" && a[4] != "d")) bad("${a[0]} form") else {
                        val upd = if (a[5] == "-") -1 else int10(a[5], 0, 31)
                        if (a[0] == "fld") FLoad(int10(a[1], 0, 31), operand(a[2]), operand(a[3]), a[4] == "s", upd)
                        else FStore(int10(a[1], 0, 31), operand(a[2]), operand(a[3]), a[4] == "s", upd)
                    }
                    "fbin" -> if (a.size != 6 || (a[2] != "s" && a[2] != "d")) bad("fbin form") else FBin(
                        FBinKind.entries.firstOrNull { it.name.lowercase() == a[1] } ?: bad("bad fbin kind"), a[2] == "s", int10(a[3], 0, 31), int10(a[4], 0, 31), int10(a[5], 0, 31),
                    )
                    "ffma" -> if (a.size != 7 || (a[2] != "s" && a[2] != "d")) bad("ffma form") else FFma(
                        FFmaKind.entries.firstOrNull { it.name.lowercase() == a[1] } ?: bad("bad ffma kind"), a[2] == "s", int10(a[3], 0, 31), int10(a[4], 0, 31), int10(a[5], 0, 31), int10(a[6], 0, 31),
                    )
                    "fun" -> if (a.size != 4) bad("fun arity") else FUn(
                        FUnKind.entries.firstOrNull { it.name.lowercase() == a[1] } ?: bad("bad fun kind"), int10(a[2], 0, 31), int10(a[3], 0, 31),
                    )
                    "fsel" -> if (a.size != 5) bad("fsel arity") else FSel(int10(a[1], 0, 31), int10(a[2], 0, 31), int10(a[3], 0, 31), int10(a[4], 0, 31))
                    "fcmp" -> if (a.size != 4) bad("fcmp arity") else FCmpOp(int10(a[1], 0, 7), int10(a[2], 0, 31), int10(a[3], 0, 31))
                    "rot64" -> if (a.size != 6 || (a[5] != "i" && a[5] != "m") || a[4].isEmpty() || a[4].length > 16) bad("rot64 form") else Rot64(
                        int10(a[1], 0, 31), operand(a[2]), operand(a[3]), a[4].toULongOrNull(16)?.toLong() ?: bad("bad mask"), a[5] == "i",
                    )
                    "sh64" -> if (a.size != 5) bad("sh64 arity") else Shift64Op(
                        Shift64Kind.entries.firstOrNull { it.name.lowercase() == a[1] } ?: bad("bad sh64 kind"), int10(a[2], 0, 31), operand(a[3]), operand(a[4]),
                    )
                    "ldu" -> if (a.size != 6 || (a[5] != "s" && a[5] != "u")) bad("ldu form") else LoadU(
                        int10(a[1], 0, 31), int10(a[2], 1, 31), operand(a[3]), width(a[4]), a[5] == "s",
                    )
                    "stu" -> if (a.size != 5) bad("stu arity") else StoreU(int10(a[1], 0, 31), int10(a[2], 1, 31), operand(a[3]), width(a[4]))
                    "ld" -> if (a.size != 4) bad("ld arity") else Load32(int10(a[1], 0, 31), operand(a[2]), a[3].toLongOrNull() ?: bad("bad displacement"))
                    "st" -> if (a.size != 4) bad("st arity") else Store32(int10(a[1], 0, 31), operand(a[2]), a[3].toLongOrNull() ?: bad("bad displacement"))
                    "cmp" -> if (a.size != 5 || (a[2] != "s" && a[2] != "u")) bad("cmp form") else Cmp32(int10(a[1], 0, 7), a[2] == "s", operand(a[3]), operand(a[4]))
                    "rec" -> if (a.size != 2) bad("rec arity") else SetCr0(int10(a[1], 0, 31))
                    "mfspr" -> if (a.size != 3) bad("mfspr arity") else GetSpr(int10(a[1], 0, 31), int10(a[2], 1, 9).takeIf { it == 1 || it == 8 || it == 9 } ?: bad("bad spr"))
                    "mtspr" -> if (a.size != 3) bad("mtspr arity") else SetSpr(int10(a[1], 1, 9).takeIf { it == 1 || it == 8 || it == 9 } ?: bad("bad spr"), int10(a[2], 0, 31))
                    "host" -> if (a.size != 1) bad("host arity") else HostCall
                    else -> bad("unknown op")
                }
            }

            fun parseTerm(rest: String): Terminator {
                val a = rest.split(' ', limit = 4)
                return when (a[0]) {
                    "jump" -> rest.split(' ').let { x -> if (x.size != 4) bad("jump arity") else Jump(addr(x[1]), addr(x[2]), link(x[3])) }
                    "cond" -> rest.split(' ').let { x -> if (x.size != 7) bad("cond arity") else CondBranch(addr(x[1]), int10(x[2], 0, 31), int10(x[3], 0, 31), addr(x[4]), addr(x[5]), link(x[6])) }
                    "ret" -> rest.split(' ').let { x -> if (x.size != 6) bad("ret arity") else ReturnLr(addr(x[1]), int10(x[2], 0, 31), int10(x[3], 0, 31), addr(x[4]), link(x[5])) }
                    "ctr" -> rest.split(' ').let { x -> if (x.size != 6) bad("ctr arity") else ReturnCtr(addr(x[1]), int10(x[2], 0, 31), int10(x[3], 0, 31), addr(x[4]), link(x[5])) }
                    "fall" -> rest.split(' ').let { x -> if (x.size != 2) bad("fall arity") else FallThrough(addr(x[1])) }
                    "trap" -> rest.split(' ', limit = 4).let { x ->
                        if (x.size != 4) bad("trap arity") else Trap(addr(x[1]), (x[2].toLongOrNull(16) ?: bad("bad word")).toInt(), x[3])
                    }
                    else -> bad("unknown terminator")
                }
            }

            fun next(): String? { while (lineNo < lines.size) { val l = lines[lineNo++]; if (l.isNotEmpty()) return l }; return null }

            if (next() != HEADER) { return IrParseResult.Failure(lineNo, "bad header") }
            var l = next() ?: bad("missing entry")
            if (!l.startsWith("entry ")) bad("expected entry")
            val entry = addr(l.removePrefix("entry "))
            l = next() ?: bad("missing code line")
            val cp = l.split(' ')
            if (cp.size != 3 || cp[0] != "code") bad("expected code line")
            val codeBase = addr(cp[1]); val codeSize = int10(cp[2], 0, 1 shl 24)

            val blocks = ArrayList<IrBlock>()
            val seen = HashSet<Long>()
            while (true) {
                l = next() ?: bad("missing end marker")
                if (l == "end") break
                if (!l.startsWith("block ")) bad("expected block")
                val start = addr(l.removePrefix("block "))
                if (!seen.add(start)) bad("duplicate block")
                val steps = ArrayList<IrStep>()
                var term: Terminator? = null
                while (term == null) {
                    l = next() ?: bad("unterminated block")
                    when {
                        l.startsWith("s ") -> {
                            val body = l.removePrefix("s ")
                            val sp = body.indexOf(' ')
                            if (sp < 0) bad("empty step")
                            val pc = addr(body.substring(0, sp))
                            if (pc and 3L != 0L) bad("unaligned pc")
                            steps += IrStep(pc, body.substring(sp + 1).split(" ; ").map { parseOp(it) })
                        }
                        l.startsWith("t ") -> term = parseTerm(l.removePrefix("t "))
                        else -> bad("expected step or terminator")
                    }
                }
                blocks += IrBlock(start, steps, term)
            }
            if (next() != null) bad("trailing content")
            if (entry !in seen) bad("entry block missing")
            return IrParseResult.Success(IrProgram(entry, codeBase, codeSize, blocks))
        } catch (b: Bad) {
            return IrParseResult.Failure(lineNo, b.msg)
        }
    }
}
