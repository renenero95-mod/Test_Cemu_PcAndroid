package dev.console2android.core

import dev.console2android.core.arm64.A64CodeGen
import dev.console2android.core.convert.CacheKey
import dev.console2android.core.convert.GuestImage
import dev.console2android.core.convert.ImageKind
import dev.console2android.core.convert.JobRunner
import dev.console2android.core.convert.PackageRuntime
import dev.console2android.core.convert.PackageStore
import dev.console2android.core.convert.PackageValidator
import dev.console2android.core.convert.Fx1Pipeline
import dev.console2android.core.convert.PipelineOutcome
import dev.console2android.core.job.ConversionMode
import dev.console2android.core.job.JobState
import dev.console2android.core.library.ImportResult
import dev.console2android.core.library.JobFactory
import dev.console2android.core.library.JobStore
import dev.console2android.core.library.LibraryEntry
import dev.console2android.core.library.SourceKind
import dev.console2android.core.library.SourceLibrary
import dev.console2android.core.ppc.StopKind
import dev.console2android.core.report.DeviceInfo
import dev.console2android.core.validation.CheckResult
import dev.console2android.core.validation.FcvOverall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import dev.console2android.core.ppc.PpcAsm as A

/**
 * PE and plain-XEX2 sources through the whole conversion pipeline (validate → load → extract → translate → ARM64 → package → FCV).
 * All images are synthetic; nothing here says anything about real console executables.
 */
class PePipelineTest {
    private lateinit var root: File
    private lateinit var library: SourceLibrary
    private lateinit var packages: PackageStore
    private lateinit var store: JobStore
    private val device = DeviceInfo("test-device", "0", "none")
    private var jobCounter = 0

    @Before fun setUp() {
        root = Files.createTempDirectory("c2a-pe").toFile()
        library = SourceLibrary(root, { 1_000L }, 0L); packages = PackageStore(root); store = JobStore(root)
    }
    @After fun tearDown() { root.deleteRecursively() }

    private fun runner() = JobRunner(library, packages, store, device, Fx1Pipeline.stages()) { 1_000L }
    private fun import(bytes: ByteArray, name: String): LibraryEntry = (library.importSource(ByteArrayInputStream(bytes), name) as ImportResult.Added).entry
    private fun run(e: LibraryEntry, mode: ConversionMode = ConversionMode.STRICT): PipelineOutcome = runner().run(JobFactory.create(e, mode, null) { "job-${++jobCounter}" })
    private fun codes(o: PipelineOutcome) = o.events.map { it.event.code }

    private fun put32(b: ByteArray, o: Int, v: Long) { for (k in 0 until 4) b[o + k] = (v ushr (24 - 8 * k)).toByte() }
    private fun put16(b: ByteArray, o: Int, v: Int) { b[o] = (v ushr 8).toByte(); b[o + 1] = v.toByte() }
    private val base = 0x8200_0000L
    private val table = 0x80 + 24 + 224

    /** `.text` VA 0x1000 (code), `.data` VA 0x2000 (first word 41), optional `.text2` VA 0x3000 (code). Raw pointer == VA, so it is valid as a PE file and as a memory-layout payload. */
    private fun pe(code: IntArray, code2: IntArray? = null, machine: Int = 0x1F2, entryRva: Long = 0x1000): ByteArray {
        val img = ByteArray(0x4000)
        img[0] = 'M'.code.toByte(); img[1] = 'Z'.code.toByte(); put32(img, 0x3C, 0x80)
        "PE".toByteArray().copyInto(img, 0x80)
        put16(img, 0x84, machine); put16(img, 0x86, if (code2 != null) 3 else 2); put16(img, 0x80 + 20, 224)
        val opt = 0x80 + 24
        put16(img, opt, 0x10B); put32(img, opt + 16, entryRva); put32(img, opt + 28, base); put32(img, opt + 56, 0x4000)
        fun section(i: Int, name: String, va: Long, flags: Long) {
            val o = table + 40 * i
            name.toByteArray().copyInto(img, o); put32(img, o + 8, 0x1000); put32(img, o + 12, va); put32(img, o + 16, 0x1000); put32(img, o + 20, va); put32(img, o + 36, flags)
        }
        section(0, ".text", 0x1000, 0x6000_0020); section(1, ".data", 0x2000, 0xC000_0040)
        if (code2 != null) section(2, ".text2", 0x3000, 0x6000_0020)
        for ((i, w) in code.withIndex()) put32(img, 0x1000 + 4 * i, w.toLong() and 0xFFFFFFFFL)
        code2?.forEachIndexed { i, w -> put32(img, 0x3000 + 4 * i, w.toLong() and 0xFFFFFFFFL) }
        put32(img, 0x2000, 41)
        return img
    }

    /** r11 = data base; r3 = data[0] (41); r3 = f(r3) (r3 + 1) through bl; data[1] = r3; r3 = data[1]; exit(r3) → 42. */
    private fun program(callOffset: Int) = intArrayOf(
        A.li(11, 0x82), A.sldi(11, 11, 24), A.ori(11, 11, 0x2000), A.lwz(3, 0, 11),
        A.bl(callOffset), A.stw(3, 4, 11), A.lwz(3, 4, 11), A.li(0, 2), A.sc(), A.b(0) /* after sc execution could continue: park on a self-branch */,
        A.addi(3, 3, 1), A.blr(),
    )
    private val sameSectionPe get() = pe(program(24))

    private fun be(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    /** XEX2 header with a file-format-info header (encryption [enc], compression [comp]) and [payload] at 0x400. */
    private fun xex(payload: ByteArray, enc: Int = 0, comp: Int = 0): ByteArray {
        val out = ByteArray(0x400) + payload
        ("XEX2".toByteArray() + be(1) + be(0x400) + be(0) + be(0x300) + be(1) + be(0x3FF) + be(0x100)).copyInto(out)
        (be(8) + byteArrayOf((enc ushr 8).toByte(), enc.toByte(), (comp ushr 8).toByte(), comp.toByte())).copyInto(out, 0x100)
        return out
    }

    private fun readyPackage(o: PipelineOutcome) = checkNotNull(packages.get(checkNotNull(o.packageId)))

    @Test fun peFileIsDetectedConvertedValidatedAndRunsOnEveryEngine() {
        val e = import(sameSectionPe, "game.pe")
        assertEquals(SourceKind.PE, e.kind)
        val o = run(e)
        assertEquals(codes(o).toString(), JobState.READY, o.job.state)
        val pkg = readyPackage(o)
        assertEquals("pe", pkg.manifest["imageKind"]); assertEquals("true", pkg.manifest["addr32"])
        assertTrue(File(pkg.dir, "image-pe.bin").isFile); assertNotNull(pkg.manifest["imageSha256"])
        assertEquals((base + 0x1000).toString(16), pkg.manifest["entry"]); assertEquals((base + 0x1000).toString(16), pkg.manifest["codeBase"])
        assertTrue(pkg.hasNative); assertTrue(pkg.integrityProblems().isEmpty())
        val v = checkNotNull(o.validation)
        assertTrue(v.fcv != FcvOverall.FAIL)
        for (id in listOf("smoke-differential", "native-reproducible", "native-differential")) assertEquals(id, CheckResult.PASS, v.checks.single { it.id == id }.result)
        // all three engines, from the package alone
        val l = (PackageRuntime.load(pkg) as PackageRuntime.LoadResult.Ok).loaded
        assertEquals(ImageKind.PE, l.image.kind); assertTrue(l.image.addr32); assertTrue(l.native!!.addr32)
        val ref = PackageRuntime.runReference(l); val ir = PackageRuntime.run(l); val nat = checkNotNull(PackageRuntime.runNative(l))
        assertEquals(StopKind.EXIT, ref.stop); assertEquals(42, ref.exitCode)
        assertEquals(ref, ir.run); assertEquals(ref, nat.run)
        assertTrue(nat.nativeSteps > 0)
        assertEquals(0L, ir.fallbackSteps)
    }

    @Test fun plainXex2PayloadIsConvertedLikeAPeFile() {
        val e = import(xex(sameSectionPe), "game.xex")
        assertEquals(SourceKind.XEX2, e.kind)
        val o = run(e)
        assertEquals(codes(o).toString(), JobState.READY, o.job.state)
        val l = (PackageRuntime.load(readyPackage(o)) as PackageRuntime.LoadResult.Ok).loaded
        val r = PackageRuntime.run(l)
        assertEquals(StopKind.EXIT, r.run.stop); assertEquals(42, r.run.exitCode)
        assertEquals(PackageRuntime.runReference(l), r.run)
    }

    @Test fun encryptedOrCompressedXexIsStillRefusedAndNothingIsPackaged() {
        for ((enc, comp, word) in listOf(Triple(1, 0, "encrypted"), Triple(0, 2, "compressed"))) {
            val o = run(import(xex(sameSectionPe, enc, comp) + byteArrayOf(enc.toByte(), comp.toByte()), "g$enc$comp.xex"))
            assertEquals(JobState.FAILED, o.job.state)
            val msg = o.events.single { it.event.code == "FORMAT-UNSUPPORTED" }.event.message
            assertTrue(msg, msg.contains(word))
        }
        assertTrue(packages.list().isEmpty())
    }

    @Test fun plainXexWithoutAReadablePeIsRefusedWithTheLoaderReason() {
        val o = run(import(xex(ByteArray(0x200)), "junk.xex"))
        assertEquals(JobState.FAILED, o.job.state)
        val msg = o.events.single { it.event.code == "FORMAT-UNSUPPORTED" }.event.message
        assertTrue(msg, msg.contains("not a readable PE image"))
    }

    @Test fun nonPowerPcPeIsRefused() {
        val e = import(pe(program(24), machine = 0x14C), "x86.exe")
        assertEquals(SourceKind.PE, e.kind) // detection is by headers; convertibility is decided by the loader
        val o = run(e)
        assertEquals(JobState.FAILED, o.job.state)
        assertTrue(o.events.single { it.event.code == "FORMAT-UNSUPPORTED" }.event.message.contains("not PowerPC"))
        assertTrue(packages.list().isEmpty())
    }

    @Test fun mzFileWithoutPeHeadersStaysUnknown() {
        assertEquals(SourceKind.UNKNOWN, import(byteArrayOf('M'.code.toByte(), 'Z'.code.toByte()) + ByteArray(300), "dos.exe").kind)
    }

    @Test fun callIntoAnotherExecutableSectionIsReportedAndStillRunsThroughTheFallback() {
        // .text calls a function that lives in .text2 (not translated): an external target, executed by the interpreter fallback
        val p = pe(program(0x3000 - 0x1000 - 4 * 4), code2 = intArrayOf(A.addi(3, 3, 1), A.blr()))
        val e = import(p, "two.pe")
        val strict = run(e, ConversionMode.STRICT)
        assertEquals(JobState.FAILED, strict.job.state) // STRICT refuses partial translation
        val bal = run(e, ConversionMode.BALANCED)
        assertEquals(codes(bal).toString(), JobState.READY, bal.job.state)
        assertTrue(codes(bal).contains("TRANSLATED"))
        val pkg = readyPackage(bal)
        assertEquals("1", pkg.manifest["external"])
        val l = (PackageRuntime.load(pkg) as PackageRuntime.LoadResult.Ok).loaded
        val ref = PackageRuntime.runReference(l); val ir = PackageRuntime.run(l); val nat = checkNotNull(PackageRuntime.runNative(l))
        assertEquals(StopKind.EXIT, ref.stop); assertEquals(42, ref.exitCode)
        assertEquals(ref, ir.run); assertEquals(ref, nat.run)
        assertTrue(ir.fallbackSteps > 0)
    }

    @Test fun conversionIsCachedAndDeterministic() {
        val e = import(sameSectionPe, "game.pe")
        val a = run(e); val key = CacheKey.of(e.sha256, ConversionMode.STRICT)
        assertEquals(key, a.packageId)
        val hashes = readyPackage(a).manifest.filterKeys { it.endsWith("Sha256") }
        val b = run(e)
        assertEquals(JobState.READY, b.job.state)
        assertTrue(codes(b).contains("PACKAGE-CACHE-HIT"))
        assertEquals(hashes, readyPackage(b).manifest.filterKeys { it.endsWith("Sha256") })
    }

    @Test fun tamperedImageMapIsDetectedByIntegrityAndByTheValidator() {
        val o = run(import(sameSectionPe, "game.pe"))
        val pkg = readyPackage(o)
        val f = File(pkg.dir, "image-pe.bin")
        val bytes = f.readBytes()
        // change one byte of the data section inside the map: hash binding must notice
        val tampered = bytes.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        f.writeBytes(tampered)
        assertTrue(pkg.integrityProblems().any { it.contains("image-pe.bin") })
        assertTrue(PackageRuntime.load(pkg) is PackageRuntime.LoadResult.Failed)
        assertEquals(FcvOverall.FAIL, PackageValidator.validate(pkg, ConversionMode.STRICT).fcv)
        // missing map
        f.delete()
        assertTrue(pkg.integrityProblems().any { it.contains("missing image-pe.bin") })
    }

    @Test fun manifestThatLiesAboutTheImageKindOrDropsTheMapDoesNotLoad() {
        val o = run(import(sameSectionPe, "game.pe"))
        val pkg = readyPackage(o)
        // a PE package whose manifest claims FX1 must not load (the FX1 code base differs) – rewrite manifest and its hash binding stays valid
        val mf = File(pkg.dir, "manifest.properties")
        mf.writeText(mf.readText().replace("imageKind=pe", "imageKind=fx1"))
        val reopened = checkNotNull(dev.console2android.core.convert.ConvertedPackage.open(pkg.dir))
        assertTrue(PackageRuntime.load(reopened) is PackageRuntime.LoadResult.Failed)
        mf.writeText(mf.readText().replace("imageKind=fx1", "imageKind=weird"))
        val weird = checkNotNull(dev.console2android.core.convert.ConvertedPackage.open(pkg.dir))
        assertNull(weird.imageKind)
        assertTrue(weird.integrityProblems().any { it.contains("unknown image kind") })
    }

    @Test fun nativeCodeForPeUses32BitAddressing() {
        val o = run(import(sameSectionPe, "game.pe"))
        val l = (PackageRuntime.load(readyPackage(o)) as PackageRuntime.LoadResult.Ok).loaded
        val np = checkNotNull(l.native)
        assertTrue(np.addr32)
        // the 64-bit variant is different code: a package built with the wrong address mode would fail native-reproducible
        assertFalse(A64CodeGen(false).compile(l.program).code.contentEquals(np.code))
    }

    @Test fun guestImageBlobIsStrict() {
        val o = run(import(sameSectionPe, "game.pe"))
        val l = (PackageRuntime.load(readyPackage(o)) as PackageRuntime.LoadResult.Ok).loaded
        val blob = checkNotNull(l.image.regionBlob())
        val size = l.image.code.size
        assertNotNull(GuestImage.fromBlob(blob, l.image.codeBase, size))
        assertNull(GuestImage.fromBlob(blob + byteArrayOf(0), l.image.codeBase, size))           // trailing byte
        assertNull(GuestImage.fromBlob(blob.copyOf(blob.size - 3), l.image.codeBase, size))       // truncated
        assertNull(GuestImage.fromBlob(blob, l.image.codeBase + 4, size))                          // no executable region there
        assertNull(GuestImage.fromBlob(blob, l.image.codeBase, size + 0x2000))                     // code range larger than the region
        assertNull(GuestImage.fromBlob(blob.copyOf().also { it[0] = 'X'.code.toByte() }, l.image.codeBase, size)) // magic
    }

    @Test fun existingFx1PackagesStillReportTheFx1KindAndNoImageFile() {
        val o = run(import(dev.console2android.core.fx1.Fx1Samples.sumAndDouble(), "s.fx1"))
        val pkg = readyPackage(o)
        assertEquals("fx1", pkg.manifest["imageKind"]); assertEquals("false", pkg.manifest["addr32"])
        assertFalse(File(pkg.dir, "image-pe.bin").exists()); assertNull(pkg.manifest["imageSha256"])
    }
}
