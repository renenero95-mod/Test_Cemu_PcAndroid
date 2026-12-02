package dev.console2android.core.arm64

import dev.console2android.core.convert.CacheKey
import dev.console2android.core.convert.ConvertedPackage
import dev.console2android.core.convert.Fx1Pipeline
import dev.console2android.core.convert.JobRunner
import dev.console2android.core.convert.PackageFiles
import dev.console2android.core.convert.PackageInput
import dev.console2android.core.convert.PackageRuntime
import dev.console2android.core.convert.PackageStore
import dev.console2android.core.convert.PackageValidator
import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1ParseResult
import dev.console2android.core.fx1.Fx1Samples
import dev.console2android.core.ir.IrText
import dev.console2android.core.ir.PpcTranslator
import dev.console2android.core.job.ConversionMode
import dev.console2android.core.job.JobState
import dev.console2android.core.library.ImportResult
import dev.console2android.core.library.JobFactory
import dev.console2android.core.library.JobStore
import dev.console2android.core.library.SourceLibrary
import dev.console2android.core.ppc.PpcAsm as A
import dev.console2android.core.ppc.StopKind
import dev.console2android.core.report.DeviceInfo
import dev.console2android.core.validation.CheckResult
import dev.console2android.core.validation.FcvOverall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

/** The ARM64 artifact inside a Converted Game Package: written by the pipeline, hash-bound, validated by the FCV, and corrupted/forged variants are rejected. */
class NativePackageTest {
    private lateinit var root: File
    private lateinit var library: SourceLibrary
    private lateinit var packages: PackageStore
    private lateinit var store: JobStore
    @Before fun setUp() {
        root = Files.createTempDirectory("c2a-native").toFile()
        library = SourceLibrary(root, { 1_000L }, 0L); packages = PackageStore(root); store = JobStore(root)
    }
    @After fun tearDown() { root.deleteRecursively() }

    private fun convert(bytes: ByteArray, name: String): ConvertedPackage {
        val e = (library.importSource(ByteArrayInputStream(bytes), name) as ImportResult.Added).entry
        var n = 0
        val o = JobRunner(library, packages, store, DeviceInfo("t", "0", "none"), Fx1Pipeline.stages()) { 1_000L }.run(JobFactory.create(e, ConversionMode.STRICT, null) { "job-${++n}" })
        assertEquals(o.events.toString(), JobState.READY, o.job.state)
        return checkNotNull(packages.get(checkNotNull(o.packageId)))
    }

    @Test fun pipelineWritesHashBoundNativeArtifactAndFcvValidatesIt() {
        val pkg = convert(Fx1Samples.sumAndDouble(), Fx1Samples.SUM_AND_DOUBLE_NAME)
        assertTrue(pkg.hasNative)
        assertTrue(File(pkg.dir, PackageFiles.NATIVE_CODE).length() > 0)
        assertEquals(A64CodeGen.VERSION, pkg.manifest["nativeCodegen"])
        assertTrue(pkg.integrityProblems().isEmpty())
        val v = PackageValidator.validate(pkg, ConversionMode.STRICT)
        for (id in listOf("target-architecture", "native-loadable", "native-reproducible", "native-differential"))
            assertEquals(id, CheckResult.PASS, v.checks.single { it.id == id }.result)
        assertTrue(checkNotNull(v.nativeSteps) > 0)
        assertEquals(v.nativeSteps.toString(), v.toStatusMap(0L)["nativeSteps"])
        assertTrue(v.fcv != FcvOverall.FAIL)
        // the packaged native code runs and equals the reference interpreter
        val loaded = (PackageRuntime.load(pkg) as PackageRuntime.LoadResult.Ok).loaded
        assertNotNull(loaded.native)
        val nat = checkNotNull(PackageRuntime.runNative(loaded))
        assertEquals(StopKind.EXIT, nat.run.stop)
        assertEquals(Fx1Samples.SUM_AND_DOUBLE_OUTPUT, nat.run.output)
        assertEquals(PackageRuntime.runReference(loaded), nat.run)
        assertTrue(nat.nativeSteps > 0)
    }

    @Test fun checksumSampleRunsNatively() {
        val pkg = convert(Fx1Samples.checksum(), Fx1Samples.CHECKSUM_NAME)
        val loaded = (PackageRuntime.load(pkg) as PackageRuntime.LoadResult.Ok).loaded
        val nat = checkNotNull(PackageRuntime.runNative(loaded))
        assertEquals(Fx1Samples.CHECKSUM_OUTPUT, nat.run.output)
        assertEquals(PackageRuntime.runReference(loaded), nat.run)
    }

    @Test fun tamperedNativeCodeIsDetectedAndTheCachedPackageIsDropped() {
        val pkg = convert(Fx1Samples.sumAndDouble(), Fx1Samples.SUM_AND_DOUBLE_NAME)
        val f = File(pkg.dir, PackageFiles.NATIVE_CODE)
        val b = f.readBytes(); b[8] = (b[8].toInt() xor 0x10).toByte(); f.writeBytes(b)
        assertTrue(pkg.integrityProblems().any { it.contains(PackageFiles.NATIVE_CODE) })
        assertNull(packages.lookupIntact(pkg.id))
        assertNull(packages.get(pkg.id))
    }

    @Test fun missingNativeFileIsReported() {
        val pkg = convert(Fx1Samples.sumAndDouble(), Fx1Samples.SUM_AND_DOUBLE_NAME)
        File(pkg.dir, PackageFiles.NATIVE_INDEX).delete()
        assertTrue(pkg.integrityProblems().contains("missing ${PackageFiles.NATIVE_INDEX}"))
    }

    private fun compiled(words: IntArray): Triple<ByteArray, NativeProgram, String> {
        val img = Fx1ImageOf(words)
        val tr = PpcTranslator.translate(img.first, Fx1.CODE_BASE, Fx1.CODE_BASE)
        return Triple(img.first, A64CodeGen(false).compile(tr.program), IrText.write(tr.program))
    }
    private fun Fx1ImageOf(words: IntArray) = A.assemble(*words) to ByteArray(0)

    @Test fun indexRoundTripsAndRejectsDamage() {
        val (_, np, _) = compiled(intArrayOf(A.li(3, 1), A.fadd(1, 2, 3), A.li(4, 2), A.b(8), A.nop(), A.li(0, 2), A.sc()))
        val idx = NativeProgramIo.writeIndex(np)
        val back = checkNotNull(NativeProgramIo.parse(idx, np.code))
        assertEquals(idx, NativeProgramIo.writeIndex(back))
        assertTrue(back.code.contentEquals(np.code)); assertEquals(np.segments.size, back.segments.size)
        assertEquals(np.coverage.notNative, back.coverage.notNative)
        // damaged variants
        assertNull(NativeProgramIo.parse(idx, np.code.copyOf(np.code.size + 4)))                     // code size mismatch
        assertNull(NativeProgramIo.parse(idx.replace("C2ANATIVE 1", "C2ANATIVE 2"), np.code))         // format
        assertNull(NativeProgramIo.parse(idx.replace("codegen ${A64CodeGen.VERSION}", "codegen c2a-a64/0"), np.code))
        assertNull(NativeProgramIo.parse(idx + "bogus line\n", np.code))
        assertNull(NativeProgramIo.parse(idx.replace(Regex("seg ([0-9a-f]+) 0 "), "seg $1 2 "), np.code)) // misaligned offset
        val first = np.segments.first()
        assertNull(NativeProgramIo.parse(idx.replace(" ${first.codeSize} ", " ${np.code.size + 4} "), np.code)) // size beyond blob
        assertNull(NativeProgramIo.parse(idx + "seg ${first.startPc.toString(16)} ${first.codeOffset} ${first.codeSize} 0 -\n", np.code)) // duplicate start / overlap
    }

    @Test fun forgedNativeCodeFromAnotherProgramFailsTheValidator() {
        val sample = (Fx1.parse(Fx1Samples.sumAndDouble()) as Fx1ParseResult.Success).image
        val tr = PpcTranslator.translate(sample.code, Fx1.CODE_BASE, Fx1.CODE_BASE + sample.entryOffset)
        val (_, otherNative, _) = compiled(intArrayOf(A.li(3, 9), A.li(0, 2), A.sc()))
        val sourceSha = "ab".repeat(32)
        val pkg = packages.write(PackageInput(
            cacheKey = CacheKey.of(sourceSha, ConversionMode.STRICT), sourceSha256 = sourceSha, mode = ConversionMode.STRICT, programText = IrText.write(tr.program),
            code = sample.code, data = sample.data, entry = Fx1.CODE_BASE + sample.entryOffset, codeBase = Fx1.CODE_BASE,
            translatedInstructions = tr.instructionCount, unsupportedCount = 0, externalTargets = 0, createdAtEpochMs = 1L, native = otherNative,
        ))
        assertTrue(pkg.integrityProblems().isEmpty()) // hashes are honest: only the content is wrong
        val v = PackageValidator.validate(pkg, ConversionMode.STRICT)
        assertEquals(CheckResult.FAIL, v.checks.single { it.id == "native-reproducible" }.result)
        assertEquals(FcvOverall.FAIL, v.fcv)
    }

    @Test fun packageWithoutNativeCodeIsStillValidButWarned() {
        val sample = (Fx1.parse(Fx1Samples.sumAndDouble()) as Fx1ParseResult.Success).image
        val tr = PpcTranslator.translate(sample.code, Fx1.CODE_BASE, Fx1.CODE_BASE + sample.entryOffset)
        val sourceSha = "cd".repeat(32)
        val pkg = packages.write(PackageInput(
            cacheKey = CacheKey.of(sourceSha, ConversionMode.STRICT), sourceSha256 = sourceSha, mode = ConversionMode.STRICT, programText = IrText.write(tr.program),
            code = sample.code, data = sample.data, entry = Fx1.CODE_BASE + sample.entryOffset, codeBase = Fx1.CODE_BASE,
            translatedInstructions = tr.instructionCount, unsupportedCount = 0, externalTargets = 0, createdAtEpochMs = 1L,
        ))
        assertTrue(!pkg.hasNative)
        val v = PackageValidator.validate(pkg, ConversionMode.STRICT)
        assertEquals(CheckResult.WARN, v.checks.single { it.id == "target-architecture" }.result)
        assertTrue(v.checks.none { it.id.startsWith("native-") })
        assertNull(v.nativeSteps)
    }
}
