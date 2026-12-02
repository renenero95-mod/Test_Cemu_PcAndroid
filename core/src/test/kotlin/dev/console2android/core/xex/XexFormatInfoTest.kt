package dev.console2android.core.xex

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class XexFormatInfoTest {
    private lateinit var dir: File
    @Before fun setUp() { dir = Files.createTempDirectory("c2a-xfi").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun be(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun be16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())

    /** Synthetic XEX2: header + optional headers (entry point, base address, optionally file-format info at 0x100). */
    private fun xex(enc: Int?, comp: Int?, fmtOffset: Long = 0x100, size: Int = 0x400, entry: Long = 0x82001234, base: Long = 0x82000000): File {
        val entries = ArrayList<Pair<Long, Long>>()
        entries += XexFormatInfo.KEY_ENTRY_POINT to entry
        entries += XexFormatInfo.KEY_BASE_ADDRESS to base
        if (enc != null) entries += XexFormatInfo.KEY_FILE_FORMAT_INFO to fmtOffset
        val out = ByteArray(size)
        val head = "XEX2".toByteArray() + be(1) + be(0x200) + be(0) + be(0x300) + be(entries.size.toLong()) +
            entries.flatMap { (k, v) -> (be(k) + be(v)).toList() }.toByteArray()
        head.copyInto(out)
        if (enc != null && fmtOffset + 8 <= size) (be(8) + be16(enc) + be16(comp ?: 0)).copyInto(out, fmtOffset.toInt())
        return File(dir, "t.xex").also { it.writeBytes(out) }
    }

    @Test fun plainAndCompressedAndEncryptedAreClassified() {
        assertEquals(PayloadClass.PLAIN, XexFormatInfo.read(xex(0, 0))!!.payload)
        assertEquals(PayloadClass.COMPRESSED, XexFormatInfo.read(xex(0, 1))!!.payload)
        assertEquals(PayloadClass.COMPRESSED, XexFormatInfo.read(xex(0, 2))!!.payload)
        assertEquals(PayloadClass.ENCRYPTED, XexFormatInfo.read(xex(1, 0))!!.payload)
        assertEquals(PayloadClass.ENCRYPTED, XexFormatInfo.read(xex(1, 2))!!.payload)
    }

    @Test fun entryPointAndBaseAreReadAndDescribed() {
        val i = XexFormatInfo.read(xex(0, 0))!!
        assertEquals(0x82001234L, i.entryPoint); assertEquals(0x82000000L, i.baseAddress)
        val d = i.describe()
        assertTrue(d, d.contains("not encrypted, not compressed") && d.contains("0x82001234") && d.contains("0x82000000"))
        assertTrue(XexFormatInfo.read(xex(1, 2))!!.describe().contains("encrypted"))
        assertTrue(XexFormatInfo.read(xex(0, 2))!!.describe().contains("LZX"))
    }

    @Test fun missingOrBrokenFormatInfoIsUnknownNeverGuessed() {
        assertEquals(PayloadClass.UNKNOWN, XexFormatInfo.read(xex(null, null))!!.payload)
        val outside = XexFormatInfo.read(xex(0, 0, fmtOffset = 0x7FFFFFF0))
        // the probe/offset check rejects it: either unparseable (null) or UNKNOWN, but never PLAIN
        assertTrue(outside == null || outside.payload == PayloadClass.UNKNOWN)
    }

    @Test fun nonXexAndTruncatedFilesGiveNull() {
        assertNull(XexFormatInfo.read(File(dir, "x.bin").also { it.writeBytes(ByteArray(100)) }))
        assertNull(XexFormatInfo.read(File(dir, "y.bin").also { it.writeBytes("XEX2".toByteArray()) }))
        assertNull(XexFormatInfo.read(File(dir, "missing.bin")))
    }

    @Test fun executionInfoAndModuleNameAreReadWhenPresent() {
        val out = ByteArray(0x400)
        val entries = listOf(XexFormatInfo.KEY_EXECUTION_INFO to 0x200L, XexFormatInfo.KEY_ORIGINAL_NAME to 0x240L)
        ("XEX2".toByteArray() + be(1) + be(0x1F0) + be(0) + be(0x300) + be(2) + entries.flatMap { (k, v) -> (be(k) + be(v)).toList() }.toByteArray()).copyInto(out)
        (be(0x11111111) + be(0) + be(0) + be(0x4D5307E6)).copyInto(out, 0x200)       // media id, version, base version, title id
        (be(16) + "default.exe\u0000".toByteArray()).copyInto(out, 0x240)
        val f = File(dir, "e.xex").also { it.writeBytes(out) }
        val i = XexFormatInfo.read(f)!!
        assertEquals(0x4D5307E6L, i.titleId); assertEquals(0x11111111L, i.mediaId); assertEquals("default.exe", i.moduleName)
        assertTrue(i.describe().contains("title ID 4D5307E6") && i.describe().contains("module default.exe"))
    }

    @Test fun badOffsetsForOptionalInfoAreIgnored() {
        val out = ByteArray(0x300)
        val entries = listOf(XexFormatInfo.KEY_EXECUTION_INFO to 0x7FFFFFF0L, XexFormatInfo.KEY_ORIGINAL_NAME to 0x10L)
        ("XEX2".toByteArray() + be(1) + be(0x100) + be(0) + be(0x200) + be(2) + entries.flatMap { (k, v) -> (be(k) + be(v)).toList() }.toByteArray()).copyInto(out)
        val i = XexFormatInfo.read(File(dir, "b.xex").also { it.writeBytes(out) })!!
        assertNull(i.titleId); assertNull(i.moduleName)
    }
}
