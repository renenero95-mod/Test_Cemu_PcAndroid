package dev.console2android.core.pe

import dev.console2android.core.ppc.PpcAsm as A
import dev.console2android.core.xex.XexFormatInfo
import dev.console2android.core.xex.XexPayloadReport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PeAndPayloadTest {
    private lateinit var dir: File
    @Before fun setUp() { dir = Files.createTempDirectory("c2a-pe").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun put32(b: ByteArray, o: Int, v: Long, big: Boolean) { for (k in 0 until 4) b[if (big) o + k else o + 3 - k] = (v ushr (24 - 8 * k)).toByte() }
    private fun put16(b: ByteArray, o: Int, v: Int, big: Boolean) { if (big) { b[o] = (v ushr 8).toByte(); b[o + 1] = v.toByte() } else { b[o + 1] = (v ushr 8).toByte(); b[o] = v.toByte() } }

    /** Synthetic PE32: headers in page 0, `.text` at VA 0x1000 (code words), `.data` at VA 0x2000. Memory layout: raw pointer == VA. */
    private fun pe(codeWords: IntArray, big: Boolean, machine: Int = 0x1F2, rawPtrOverride: Long? = null): ByteArray {
        val img = ByteArray(0x3000)
        img[0] = 'M'.code.toByte(); img[1] = 'Z'.code.toByte(); put32(img, 0x3C, 0x80, big)
        val p = 0x80
        "PE".toByteArray().copyInto(img, p)
        put16(img, p + 4, machine, big); put16(img, p + 6, 2, big); put16(img, p + 20, 224, big)
        val opt = p + 24
        put16(img, opt, 0x10B, big); put32(img, opt + 16, 0x1000, big); put32(img, opt + 28, 0x82000000, big); put32(img, opt + 56, 0x3000, big)
        val t = opt + 224
        ".text".toByteArray().copyInto(img, t); put32(img, t + 8, 0x1000, big); put32(img, t + 12, 0x1000, big); put32(img, t + 16, 0x1000, big)
        put32(img, t + 20, rawPtrOverride ?: 0x1000, big); put32(img, t + 36, 0x6000_0020, big)
        ".data".toByteArray().copyInto(img, t + 40); put32(img, t + 48, 0x1000, big); put32(img, t + 52, 0x2000, big); put32(img, t + 56, 0x1000, big)
        put32(img, t + 60, 0x2000, big); put32(img, t + 76, 0xC000_0040, big)
        for ((i, w) in codeWords.withIndex()) put32(img, 0x1000 + 4 * i, w.toLong() and 0xFFFFFFFFL, true)
        return img
    }

    private fun be(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun be16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())

    private fun xex(payload: ByteArray, enc: Int = 0, comp: Int = 0): File {
        val peOff = 0x400
        val entries = listOf(XexFormatInfo.KEY_FILE_FORMAT_INFO to 0x100L)
        val out = ByteArray(peOff) + payload
        val head = "XEX2".toByteArray() + be(1) + be(peOff.toLong()) + be(0) + be(0x300) + be(entries.size.toLong()) + entries.flatMap { (k, v) -> (be(k) + be(v)).toList() }.toByteArray()
        head.copyInto(out)
        (be(8) + be16(enc) + be16(comp)).copyInto(out, 0x100)
        return File(dir, "t.xex").also { it.writeBytes(out) }
    }

    private val code = intArrayOf(A.li(3, 5), A.addi(3, 3, 1), A.blr(), 0, 0xFC000034.toInt() /* frsqrte: op63 xo26, estimate instructions not modelled */, 0x10000000 /* vmx op4 */, A.lwz(4, 0, 1))

    @Test fun parsesBothHeaderByteOrders() {
        for (big in listOf(true, false)) {
            val r = PeParser.parse(pe(code, big)) as PeResult.Success
            val i = r.image
            assertEquals(big, i.bigEndianHeaders); assertEquals(0x1F2, i.machine); assertTrue(i.isPowerPc)
            assertEquals(0x82000000L, i.imageBase); assertEquals(0x1000L, i.entryPointRva); assertEquals(2, i.sections.size)
            assertEquals(".text", i.sections[0].name); assertTrue(i.sections[0].isCode && i.sections[0].isExecutable)
            assertEquals(".data", i.sections[1].name); assertTrue(!i.sections[1].isExecutable)
        }
    }

    @Test fun rejectsGarbageAndInconsistentHeaders() {
        assertTrue(PeParser.parse(ByteArray(10)) is PeResult.NotPe)
        assertTrue(PeParser.parse(ByteArray(0x200)) is PeResult.NotPe)
        val bad = pe(code, true).also { it[0x80] = 'X'.code.toByte() }
        assertTrue(PeParser.parse(bad) is PeResult.NotPe)
        val noSections = pe(code, true).also { put16(it, 0x86, 0, true) }
        assertTrue(PeParser.parse(noSections) is PeResult.NotPe)
        val hugeOff = pe(code, true).also { put32(it, 0x3C, 0x7FFFFFF0, true) }
        assertTrue(PeParser.parse(hugeOff) is PeResult.NotPe)
    }

    @Test fun coverageCountsSupportedUnsupportedAndPadding() {
        val bytes = ByteArray(code.size * 4).also { b -> code.forEachIndexed { i, w -> put32(b, 4 * i, w.toLong() and 0xFFFFFFFFL, true) } }
        val c = PpcCoverage.scan(bytes)
        assertEquals(7L, c.totalWords); assertEquals(1L, c.zeroWords)
        assertEquals(4L, c.supportedWords) // li, addi, blr, lwz
        assertEquals(1L, c.unsupportedByKey["op63/xo26"]); assertEquals(1L, c.unsupportedByKey["op4(vmx)"]); assertEquals(2L, c.unsupportedWords)
        assertEquals(4 * 100.0 / 6, c.percentSupported(), 0.001) // 4 of the 6 non-zero words
        assertEquals(PpcCoverage.merge(listOf(c, c)).totalWords, 14L)
    }

    @Test fun payloadReportIncludesTheStaticMappingVerdict() {
        val ok = XexPayloadReport.describe(xex(pe(code, true)))
        assertTrue(ok, ok.contains("Static mapping: ok, 2 section(s)") && ok.contains("entry 0x82001000"))
        val bad = XexPayloadReport.describe(xex(pe(code, true, machine = 0x1F0)))
        assertTrue(bad, bad.contains("Static mapping: refused - little-endian PowerPC is not supported"))
    }

    @Test fun payloadReportForPlainXex() {
        val text = XexPayloadReport.describe(xex(pe(code, true)))
        assertTrue(text, text.contains("PowerPC (big-endian)") && text.contains("2 sections") && text.contains(".text") && text.contains("op63/xo26"))
        assertTrue(text, text.contains("1024 words") && text.contains("66.7%") && text.contains("not implemented"))
    }

    @Test fun payloadReportUsesVirtualAddressAndNotesRawPointerMismatch() {
        val text = XexPayloadReport.describe(xex(pe(code, false, rawPtrOverride = 0x400)))
        assertTrue(text, text.contains("differs from VA"))
    }

    @Test fun encryptedAndCompressedPayloadsAreNeverRead() {
        val e = XexPayloadReport.describe(xex(pe(code, true), enc = 1))
        assertTrue(e, e.contains("encrypted") && e.contains("does not decrypt") && !e.contains("PE image"))
        val c = XexPayloadReport.describe(xex(pe(code, true), comp = 1))
        assertTrue(c, c.contains("compressed") && c.contains("not implemented") && !c.contains("PE image"))
    }

    @Test fun nonPowerPcAndBrokenPayloadsAreReportedHonestly() {
        val arm = XexPayloadReport.describe(xex(pe(code, true, machine = 0x1C0)))
        assertTrue(arm, arm.contains("Not PowerPC"))
        val junk = XexPayloadReport.describe(xex(ByteArray(0x3000)))
        assertTrue(junk, junk.contains("not a readable PE"))
        assertTrue(XexPayloadReport.describe(File(dir, "nothing.bin").also { it.writeBytes(ByteArray(50)) }).contains("not readable"))
    }
}
