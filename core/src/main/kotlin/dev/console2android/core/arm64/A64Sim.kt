package dev.console2android.core.arm64

import java.math.BigInteger

/** Little-endian host memory for [A64Sim]: disjoint regions at fake host addresses. */
class SimMemory {
    class Region(val base: Long, val bytes: ByteArray)
    private val regions = ArrayList<Region>()
    fun map(base: Long, bytes: ByteArray): Region = Region(base, bytes).also { r ->
        require(regions.none { base < it.base + it.bytes.size && it.base < base + bytes.size }) { "overlapping sim regions" }
        regions += r
    }
    private fun find(a: Long, n: Int): Region = regions.firstOrNull { a >= it.base && a + n <= it.base + it.bytes.size } ?: throw SimFault("access of $n bytes at 0x${a.toString(16)} is outside the simulated memory")
    fun read(a: Long, n: Int): Long {
        val r = find(a, n); val o = (a - r.base).toInt(); var v = 0L
        for (k in n - 1 downTo 0) v = (v shl 8) or (r.bytes[o + k].toLong() and 0xFF)
        return v
    }
    fun write(a: Long, n: Int, value: Long) {
        val r = find(a, n); val o = (a - r.base).toInt()
        for (k in 0 until n) r.bytes[o + k] = (value ushr (8 * k)).toByte()
    }
}

class SimFault(message: String) : RuntimeException(message)

/**
 * Simulator for the AArch64 subset emitted by the C2A code generator. It decodes instruction words from their bit patterns
 * (independently of [A64]'s encoder) and follows the Arm architecture pseudocode for the data-processing, load/store and branch
 * instructions it knows; any other word raises [SimFault] so unintended encodings are caught. It lets the translated code be checked
 * (differential tests, the on-device validator smoke test) without executing generated machine code natively.
 */
class A64Sim(val mem: SimMemory) {
    val x = LongArray(31)
    var sp = 0L
    var pc = 0L
    var n = false; var z = false; var c = false; var v = false
    var executed = 0L
    /** Host-call stubs: BLR/BR to one of these addresses runs the lambda and then returns to the caller (as a real function would). */
    val stubs = HashMap<Long, (A64Sim) -> Unit>()

    companion object { const val RETURN_ADDRESS = -0x1000L /* 0xFFFF_FFFF_FFFF_F000: never mapped */ }

    private fun rd(i: Int) = if (i == 31) 0L else x[i]
    private fun wr(i: Int, value: Long) { if (i != 31) x[i] = value }
    private fun rdSp(i: Int) = if (i == 31) sp else x[i]
    private fun wrSp(i: Int, value: Long) { if (i == 31) sp = value else x[i] = value }
    private fun mask(w32: Boolean, value: Long) = if (w32) value and 0xFFFF_FFFFL else value
    private fun bits(w: Int, hi: Int, lo: Int) = (w ushr lo) and ((1 shl (hi - lo + 1)) - 1)

    private fun cond(c4: Int): Boolean {
        val r = when (c4 shr 1) {
            0 -> z; 1 -> c; 2 -> n; 3 -> v; 4 -> c && !z; 5 -> n == v; 6 -> !z && n == v; else -> true
        }
        return if (c4 and 1 == 1 && c4 != 15) !r else r
    }

    /** AddWithCarry; sets flags when [setFlags]. */
    private fun addc(a: Long, b: Long, cin: Long, w32: Boolean, setFlags: Boolean): Long {
        val size = if (w32) 32 else 64
        val ua = BigInteger.valueOf(mask(w32, a)).let { if (it.signum() < 0) it.add(BigInteger.ONE.shiftLeft(64)) else it }
        val ub = BigInteger.valueOf(mask(w32, b)).let { if (it.signum() < 0) it.add(BigInteger.ONE.shiftLeft(64)) else it }
        val usum = ua.add(ub).add(BigInteger.valueOf(cin))
        fun signed(x: Long): BigInteger = if (w32) BigInteger.valueOf(x.toInt().toLong()) else BigInteger.valueOf(x)
        val ssum = signed(a).add(signed(b)).add(BigInteger.valueOf(cin))
        val result = mask(w32, usum.toLong())
        if (setFlags) {
            n = (if (w32) (result shr 31) and 1L else (result ushr 63)) == 1L
            z = result == 0L
            c = usum.testBit(size)
            val res = if (w32) BigInteger.valueOf(result.toInt().toLong()) else BigInteger.valueOf(result)
            v = res != ssum
        }
        return result
    }

    private fun shiftVal(value: Long, type: Int, amt: Int, w32: Boolean): Long {
        val size = if (w32) 32 else 64
        val a = mask(w32, value)
        return mask(w32, when (type) {
            0 -> a shl amt
            1 -> a ushr amt
            2 -> (if (w32) a.toInt().toLong() else a) shr amt
            else -> if (amt == 0) a else (a ushr amt) or (a shl (size - amt))
        })
    }

    /** Arm DecodeBitMasks for bitfield instructions (immediate = false): returns wmask to tmask. */
    private fun bitMasks(nBit: Int, imms: Int, immr: Int, size: Int): Pair<Long, Long> {
        val combined = (nBit shl 6) or (imms.inv() and 0x3F)
        var len = 31 - Integer.numberOfLeadingZeros(combined)
        if (len < 1) throw SimFault("reserved bitfield encoding")
        val levels = (1 shl len) - 1
        val s = imms and levels; val r = immr and levels
        val diff = (s - r) and 0x3F
        val esize = 1 shl len
        val d = diff and levels
        fun ones(k: Int): Long = if (k >= 64) -1L else (1L shl k) - 1
        fun rorE(v: Long, amt: Int): Long = if (amt == 0) v else ((v ushr amt) or (v shl (esize - amt))) and ones(esize)
        val welem = ones(s + 1); val telem = ones(d + 1)
        var wmask = rorE(welem, r); var tmask = telem
        var e = esize
        while (e < size) { wmask = wmask or (wmask shl e); tmask = tmask or (tmask shl e); e *= 2 }
        return (if (size == 32) wmask and 0xFFFF_FFFFL else wmask) to (if (size == 32) tmask and 0xFFFF_FFFFL else tmask)
    }

    private fun fetch(): Int = mem.read(pc, 4).toInt()

    private fun execBitfield(w: Int) {
        val sf = bits(w, 31, 31) == 0 // true = 32-bit
        val opc = bits(w, 30, 29); val nBit = bits(w, 22, 22); val immr = bits(w, 21, 16); val imms = bits(w, 15, 10)
        val rn = bits(w, 9, 5); val rdI = bits(w, 4, 0)
        if (sf == (nBit == 1)) throw SimFault("bitfield: N must equal sf")
        val size = if (sf) 32 else 64
        val (wmask, tmask) = bitMasks(nBit, imms, immr, size)
        val src = mask(sf, rd(rn))
        val bot = mask(sf, shiftVal(src, 3, immr, sf)) and wmask
        val dst = mask(sf, rd(rdI))
        when (opc) {
            2 -> wr(rdI, bot and tmask)
            0 -> {
                val signBit = (src ushr imms) and 1L
                val top = if (signBit == 1L) mask(sf, -1L) else 0L
                wr(rdI, mask(sf, (top and tmask.inv()) or (bot and tmask)))
            }
            1 -> {
                val merged = (dst and wmask.inv()) or bot
                wr(rdI, mask(sf, (dst and tmask.inv()) or (merged and tmask)))
            }
            else -> throw SimFault("bitfield opc 3")
        }
    }

    /** Executes one instruction. */
    fun step() {
        val w = fetch()
        executed++
        var next = pc + 4
        val w32 = (w ushr 31) == 0
        val rdI = w and 0x1F; val rnI = (w ushr 5) and 0x1F; val rmI = (w ushr 16) and 0x1F
        when {
            w == 0xD503201F.toInt() -> {}
            // move wide immediate
            (w and 0x1F800000) == 0x12800000 -> {
                val opc = bits(w, 30, 29); val hw = bits(w, 22, 21); val imm = bits(w, 20, 5).toLong()
                if (w32 && hw > 1) throw SimFault("movw hw")
                val sh = 16 * hw
                when (opc) {
                    2 -> wr(rdI, imm shl sh)
                    0 -> wr(rdI, mask(w32, (imm shl sh).inv()))
                    3 -> wr(rdI, mask(w32, (rd(rdI) and (0xFFFFL shl sh).inv()) or (imm shl sh)))
                    else -> throw SimFault("movw opc 1")
                }
            }
            // add/sub immediate
            (w and 0x1F000000) == 0x11000000 -> {
                val op = bits(w, 30, 30); val s = bits(w, 29, 29); val sh = bits(w, 22, 22); val imm = bits(w, 21, 10).toLong() shl (12 * sh)
                val a = if (s == 1) rd(rnI) else rdSp(rnI).let { if (rnI == 31) sp else it }
                val res = if (op == 0) addc(a, imm, 0, w32, s == 1) else addc(a, mask(w32, imm.inv()), 1, w32, s == 1)
                if (s == 1) wr(rdI, res) else wrSp(rdI, res)
            }
            // add/sub shifted register
            (w and 0x1F200000) == 0x0B000000 -> {
                val op = bits(w, 30, 30); val s = bits(w, 29, 29); val sh = bits(w, 23, 22); val amt = bits(w, 15, 10)
                if (sh == 3) throw SimFault("add/sub shift 3")
                val b = shiftVal(rd(rmI), sh, amt, w32)
                val res = if (op == 0) addc(rd(rnI), b, 0, w32, s == 1) else addc(rd(rnI), mask(w32, b.inv()), 1, w32, s == 1)
                wr(rdI, res)
            }
            // add/sub with carry
            (w and 0x1FE0FC00) == 0x1A000000 -> {
                val op = bits(w, 30, 30); val s = bits(w, 29, 29)
                val cin = if (c) 1L else 0L
                val b = if (op == 0) rd(rmI) else mask(w32, rd(rmI).inv())
                wr(rdI, addc(rd(rnI), b, cin, w32, s == 1))
            }
            // logical shifted register
            (w and 0x1F000000) == 0x0A000000 -> {
                val opc = bits(w, 30, 29); val sh = bits(w, 23, 22); val nb = bits(w, 21, 21); val amt = bits(w, 15, 10)
                var b = shiftVal(rd(rmI), sh, amt, w32)
                if (nb == 1) b = mask(w32, b.inv())
                val a = mask(w32, rd(rnI))
                val res = when (opc) { 0, 3 -> a and b; 1 -> a or b; else -> a xor b }
                wr(rdI, mask(w32, res))
                if (opc == 3) { n = (if (w32) (res shr 31) and 1L else res ushr 63) == 1L; z = mask(w32, res) == 0L; c = false; v = false }
            }
            // bitfield
            (w and 0x1F800000) == 0x13000000 -> execBitfield(w)
            // extract
            (w and 0x1FA00000) == 0x13800000 -> {
                val lsb = bits(w, 15, 10)
                if (w32 == (bits(w, 22, 22) == 1)) throw SimFault("extr N")
                val size = if (w32) 32 else 64
                val hi = mask(w32, rd(rnI)); val lo = mask(w32, rd(rmI))
                wr(rdI, if (lsb == 0) lo else mask(w32, (lo ushr lsb) or (hi shl (size - lsb))))
            }
            // data processing (2 source)
            (w and 0x5FE00000) == 0x1AC00000 -> {
                val opcode = bits(w, 15, 10)
                val a = mask(w32, rd(rnI)); val b = mask(w32, rd(rmI))
                val size = if (w32) 32 else 64
                val res = when (opcode) {
                    2 -> if (b == 0L) 0L else java.lang.Long.divideUnsigned(a, b)
                    3 -> if (b == 0L) 0L else {
                        val sa = if (w32) a.toInt().toLong() else a; val sb = if (w32) b.toInt().toLong() else b
                        if (sb == -1L) -sa else sa / sb
                    }
                    8 -> shiftVal(a, 0, (b % size).toInt(), w32)
                    9 -> shiftVal(a, 1, (b % size).toInt(), w32)
                    10 -> shiftVal(a, 2, (b % size).toInt(), w32)
                    11 -> shiftVal(a, 3, (b % size).toInt(), w32)
                    else -> throw SimFault("dp2 opcode $opcode")
                }
                wr(rdI, mask(w32, res))
            }
            // data processing (3 source)
            (w and 0x1F000000) == 0x1B000000 -> {
                val op31 = bits(w, 23, 21); val o0 = bits(w, 15, 15); val raI = bits(w, 14, 10)
                val a = rd(rnI); val b = rd(rmI); val acc = rd(raI)
                fun uBig(v: Long) = BigInteger.valueOf(v).let { if (it.signum() < 0) it.add(BigInteger.ONE.shiftLeft(64)) else it }
                when (op31) {
                    0 -> wr(rdI, mask(w32, if (o0 == 0) acc + a * b else acc - a * b))
                    1 -> { if (w32) throw SimFault("smaddl 32"); wr(rdI, if (o0 == 0) acc + a.toInt().toLong() * b.toInt().toLong() else acc - a.toInt().toLong() * b.toInt().toLong()) }
                    5 -> { if (w32) throw SimFault("umaddl 32"); wr(rdI, if (o0 == 0) acc + (a and 0xFFFFFFFFL) * (b and 0xFFFFFFFFL) else acc - (a and 0xFFFFFFFFL) * (b and 0xFFFFFFFFL)) }
                    2 -> wr(rdI, BigInteger.valueOf(a).multiply(BigInteger.valueOf(b)).shiftRight(64).toLong())
                    6 -> wr(rdI, uBig(a).multiply(uBig(b)).shiftRight(64).toLong())
                    else -> throw SimFault("dp3 op31 $op31")
                }
            }
            // data processing (1 source)
            (w and 0x5FE00000) == 0x5AC00000 -> {
                val opcode = bits(w, 15, 10); val a = mask(w32, rd(rnI)); val size = if (w32) 32 else 64
                fun revBytes(value: Long, nb: Int): Long { var out = 0L; for (k in 0 until nb) out = (out shl 8) or ((value ushr (8 * k)) and 0xFF); return out }
                wr(rdI, when (opcode) {
                    4 -> (if (w32) Integer.numberOfLeadingZeros(a.toInt()) else java.lang.Long.numberOfLeadingZeros(a)).toLong()
                    1 -> { var out = 0L; for (h in 0 until size / 16) out = out or (revBytes((a ushr (16 * h)) and 0xFFFF, 2) shl (16 * h)); out }
                    2 -> if (w32) revBytes(a, 4) else revBytes(a ushr 0, 4) or (revBytes(a ushr 32, 4) shl 32)
                    3 -> if (w32) throw SimFault("rev opcode 3 with sf=0") else revBytes(a, 8)
                    else -> throw SimFault("dp1 opcode $opcode")
                })
            }
            // conditional select
            (w and 0x1FE00000) == 0x1A800000 -> {
                val op = bits(w, 30, 30); val op2 = bits(w, 11, 10); val cnd = bits(w, 15, 12)
                if (bits(w, 29, 29) != 0 || op2 > 1) throw SimFault("csel variant")
                val a = rd(rnI); val b = rd(rmI)
                val res = if (cond(cnd)) a else when (op * 2 + op2) { 0 -> b; 1 -> b + 1; 2 -> b.inv(); else -> -b }
                wr(rdI, mask(w32, res))
            }
            // load/store register, unsigned immediate
            (w and 0x3B000000) == 0x39000000 -> {
                val size = bits(w, 31, 30); val opc = bits(w, 23, 22); val off = bits(w, 21, 10).toLong() shl size
                val addr = rdSp(rnI) + off; val nbytes = 1 shl size
                when (opc) {
                    0 -> mem.write(addr, nbytes, rd(rdI))
                    1 -> wr(rdI, mem.read(addr, nbytes))
                    2, 3 -> {
                        val raw = mem.read(addr, nbytes); val sh = 64 - 8 * nbytes
                        val sx = (raw shl sh) shr sh
                        wr(rdI, if (opc == 2) sx else mask(true, sx))
                    }
                }
            }
            // load/store pair (64-bit)
            (w and 0x3E000000) == 0x28000000 -> {
                if (bits(w, 31, 30) != 2) throw SimFault("pair size")
                val mode = bits(w, 24, 23); val load = bits(w, 22, 22) == 1
                val imm7 = (bits(w, 21, 15) shl 25) shr 25; val rt2 = bits(w, 14, 10)
                val off = imm7.toLong() * 8
                val base = rdSp(rnI)
                val addr = if (mode == 1) base else base + off
                if (load) { wr(rdI, mem.read(addr, 8)); wr(rt2, mem.read(addr + 8, 8)) } else { mem.write(addr, 8, rd(rdI)); mem.write(addr + 8, 8, rd(rt2)) }
                if (mode == 1 || mode == 3) wrSp(rnI, base + off)
            }
            // unconditional branch (immediate)
            (w and 0x7C000000) == 0x14000000 -> {
                val off = ((w shl 6) shr 6).toLong() * 4
                if (w < 0) x[30] = pc + 4
                next = pc + off
            }
            // conditional branch
            (w and 0xFF000010.toInt()) == 0x54000000 -> {
                val off = (((w ushr 5) and 0x7FFFF) shl 13 shr 13).toLong() * 4
                if (cond(w and 0xF)) next = pc + off
            }
            // compare and branch
            (w and 0x7E000000) == 0x34000000 -> {
                val nz = bits(w, 24, 24); val off = (((w ushr 5) and 0x7FFFF) shl 13 shr 13).toLong() * 4
                val value = mask(w32, rd(rdI))
                if ((value == 0L) == (nz == 0)) next = pc + off
            }
            // branch register
            (w and 0xFFFFFC1F.toInt()) == 0xD61F0000.toInt() -> next = branchTo(rd(rnI), link = false)
            (w and 0xFFFFFC1F.toInt()) == 0xD63F0000.toInt() -> { val t = rd(rnI); next = branchTo(t, link = true) }
            (w and 0xFFFFFC1F.toInt()) == 0xD65F0000.toInt() -> next = rd(rnI)
            else -> throw SimFault("unsupported instruction word %08x at 0x%x".format(w, pc))
        }
        pc = next
    }

    private fun branchTo(target: Long, link: Boolean): Long {
        val stub = stubs[target]
        if (stub != null) { stub(this); return pc + 4 } // behaves like a call that returns immediately (BLR) / tail call (BR is not used for stubs)
        if (link) x[30] = pc + 4
        return target
    }

    /** Calls a function at [entry] with up to 8 integer arguments until it returns to [RETURN_ADDRESS]. */
    fun call(entry: Long, args: LongArray, stackTop: Long, maxInstructions: Long = 5_000_000): Long {
        for (i in args.indices) x[i] = args[i]
        sp = stackTop; x[30] = RETURN_ADDRESS; pc = entry
        val start = executed
        while (pc != RETURN_ADDRESS) {
            if (executed - start > maxInstructions) throw SimFault("instruction budget exceeded")
            step()
        }
        return x[0]
    }
}
