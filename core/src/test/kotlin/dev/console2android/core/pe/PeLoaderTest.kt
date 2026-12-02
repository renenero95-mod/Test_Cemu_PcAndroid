package dev.console2android.core.pe

import dev.console2android.core.ppc.FaultKind
import dev.console2android.core.ppc.PpcInterpreter
import dev.console2android.core.ppc.StopKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.console2android.core.ppc.PpcAsm as A

/** The loader is exercised on synthetic PE32 images only (real console images are unverified). */
class PeLoaderTest {
    private fun put32(b: ByteArray, o: Int, v: Long, big: Boolean) { for (k in 0 until 4) b[if (big) o + k else o + 3 - k] = (v ushr (24 - 8 * k)).toByte() }
    private fun put16(b: ByteArray, o: Int, v: Int, big: Boolean) { if (big) { b[o] = (v ushr 8).toByte(); b[o + 1] = v.toByte() } else { b[o + 1] = (v ushr 8).toByte(); b[o] = v.toByte() } }

    private val T = 0x80 + 24 + 224 // section table offset
    private val base = 0x8200_0000L

    /** Headers in page 0, `.text` VA 0x1000 (code), `.data` VA 0x2000 (first word 41). Raw pointer == VA (memory layout). */
    private fun pe(code: IntArray, big: Boolean = true, machine: Int = 0x1F2): ByteArray {
        val img = ByteArray(0x3000)
        img[0] = 'M'.code.toByte(); img[1] = 'Z'.code.toByte(); put32(img, 0x3C, 0x80, big)
        "PE".toByteArray().copyInto(img, 0x80)
        put16(img, 0x84, machine, big); put16(img, 0x86, 2, big); put16(img, 0x80 + 20, 224, big)
        val opt = 0x80 + 24
        put16(img, opt, 0x10B, big); put32(img, opt + 16, 0x1000, big); put32(img, opt + 28, base, big); put32(img, opt + 56, 0x3000, big)
        ".text".toByteArray().copyInto(img, T); put32(img, T + 8, 0x1000, big); put32(img, T + 12, 0x1000, big); put32(img, T + 16, 0x1000, big); put32(img, T + 20, 0x1000, big); put32(img, T + 36, 0x6000_0020, big)
        ".data".toByteArray().copyInto(img, T + 40); put32(img, T + 48, 0x1000, big); put32(img, T + 52, 0x2000, big); put32(img, T + 56, 0x1000, big); put32(img, T + 60, 0x2000, big); put32(img, T + 76, 0xC000_0040, big)
        for ((i, w) in code.withIndex()) put32(img, 0x1000 + 4 * i, w.toLong() and 0xFFFFFFFFL, true)
        put32(img, 0x2000, 41, true)
        return img
    }

    private val program = intArrayOf(
        A.li(11, 0x82), A.sldi(11, 11, 24), A.ori(11, 11, 0x2000), A.lwz(3, 0, 11), A.addi(3, 3, 1), A.stw(3, 4, 11), A.lwz(3, 4, 11), A.li(0, 2), A.sc(),
    )

    private fun loaded(b: ByteArray, memoryLayout: Boolean = true) = (PeLoader.load(b, memoryLayout) as PeLoadResult.Loaded).image
    private fun refusal(b: ByteArray, memoryLayout: Boolean = true) = (PeLoader.load(b, memoryLayout) as PeLoadResult.Refused).reason

    @Test fun mapsSectionsAndRunsFromTheEntryPoint() {
        for (big in listOf(true, false)) {
            val img = loaded(pe(program, big))
            assertEquals(base, img.imageBase); assertEquals(base + 0x1000, img.entry)
            val r = PpcInterpreter(img.newMemory()).run(img.initialState(), 1000)
            assertEquals("big=$big", StopKind.EXIT, r.stop); assertEquals(42, r.exitCode)
        }
    }

    @Test fun regionsCarryPermissionsAndTheStack() {
        val img = loaded(pe(program))
        val text = img.regions.first { it.base == base + 0x1000 }; val data = img.regions.first { it.base == base + 0x2000 }
        assertTrue(text.executable && !text.writable); assertTrue(!data.executable && data.writable)
        assertEquals(PeLoader.STACK_TOP - PeLoader.STACK_SIZE, img.regions.last().base)
        assertEquals(PeLoader.STACK_TOP - 0x20, img.initialState().gpr[1])
    }

    @Test fun repeatedRunsStartFromPristineMemory() {
        val img = loaded(pe(program))
        val a = PpcInterpreter(img.newMemory()).run(img.initialState(), 1000)
        val b = PpcInterpreter(img.newMemory()).run(img.initialState(), 1000)
        assertEquals(a, b); assertEquals(42, b.exitCode)
    }

    @Test fun writingToCodeFaultsAndFetchFromDataFaults() {
        val store = loaded(pe(intArrayOf(A.li(11, 0x82), A.sldi(11, 11, 24), A.ori(11, 11, 0x1000), A.stw(3, 0, 11), A.li(0, 2), A.sc())))
        val r = PpcInterpreter(store.newMemory()).run(store.initialState(), 100)
        assertEquals(StopKind.FAULT, r.stop); assertTrue(r.detail!!, r.detail!!.contains("WRITE_TO_READ_ONLY"))
        val jump = loaded(pe(intArrayOf(A.li(11, 0x82), A.sldi(11, 11, 24), A.ori(11, 11, 0x2000), A.mtctr(11), A.bctr())))
        val j = PpcInterpreter(jump.newMemory()).run(jump.initialState(), 100)
        assertEquals(StopKind.FAULT, j.stop); assertTrue(j.detail!!, j.detail!!.contains("BAD_FETCH"))
    }

    @Test fun virtualSizeLargerThanRawDataIsZeroFilled() {
        val b = pe(program).also { put32(it, T + 48, 0x2000, true); put32(it, 0x80 + 24 + 56, 0x4000, true) }
        val data = loaded(b).regions.first { it.base == base + 0x2000 }
        assertEquals(0x2000, data.bytes.size); assertEquals(41, data.bytes[3].toInt()); assertTrue(data.bytes.drop(0x1000).all { it == 0.toByte() })
    }

    @Test fun virtualSizeSmallerThanRawDataTruncatesToTheVirtualSize() {
        val b = pe(program).also { put32(it, T + 8, 0x800, true) }
        val text = loaded(b).regions.first { it.base == base + 0x1000 }
        assertEquals(0x800, text.bytes.size); assertEquals(A.li(11, 0x82), java.nio.ByteBuffer.wrap(text.bytes).int)
    }

    @Test fun theFourGibBoundaryIsExact() {
        // memory-layout reading of a section far away is impossible (data not in the file), so use raw size 0 (zero-filled) there
        fun withData(va: Long, size: Long) = pe(program).also { put32(it, T + 52, va, true); put32(it, T + 48, size, true); put32(it, T + 56, 0, true) }
        assertTrue(PeLoader.load(withData(0x7DFF_F000, 0x1000), true) is PeLoadResult.Loaded)
        assertTrue(refusal(withData(0x7DFF_F000, 0x1001)).contains("4 GiB"))
    }

    @Test fun layoutModeSelectsRawPointerOrVirtualAddress() {
        val b = pe(program).also { put32(it, T + 20, 0x2000, true) } // .text raw pointer now points at the data page
        val mem = loaded(b, memoryLayout = true).regions.first { it.base == base + 0x1000 }
        assertEquals(A.li(11, 0x82), java.nio.ByteBuffer.wrap(mem.bytes).int)
        val file = loaded(b, memoryLayout = false).regions.first { it.base == base + 0x1000 }
        assertEquals(41, java.nio.ByteBuffer.wrap(file.bytes).int)
    }

    @Test fun refusesWhatItCannotMapFaithfully() {
        assertTrue(refusal(ByteArray(10)).contains("not a readable PE"))
        assertTrue(refusal(pe(program, machine = 0x1F0)).contains("little-endian"))
        assertTrue(refusal(pe(program, machine = 0x14C)).contains("not PowerPC"))
        assertTrue(refusal(pe(program).also { put32(it, T + 36, 0xE000_0020, true) }).contains("writable and executable"))
        assertTrue(refusal(pe(program).also { put32(it, T + 52, 0x1800, true) }).contains("overlap"))
        assertTrue(refusal(pe(program).also { put32(it, 0x80 + 24 + 16, 0x2000, true) }).contains("not inside an executable"))
        assertTrue(refusal(pe(program).also { put32(it, 0x80 + 24 + 16, 0x1002, true) }).contains("aligned"))
        assertTrue(refusal(pe(program).also { put32(it, 0x80 + 24 + 28, 0, true) }).contains("image base"))
        assertTrue(refusal(pe(program).also { put32(it, T + 8, 0x800_0001, true) }).contains("larger than"))
        assertTrue(refusal(pe(program).also { put32(it, T + 8, 0, true); put32(it, T + 16, 0, true) }).contains("no size"))
        assertTrue(refusal(pe(program).also { put32(it, T + 52, 0xFFFF_F000, true) }).contains("4 GiB"))
        assertTrue(refusal(pe(program).also { put32(it, 0x80 + 24 + 28, 0x6FFF_0000, true) }).contains("stack"))
        assertTrue(refusal(pe(program).also { put32(it, T + 20, 0x2F00, true) }, memoryLayout = false).contains("outside the file"))
    }

    /** 32-bit effective addresses: `lis` sign-extends, the storage access uses only the low 32 bits. */
    @Test fun signExtendedHighAddressesReachTheImage() {
        val img = loaded(pe(intArrayOf(A.lis(11, 0x8200.toShort().toInt()), A.lwz(3, 0x2000, 11), A.li(0, 2), A.sc())))
        val r = PpcInterpreter(img.newMemory()).run(img.initialState(), 100)
        assertEquals(StopKind.EXIT, r.stop); assertEquals(41, r.exitCode)
    }

    @Test fun indirectBranchTargetsAreTruncatedTo32Bits() {
        val ctr = intArrayOf(A.lis(12, 0x8200.toShort().toInt()), A.ori(12, 12, 0x101C), A.mtctr(12), A.bctr(), A.li(3, 1), A.li(0, 2), A.sc(), A.li(3, 9), A.li(0, 2), A.sc())
        val lr = ctr.copyOf().also { it[2] = A.mtlr(12); it[3] = A.blr() }
        for ((name, code) in listOf("ctr" to ctr, "lr" to lr)) {
            val img = loaded(pe(code))
            val ref = PpcInterpreter(img.newMemory()).run(img.initialState(), 100)
            assertEquals(name, StopKind.EXIT, ref.stop); assertEquals(name, 9, ref.exitCode)
            assertEquals("$name: pc stays a 32-bit address", 0L, ref.state.pc ushr 32)
            val text = img.regions.first { it.base == base + 0x1000 }
            val tr = dev.console2android.core.ir.PpcTranslator.translate(text.bytes, text.base, img.entry)
            val ir = dev.console2android.core.ir.IrExecutor(tr.program, img.newMemory()).run(img.initialState(), 100)
            assertEquals(name, ref.state, ir.run.state); assertEquals(name, ref.exitCode, ir.run.exitCode); assertEquals(name, ref.steps, ir.run.steps)
        }
    }

    @Test fun addressesAboveFourGibWrapInTheDataAccess() {
        // r11 = 0x1_8200_0000 (bit 32 set): the high word is ignored in 32-bit mode
        val img = loaded(pe(intArrayOf(A.li(11, 1), A.sldi(11, 11, 32), A.li(12, 0x82), A.sldi(12, 12, 24), A.add(11, 11, 12), A.lwz(3, 0x2000, 11), A.li(0, 2), A.sc())))
        val r = PpcInterpreter(img.newMemory()).run(img.initialState(), 100)
        assertEquals(StopKind.EXIT, r.stop); assertEquals(41, r.exitCode)
    }

    @Test fun isExecutableUsesTheSameAddressRule() {
        val img = loaded(pe(program)); val mem = img.newMemory()
        assertTrue(mem.isExecutable(0xFFFF_FFFF_8200_1000uL.toLong())); assertTrue(mem.isExecutable(base + 0x1000))
        assertTrue(!mem.isExecutable(base + 0x2000))
    }

    @Test fun fx1MemoryKeepsFull64BitAddresses() {
        val mem = dev.console2android.core.fx1.Fx1.newMemory(dev.console2android.core.fx1.Fx1Image(0, ByteArray(8), ByteArray(8)))
        org.junit.Assert.assertFalse(mem.addr32)
        val r = runCatching { mem.load32(0x1_2000_0000L) }
        assertTrue(r.exceptionOrNull() is dev.console2android.core.ppc.GuestFault)
    }

    @Test fun faultKindsStayExplicitForUnmappedAccess() {
        val img = loaded(pe(intArrayOf(A.lis(11, 0x1234), A.lwz(3, 0, 11), A.li(0, 2), A.sc())))
        val r = PpcInterpreter(img.newMemory()).run(img.initialState(), 100)
        assertEquals(StopKind.FAULT, r.stop); assertTrue(r.detail!!.contains(FaultKind.UNMAPPED_READ.name))
    }
}
