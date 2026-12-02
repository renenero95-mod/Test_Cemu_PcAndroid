package dev.console2android.core.convert

import dev.console2android.core.arm64.A64CodeGen
import dev.console2android.core.diag.DiagnosticEvent
import dev.console2android.core.diag.FailureDomain
import dev.console2android.core.diag.RecoveryRoute
import dev.console2android.core.diag.Severity
import dev.console2android.core.fx1.Fx1
import dev.console2android.core.ir.IrText
import dev.console2android.core.ir.PpcTranslator
import dev.console2android.core.job.JobState
import dev.console2android.core.job.StageResult
import dev.console2android.core.library.SourceKind
import java.io.File

/**
 * The conversion pipeline: a source (C2A-FX1 synthetic fixture, PowerPC PE32 file, or XEX2 whose payload is stored in the clear)
 * is validated, loaded into a [GuestImage], extracted, translated to C2A-IR, compiled to ARM64, packaged (cache-addressed) and independently validated.
 *
 * Every stage output is a SHA-256 that chains to the previous one, so a resumed job proves that nothing changed
 * underneath it. XEX1 sources and XEX2 files with an encrypted or compressed payload are NOT converted: the validate stage rejects
 * them with a clear `FORMAT-UNSUPPORTED` event (they can still be imported, analysed and compared in the library). Nothing is decrypted or decompressed.
 */
object Fx1Pipeline {
    const val V_VALIDATE = "c2a-fx1-validate/1"
    const val V_ANALYZE = "c2a-fx1-analyze/1"
    const val V_EXTRACT = "c2a-fx1-extract/1"
    const val V_PACKAGE = "c2a-fx1-package/2"
    const val V_FINAL = "c2a-fx1-final/1"
    val V_TRANSLATE = "${ToolVersions.TRANSLATOR}+${ToolVersions.IR_FORMAT}"

    /** Source files above this are rejected before being read (header + two maximal sections). */
    const val MAX_SOURCE_BYTES = Fx1.HEADER_SIZE + 2 * Fx1.MAX_SECTION

    fun stages(): List<Stage> = listOf(ValidateStage, AnalyzeStage, ExtractStage, TranslateStage, PackageStage, FinalValidationStage)

    internal fun ev(code: String, sev: Severity, stage: String, msg: String, domain: FailureDomain = FailureDomain.UNKNOWN, subject: String? = null, route: RecoveryRoute = RecoveryRoute.NONE) =
        DiagnosticEvent(code, sev, domain, "fx1-pipeline", stage, msg, route, subject)

    internal fun extractHash(imageIdentity: String): String = sha256("c2a-extract/1|$imageIdentity")

    internal const val EXTRACT_PROPS = "extract.properties"

    /** Reads the extracted image back from the job work directory (null when missing or inconsistent). */
    internal fun loadExtracted(dir: File): GuestImage? {
        val p = readProps(File(dir, EXTRACT_PROPS))
        return when (p["kind"] ?: "fx1") {
            "fx1" -> {
                val entry = p["entry"]?.toIntOrNull() ?: return null
                val codeF = File(dir, PackageFiles.CODE); val dataF = File(dir, PackageFiles.DATA)
                if (!codeF.isFile || !dataF.isFile) return null
                val code = codeF.readBytes(); val data = dataF.readBytes()
                if (sha256(code) != p["codeSha256"] || sha256(data) != p["dataSha256"]) return null
                GuestImage.fromFx1(dev.console2android.core.fx1.Fx1Image(entry, code, data))
            }
            "pe" -> {
                val f = File(dir, PackageFiles.IMAGE)
                if (!f.isFile) return null
                val blob = f.readBytes()
                if (sha256(blob) != p["imageSha256"]) return null
                val base = p["codeBase"]?.toLongOrNull(16) ?: return null
                val size = p["codeSize"]?.toIntOrNull() ?: return null
                val img = GuestImage.fromBlob(blob, base, size) ?: return null
                if (sha256(img.code) != p["codeSha256"] || img.identity != p["identity"]) null else img
            }
            else -> null
        }
    }

    /** Extract-stage files + properties for [img] (the properties bind what [loadExtracted] later re-verifies). */
    internal fun writeExtracted(dir: File, img: GuestImage) {
        val props = linkedMapOf("kind" to img.kind.id, "codeSha256" to sha256(img.code), "identity" to img.identity)
        when (img.kind) {
            ImageKind.FX1 -> {
                File(dir, PackageFiles.CODE).writeBytes(img.code)
                File(dir, PackageFiles.DATA).writeBytes(img.data)
                props["entry"] = (img.entry - img.codeBase).toString(); props["dataSha256"] = sha256(img.data)
            }
            ImageKind.PE -> {
                val blob = checkNotNull(img.regionBlob())
                File(dir, PackageFiles.IMAGE).writeBytes(blob)
                props["imageSha256"] = sha256(blob); props["codeBase"] = img.codeBase.toString(16); props["codeSize"] = img.code.size.toString()
            }
        }
        writeAtomic(File(dir, EXTRACT_PROPS), canonicalProps(props))
    }

    internal fun translate(img: GuestImage) = PpcTranslator.translate(img.code, img.codeBase, img.entry)
}

private fun fail(stage: String, code: String, msg: String, subject: String? = null) =
    StageResult.Failure(Fx1Pipeline.ev(code, Severity.ERROR, stage, msg, subject = subject))

internal object ValidateStage : Stage {
    override val state = JobState.VALIDATING
    override val toolVersion = Fx1Pipeline.V_VALIDATE

    override fun execute(ctx: PipelineContext, input: String): StageResult {
        val entry = ctx.source
        if (!SourceImages.supports(entry.kind)) {
            return StageResult.Unsupported(listOf(Fx1Pipeline.ev(
                "FORMAT-UNSUPPORTED", Severity.ERROR, "validate",
                "Conversion of ${entry.kind} sources is not implemented: only C2A-FX1 fixtures, PowerPC PE32 files and XEX2 files with a plain (not encrypted, not compressed) payload can be converted. " +
                    "The source stays in the library and can still be analysed and compared with the XEX1/XEX2 reference identifiers.",
                FailureDomain.INPUT_VALIDATION, route = RecoveryRoute.UNSUPPORTED,
            )))
        }
        val limit = if (entry.kind == SourceKind.C2AFX1) Fx1Pipeline.MAX_SOURCE_BYTES.toLong() else SourceImages.MAX_PE_SOURCE_BYTES
        if (entry.sizeBytes > limit) return fail("validate", if (entry.kind == SourceKind.C2AFX1) "FX1-TOO-LARGE" else "PE-TOO-LARGE", "Source is larger than $limit bytes.")
        if (!ctx.library.verify(entry.sha256)) return fail("validate", "SOURCE-CORRUPT", "The stored source no longer matches its SHA-256.", entry.sha256.take(16))
        // XEX2 is only convertible when the payload is in the clear: decide here, with the exact reason, before any later stage runs.
        if (entry.kind == SourceKind.XEX2) {
            val file = ctx.library.sourceFile(entry.sha256) ?: return fail("validate", "SOURCE-MISSING", "The source file is missing.")
            val r = SourceImages.load(entry.kind, file)
            if (r is SourceLoad.Unsupported) return unsupported(entry.kind.name, r)
        }
        return StageResult.Success(sha256("c2a-validated/1|$input|${entry.kind}"))
    }

    internal fun unsupported(kind: String, r: SourceLoad.Unsupported) = StageResult.Unsupported(listOf(Fx1Pipeline.ev(
        "FORMAT-UNSUPPORTED", Severity.ERROR, "validate",
        "Conversion of this $kind source is not possible: ${r.message.trim()} The source stays in the library and can still be analysed.",
        FailureDomain.INPUT_VALIDATION, route = RecoveryRoute.UNSUPPORTED,
    )))
}

internal object AnalyzeStage : Stage {
    override val state = JobState.ANALYZING
    override val toolVersion = Fx1Pipeline.V_ANALYZE

    override fun execute(ctx: PipelineContext, input: String): StageResult {
        val file = ctx.library.sourceFile(ctx.source.sha256) ?: return fail("analyze", "SOURCE-MISSING", "The source file is missing.")
        return when (val r = SourceImages.load(ctx.source.kind, file)) {
            is SourceLoad.Malformed -> StageResult.Unsupported(r.events)
            is SourceLoad.Failed -> fail("analyze", r.code, r.message)
            is SourceLoad.Unsupported -> ValidateStage.unsupported(ctx.source.kind.name, r)
            is SourceLoad.Ok -> {
                val img = r.image
                if (img.kind == ImageKind.FX1) {
                    ctx.events += Fx1Pipeline.ev("FX1-PARSED", Severity.INFO, "analyze",
                        "C2A-FX1 parsed: ${img.code.size / 4} code words, ${img.data.size} data bytes.", FailureDomain.INPUT_VALIDATION)
                } else {
                    ctx.events += Fx1Pipeline.ev("PE-LOADED", Severity.INFO, "analyze",
                        "PE image mapped: ${img.regions.size - 1} section(s) at their preferred base, entry 0x${img.entry.toString(16)}, translated code range 0x${img.codeBase.toString(16)}+0x${img.code.size.toString(16)}, 32-bit addressing.",
                        FailureDomain.INPUT_VALIDATION)
                    if (img.imports.isNotEmpty()) {
                        val un = img.imports.filter { !it.resolved }
                        ctx.events += Fx1Pipeline.ev("PE-IMPORTS", if (un.isEmpty()) Severity.INFO else Severity.WARNING, "analyze",
                            "${img.imports.size} import(s) from ${img.imports.map { it.module }.toSet().size} module(s) bound to stubs: ${img.imports.size - un.size} resolved to host services, ${un.size} unresolved" +
                                (if (un.isEmpty()) "." else " (" + un.take(8).joinToString { "${it.label()} -> host call ${it.stubId}" } + (if (un.size > 8) ", ..." else "") + "); calling an unresolved import stops execution."),
                            FailureDomain.INPUT_VALIDATION)
                    }
                    ctx.events += Fx1Pipeline.ev("PE-NO-KERNEL", Severity.WARNING, "analyze",
                        "There is no Xbox 360 kernel/library layer: only the project's own host services (module c2a_host: print_int, exit) are implemented. Relocations are not applied (preferred base only).",
                        FailureDomain.INPUT_VALIDATION)
                }
                StageResult.Success(img.identity)
            }
        }
    }
}

internal object ExtractStage : Stage {
    override val state = JobState.EXTRACTING
    override val toolVersion = Fx1Pipeline.V_EXTRACT

    override fun outputStillValid(ctx: PipelineContext, outputSha256: String): Boolean {
        val img = Fx1Pipeline.loadExtracted(ctx.workDir) ?: return false
        return Fx1Pipeline.extractHash(img.identity) == outputSha256
    }

    override fun execute(ctx: PipelineContext, input: String): StageResult {
        val file = ctx.library.sourceFile(ctx.source.sha256) ?: return fail("extract", "SOURCE-MISSING", "The source file is missing.")
        val img = (SourceImages.load(ctx.source.kind, file) as? SourceLoad.Ok)?.image
            ?: return fail("extract", "SOURCE-REPARSE", "The source no longer loads.")
        if (img.identity != input) return fail("extract", "INPUT-CHANGED", "The source differs from what the previous stage analysed.")
        Fx1Pipeline.writeExtracted(ctx.workDir, img)
        return StageResult.Success(Fx1Pipeline.extractHash(input))
    }
}

internal object TranslateStage : Stage {
    override val state = JobState.TRANSLATING
    override val toolVersion = Fx1Pipeline.V_TRANSLATE

    override fun outputStillValid(ctx: PipelineContext, outputSha256: String): Boolean {
        val f = File(ctx.workDir, PackageFiles.PROGRAM)
        return f.isFile && sha256(f.readText(Charsets.UTF_8)) == outputSha256
    }

    override fun execute(ctx: PipelineContext, input: String): StageResult {
        val img = Fx1Pipeline.loadExtracted(ctx.workDir) ?: return fail("translate", "EXTRACT-MISSING", "Extracted sections are missing or damaged.")
        if (Fx1Pipeline.extractHash(img.identity) != input) {
            return fail("translate", "INPUT-CHANGED", "Extracted sections differ from the previous stage's output.")
        }
        val tr = Fx1Pipeline.translate(img)
        val text = IrText.write(tr.program)
        writeAtomic(File(ctx.workDir, PackageFiles.PROGRAM), text)
        ctx.events += Fx1Pipeline.ev("TRANSLATED", Severity.INFO, "translate",
            "${tr.instructionCount} reachable instructions in ${tr.program.blocks.size} blocks; ${tr.unsupported.size} unsupported, ${tr.externalTargets.size} external target(s).",
            FailureDomain.CPU_SEMANTICS)
        val out = sha256(text)
        return if (tr.unsupported.isEmpty() && tr.externalTargets.isEmpty()) StageResult.Success(out) else StageResult.Partial(out, tr.events)
    }
}

internal object PackageStage : Stage {
    override val state = JobState.PACKAGING
    override val toolVersion = Fx1Pipeline.V_PACKAGE

    private fun outHash(key: String, program: String) = sha256("c2a-pkg/1|$key|$program")

    override fun outputStillValid(ctx: PipelineContext, outputSha256: String): Boolean {
        val key = CacheKey.of(ctx.job.sourceSha256, ctx.job.mode)
        val pkg = ctx.packages.lookupIntact(key) ?: return false
        ctx.packageId = key
        return outHash(key, pkg.manifest.getValue("programSha256")) == outputSha256
    }

    override fun execute(ctx: PipelineContext, input: String): StageResult {
        val programFile = File(ctx.workDir, PackageFiles.PROGRAM)
        if (!programFile.isFile) return fail("package", "PROGRAM-MISSING", "The translated program is missing.")
        val programText = programFile.readText(Charsets.UTF_8)
        if (sha256(programText) != input) return fail("package", "INPUT-CHANGED", "The translated program differs from the previous stage's output.")
        val img = Fx1Pipeline.loadExtracted(ctx.workDir) ?: return fail("package", "EXTRACT-MISSING", "Extracted sections are missing or damaged.")

        val key = CacheKey.of(ctx.job.sourceSha256, ctx.job.mode)
        val hit = ctx.packages.lookupIntact(key)
        if (hit != null && hit.manifest["programSha256"] == input) {
            ctx.packageId = key
            ctx.events += Fx1Pipeline.ev("PACKAGE-CACHE-HIT", Severity.INFO, "package", "An identical, intact package already exists; it is reused.", subject = key.take(16))
            return StageResult.Success(outHash(key, input))
        }
        if (hit != null) ctx.packages.remove(key) // same key but different program: never trust it

        // Counts come from a fresh translation, which also proves the program text is reproducible.
        val tr = Fx1Pipeline.translate(img)
        if (sha256(IrText.write(tr.program)) != input) return fail("package", "NOT-REPRODUCIBLE", "Re-translation does not reproduce the program.")
        val native = A64CodeGen(addr32 = img.addr32).compile(tr.program)
        ctx.events += Fx1Pipeline.ev("NATIVE-GENERATED", Severity.INFO, "package",
            "ARM64 code generated: ${native.segments.size} segments, ${native.coverage.nativeSteps} of ${native.coverage.totalSteps} guest steps native" +
                (if (native.coverage.notNative.isEmpty()) "." else "; interpreter fallback for: " + native.coverage.notNative.entries.joinToString { "${it.key}=${it.value}" } + "."),
            FailureDomain.CPU_SEMANTICS)
        val pkg = try {
            ctx.packages.write(PackageInput(
                cacheKey = key, sourceSha256 = ctx.job.sourceSha256, mode = ctx.job.mode, programText = programText,
                code = img.code, data = img.data, entry = img.entry, codeBase = img.codeBase,
                translatedInstructions = tr.instructionCount, unsupportedCount = tr.unsupported.size,
                externalTargets = tr.externalTargets.size, createdAtEpochMs = ctx.nowMs(),
                native = native, imageKind = img.kind, addr32 = img.addr32, imageBlob = img.regionBlob(), imports = img.imports,
            ))
        } catch (e: java.io.IOException) {
            return fail("package", "PACKAGE-WRITE", "The package could not be written (${e.javaClass.simpleName}).")
        }
        ctx.packageId = pkg.id
        ctx.events += Fx1Pipeline.ev("PACKAGE-WRITTEN", Severity.INFO, "package", "Package written.", subject = key.take(16))
        return StageResult.Success(outHash(key, input))
    }
}

/** Always runs (never checkpoint-reused): the validator must judge the package as it is on disk right now. */
internal object FinalValidationStage : Stage {
    override val state = JobState.FINAL_VALIDATION
    override val toolVersion = Fx1Pipeline.V_FINAL
    override val reusable: Boolean get() = false

    override fun execute(ctx: PipelineContext, input: String): StageResult {
        val key = CacheKey.of(ctx.job.sourceSha256, ctx.job.mode)
        ctx.packageId = key
        val pkg = ctx.packages.get(key) ?: return fail("final-validation", "PACKAGE-MISSING", "The package to validate does not exist.", key.take(16))
        val outcome = PackageValidator.validate(pkg, ctx.job.mode, ctx.job.reference)
        runCatching { pkg.writeStatus(outcome.toStatusMap(ctx.nowMs())) }
        ctx.validation = outcome
        ctx.events += outcome.events
        return StageResult.Success(sha256("c2a-final/1|$key|${outcome.fcv}|${outcome.status}"))
    }
}
