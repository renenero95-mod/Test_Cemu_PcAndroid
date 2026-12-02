package dev.console2android.core

import dev.console2android.core.convert.JobRunner
import dev.console2android.core.convert.Fx1Pipeline
import dev.console2android.core.convert.PackageRuntime
import dev.console2android.core.convert.PackageStore
import dev.console2android.core.convert.PackageValidator
import dev.console2android.core.job.ConversionMode
import dev.console2android.core.job.JobState
import dev.console2android.core.library.ImportResult
import dev.console2android.core.library.JobFactory
import dev.console2android.core.library.JobStore
import dev.console2android.core.library.SourceLibrary
import dev.console2android.core.pe.PeImports
import dev.console2android.core.pe.PeLoadResult
import dev.console2android.core.pe.PeLoader
import dev.console2android.core.ppc.PpcInterpreter
import dev.console2android.core.ppc.StopKind
import dev.console2android.core.report.DeviceInfo
import dev.console2android.core.validation.CheckResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import dev.console2android.core.ppc.PpcAsm as A

/** Standard PE import directory → stubs → host services; unresolved imports are named and stop execution. Synthetic images only. */
class PeImportsTest {
    private val base = 0x8200_0000L
    private val table = 0x80 + 24 + 224
    private fun put32(b: ByteArray, o: Int, v: Long, big: Boolean = true) { for (k in 0 until 4) b[if (big) o + k else o + 3 - k] = (v ushr (24 - 8 * k)).toByte() }
    private fun put16(b: ByteArray, o: Int, v: Int, big: Boolean = true) { if (big) { b[o] = (v ushr 8).toByte(); b[o + 1] = v.toByte() } else { b[o + 1] = (v ushr 8).toByte(); b[o] = v.toByte() } }

    /** Lays out an import directory at VA 0x3000; returns bytes and the IAT RVA of every "module!name". */
    private class Idata(val bytes: ByteArray, val iat: Map<String, Long>)
    private fun idata(imports: List<Pair<String, List<String>>>, big: Boolean = true, byOrdinal: Boolean = false): Idata {
        val out = ByteArray(0x1000); val va = 0x3000L
        var p = 20 * (imports.size + 1)
        val iat = LinkedHashMap<String, Long>()
        fun str(s: String): Int { val o = p; s.toByteArray().copyInto(out, o); p += (s.length + 1 + 3) and 3.inv(); return o }
        for ((d, imp) in imports.withIndex()) {
            val (dll, names) = imp
            val nameOff = str(dll)
            val intOff = p; p += 4 * (names.size + 1)
            val iatOff = p; p += 4 * (names.size + 1)
            for ((i, n) in names.withIndex()) {
                if (byOrdinal) { put32(out, intOff + 4 * i, 0x8000_0000L or (i + 1).toLong(), big); put32(out, iatOff + 4 * i, 0x8000_0000L or (i + 1).toLong(), big) }
                else {
                    val hn = p; p += 2; val s = str(n); require(s == hn + 2); // hint(2) + name
                    put32(out, intOff + 4 * i, va + hn, big); put32(out, iatOff + 4 * i, va + hn, big)
                }
                iat["$dll!${if (byOrdinal) "#${i + 1}" else n}"] = va + iatOff + 4 * i
            }
            val o = 20 * d
            put32(out, o, va + intOff, big); put32(out, o + 12, va + nameOff, big); put32(out, o + 16, va + iatOff, big)
        }
        return Idata(out, iat)
    }

    private fun pe(code: IntArray, id: Idata?, big: Boolean = true, impRvaOverride: Long? = null): ByteArray {
        val img = ByteArray(0x5000)
        img[0] = 'M'.code.toByte(); img[1] = 'Z'.code.toByte(); put32(img, 0x3C, 0x80, big)
        "PE".toByteArray().copyInto(img, 0x80)
        put16(img, 0x84, 0x1F2, big); put16(img, 0x86, if (id != null) 3 else 2, big); put16(img, 0x80 + 20, 224, big)
        val opt = 0x80 + 24
        put16(img, opt, 0x10B, big); put32(img, opt + 16, 0x1000, big); put32(img, opt + 28, base, big); put32(img, opt + 56, 0x5000, big)
        put32(img, opt + 92, 16, big)
        if (id != null) { put32(img, opt + 104, impRvaOverride ?: 0x3000, big); put32(img, opt + 108, 40, big) }
        fun section(i: Int, name: String, va: Long, flags: Long) {
            val o = table + 40 * i
            name.toByteArray().copyInto(img, o); put32(img, o + 8, 0x1000, big); put32(img, o + 12, va, big); put32(img, o + 16, 0x1000, big); put32(img, o + 20, va, big); put32(img, o + 36, flags, big)
        }
        section(0, ".text", 0x1000, 0x6000_0020); section(1, ".data", 0x2000, 0xC000_0040)
        if (id != null) { section(2, ".idata", 0x3000, 0xC000_0040); id.bytes.copyInto(img, 0x3000) }
        for ((i, w) in code.withIndex()) put32(img, 0x1000 + 4 * i, w.toLong() and 0xFFFFFFFFL, true)
        return img
    }

    /** r12 = &IAT slot; r12 = [r12]; mtctr; bctrl */
    private fun callThrough(iatRva: Long) = intArrayOf(A.li(12, 0x82), A.sldi(12, 12, 24), A.ori(12, 12, iatRva.toInt()), A.lwz(12, 0, 12), A.mtctr(12), A.bctrl())

    private fun printAndExit(iat: Map<String, Long>, mid: IntArray = IntArray(0)) =
        intArrayOf(A.li(3, 42)) + callThrough(iat.getValue("c2a_host.dll!print_int")) + mid + intArrayOf(A.li(3, 7)) + callThrough(iat.getValue("c2a_host.dll!exit")) + intArrayOf(A.b(0))

    @Test fun iatSlotsPointToStubsAndHostServicesRun() {
        for (big in listOf(true, false)) {
            val id = idata(listOf("c2a_host.dll" to listOf("print_int", "exit")), big)
            val img = (PeLoader.load(pe(printAndExit(id.iat), id, big), memoryLayout = true) as PeLoadResult.Loaded).image
            assertEquals(2, img.imports.size); assertTrue(img.imports.all { it.resolved })
            assertEquals(PeImports.STUB_BASE, img.imports[0].stubAddress); assertEquals(PeImports.STUB_BASE + 16, img.imports[1].stubAddress)
            val mem = img.newMemory()
            assertEquals(PeImports.STUB_BASE, mem.load(img.imports[0].iatAddress, 4)) // IAT patched
            val r = PpcInterpreter(mem).run(img.initialState(), 1000)
            assertEquals("big=$big", StopKind.EXIT, r.stop); assertEquals(7, r.exitCode); assertEquals(listOf(42), r.output)
        }
    }

    @Test fun unresolvedImportStopsWithItsHostCallNumber() {
        val id = idata(listOf("c2a_host.dll" to listOf("print_int", "exit"), "xboxkrnl.exe" to listOf("NtAllocateVirtualMemory")))
        val code = printAndExit(id.iat, callThrough(id.iat.getValue("xboxkrnl.exe!NtAllocateVirtualMemory")))
        val img = (PeLoader.load(pe(code, id), true) as PeLoadResult.Loaded).image
        val un = img.imports.single { !it.resolved }
        assertEquals("xboxkrnl.exe!NtAllocateVirtualMemory", un.label()); assertEquals(PeImports.FIRST_UNRESOLVED_ID + 2, un.stubId)
        val r = PpcInterpreter(img.newMemory()).run(img.initialState(), 1000)
        assertEquals(StopKind.UNSUPPORTED, r.stop); assertEquals(listOf(42), r.output)
        assertTrue(r.detail!!, r.detail!!.contains("host call ${un.stubId}"))
    }

    @Test fun importsByOrdinalAreNamedAndUnresolved() {
        val id = idata(listOf("xam.xex" to listOf("a", "b")), byOrdinal = true)
        val img = (PeLoader.load(pe(intArrayOf(A.blr()), id), true) as PeLoadResult.Loaded).image
        assertEquals(listOf("xam.xex!#1", "xam.xex!#2"), img.imports.map { it.label() }); assertTrue(img.imports.none { it.resolved })
    }

    @Test fun malformedImportDirectoriesAreRefusedNotRepaired() {
        val id = idata(listOf("c2a_host.dll" to listOf("print_int")))
        fun refusal(b: ByteArray) = (PeLoader.load(b, true) as PeLoadResult.Refused).reason
        assertTrue(refusal(pe(intArrayOf(A.blr()), id, impRvaOverride = 0x9000)).contains("outside the mapped sections"))
        val badName = pe(intArrayOf(A.blr()), id).also { it[0x3000 + 20 * 2 + 1] = '!'.code.toByte() } // module name starts after 2 descriptors: corrupt a character
        assertTrue(refusal(badName).contains("unreadable or unsupported module name"))
        val noTerminator = pe(intArrayOf(A.blr()), id).also { put32(it, 0x3000 + 20 + 12, 1) } // second descriptor non-zero, no module name rva valid
        assertTrue(refusal(noTerminator).isNotEmpty())
    }

    @Test fun imageWithoutImportDirectoryIsUnchanged() {
        val img = (PeLoader.load(pe(intArrayOf(A.blr()), null), true) as PeLoadResult.Loaded).image
        assertTrue(img.imports.isEmpty()); assertTrue(img.regions.none { it.base == PeImports.STUB_BASE })
    }

    // ---- pipeline ----
    private lateinit var root: File
    @Before fun setUp() { root = Files.createTempDirectory("c2a-imp").toFile() }
    @After fun tearDown() { root.deleteRecursively() }

    private fun convert(bytes: ByteArray, mode: ConversionMode = ConversionMode.STRICT): Triple<dev.console2android.core.convert.PipelineOutcome, PackageStore, dev.console2android.core.convert.ConvertedPackage?> {
        val lib = SourceLibrary(root, { 1L }, 0L); val pk = PackageStore(root)
        val e = (lib.importSource(ByteArrayInputStream(bytes), "g.pe") as ImportResult.Added).entry
        val o = JobRunner(lib, pk, JobStore(root), DeviceInfo("t", "0", "none"), Fx1Pipeline.stages()) { 1L }.run(JobFactory.create(e, mode, null) { "j" })
        return Triple(o, pk, o.packageId?.let { pk.get(it) })
    }

    @Test fun peWithHostImportsConvertsAndAllEnginesAgreeIncludingNativeStubCalls() {
        val id = idata(listOf("c2a_host.dll" to listOf("print_int", "exit")))
        val (o, _, pkg) = convert(pe(printAndExit(id.iat), id))
        assertEquals(o.events.map { it.event.code }.toString(), JobState.READY, o.job.state)
        pkg!!
        assertEquals("2", pkg.manifest["importsTotal"]); assertEquals("2", pkg.manifest["importsResolved"]); assertEquals("", pkg.manifest["importsUnresolved"])
        assertEquals(CheckResult.PASS, o.validation!!.checks.single { it.id == "imports" }.result)
        val l = (PackageRuntime.load(pkg) as PackageRuntime.LoadResult.Ok).loaded
        assertEquals(2, l.image.imports.size)
        val ref = PackageRuntime.runReference(l); val ir = PackageRuntime.run(l); val nat = checkNotNull(PackageRuntime.runNative(l))
        assertEquals(StopKind.EXIT, ref.stop); assertEquals(7, ref.exitCode); assertEquals(listOf(42), ref.output)
        assertEquals(ref, ir.run); assertEquals(ref, nat.run)
        assertTrue(ir.fallbackSteps > 0) // the stubs live outside the translated range
    }

    @Test fun unresolvedImportsAreListedInManifestEventsAndAWarningCheck() {
        val id = idata(listOf("c2a_host.dll" to listOf("print_int", "exit"), "xboxkrnl.exe" to listOf("NtAllocateVirtualMemory")))
        val code = printAndExit(id.iat, callThrough(id.iat.getValue("xboxkrnl.exe!NtAllocateVirtualMemory")))
        val (o, _, pkg) = convert(pe(code, id))
        assertEquals(JobState.READY, o.job.state) // a package that stops at an unimplemented import is still a valid, honest conversion
        pkg!!
        assertEquals("3", pkg.manifest["importsTotal"]); assertEquals("2", pkg.manifest["importsResolved"])
        assertTrue(pkg.manifest["importsUnresolved"]!!.contains("xboxkrnl.exe!NtAllocateVirtualMemory"))
        val chk = o.validation!!.checks.single { it.id == "imports" }
        assertEquals(CheckResult.WARN, chk.result); assertTrue(chk.reason.contains("NtAllocateVirtualMemory"))
        assertTrue(o.events.any { it.event.code == "PE-IMPORTS" && it.event.message.contains("1 unresolved") })
        assertTrue(o.events.any { it.event.code == "PE-NO-KERNEL" })
        // all engines stop identically at the unresolved import
        val l = (PackageRuntime.load(pkg) as PackageRuntime.LoadResult.Ok).loaded
        val ref = PackageRuntime.runReference(l); val ir = PackageRuntime.run(l); val nat = checkNotNull(PackageRuntime.runNative(l))
        assertEquals(StopKind.UNSUPPORTED, ref.stop); assertEquals(ref, ir.run); assertEquals(ref, nat.run)
        assertEquals(CheckResult.PASS, o.validation!!.checks.single { it.id == "native-differential" }.result)
    }

    @Test fun tamperedImportListChangesTheImageHashAndIsRejected() {
        val id = idata(listOf("c2a_host.dll" to listOf("print_int", "exit")))
        val (_, _, pkg) = convert(pe(printAndExit(id.iat), id))
        val f = File(pkg!!.dir, "image-pe.bin"); val b = f.readBytes()
        f.writeBytes(b.copyOf(b.size - 1).also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
        assertTrue(pkg.integrityProblems().any { it.contains("image-pe.bin") })
        assertEquals(dev.console2android.core.validation.FcvOverall.FAIL, PackageValidator.validate(pkg, ConversionMode.STRICT).fcv)
    }
}
