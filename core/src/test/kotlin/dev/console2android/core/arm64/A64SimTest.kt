package dev.console2android.core.arm64

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.console2android.core.arm64.A64 as I

/** Hand-computed semantics of the simulated instructions (expected values come from the Arm architecture rules, not from the simulator). */
class A64SimTest {
    private val codeBase = 0x1000_0000L
    private val dataBase = 0x2000_0000L
    private val stackBase = 0x3000_0000L

    private fun sim(vararg words: Int, setup: (A64Sim) -> Unit = {}): A64Sim {
        val code = ByteArray(words.size * 4 + 4)
        for ((i, w) in (words.toList() + I.ret()).withIndex()) for (k in 0 until 4) code[4 * i + k] = (w ushr (8 * k)).toByte()
        val mem = SimMemory(); mem.map(codeBase, code); mem.map(dataBase, ByteArray(256)); mem.map(stackBase, ByteArray(0x1000))
        val s = A64Sim(mem); setup(s)
        s.call(codeBase, LongArray(0), stackBase + 0x1000)
        return s
    }

    @Test fun addSubFlags() {
        val s = sim(I.adds(2, 0, 1), I.cset(3, I.Cond.HS), I.cset(4, I.Cond.EQ), I.cset(5, 6 /*VS*/)) { it.x[0] = -1; it.x[1] = 1 }
        assertEquals(0, s.x[2]); assertEquals(1, s.x[3]); assertEquals(1, s.x[4]); assertEquals(0, s.x[5])
        val o = sim(I.adds(2, 0, 1), I.cset(3, 6)) { it.x[0] = Long.MAX_VALUE; it.x[1] = 1 }   // signed overflow, no carry
        assertEquals(Long.MIN_VALUE, o.x[2]); assertEquals(1, o.x[3]); assertTrue(o.n); assertFalse(o.c)
        val cmpUnsigned = sim(I.cmp(0, 1), I.cset(2, I.Cond.LO), I.cset(3, I.Cond.HI), I.cset(4, I.Cond.LT), I.cset(5, I.Cond.GT)) { it.x[0] = 1; it.x[1] = -1 }
        assertEquals(listOf(1L, 0L, 0L, 1L), listOf(cmpUnsigned.x[2], cmpUnsigned.x[3], cmpUnsigned.x[4], cmpUnsigned.x[5]))
        val w = sim(I.cmp(0, 1, true), I.cset(2, I.Cond.EQ)) { it.x[0] = 0x1_0000_0005L; it.x[1] = 5 }
        assertEquals(1, w.x[2]) // only the low words are compared
    }

    @Test fun carryChain() {
        // 0xFFFF_FFFF_FFFF_FFFF + 1 -> carry out; adcs adds it into the next word
        val s = sim(I.adds(2, 0, 1), I.adcs(3, 4, 5), I.cset(6, I.Cond.HS)) { it.x[0] = -1; it.x[1] = 1; it.x[4] = 10; it.x[5] = 20 }
        assertEquals(0, s.x[2]); assertEquals(31, s.x[3]); assertEquals(0, s.x[6])
        val sub = sim(I.subs(2, 0, 1), I.sbcs(3, 4, 5)) { it.x[0] = 5; it.x[1] = 7; it.x[4] = 10; it.x[5] = 3 } // borrow: C=0 -> 10-3-1
        assertEquals(-2, sub.x[2]); assertEquals(6, sub.x[3])
        // C = ca trick used by the generator: subs xzr, ca, #1
        val set = sim(I.subsImm(31, 0, 1), I.adcs(2, 3, 4)) { it.x[0] = 1; it.x[3] = 5; it.x[4] = 6 }
        assertEquals(12, set.x[2])
        val clr = sim(I.subsImm(31, 0, 1), I.adcs(2, 3, 4)) { it.x[0] = 0; it.x[3] = 5; it.x[4] = 6 }
        assertEquals(11, clr.x[2])
    }

    @Test fun logicalAndShifts() {
        val s = sim(I.bic(2, 0, 1), I.orn(3, 0, 1), I.eon(4, 0, 1), I.mvn(5, 0), I.orrLsl(6, 0, 1, 8)) { it.x[0] = 0xF0F0; it.x[1] = 0xFF00 }
        assertEquals(0x00F0L, s.x[2]); assertEquals(0xF0F0L or 0xFFFF_FFFF_FFFF_00FFuL.toLong(), s.x[3])
        assertEquals((0xF0F0L xor 0xFF00L).inv(), s.x[4]); assertEquals(0xF0F0L.inv(), s.x[5]); assertEquals(0xF0F0L or (0xFF00L shl 8), s.x[6])
        val w = sim(I.mov(1, 0, true)) { it.x[0] = -1 }
        assertEquals(0xFFFF_FFFFL, w.x[1])
        val v = sim(I.lslv(2, 0, 1), I.lsrv(3, 0, 1), I.asrv(4, 0, 1), I.rorv(5, 0, 1)) { it.x[0] = 0x8000_0000_0000_0001uL.toLong(); it.x[1] = 65 } // amount mod 64 = 1
        assertEquals(2L, v.x[2]); assertEquals(0x4000_0000_0000_0000L, v.x[3]); assertEquals(0xC000_0000_0000_0000uL.toLong(), v.x[4]); assertEquals(0xC000_0000_0000_0000uL.toLong(), v.x[5])
        val v32 = sim(I.lslv(2, 0, 1, true), I.rorv(3, 0, 1, true)) { it.x[0] = 0xFFFF_FFFF_8000_0001uL.toLong(); it.x[1] = 33 } // mod 32 = 1, result zero-extended
        assertEquals(2L, v32.x[2]); assertEquals(0xC000_0000L, v32.x[3])
    }

    @Test fun bitfieldFamily() {
        val s = sim(I.ubfx(2, 0, 28, 4), I.sbfx(3, 0, 28, 4), I.lslImm(4, 0, 4), I.lsrImm(5, 0, 60), I.asrImm(6, 0, 60), I.ubfx(7, 0, 0, 1, true)) { it.x[0] = 0xA000_0000_0000_0001uL.toLong().ushr(0) or 0xA000_0000L }
        // x0 = 0xA000_0000_A000_0001 : bits 28..31 = 0xA
        assertEquals(0xAL, s.x[2]); assertEquals(-6L, s.x[3]); assertEquals(0x0000_000A_0000_0010L, s.x[4]); assertEquals(0xAL, s.x[5]); assertEquals(-6L, s.x[6]); assertEquals(1L, s.x[7])
        val ins = sim(I.bfi(0, 1, 28, 4, true), I.bfi(2, 3, 8, 16)) { it.x[0] = 0x1234_5678; it.x[1] = 0xFFFF_FFFF_0000_000AuL.toLong(); it.x[2] = -1; it.x[3] = 0x1234 }
        assertEquals(0xA234_5678L, ins.x[0]); assertEquals(0xFFFF_FFFF_FF12_34FFuL.toLong(), ins.x[2])
        val ext = sim(I.sxtb(1, 0), I.sxth(2, 0), I.sxtw(3, 0)) { it.x[0] = 0x1_8000_8080L }
        assertEquals(-128L, ext.x[1]); assertEquals(-32640L, ext.x[2]); assertEquals(0xFFFF_FFFF_8000_8080uL.toLong(), ext.x[3])
        val e = sim(I.extr(2, 0, 1, 8), I.rorImm(3, 0, 4, true)) { it.x[0] = 0x1122_3344_5566_7788; it.x[1] = 0x99AA_BBCC_DDEE_FF00uL.toLong() }
        assertEquals(0x8899_AABB_CCDD_EEFFuL.toLong(), e.x[2]); assertEquals(0x8556_6778L, e.x[3])
    }

    @Test fun multiplyDivideAndBitOps() {
        val s = sim(I.mul(2, 0, 1), I.smull(3, 0, 1), I.umull(4, 0, 1), I.smulh(5, 0, 1), I.umulh(6, 0, 1), I.madd(7, 0, 1, 8), I.msub(9, 0, 1, 8)) { it.x[0] = -3; it.x[1] = 0x1_0000_0002L; it.x[8] = 100 }
        assertEquals(-3L * 0x1_0000_0002L, s.x[2])
        assertEquals(-3L * 2L, s.x[3])                                   // smull uses the low words: (-3 as int) * 2
        assertEquals(0xFFFF_FFFDL * 2L, s.x[4])                          // umull: 4294967293 * 2
        assertEquals(-1L, s.x[5])                                       // high word of a negative product
        val hi = java.math.BigInteger("18446744073709551613").multiply(java.math.BigInteger.valueOf(0x1_0000_0002L)).shiftRight(64).toLong()
        assertEquals(hi, s.x[6])
        assertEquals(100 + (-3L * 0x1_0000_0002L), s.x[7]); assertEquals(100 - (-3L * 0x1_0000_0002L), s.x[9])
        val d = sim(I.udiv(2, 0, 1), I.sdiv(3, 0, 1), I.udiv(4, 0, 5), I.sdiv(6, 7, 8, true), I.sdiv(9, 10, 11)) { it.x[0] = -7; it.x[1] = 2; it.x[5] = 0; it.x[7] = Int.MIN_VALUE.toLong(); it.x[8] = -1; it.x[10] = Long.MIN_VALUE; it.x[11] = -1 }
        assertEquals(0x7FFF_FFFF_FFFF_FFFCL, d.x[2]); assertEquals(-3L, d.x[3]); assertEquals(0L, d.x[4])         // division by zero gives 0
        assertEquals(0x8000_0000L, d.x[6]); assertEquals(Long.MIN_VALUE, d.x[9])                                 // INT_MIN / -1 wraps (32-bit result zero-extended)
        val b = sim(I.clz(1, 0), I.clz(2, 0, true), I.rev(3, 0), I.rev(4, 0, true), I.rev16(5, 0, true), I.neg(6, 0)) { it.x[0] = 0x0000_0001_0203_0405L }
        assertEquals(31L, b.x[1]); assertEquals(6L, b.x[2])
        assertEquals(0x0504_0302_0100_0000L, b.x[3]); assertEquals(0x0504_0302L, b.x[4]); assertEquals(0x0302_0504L, b.x[5]); assertEquals(-0x0000_0001_0203_0405L, b.x[6])
    }

    @Test fun conditionalSelect() {
        val s = sim(I.cmp(0, 1), I.csel(2, 3, 4, I.Cond.EQ), I.csel(5, 3, 4, I.Cond.NE), I.csinc(6, 3, 4, I.Cond.EQ), I.csel(7, 3, 4, I.Cond.LS, true)) { it.x[0] = 9; it.x[1] = 9; it.x[3] = 100; it.x[4] = 200 }
        assertEquals(100L, s.x[2]); assertEquals(200L, s.x[5]); assertEquals(100L, s.x[6]); assertEquals(100L, s.x[7])
    }

    @Test fun memoryAndStack() {
        val s = sim(I.movz(0, 0x7788), I.movk(0, 0x5566, 1), I.movk(0, 0x3344, 2), I.movk(0, 0x1122, 3), I.strX(0, 1, 8), I.ldrW(2, 1, 8), I.ldrH(3, 1, 10), I.ldrB(4, 1, 15), I.ldrX(5, 1, 8), I.strW(0, 1, 32), I.ldrX(6, 1, 32),
            I.stpPre(19, 20, 31, -16), I.ldpPost(21, 22, 31, 16)) { it.x[1] = dataBase; it.x[19] = 0xAA; it.x[20] = 0xBB }
        assertEquals(0x1122_3344_5566_7788L, s.x[5]); assertEquals(0x5566_7788L, s.x[2]); assertEquals(0x5566L, s.x[3]); assertEquals(0x11L, s.x[4])
        assertEquals(0x5566_7788L, s.x[6])
        assertEquals(0xAAL, s.x[21]); assertEquals(0xBBL, s.x[22]); assertEquals(stackBase + 0x1000, s.sp)
    }

    @Test fun branchesLoopsAndStubs() {
        // x0 = sum 1..5 via a counted loop: x1 = 5; loop: x0 += x1; x1 -= 1; cbnz x1, loop
        val loop = sim(I.movz(1, 5), I.add(0, 0, 1), I.subImm(1, 1, 1), I.cbnz(1, -8), I.nop())
        assertEquals(15L, loop.x[0])
        val skip = sim(I.cmpImm(0, 0), I.bCond(I.Cond.EQ, 12), I.movz(1, 111), I.b(8), I.movz(1, 222)) { it.x[0] = 0 }
        assertEquals(222L, skip.x[1])
        val stubbed = sim(I.movz(16, 0x4000), I.movk(16, 0x7000, 1), I.stpPre(30, 31, 31, -16), I.movz(0, 21), I.blr(16), I.ldpPost(30, 31, 31, 16), I.add(0, 0, 0)) { it.stubs[0x7000_4000L] = { m -> m.x[0] *= 2 } }
        assertEquals(84L, stubbed.x[0])
    }

    @Test fun unknownWordsAreRejected() {
        val bad = runCatching { sim(0x0E20_8400) } // an AdvSIMD instruction, outside the simulated subset
        assertTrue(bad.exceptionOrNull() is SimFault)
        val wild = runCatching { sim(I.ldrX(0, 1, 0)) { it.x[1] = 0x1234 } }
        assertTrue(wild.exceptionOrNull() is SimFault)
    }
}
