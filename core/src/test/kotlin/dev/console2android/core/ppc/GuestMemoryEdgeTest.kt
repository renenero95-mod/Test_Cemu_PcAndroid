package dev.console2android.core.ppc

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** Address edge cases: nothing may be reached through signed overflow of `addr + len` (regression found while writing the native runtime's host test). */
class GuestMemoryEdgeTest {
    private val low = GuestRegion(0x1000, ByteArray(64) { (0x10 + it).toByte() }, writable = true, executable = false)
    private val mem = GuestMemory(listOf(low))

    private fun faultOf(block: () -> Unit): GuestFault {
        try { block() } catch (f: GuestFault) { return f }
        fail("expected a guest fault"); throw IllegalStateException()
    }

    @Test fun addressesNearTwoToThe63AreUnmappedNotAnException() {
        for (a in longArrayOf(Long.MAX_VALUE - 7, Long.MAX_VALUE - 3, Long.MAX_VALUE, Long.MIN_VALUE, -4L, -8L)) {
            assertEquals("read $a", FaultKind.UNMAPPED_READ, faultOf { mem.load(a and -8L, 8) }.kind)
            assertEquals("read4 $a", FaultKind.UNMAPPED_READ, faultOf { mem.load(a and -4L, 4) }.kind)
            assertEquals("write $a", FaultKind.UNMAPPED_WRITE, faultOf { mem.store(a and -4L, 1, 4) }.kind)
            assertEquals("fetch $a", FaultKind.BAD_FETCH, faultOf { mem.fetch(a and -4L) }.kind)
        }
    }

    @Test fun regionBoundsAreExactAtBothEnds() {
        assertEquals(0x10111213L, mem.load(0x1000, 4)); assertEquals(0x4C4D4E4FL, mem.load(0x103C, 4))
        assertEquals(FaultKind.UNMAPPED_READ, faultOf { mem.load(0x1040, 4) }.kind)
        assertEquals(FaultKind.UNMAPPED_READ, faultOf { mem.load(0x0FFC, 4) }.kind)
        assertEquals(0x38393A3B3C3D3E3FL, mem.load(0x1028, 8))
    }

    @Test fun aRegionEndingAtTwoToThe63IsFullyAddressable() {
        val top = GuestRegion(Long.MAX_VALUE - 31, ByteArray(32) { it.toByte() }, writable = true, executable = false)
        val m = GuestMemory(listOf(low, top))
        assertEquals(0x0001020304050607L, m.load(Long.MAX_VALUE - 31, 8))
        assertEquals(0x18191A1B1C1D1E1FL, m.load(Long.MAX_VALUE - 7, 8))
        assertEquals(0x1C1D1E1FL, m.load(Long.MAX_VALUE - 3, 4))
        m.store(Long.MAX_VALUE - 3, 0x01020304L, 4); assertEquals(0x01020304L, m.load(Long.MAX_VALUE - 3, 4))
    }
}
