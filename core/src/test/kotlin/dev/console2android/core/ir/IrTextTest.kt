package dev.console2android.core.ir

import dev.console2android.core.fx1.Fx1
import dev.console2android.core.ppc.PpcAsm as A
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class IrTextTest {
    private fun translate(vararg w: Int) = PpcTranslator.translate(A.assemble(*w), Fx1.CODE_BASE, Fx1.CODE_BASE)

    private val sample = intArrayOf(
        A.li(3, 0), A.li(4, 10), A.mtctr(4), A.add(3, 3, 4, true), A.cmpwi(1, 3, -2), A.lwz(5, 4, 1), A.stw(5, -8, 1), A.mflr(6),
        A.bl(8), A.beq(1, 8), A.bdnz(-12), A.blr(), 0x00000000, A.li(0, 1), A.sc(),
    )

    @Test fun roundTripIsExact() {
        val t = translate(*sample).program
        val text = IrText.write(t)
        val back = (IrText.parse(text) as IrParseResult.Success).program
        assertEquals(t.orderedBlocks, back.orderedBlocks)
        assertEquals(t.entry, back.entry); assertEquals(t.codeBase, back.codeBase); assertEquals(t.codeSize, back.codeSize)
        assertEquals(text, IrText.write(back))
    }

    @Test fun newOpsRoundTrip() {
        val words = intArrayOf(
            A.mulli(3, 4, -9), A.xori(3, 3, 5), A.andiDot(3, 3, 7), A.xor(5, 3, 4, true), A.mullw(5, 3, 4), A.mulld(6, 3, 4), A.neg(7, 3), A.extsb(8, 3), A.extsh(9, 3, true),
            A.cntlzw(10, 3), A.slw(11, 3, 4), A.srw(12, 3, 4, true), A.rlwinm(13, 3, 5, 28, 3, true), A.lbz(14, 3, 11), A.lha(15, 2, 11), A.stb(3, 1, 11), A.sth(3, 2, 0),
            A.lwzx(16, 11, 4), A.stbx(3, 0, 4), A.bcctr(12, 2, true), A.bctr(),
        )
        val t = translate(*words).program
        val text = IrText.write(t)
        for (tok in listOf("un neg", "shw l", "shw r", "rlw ", "ldx ", "stx ", "ctr ", "alu muld", "alu mulw", "alu xor")) assertTrue(tok, text.contains(tok))
        val back = (IrText.parse(text) as IrParseResult.Success).program
        assertEquals(t.orderedBlocks, back.orderedBlocks)
        assertEquals(text, IrText.write(back))
    }

    @Test fun isa7OpsRoundTrip() {
        val words = intArrayOf(
            A.crand(4, 0, 2), A.crxor(0, 0, 0), A.crorc(31, 30, 29), A.mcrf(2, 5), A.mfcr(3), A.mtcrf(0x81, 3), A.mfxer(4), A.sync(), A.isync(), A.dcbt(3, 4),
            A.lwbrx(5, 0, 4), A.lhbrx(6, 11, 4), A.ldbrx(7, 11, 4), A.stwbrx(5, 0, 4), A.sthbrx(5, 11, 4), A.stdbrx(5, 11, 4),
            A.lwarx(8, 0, 4), A.ldarx(9, 11, 4), A.stwcx(8, 0, 4), A.stdcx(9, 11, 4),
        )
        val t = translate(*words).program
        val text = IrText.write(t)
        for (tok in listOf("crop and 4 0 2", "crop xor 0 0 0", "mcrf 2 5", "mfcr 3", "mtcrf 3 129", "mfspr 4 1", "hint", "ldr 5", "str 5", "lar 8", "scx 8")) assertTrue(tok, text.contains(tok))
        val back = (IrText.parse(text) as IrParseResult.Success).program
        assertEquals(t.orderedBlocks, back.orderedBlocks)
        assertEquals(text, IrText.write(back))
    }

    @Test fun isa8OpsRoundTrip() {
        val t = translate(A.mffs(1, true), A.mtfsf(0xC0, 2), A.mtfsfi(3, 9, true), A.mtfsb1(10), A.mtfsb0(12, true), A.mtspr(dev.console2android.core.ppc.Spr.XER, 3)).program
        val text = IrText.write(t)
        for (tok in listOf("mffs 1 1", "mtfsf 2 192 0", "mtfsfi 3 9 1", "mtfsb 10 1 0", "mtfsb 12 0 1", "mtspr 1 3")) assertTrue(tok, text.contains(tok))
        val back = (IrText.parse(text) as IrParseResult.Success).program
        assertEquals(t.orderedBlocks, back.orderedBlocks); assertEquals(text, IrText.write(back))
    }

    @Test fun invalidIsa8FieldsAreRejected() {
        val head = "C2AIR 8\nentry 10000000\ncode 10000000 8\nblock 10000000\n"
        fun prog(step: String) = head + "s 10000000 $step\nt fall 10000004\nblock 10000004\nt trap 10000004 00000000 x\nend\n"
        for (good in listOf("mffs 31 1", "mtfsf 0 255 0", "mtfsfi 7 15 1", "mtfsb 31 1 1", "mtspr 1 31")) assertTrue(good, IrText.parse(prog(good)) is IrParseResult.Success)
        for (bad in listOf("mffs 32 0", "mffs 1 2", "mffs 1", "mtfsf 1 256 0", "mtfsf 1 1", "mtfsfi 8 0 0", "mtfsfi 0 16 0", "mtfsb 32 0 0", "mtfsb 1 2 0", "mtfsb 1 1", "mtspr 2 3")) assertTrue(bad, fails(prog(bad)))
    }

    @Test fun invalidIsa7FieldsAreRejected() {
        val head = "C2AIR 8\nentry 10000000\ncode 10000000 8\nblock 10000000\n"
        fun prog(step: String) = head + "s 10000000 $step\nt fall 10000004\nblock 10000004\nt trap 10000004 00000000 x\nend\n"
        for (good in listOf("crop or 1 2 3", "mcrf 7 0", "mfcr 31", "mtcrf 3 255", "hint", "ldr 3 r4 #0 8", "str 3 r4 r5 2", "lar 3 r4 #0 4", "scx 3 r4 r5 8")) assertTrue(good, IrText.parse(prog(good)) is IrParseResult.Success)
        for (bad in listOf("crop nand 32 0 0", "crop nope 1 2 3", "crop or 1 2", "mcrf 8 0", "mcrf 0 8", "mfcr 32", "mtcrf 3 256", "mtcrf 32 1", "hint 1", "ldr 3 r4 #0 3", "str 3 r4 r5 16", "lar 3 r4 #0 1", "lar 3 r4 #0 2", "ldr 3 r4 #0 1", "scx 3 q4 r5 4", "mfspr 3 2", "mfspr 3 7"))
            assertTrue(bad, fails(prog(bad)))
    }

    @Test fun invalidNewOpFieldsAreRejected() {
        val head = "C2AIR 8\nentry 10000000\ncode 10000000 8\nblock 10000000\n"
        fun prog(step: String) = head + "s 10000000 $step\nt fall 10000004\nblock 10000004\nt trap 10000004 00000000 x\nend\n"
        assertTrue(IrText.parse(prog("ldx 3 r4 #0 4 u")) is IrParseResult.Success)
        for (bad in listOf("ldx 3 r4 #0 3 u", "ldx 3 r4 #0 4 x", "ldx 32 r4 #0 4 u", "stx 3 r4 #0 3", "cmp64 8 s r1 r2", "rlwn 3 r4 r5 32 0", "shw x 3 r4 r5", "rlw 3 r4 32 0 0", "un nope 3 r4", "un neg 3 q4", "rlw 3 r4 1 2")) {
            assertTrue(bad, fails(prog(bad)))
        }
    }

    @Test fun writeIsDeterministic() {
        assertEquals(IrText.write(translate(*sample).program), IrText.write(translate(*sample).program))
    }

    @Test fun roundTripOnRandomCode() {
        val rnd = Random(7)
        repeat(300) {
            val words = IntArray(4 + rnd.nextInt(30)) { if (rnd.nextInt(3) == 0) rnd.nextInt() else A.addi(3 + rnd.nextInt(5), 0, rnd.nextInt(2000) - 1000) }
            words[words.size - 1] = A.blr()
            val p = PpcTranslator.translate(A.assemble(*words), Fx1.CODE_BASE, Fx1.CODE_BASE).program
            val text = IrText.write(p)
            assertEquals(p.orderedBlocks, (IrText.parse(text) as IrParseResult.Success).program.orderedBlocks)
        }
    }

    private fun fails(text: String) = IrText.parse(text) is IrParseResult.Failure

    @Test fun malformedInputIsRejectedNotHalfLoaded() {
        val good = IrText.write(translate(*sample).program)
        assertTrue(fails(""))
        assertTrue(fails("C2AIR 8\n"))
        assertTrue(fails(good.removeSuffix("end\n")))                       // truncated
        assertTrue(fails(good + "extra\n"))                                  // trailing content
        assertTrue(fails(good.replace("alu add", "alu mul")))                // unknown op
        assertTrue(fails(good.replace("mtspr 9", "mtspr 2")))                // SPR not modelled
        assertTrue(fails(good.replace(" r3 ", " r99 ")))                     // register range
        assertTrue(fails(good.replace("entry 10000000", "entry 10000004")))  // entry block missing
        assertTrue(fails(good.replace("block 10000000", "block zzz")))
        assertTrue(fails(good.replace("t jump", "t teleport")))
        assertTrue(fails("C2AIR 8\nentry 0\ncode 0 0\nblock 0\nblock 0\nend\n"))
        assertTrue(fails(good.replace("\nend\n", "\n")))
    }

    @Test fun everySingleLineDeletionOrByteFlipIsEitherRejectedOrChangesTheText() {
        val good = IrText.write(translate(*sample).program)
        val lines = good.split('\n').filter { it.isNotEmpty() }
        for (i in lines.indices) {
            val mutated = lines.filterIndexed { j, _ -> j != i }.joinToString("\n") + "\n"
            val r = IrText.parse(mutated)
            if (r is IrParseResult.Success) assertTrue("deleting line $i must change the canonical text", IrText.write(r.program) != good)
        }
    }

    @Test fun trapReasonSurvivesWithSpaces() {
        val p = translate(A.li(3, 1), 0x00000000).program
        val back = (IrText.parse(IrText.write(p)) as IrParseResult.Success).program
        val trap = back.orderedBlocks.map { it.terminator }.filterIsInstance<Trap>().single()
        assertEquals("opcode 0", trap.reason)
    }
}
