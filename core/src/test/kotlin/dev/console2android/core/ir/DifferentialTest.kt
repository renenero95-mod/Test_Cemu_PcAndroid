package dev.console2android.core.ir

import dev.console2android.core.arm64.A64CodeGen
import dev.console2android.core.arm64.NativeExecutor
import dev.console2android.core.arm64.NativeOutcome
import dev.console2android.core.ppc.Spr
import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1Image
import dev.console2android.core.ppc.PpcAsm as A
import dev.console2android.core.ppc.PpcInterpreter
import dev.console2android.core.ppc.PpcState
import dev.console2android.core.ppc.RunResult
import dev.console2android.core.ppc.StopKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** Interpreter (oracle) vs. translated IR must be observably identical: stop, exit code, detail, steps, registers, memory, output. */
class DifferentialTest {
    class Pair2(val ref: RunResult, val ir: ExecutionOutcome, val tr: TranslationResult, val nat: NativeOutcome)

    private fun both(words: IntArray, data: ByteArray = ByteArray(0), maxSteps: Long = 20_000, addr32: Boolean = false, init: (PpcState) -> Unit = {}): Pair2 {
        val img = Fx1Image(0, A.assemble(*words), data)
        val s1 = Fx1.initialState(img).also(init)
        val ref = PpcInterpreter(Fx1.newMemory(img, addr32)).run(s1, maxSteps)
        val tr = PpcTranslator.translate(img.code, Fx1.CODE_BASE, Fx1.CODE_BASE + img.entryOffset)
        val s2 = Fx1.initialState(img).also(init)
        val ir = IrExecutor(tr.program, Fx1.newMemory(img, addr32)).run(s2, maxSteps)
        val np = A64CodeGen(addr32).compile(tr.program)
        val s3 = Fx1.initialState(img).also(init)
        val nat = NativeExecutor(np, Fx1.newMemory(img, addr32)).run(s3, maxSteps)
        return Pair2(ref, ir, tr, nat)
    }

    private fun assertSame(p: Pair2, label: String = "") {
        assertEquals("$label stop", p.ref.stop, p.ir.run.stop)
        assertEquals("$label exit", p.ref.exitCode, p.ir.run.exitCode)
        assertEquals("$label detail", p.ref.detail, p.ir.run.detail)
        assertEquals("$label steps", p.ref.steps, p.ir.run.steps)
        assertEquals("$label state", p.ref.state, p.ir.run.state)
        assertEquals("$label output", p.ref.output, p.ir.run.output)
        assertEquals("$label memory", p.ref.memoryDigest, p.ir.run.memoryDigest)
        // the ARM64 backend (run in the A64 simulator) must be indistinguishable from the interpreter as well
        assertEquals("$label native stop", p.ref.stop, p.nat.run.stop)
        assertEquals("$label native exit", p.ref.exitCode, p.nat.run.exitCode)
        assertEquals("$label native detail", p.ref.detail, p.nat.run.detail)
        assertEquals("$label native steps", p.ref.steps, p.nat.run.steps)
        assertEquals("$label native state", p.ref.state, p.nat.run.state)
        assertEquals("$label native output", p.ref.output, p.nat.run.output)
        assertEquals("$label native memory", p.ref.memoryDigest, p.nat.run.memoryDigest)
    }

    private val exit = intArrayOf(A.li(0, 2), A.sc())

    @Test fun sumLoop() {
        val p = both(intArrayOf(
            A.li(3, 0), A.li(4, 10), A.mtctr(4), A.li(5, 0), A.addi(5, 5, 1), A.add(3, 3, 5), A.bdnz(-8),
            A.li(0, 1), A.sc(), A.li(3, 0), A.li(0, 2), A.sc(),
        ))
        assertSame(p); assertEquals(listOf(55), p.ir.run.output); assertEquals(0L, p.ir.fallbackSteps)
    }

    @Test fun callReturn() {
        val p = both(intArrayOf(A.li(3, 20), A.bl(20), A.li(0, 1), A.sc(), A.li(0, 2), A.sc(), A.addi(3, 3, 22), A.blr()))
        assertSame(p); assertEquals(42, p.ir.run.exitCode); assertEquals(0L, p.ir.fallbackSteps)
    }

    @Test fun fibonacciWithMemory() {
        // data[0..] = results; computes fib(1..12) into memory and prints the last
        val p = both(intArrayOf(
            A.lis(11, 0x2000), A.li(3, 0), A.li(4, 1), A.li(6, 12), A.mtctr(6), A.li(7, 0),
            /*loop*/ A.add(5, 3, 4), A.mr(3, 4), A.mr(4, 5), A.stw(5, 0, 11), A.addi(11, 11, 4), A.bdnz(-20),
            A.mr(3, 5), A.li(0, 1), A.sc(), A.li(3, 0), A.li(0, 2), A.sc(),
        ), data = ByteArray(64))
        assertSame(p); assertEquals(listOf(233), p.ir.run.output)
    }

    @Test fun reachableUnsupportedInstructionTraps() {
        val p = both(intArrayOf(A.li(3, 1), 0x00000000, *exit))
        assertSame(p); assertEquals(StopKind.UNSUPPORTED, p.ir.run.stop)
        assertEquals(1, p.tr.unsupported.size)
        assertTrue(p.tr.events.any { it.code == "PPC-UNSUPPORTED-INSN" })
    }

    @Test fun unreachableUnsupportedWordIsNotTranslatedAndNotReported() {
        val p = both(intArrayOf(A.li(3, 5), A.b(12), 0x00000000, 0x00000000, *exit))
        assertSame(p); assertEquals(StopKind.EXIT, p.ir.run.stop); assertTrue(p.tr.unsupported.isEmpty())
    }

    @Test fun faultsMatch() {
        for (w in listOf(
            intArrayOf(A.li(3, 0), A.lwz(4, 0, 3)), intArrayOf(A.li(3, 0), A.stw(4, 0, 3)), intArrayOf(A.lis(3, 0x1000), A.stw(4, 0, 3)),
            intArrayOf(A.lis(3, 0x2000), A.lwz(4, 2, 3)), intArrayOf(A.b(0x100000)), intArrayOf(A.nop()), intArrayOf(A.li(0, 7), A.sc()),
        )) assertSame(both(w, ByteArray(16)), w.joinToString { "%08x".format(it) })
    }

    @Test fun stepLimitMatchesExactly() {
        for (limit in listOf(1L, 2L, 3L, 7L, 100L)) assertSame(both(intArrayOf(A.li(3, 0), A.addi(3, 3, 1), A.b(-4)), maxSteps = limit), "limit=$limit")
        // limit exactly at a terminator and exactly at an op
        for (limit in 1L..12L) assertSame(both(intArrayOf(A.li(3, 3), A.mtctr(3), A.bdnz(0), *exit), maxSteps = limit), "limit=$limit")
    }

    @Test fun indirectReturnToUntranslatedAddressFallsBackToInterpreterExplicitly() {
        // mtlr to an address that is code but not statically reachable; blr then lands there.
        val target = Fx1.CODE_BASE + 24
        val p = both(intArrayOf(
            A.lis(3, (target ushr 16).toInt()), A.ori(3, 3, (target and 0xFFFF).toInt()), A.mtlr(3), A.blr(), A.nop(), A.nop(),
            /*24*/ A.li(3, 9), A.li(0, 1), A.sc(), A.li(3, 0), A.li(0, 2), A.sc(),
        ))
        assertSame(p)
        assertTrue("fallback must be counted, not silent", p.ir.fallbackSteps > 0)
        assertEquals(p.ir.fallbackSteps, p.ir.fallbackPcs.size.toLong())
        assertEquals(listOf(9), p.ir.run.output)
    }

    @Test fun fixedConditionMatrix() {
        val cmps = listOf(A.cmpwi(0, 4, 5), A.cmpwi(0, 4, 6), A.cmpwi(0, 4, 4), A.cmplwi(0, 4, 5), A.cmpw(0, 4, 3), A.cmplw(0, 3, 4))
        val brs = listOf(A.beq(0, 8), A.bne(0, 8), A.blt(0, 8), A.bge(0, 8), A.bgt(0, 8), A.ble(0, 8), A.bdnz(8), A.bc(0, 2, 8), A.bc(2, 2, 8), A.bc(8, 2, 8), A.bc(10, 2, 8), A.bc(20, 0, 8))
        for (c in cmps) for (b in brs) for (ctr in listOf(0L, 1L, 2L)) {
            assertSame(both(intArrayOf(A.li(3, -1), A.li(4, 5), c, b, A.li(6, 1), *exit)) { it.ctr = ctr }, "c=%08x b=%08x ctr=$ctr".format(c, b))
        }
    }

    // -------- randomized differential testing (seeded, reproducible) --------

    private fun randomProgram(rnd: Random): IntArray {
        val n = 8 + rnd.nextInt(40)
        val out = ArrayList<Int>()
        out += A.lis(11, 0x2000) // r11 = data base (some programs clobber it on purpose later)
        fun r() = 3 + rnd.nextInt(8)  // r3..r10
        fun simm() = rnd.nextInt(65536) - 32768
        for (i in 0 until n) {
            val remaining = n - i
            out += when (rnd.nextInt(90)) {
                82 -> A.mffs(rnd.nextInt(8), rnd.nextBoolean())
                83 -> A.mtfsf(if (rnd.nextInt(8) == 0) rnd.nextInt(256) else rnd.nextInt(64) shl 2, rnd.nextInt(8), rnd.nextBoolean())
                84 -> A.mtfsfi(rnd.nextInt(7), rnd.nextInt(16), rnd.nextBoolean())
                85 -> if (rnd.nextBoolean()) A.mtfsb1(8 + rnd.nextInt(16), rnd.nextBoolean()) else A.mtfsb0(rnd.nextInt(32), rnd.nextBoolean())
                86 -> if (rnd.nextInt(4) == 0) A.mtfsb1(rnd.nextInt(32)) else A.mtfsb1(8 + rnd.nextInt(16))
                87 -> A.mtspr(Spr.XER, r())
                88 -> A.mfxer(r())
                89 -> if (rnd.nextInt(4) == 0) A.mtfsfi(7, rnd.nextInt(16)) else A.mtfsfi(rnd.nextInt(7), rnd.nextInt(16))
                68 -> listOf(A.crand(rnd.nextInt(32), rnd.nextInt(32), rnd.nextInt(32)), A.cror(rnd.nextInt(32), rnd.nextInt(32), rnd.nextInt(32)), A.crxor(rnd.nextInt(32), rnd.nextInt(32), rnd.nextInt(32)),
                    A.crnor(rnd.nextInt(32), rnd.nextInt(32), rnd.nextInt(32)), A.creqv(rnd.nextInt(32), rnd.nextInt(32), rnd.nextInt(32)), A.crnand(rnd.nextInt(32), rnd.nextInt(32), rnd.nextInt(32)),
                    A.crandc(rnd.nextInt(32), rnd.nextInt(32), rnd.nextInt(32)), A.crorc(rnd.nextInt(32), rnd.nextInt(32), rnd.nextInt(32)))[rnd.nextInt(8)]
                69 -> A.mcrf(rnd.nextInt(8), rnd.nextInt(8))
                70 -> A.mfcr(r())
                71 -> A.mtcrf(if (rnd.nextBoolean()) 255 else rnd.nextInt(256), r())
                72 -> A.mfxer(r())
                73 -> listOf(A.sync(), A.eieio(), A.isync(), A.dcbt(r(), r()), A.icbi(0, r()))[rnd.nextInt(5)]
                74 -> A.lwbrx(r(), 11, r())
                75 -> A.lhbrx(r(), 11, r())
                76 -> A.ldbrx(r(), 11, r())
                77 -> listOf(A.stwbrx(r(), 11, r()), A.sthbrx(r(), 11, r()), A.stdbrx(r(), 11, r()))[rnd.nextInt(3)]
                78 -> A.lwarx(r(), 11, r())
                79 -> A.ldarx(r(), 11, r())
                80 -> A.stwcx(r(), 11, r())
                81 -> A.stdcx(r(), 11, r())
                0 -> A.addi(r(), if (rnd.nextBoolean()) 0 else r(), simm())
                1 -> A.addis(r(), if (rnd.nextBoolean()) 0 else r(), simm())
                2 -> A.ori(r(), r(), rnd.nextInt(65536))
                3 -> A.add(r(), r(), r(), rnd.nextBoolean())
                4 -> A.subf(r(), r(), r(), rnd.nextBoolean())
                5 -> A.and(r(), r(), r(), rnd.nextBoolean())
                6 -> A.or(r(), r(), r(), rnd.nextBoolean())
                7 -> A.cmpwi(rnd.nextInt(8), r(), simm())
                8 -> A.cmplwi(rnd.nextInt(8), r(), rnd.nextInt(65536))
                9 -> if (rnd.nextBoolean()) A.cmpw(rnd.nextInt(8), r(), r()) else A.cmplw(rnd.nextInt(8), r(), r())
                10 -> A.lwz(r(), 4 * rnd.nextInt(16), if (rnd.nextInt(12) == 0) r() else 11)
                11 -> A.stw(r(), 4 * rnd.nextInt(16), if (rnd.nextInt(12) == 0) r() else 11)
                12 -> A.stw(r(), -4 * (1 + rnd.nextInt(8)), 1)
                13 -> if (rnd.nextBoolean()) A.mtctr(r()) else A.mtlr(r())
                14 -> if (rnd.nextBoolean()) A.mflr(r()) else A.mfspr(r(), 9)
                15 -> listOf(
                    A.addic(r(), r(), simm()), A.addicDot(r(), r(), simm()), A.subfic(r(), r(), simm()),
                    A.addc(r(), r(), r(), rnd.nextBoolean()), A.adde(r(), r(), r(), rnd.nextBoolean()), A.addze(r(), r(), rnd.nextBoolean()),
                    A.subfc(r(), r(), r(), rnd.nextBoolean()), A.subfe(r(), r(), r(), rnd.nextBoolean()),
                )[rnd.nextInt(8)]
                32 -> when (rnd.nextInt(3)) {
                    0 -> A.srawi(r(), r(), rnd.nextInt(32), rnd.nextBoolean())
                    1 -> A.sraw(r(), r(), r(), rnd.nextBoolean())
                    else -> if (rnd.nextBoolean()) A.divw(r(), r(), r()) else A.divwu(r(), r(), r())
                }
                33 -> { // update forms; r11 (data base) is used as rA, rD/rS may collide with it on purpose
                    val d = rnd.nextInt(8) * 4
                    listOf(A.lwzu(r(), d, 11), A.lbzu(r(), d + rnd.nextInt(4), 11), A.lhzu(r(), d, 11), A.lhau(r(), d, 11), A.stwu(r(), d, 11), A.stbu(r(), d, 11), A.sthu(r(), d, 11))[rnd.nextInt(7)]
                }
                34 -> listOf(A.lwzux(r(), 11, r()), A.lbzux(r(), 11, r()), A.lhzux(r(), 11, r()), A.lhaux(r(), 11, r()), A.stwux(r(), 11, r()), A.stbux(r(), 11, r()), A.sthux(r(), 11, r()))[rnd.nextInt(7)]
                35 -> A.lis(11, 0x2000) // re-establish the data base after update forms moved it
                36 -> listOf(A.nor(r(), r(), r(), rnd.nextBoolean()), A.nand(r(), r(), r(), rnd.nextBoolean()), A.andc(r(), r(), r(), rnd.nextBoolean()),
                    A.orc(r(), r(), r(), rnd.nextBoolean()), A.eqv(r(), r(), r(), rnd.nextBoolean()), A.mulhw(r(), r(), r()), A.mulhwu(r(), r(), r()),
                    A.extsw(r(), r(), rnd.nextBoolean()))[rnd.nextInt(8)]
                37 -> if (rnd.nextBoolean()) A.rlwnm(r(), r(), r(), rnd.nextInt(32), rnd.nextInt(32), rnd.nextBoolean()) else A.rlwimi(r(), r(), rnd.nextInt(32), rnd.nextInt(32), rnd.nextInt(32), rnd.nextBoolean())
                38 -> listOf(A.cmpd(rnd.nextInt(8), r(), r()), A.cmpld(rnd.nextInt(8), r(), r()), A.cmpdi(rnd.nextInt(8), r(), simm()), A.cmpldi(rnd.nextInt(8), r(), rnd.nextInt(65536)))[rnd.nextInt(4)]
                39 -> { // doubleword accesses, mostly aligned, sometimes not
                    val d = 8 * rnd.nextInt(6) + (if (rnd.nextInt(12) == 0) 4 else 0)
                    listOf(A.ld(r(), d, 11), A.lwa(r(), d, 11), A.std(r(), d, 11), A.ldx(r(), 11, r()), A.lwax(r(), 11, r()), A.stdx(r(), 11, r()),
                        A.ldu(r(), d, 11), A.stdu(r(), d, 11), A.ldux(r(), 11, r()), A.lwaux(r(), 11, r()), A.stdux(r(), 11, r()))[rnd.nextInt(11)]
                }
                40 -> {
                    val sh = rnd.nextInt(64); val m = rnd.nextInt(64); val rc = rnd.nextBoolean()
                    listOf(A.rldicl(r(), r(), sh, m, rc), A.rldicr(r(), r(), sh, m, rc), A.rldic(r(), r(), sh, m, rc), A.rldimi(r(), r(), sh, m, rc),
                        A.rldcl(r(), r(), r(), m, rc), A.rldcr(r(), r(), r(), m, rc))[rnd.nextInt(6)]
                }
                41 -> listOf(A.sld(r(), r(), r(), rnd.nextBoolean()), A.srd(r(), r(), r(), rnd.nextBoolean()), A.srad(r(), r(), r(), rnd.nextBoolean()),
                    A.sradi(r(), r(), rnd.nextInt(64), rnd.nextBoolean()), A.cntlzd(r(), r(), rnd.nextBoolean()), A.divd(r(), r(), r()), A.divdu(r(), r(), r()),
                    A.mulhd(r(), r(), r(), rnd.nextBoolean()), A.mulhdu(r(), r(), r(), rnd.nextBoolean()))[rnd.nextInt(9)]
                42 -> if (rnd.nextBoolean()) A.lmw(26 + rnd.nextInt(6), 4 * rnd.nextInt(8), 11) else A.stmw(26 + rnd.nextInt(6), 4 * rnd.nextInt(8), 11)
                43 -> {
                    fun fr() = rnd.nextInt(8)
                    val d = 8 * rnd.nextInt(6) + (if (rnd.nextInt(12) == 0) 4 else 0)
                    listOf(
                        A.lfd(fr(), d, 11), A.lfs(fr(), d, 11), A.stfd(fr(), d, 11), A.stfs(fr(), d, 11), A.lfdu(fr(), d, 11), A.stfdu(fr(), d, 11), A.lfdx(fr(), 11, r()), A.stfsx(fr(), 11, r()),
                        A.fadd(fr(), fr(), fr()), A.fsub(fr(), fr(), fr()), A.fmul(fr(), fr(), fr()), A.fdiv(fr(), fr(), fr()), A.fsqrt(fr(), fr()),
                        A.fadds(fr(), fr(), fr()), A.fmuls(fr(), fr(), fr()), A.fdivs(fr(), fr(), fr()), A.fsqrts(fr(), fr()),
                        A.fmadd(fr(), fr(), fr(), fr()), A.fmsub(fr(), fr(), fr(), fr(), true), A.fnmadd(fr(), fr(), fr(), fr()), A.fnmsub(fr(), fr(), fr(), fr(), true), A.fsel(fr(), fr(), fr(), fr()),
                        A.fmr(fr(), fr()), A.fneg(fr(), fr()), A.fabs(fr(), fr()), A.fnabs(fr(), fr()), A.frsp(fr(), fr()), A.fctiw(fr(), fr()), A.fctiwz(fr(), fr()), A.fctid(fr(), fr()),
                        A.fctidz(fr(), fr()), A.fcfid(fr(), fr()), A.fcmpu(rnd.nextInt(8), fr(), fr()), A.fcmpo(rnd.nextInt(8), fr(), fr()),
                    )[rnd.nextInt(34)]
                }
                16 -> A.mulli(r(), r(), simm())
                17 -> listOf(A.xori(r(), r(), rnd.nextInt(65536)), A.xoris(r(), r(), rnd.nextInt(65536)), A.oris(r(), r(), rnd.nextInt(65536)))[rnd.nextInt(3)]
                18 -> if (rnd.nextBoolean()) A.andiDot(r(), r(), rnd.nextInt(65536)) else A.andisDot(r(), r(), rnd.nextInt(65536))
                19 -> listOf(A.xor(r(), r(), r(), rnd.nextBoolean()), A.mullw(r(), r(), r(), rnd.nextBoolean()), A.mulld(r(), r(), r(), rnd.nextBoolean()))[rnd.nextInt(3)]
                20 -> listOf(A.neg(r(), r(), rnd.nextBoolean()), A.extsb(r(), r(), rnd.nextBoolean()), A.extsh(r(), r(), rnd.nextBoolean()), A.cntlzw(r(), r(), rnd.nextBoolean()))[rnd.nextInt(4)]
                21 -> if (rnd.nextBoolean()) A.slw(r(), r(), r(), rnd.nextBoolean()) else A.srw(r(), r(), r(), rnd.nextBoolean())
                22, 23 -> A.rlwinm(r(), r(), rnd.nextInt(32), rnd.nextInt(32), rnd.nextInt(32), rnd.nextBoolean())
                24 -> A.lbz(r(), rnd.nextInt(64), if (rnd.nextInt(12) == 0) r() else 11)
                25 -> if (rnd.nextBoolean()) A.lhz(r(), 2 * rnd.nextInt(32), 11) else A.lha(r(), 2 * rnd.nextInt(32) + (if (rnd.nextInt(15) == 0) 1 else 0), 11)
                26 -> A.stb(r(), rnd.nextInt(64), 11)
                27 -> A.sth(r(), 2 * rnd.nextInt(32), 11)
                28 -> listOf(A.lwzx(r(), 11, r()), A.lbzx(r(), 11, r()), A.lhzx(r(), 11, r()), A.lhax(r(), 11, r()))[rnd.nextInt(4)]
                29 -> listOf(A.stwx(r(), 11, r()), A.stbx(r(), 11, r()), A.sthx(r(), 11, r()))[rnd.nextInt(3)]
                30 -> A.li(r(), rnd.nextInt(16) * 4) // small indices make the indexed accesses above hit the data region
                31 -> if (rnd.nextInt(6) == 0) A.bctr() else A.bcctr(listOf(12, 4)[rnd.nextInt(2)], rnd.nextInt(32), rnd.nextInt(4) == 0)
                else -> { // forward conditional/unconditional branch within the program (always terminates)
                    val skip = 1 + rnd.nextInt(minOf(3, remaining))
                    when (rnd.nextInt(4)) {
                        0 -> A.b(4 * (skip + 1))
                        1 -> A.bc(listOf(12, 4, 16, 18, 8, 0, 10, 2, 20)[rnd.nextInt(9)], rnd.nextInt(32), 4 * (skip + 1), rnd.nextInt(5) == 0)
                        2 -> A.beq(rnd.nextInt(8), 4 * (skip + 1))
                        else -> A.bgt(rnd.nextInt(8), 4 * (skip + 1))
                    }
                }
            }
        }
        out.addAll(listOf(A.li(0, 1), A.mr(3, r()), A.sc(), A.li(0, 2), A.sc()))
        return out.toIntArray()
    }

    @Test fun randomPrograms() {
        var exits = 0; var faults = 0; var nativeSteps = 0L; var allSteps = 0L
        for (seed in 1L..900L) {
            val rnd = Random(seed)
            val words = randomProgram(rnd)
            val regs = LongArray(32) { rnd.nextLong() }
            val fregs = LongArray(8) { fpEdge[rnd.nextInt(fpEdge.size)] }
            val p = both(words, ByteArray(64) { rnd.nextInt().toByte() }, maxSteps = 5_000) { s -> for (i in 3..10) s.gpr[i] = regs[i]; s.ctr = regs[0] and 7; s.lr = regs[1]; s.cr = regs[2].toInt(); s.ca = regs[3] < 0; s.fpscr = regs[4].toInt() and 0xFFFFFF00.toInt() and 0x9FFFFFFF.toInt(); for (i in 0..7) s.fpr[i] = fregs[i] }
            assertSame(p, "seed=$seed")
            if (p.ir.run.stop == StopKind.EXIT) exits++ else faults++
            nativeSteps += p.nat.nativeSteps; allSteps += p.nat.run.steps
            System.getenv("C2A_DUMP_DIR")?.let { dir ->
                val img = Fx1Image(0, A.assemble(*words), ByteArray(0))
                val np = A64CodeGen(false).compile(PpcTranslator.translate(img.code, Fx1.CODE_BASE, Fx1.CODE_BASE + img.entryOffset).program)
                java.io.File(dir, "seed$seed.bin").writeBytes(np.code)
            }
        }
        assertTrue("generator should reach both normal exits and faults ($exits/$faults)", exits > 50 && faults > 20)
        assertTrue("most random steps must really run as generated ARM64 code ($nativeSteps of $allSteps)", nativeSteps * 100 > allSteps * 60)
    }

    @Test fun randomWordsDecodeAndExecuteIdentically() {
        val rnd = Random(2026)
        var unsupported = 0
        repeat(4000) { i ->
            val w = if (i % 2 == 0) rnd.nextInt() else (rnd.nextInt(64) shl 26) or (rnd.nextInt() and 0x03FFFFFF)
            val regs = LongArray(32) { rnd.nextLong() }
            val p = both(intArrayOf(w, *exit), ByteArray(64), maxSteps = 100) { s -> for (k in 1..31) s.gpr[k] = regs[k]; s.gpr[1] = Fx1.STACK_TOP - 0x20; s.ctr = regs[2] and 3 }
            assertSame(p, "word=%08x".format(w))
            if (p.ir.run.stop == StopKind.UNSUPPORTED) unsupported++
        }
        assertTrue(unsupported > 1000)
    }

    // -------- ISA-2 additions: edge-value matrix and indirect branches --------

    private fun d(v: Double) = v.toRawBits()
    private val fpEdge: List<Long> = listOf(
        d(0.0), d(-0.0), d(1.0), d(-1.0), d(0.5), d(1.5), d(2.5), d(-2.5), d(3.5), d(0.1), d(1e300), d(-1e300), d(1e-300), d(Double.MIN_VALUE), d(java.lang.Double.MAX_VALUE),
        d(Double.POSITIVE_INFINITY), d(Double.NEGATIVE_INFINITY), 0x7FF8_0000_0000_0000L, 0x7FF4_0000_0000_0001L, 0x7FF0_0000_0000_0001L, 0xFFF8_0000_0000_1234uL.toLong(), d(2147483648.0), d(-2147483649.0), d(4294967296.0),
        d(9.223372036854775807E18), d(-9.223372036854775808E18), d(1e30), d(3.0), d(0.1f.toDouble()), d(16777217.0), d(1.0 + Math.ulp(1.0)), d(1.0 - Math.ulp(1.0) / 2),
        (1L shl 53) + 1, 5L, -5L, Long.MIN_VALUE, Long.MAX_VALUE, (1L shl 53) + 3, d(Float.MAX_VALUE.toDouble() * 2.0), d(1.401298464324817e-45), d(1.17549435e-38),
    )
    private val edge = listOf(0L, 1L, -1L, 0x7FFF_FFFFL, 0x8000_0000L, 0xFFFF_FFFFL, 0x1_0000_0000L, 0x1_8000_0001L, Long.MIN_VALUE, Long.MAX_VALUE, 31L, 32L, 33L, 63L, 64L, 65L)

    @Test fun newInstructionsOnEdgeValuesMatchTheReferenceInterpreter() {
        val ops = listOf<(Boolean) -> Int>(
            { rc -> A.xor(5, 3, 4, rc) }, { rc -> A.mullw(5, 3, 4, rc) }, { rc -> A.mulld(5, 3, 4, rc) }, { rc -> A.neg(5, 3, rc) },
            { rc -> A.extsb(5, 3, rc) }, { rc -> A.extsh(5, 3, rc) }, { rc -> A.cntlzw(5, 3, rc) }, { rc -> A.slw(5, 3, 4, rc) }, { rc -> A.srw(5, 3, 4, rc) },
            { rc -> A.rlwinm(5, 3, 0, 0, 31, rc) }, { rc -> A.rlwinm(5, 3, 5, 3, 20, rc) }, { rc -> A.rlwinm(5, 3, 31, 28, 3, rc) },
            { rc -> A.rlwinm(5, 3, 17, 31, 0, rc) }, { rc -> A.rlwinm(5, 3, 9, 9, 9, rc) }, { rc -> A.rlwinm(5, 3, 1, 0, 0, rc) },
        )
        var n = 0
        for (op in ops) for (rc in listOf(false, true)) for (a in edge) for (b in edge) {
            assertSame(both(intArrayOf(op(rc), *exit)) { it.gpr[3] = a; it.gpr[4] = b }, "op=%08x a=%x b=%x".format(op(rc), a, b)); n++
        }
        for (imm in listOf(-32768, -1, 0, 1, 10, 32767)) for (a in edge) {
            assertSame(both(intArrayOf(A.mulli(5, 3, imm), *exit)) { it.gpr[3] = a }, "mulli $imm a=%x".format(a))
        }
        for (imm in listOf(0, 1, 0x00FF, 0x8000, 0xFFFF)) for (a in edge) for (w in listOf(
            A.andiDot(5, 3, imm), A.andisDot(5, 3, imm), A.xori(5, 3, imm), A.xoris(5, 3, imm), A.oris(5, 3, imm),
        )) assertSame(both(intArrayOf(w, *exit)) { it.gpr[3] = a }, "w=%08x a=%x".format(w, a))
        assertTrue(n > 7000)
    }

    @Test fun carryShiftAndDivideMatchOnEdgeValuesAndBothCarryStates() {
        val ops = listOf<(Boolean) -> Int>(
            { rc -> A.addc(5, 3, 4, rc) }, { rc -> A.adde(5, 3, 4, rc) }, { rc -> A.addze(5, 3, rc) },
            { rc -> A.subfc(5, 3, 4, rc) }, { rc -> A.subfe(5, 3, 4, rc) },
            { rc -> A.sraw(5, 3, 4, rc) }, { rc -> A.srawi(5, 3, 0, rc) }, { rc -> A.srawi(5, 3, 1, rc) }, { rc -> A.srawi(5, 3, 31, rc) },
            { _ -> A.divw(5, 3, 4) }, { _ -> A.divwu(5, 3, 4) },
        )
        var n = 0
        for (op in ops) for (rc in listOf(false, true)) for (ca in listOf(false, true)) for (a in edge) for (b in edge) {
            assertSame(both(intArrayOf(op(rc), *exit)) { it.gpr[3] = a; it.gpr[4] = b; it.ca = ca }, "op=%08x ca=$ca a=%x b=%x".format(op(rc), a, b)); n++
        }
        for (imm in listOf(-32768, -1, 0, 1, 32767)) for (a in edge) for (w in listOf(A.addic(5, 3, imm), A.addicDot(5, 3, imm), A.subfic(5, 3, imm)))
            assertSame(both(intArrayOf(w, *exit)) { it.gpr[3] = a }, "w=%08x a=%x".format(w, a))
        assertTrue(n > 5000)
    }

    @Test fun updateFormsMatchIncludingFaultsAndCollidingRegisters() {
        val offsets = listOf(0, 1, 2, 3, 4, 6, 8, 15, -1, 100)
        for (off in offsets) for (w in listOf(
            A.lwzu(5, off, 11), A.lbzu(5, off, 11), A.lhzu(5, off, 11), A.lhau(5, off, 11), A.stwu(3, off, 11), A.stbu(3, off, 11), A.sthu(3, off, 11), A.stwu(11, off, 11),
        )) assertSame(both(intArrayOf(A.lis(11, 0x2000), w, A.lwz(6, 0, 11), *exit), ByteArray(16) { (it * 29 + 0x81).toByte() }) { it.gpr[3] = 0x1_8000_81FFL }, "off=$off w=%08x".format(w))
        for (idx in offsets) for (w in listOf(
            A.lwzux(5, 11, 4), A.lbzux(5, 11, 4), A.lhzux(5, 11, 4), A.lhaux(5, 11, 4), A.stwux(3, 11, 4), A.stbux(3, 11, 4), A.sthux(3, 11, 4),
            A.lwzux(4, 11, 4), A.lhaux(4, 11, 4), A.stwux(4, 11, 4), A.stwux(11, 11, 4), // rB == rD, rS == rB, rS == rA
        )) assertSame(both(intArrayOf(A.lis(11, 0x2000), w, *exit), ByteArray(16) { (it * 11).toByte() }) { it.gpr[3] = 0x1_8000_81FFL; it.gpr[4] = idx.toLong() }, "idx=$idx w=%08x".format(w))
    }

    @Test fun isa4OpsMatchOnEdgeValues() {
        val ops = listOf<(Boolean) -> Int>(
            { rc -> A.nor(5, 3, 4, rc) }, { rc -> A.nand(5, 3, 4, rc) }, { rc -> A.andc(5, 3, 4, rc) }, { rc -> A.orc(5, 3, 4, rc) }, { rc -> A.eqv(5, 3, 4, rc) },
            { _ -> A.mulhw(5, 3, 4) }, { _ -> A.mulhwu(5, 3, 4) }, { rc -> A.extsw(5, 3, rc) },
            { rc -> A.rlwnm(5, 3, 4, 0, 31, rc) }, { rc -> A.rlwnm(5, 3, 4, 7, 20, rc) }, { rc -> A.rlwnm(5, 3, 4, 28, 3, rc) },
            { rc -> A.rlwimi(5, 3, 0, 0, 31, rc) }, { rc -> A.rlwimi(5, 3, 9, 4, 11, rc) }, { rc -> A.rlwimi(5, 3, 30, 28, 3, rc) },
            { _ -> A.cmpd(1, 3, 4) }, { _ -> A.cmpld(1, 3, 4) }, { _ -> A.cmpdi(1, 3, -1) }, { _ -> A.cmpldi(1, 3, 0xFFFF) },
        )
        var n = 0
        for (op in ops) for (rc in listOf(false, true)) for (a in edge) for (b in edge) {
            assertSame(both(intArrayOf(op(rc), *exit)) { it.gpr[3] = a; it.gpr[4] = b; it.gpr[5] = 0x0123_4567_89AB_CDEFL }, "op=%08x a=%x b=%x".format(op(rc), a, b)); n++
        }
        assertTrue(n > 8000)
    }

    @Test fun isa5OpsMatchOnEdgeValues() {
        val ops = listOf<(Boolean) -> Int>(
            { rc -> A.rldicl(5, 3, 0, 0, rc) }, { rc -> A.rldicl(5, 3, 13, 40, rc) }, { rc -> A.rldicl(5, 3, 63, 63, rc) }, { rc -> A.rldicr(5, 3, 8, 55, rc) },
            { rc -> A.rldicr(5, 3, 0, 0, rc) }, { rc -> A.rldic(5, 3, 4, 28, rc) }, { rc -> A.rldic(5, 3, 63, 0, rc) }, { rc -> A.rldimi(5, 3, 8, 48, rc) },
            { rc -> A.rldimi(5, 3, 0, 0, rc) }, { rc -> A.rldimi(5, 3, 32, 32, rc) }, { rc -> A.rldcl(5, 3, 4, 17, rc) }, { rc -> A.rldcr(5, 3, 4, 50, rc) },
            { rc -> A.rldicl(5, 3, 20, 50, rc) }, { rc -> A.rldicr(5, 3, 20, 10, rc) },
            { rc -> A.sld(5, 3, 4, rc) }, { rc -> A.srd(5, 3, 4, rc) }, { rc -> A.srad(5, 3, 4, rc) }, { rc -> A.sradi(5, 3, 0, rc) }, { rc -> A.sradi(5, 3, 1, rc) },
            { rc -> A.sradi(5, 3, 40, rc) }, { rc -> A.sradi(5, 3, 63, rc) }, { rc -> A.cntlzd(5, 3, rc) }, { _ -> A.divd(5, 3, 4) }, { _ -> A.divdu(5, 3, 4) },
            { rc -> A.mulhd(5, 3, 4, rc) }, { rc -> A.mulhdu(5, 3, 4, rc) },
        )
        var n = 0
        for (op in ops) for (rc in listOf(false, true)) for (ca in listOf(false, true)) for (a in edge) for (b in edge) {
            assertSame(both(intArrayOf(op(rc), *exit)) { it.gpr[3] = a; it.gpr[4] = b; it.gpr[5] = 0x0123_4567_89AB_CDEFL; it.ca = ca }, "op=%08x a=%x b=%x".format(op(rc), a, b)); n++
        }
        assertTrue(n > 10000)
        for (amount in 0..130) for (w in listOf(A.sld(5, 3, 4), A.srd(5, 3, 4), A.srad(5, 3, 4), A.rldcl(5, 3, 4, 9), A.rldcr(5, 3, 4, 9)))
            assertSame(both(intArrayOf(w, *exit)) { it.gpr[3] = 0xF234_5678_9ABC_DEF1uL.toLong(); it.gpr[4] = amount.toLong() }, "amount=$amount w=%08x".format(w))
        for (sh in 0..63) for (m in 0..63) for (w in listOf(A.rldicl(5, 3, sh, m), A.rldicr(5, 3, sh, m), A.rldic(5, 3, sh, m), A.rldimi(5, 3, sh, m)))
            assertSame(both(intArrayOf(w, *exit)) { it.gpr[3] = 0xF234_5678_9ABC_DEF1uL.toLong(); it.gpr[5] = 0x0F0F_0F0F_0F0F_0F0FL }, "sh=$sh m=$m w=%08x".format(w))
    }

    @Test fun floatingPointOpsMatchOnEdgeValues() {
        val ops2 = listOf(
            A.fadd(5, 1, 2), A.fsub(5, 1, 2), A.fmul(5, 1, 2), A.fdiv(5, 1, 2), A.fadds(5, 1, 2), A.fsubs(5, 1, 2), A.fmuls(5, 1, 2), A.fdivs(5, 1, 2), A.fcmpu(3, 1, 2), A.fcmpo(4, 1, 2),
        )
        var n = 0
        for (w in ops2) for (a in fpEdge) for (b in fpEdge) { assertSame(both(intArrayOf(w, *exit)) { it.fpr[1] = a; it.fpr[2] = b }, "w=%08x a=%x b=%x".format(w, a, b)); n++ }
        val ops1 = listOf(
            A.fsqrt(5, 1), A.fsqrts(5, 1), A.fmr(5, 1), A.fneg(5, 1), A.fabs(5, 1), A.fnabs(5, 1), A.frsp(5, 1), A.fctiw(5, 1), A.fctiwz(5, 1), A.fctid(5, 1), A.fctidz(5, 1), A.fcfid(5, 1),
        )
        for (w in ops1) for (a in fpEdge) { assertSame(both(intArrayOf(w, *exit)) { it.fpr[1] = a }, "w=%08x a=%x".format(w, a)); n++ }
        val small = fpEdge.filterIndexed { i, _ -> i % 3 != 2 }
        val ops3 = listOf(
            A.fmadd(5, 1, 3, 2), A.fmsub(5, 1, 3, 2), A.fnmadd(5, 1, 3, 2), A.fnmsub(5, 1, 3, 2), A.fmadd(5, 1, 3, 2, true), A.fmsub(5, 1, 3, 2, true), A.fnmadd(5, 1, 3, 2, true), A.fnmsub(5, 1, 3, 2, true),
            A.fsel(5, 1, 3, 2),
        )
        for (w in ops3) for (a in small) for (b in small) for (c in small) { assertSame(both(intArrayOf(w, *exit)) { it.fpr[1] = a; it.fpr[2] = b; it.fpr[3] = c }, "w=%08x a=%x b=%x c=%x".format(w, a, b, c)); n++ }
        assertTrue(n > 20000)
    }

    @Test fun lmwStmwMatchIncludingPartialFaults() {
        for (reg in listOf(0, 3, 20, 28, 30, 31)) for (disp in listOf(0, 4, 2, 8, 24, 40, 56, 60, 64, 100, -4)) for (w in listOf(A.lmw(reg, disp, 11), A.stmw(reg, disp, 11)))
            assertSame(both(intArrayOf(A.lis(11, 0x2000), w, A.lwz(6, 0, 11), *exit), ByteArray(64) { (it * 7 + 3).toByte() }) { for (i in 12..31) it.gpr[i] = 0x1000L + i }, "reg=$reg disp=$disp w=%08x".format(w))
    }

    @Test fun doublewordAccessesMatchIncludingFaults() {
        val offsets = listOf(0, 4, 8, 16, 24, 56, 60, 64, -8, 100)
        for (off in offsets) for (w in listOf(A.ld(5, 8, 11), A.lwa(5, 4, 11), A.std(3, 8, 11), A.ldu(5, 8, 11), A.stdu(3, 8, 11), A.stdu(11, 8, 11), A.ldx(5, 11, 4), A.lwax(5, 11, 4),
            A.stdx(3, 11, 4), A.ldux(5, 11, 4), A.lwaux(5, 11, 4), A.stdux(3, 11, 4), A.ldx(4, 11, 4), A.stdux(4, 11, 4), A.ldx(5, 0, 4)))
            assertSame(both(intArrayOf(A.lis(11, 0x2000), w, A.ld(6, 0, 11), *exit), ByteArray(64) { (it * 13 + 0x85).toByte() }) { it.gpr[3] = 0x8123_4567_89AB_CDEFuL.toLong(); it.gpr[4] = off.toLong() }, "off=$off w=%08x".format(w))
    }

    @Test fun smallLoadsAndStoresMatchIncludingFaults() {
        val offsets = listOf(0, 1, 2, 3, 6, 7, 14, 15, 16, -1, 100)
        for (off in offsets) for (w in listOf(
            A.lbz(5, off, 11), A.lhz(5, off, 11), A.lha(5, off, 11), A.stb(3, off, 11), A.sth(3, off, 11), A.lwz(5, off, 11),
        )) assertSame(both(intArrayOf(A.lis(11, 0x2000), w, A.lwz(6, 0, 11), A.lwz(7, 4, 11), *exit), ByteArray(16) { (it * 37 + 0x80).toByte() }) { it.gpr[3] = 0x1_8000_81FFL }, "off=$off w=%08x".format(w))
        for (idx in offsets) for (w in listOf(A.lbzx(5, 11, 4), A.lhzx(5, 11, 4), A.lhax(5, 11, 4), A.lwzx(5, 11, 4), A.stbx(3, 11, 4), A.sthx(3, 11, 4), A.stwx(3, 11, 4), A.lbzx(5, 0, 4), A.stwx(3, 0, 4)))
            assertSame(both(intArrayOf(A.lis(11, 0x2000), w, *exit), ByteArray(16) { (it * 11).toByte() }) { it.gpr[3] = 0x1_8000_81FFL; it.gpr[4] = idx.toLong() }, "idx=$idx w=%08x".format(w))
    }

    @Test fun bctrDispatchesThroughTheExplicitFallbackAndIsCounted() {
        val target = Fx1.CODE_BASE + 4 * 8
        val p = both(intArrayOf(
            A.lis(3, (target ushr 16).toInt()), A.ori(3, 3, (target and 0xFFFF).toInt()), A.mtctr(3), A.bctr(), A.nop(), A.nop(), A.nop(), A.nop(),
            /*8*/ A.li(3, 21), A.li(0, 1), A.sc(), A.li(3, 0), A.li(0, 2), A.sc(),
        ))
        assertSame(p)
        assertEquals(listOf(21), p.ir.run.output)
        assertTrue(p.ir.fallbackSteps > 0); assertEquals(p.ir.fallbackSteps, p.ir.fallbackPcs.size.toLong())
        assertTrue("indirect target is not discovered statically", p.tr.program.blocks.keys.none { it == target })
    }

    @Test fun bctrWithNoFallthroughDoesNotCreateAnExternalTarget() {
        val p = both(intArrayOf(A.lis(3, 0x1000), A.mtctr(3), A.bctr()), maxSteps = 50)
        assertTrue(p.tr.externalTargets.isEmpty())
        assertSame(p)
    }

    // -------- ISA 7 --------

    @Test fun crOpsMatchOnAllBitCombinations() {
        val ops = listOf(A.crand(0, 1, 2), A.crandc(0, 1, 2), A.creqv(0, 1, 2), A.crnand(0, 1, 2), A.crnor(0, 1, 2), A.cror(0, 1, 2), A.crorc(0, 1, 2), A.crxor(0, 1, 2),
            A.crand(1, 1, 2), A.crxor(2, 1, 2), A.creqv(31, 30, 31), A.cror(17, 17, 17), A.mcrf(0, 7), A.mcrf(7, 0), A.mcrf(3, 3), A.mcrf(4, 2))
        for (op in ops) for (cr in listOf(0, -1, 0x7FFFFFFF, 0x6A5C3E19, 0xE0000000.toInt(), 0x12345678, 0x01000001, 0x00000007)) {
            assertSame(both(intArrayOf(op, A.mfcr(5), *exit)) { it.cr = cr }, "op=%08x cr=%08x".format(op, cr))
        }
    }

    @Test fun mtcrfAndMfcrMatchForEveryMask() {
        for (mask in 0..255) for (v in listOf(0L, -1L, 0x9ABCDEF0L, 0x1_2345_6789L, Long.MIN_VALUE)) {
            assertSame(both(intArrayOf(A.mtcrf(mask, 3), A.mfcr(4), *exit)) { it.gpr[3] = v; it.cr = 0x5A5A5A5A }, "mask=$mask v=%x".format(v))
        }
    }

    @Test fun mfxerMatches() {
        for (ca in listOf(false, true)) assertSame(both(intArrayOf(A.mfxer(5), *exit)) { it.ca = ca }, "ca=$ca")
    }

    @Test fun hintsMatchAndAreSingleStepsEvenWithWildRegisters() {
        val p = both(intArrayOf(A.sync(), A.eieio(), A.isync(), A.dcbf(3, 4), A.dcbst(3, 4), A.dcbt(3, 4), A.dcbtst(3, 4), A.icbi(3, 4), *exit)) { it.gpr[3] = -1; it.gpr[4] = 0x1234 }
        assertSame(p); assertEquals(10L, p.ir.run.steps)
    }

    @Test fun byteReversedAccessesMatchAcrossOffsetsAndRegisterValues() {
        val offs = listOf(0, 1, 2, 3, 4, 6, 7, 8, 12, 16, 56, 60, 64, -4, 1000)
        val vals = listOf(0L, -1L, 0x0102030405060708L, 0x8000000000000001uL.toLong(), 0x1_FFFF_0001L)
        val loads = listOf<(Int, Int, Int) -> Int>(A::lwbrx, A::lhbrx, A::ldbrx)
        val stores = listOf<(Int, Int, Int) -> Int>(A::stwbrx, A::sthbrx, A::stdbrx)
        for (off in offs) for (v in vals) {
            for (l in loads) for (ra in listOf(0, 11)) assertSame(both(intArrayOf(A.lis(11, 0x2000), l(5, ra, 4), *exit), ByteArray(64) { (it * 29 + 0x81).toByte() }) { it.gpr[0] = 0x5555_0000L; it.gpr[4] = if (ra == 0) Fx1.DATA_BASE + off else off.toLong() }, "ld off=$off ra=$ra")
            for (s in stores) assertSame(both(intArrayOf(s(3, 0, 4), A.lis(11, 0x2000), A.ld(6, 0, 11), A.ld(7, 8, 11), A.ld(8, 56, 11), *exit), ByteArray(64) { (it * 29 + 0x81).toByte() }) { it.gpr[0] = 0x5555_0000L; it.gpr[3] = v; it.gpr[4] = Fx1.DATA_BASE + off }, "st ra=0 off=$off v=%x".format(v))
            for (s in stores) assertSame(both(intArrayOf(A.lis(11, 0x2000), s(3, 11, 4), A.ld(6, 0, 11), A.ld(7, 8, 11), A.ld(8, 56, 11), *exit), ByteArray(64) { (it * 29 + 0x81).toByte() }) { it.gpr[3] = v; it.gpr[4] = off.toLong() }, "st off=$off v=%x".format(v))
        }
    }

    @Test fun reservationSequencesMatch() {
        val reserve = listOf<(Int, Int, Int) -> Int>(A::lwarx, A::ldarx)
        val cond = listOf<(Int, Int, Int) -> Int>(A::stwcx, A::stdcx)
        for (rv in reserve) for (cd in cond) for (loadOff in listOf(0L, 8L, 4L, 3L)) for (storeOff in listOf(0L, 8L, 4L, 16L)) for (withLoad in listOf(true, false)) {
            val prog = buildList {
                add(A.lis(11, 0x2000))
                if (withLoad) add(rv(3, 11, 4))
                add(cd(5, 11, 6)); add(A.mfcr(7)); add(cd(5, 11, 6)); add(A.mfcr(8)); add(A.ld(9, 0, 11)); add(A.ld(10, 8, 11)); addAll(exit.toList())
            }.toIntArray()
            assertSame(both(prog, ByteArray(32) { (it * 7 + 1).toByte() }) { it.gpr[4] = loadOff; it.gpr[5] = 0x1122334455667788; it.gpr[6] = storeOff }, "rv=%08x cd=%08x l=$loadOff s=$storeOff w=$withLoad".format(rv(3, 11, 4), cd(5, 11, 6)))
        }
    }

    @Test fun reservationOpsWithRaZeroUseLiteralZero() {
        val p = both(intArrayOf(A.lwarx(3, 0, 4), A.stwcx(5, 0, 4), A.mfcr(6), *exit), ByteArray(16) { (it + 1).toByte() }) { it.gpr[0] = 0x5555_0000L; it.gpr[4] = Fx1.DATA_BASE + 8; it.gpr[5] = 0x1234 }
        assertSame(p); assertEquals(0x20000000L, p.ir.run.state.gpr[6])
    }

    @Test fun storeConditionalSucceedsAndFailsConsistentlyInIr() {
        val p = both(intArrayOf(A.lis(11, 0x2000), A.lwarx(3, 0, 11), A.stwcx(4, 0, 11), A.mfcr(5), *exit), ByteArray(16)) { it.gpr[4] = 0x55 }
        assertSame(p); assertEquals(0x20000000L, p.ir.run.state.gpr[5]); assertEquals(0L, p.ir.fallbackSteps)
    }

    // -------- ISA 8 --------

    @Test fun fpscrOpsMatchForEveryMaskAndValue() {
        val vals = listOf(0L, -1L, 0x7FFF_FFFFL, 0x1234_5678L, 0xFFFF_FF00L, 0xFFFF_FFFC_0000_0000uL.toLong(), 0x0000_0000_6000_0000L, 0xFFFFFFFF_00FFFF00uL.toLong(), 3L, 0x80L, 4L, 8L)
        for (mask in 0..255) for (v in vals) for (init in listOf(0, 0x00F0F000, 0x90000000.toInt())) for (rc in listOf(false, true)) {
            assertSame(both(intArrayOf(A.mtfsf(mask, 1, rc), A.mffs(2), *exit)) { it.fpr[1] = v; it.fpscr = init; it.cr = 0x5555_5555 }, "mask=$mask v=%x init=%x rc=$rc".format(v, init))
        }
    }

    @Test fun fpscrImmediateAndBitFormsMatchEverywhere() {
        for (rc in listOf(false, true)) for (init in listOf(0, 0x00F0F000, 0x90000000.toInt())) {
            for (f in 0..7) for (imm in 0..15) assertSame(both(intArrayOf(A.mtfsfi(f, imm, rc), A.mffs(2), *exit)) { it.fpscr = init; it.cr = 0x5555_5555 }, "f=$f imm=$imm rc=$rc init=%x".format(init))
            for (bit in 0..31) {
                assertSame(both(intArrayOf(A.mtfsb1(bit, rc), A.mffs(2), *exit)) { it.fpscr = init }, "b1 bit=$bit rc=$rc init=%x".format(init))
                assertSame(both(intArrayOf(A.mtfsb0(bit, rc), A.mffs(2), *exit)) { it.fpscr = init }, "b0 bit=$bit rc=$rc init=%x".format(init))
            }
        }
    }

    @Test fun mtsprXerMatches() {
        for (v in edge + listOf(0x2000_0000L, 0xDFFF_FFFFL, 0xFFFF_FFFF_DFFF_FFFFuL.toLong(), 0x1_2000_0000L))
            for (ca in listOf(false, true)) assertSame(both(intArrayOf(A.mtspr(Spr.XER, 3), A.mfxer(4), A.addze(5, 6), *exit)) { it.gpr[3] = v; it.gpr[6] = 100; it.ca = ca }, "v=%x ca=$ca".format(v))
    }

    @Test fun fpModeFaultIsIdenticalInBothEnginesAndKeepsState() {
        val p = both(intArrayOf(A.mtfsfi(0, 5), A.mtfsb1(30), A.li(3, 9), *exit))
        assertSame(p); assertEquals(dev.console2android.core.ppc.StopKind.FAULT, p.ir.run.stop)
    }

    // -------- 32-bit effective-address mode --------

    @Test fun randomProgramsInAddr32ModeMatchAndAliasedAddressesHit() {
        var exits = 0; var aliased = 0
        for (seed in 1L..500L) {
            val rnd = Random(seed)
            val words = randomProgram(rnd)
            val regs = LongArray(32) { if (rnd.nextInt(3) == 0) (rnd.nextLong() shl 32) or (rnd.nextInt(16) * 4L) else rnd.nextLong() }
            val p = both(words, ByteArray(64) { rnd.nextInt().toByte() }, maxSteps = 5_000, addr32 = true) { s -> for (i in 3..10) s.gpr[i] = regs[i]; s.ctr = regs[0] and 7; s.lr = regs[1]; s.cr = regs[2].toInt() }
            assertSame(p, "seed=$seed")
            if (p.ir.run.stop == StopKind.EXIT) exits++
            val q = both(words, ByteArray(64) { rnd.nextInt().toByte() }, maxSteps = 5_000, addr32 = false) { s -> for (i in 3..10) s.gpr[i] = regs[i] }
            if (p.ir.run.stop == StopKind.EXIT && q.ir.run.stop != StopKind.EXIT) aliased++
        }
        assertTrue("exits=$exits", exits > 30)
        assertTrue("aliased=$aliased", aliased > 0) // 32-bit mode reaches memory that 64-bit mode faults on
    }

    @Test fun indirectBranchWithHighBitsSetWorksOnlyIn32BitMode() {
        val target = Fx1.CODE_BASE + 4 * 6
        val prog = intArrayOf(A.li(3, 1), A.sldi(3, 3, 40), A.ori(3, 3, (target and 0xFFFF).toInt()), A.oris(3, 3, (target ushr 16).toInt()), A.mtctr(3), A.bctr(), A.li(3, 5), A.li(0, 2), A.sc())
        val p32 = both(prog, addr32 = true); assertSame(p32); assertEquals(StopKind.EXIT, p32.ir.run.stop); assertEquals(5, p32.ir.run.exitCode)
        val p64 = both(prog, addr32 = false); assertSame(p64); assertEquals(StopKind.FAULT, p64.ir.run.stop)
    }
}
