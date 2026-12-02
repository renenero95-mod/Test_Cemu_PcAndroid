package dev.console2android.core.convert

import dev.console2android.core.arm64.A64CodeGen
import dev.console2android.core.arm64.NativeBackend
import dev.console2android.core.arm64.NativeExecutor
import dev.console2android.core.arm64.NativeOutcome
import dev.console2android.core.arm64.NativeProgram
import dev.console2android.core.arm64.NativeProgramIo
import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1Image
import dev.console2android.core.ir.ExecutionOutcome
import dev.console2android.core.ir.IrExecutor
import dev.console2android.core.ir.IrParseResult
import dev.console2android.core.ir.IrProgram
import dev.console2android.core.ir.IrText
import dev.console2android.core.job.ConversionMode
import dev.console2android.core.ppc.GuestMemory
import dev.console2android.core.ppc.HostEnv
import dev.console2android.core.ppc.PpcInterpreter
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID

object ToolVersions {
    const val TRANSLATOR = "c2a-ppc-ir/8"
    const val IR_FORMAT = "c2air/8"
    const val PACKAGE_FORMAT = "c2a-cgp/3"
    const val RUNTIME = "c2a-runtime-ir/8"
    /** AArch64 code generator version; part of the cache key, so a generator change invalidates cached packages. */
    const val NATIVE_CODEGEN = A64CodeGen.VERSION
}

internal fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun sha256(text: String): String = sha256(text.toByteArray(StandardCharsets.UTF_8))

object CacheKey {
    /** Same source + same tool versions + same mode => same key (cache hit); anything else changes it. */
    fun of(sourceSha256: String, mode: ConversionMode): String =
        sha256("c2a-cache/2|$sourceSha256|${ToolVersions.TRANSLATOR}|${ToolVersions.IR_FORMAT}|${ToolVersions.NATIVE_CODEGEN}|${mode.name}")
}

object PackageFiles {
    const val MANIFEST = "manifest.properties"
    const val PROGRAM = "program.c2air"
    const val CODE = "code.bin"
    const val DATA = "data.bin"
    /** Serialized guest memory map (PE images only). */
    const val IMAGE = "image-pe.bin"
    const val NATIVE_CODE = "native-arm64.bin"
    const val NATIVE_INDEX = "native-arm64.index"
    const val STATUS = "status.properties"
    val ARTIFACTS = listOf(PROGRAM, CODE, DATA)
}

/** Everything the packager needs; hashes are computed from the bytes, never taken on trust. */
class PackageInput(
    val cacheKey: String, val sourceSha256: String, val mode: ConversionMode, val programText: String,
    val code: ByteArray, val data: ByteArray, val entry: Long, val codeBase: Long,
    val translatedInstructions: Int, val unsupportedCount: Int, val externalTargets: Int, val createdAtEpochMs: Long,
    /** ARM64 code generated from the program (null = package without native code). */
    val native: NativeProgram? = null,
    /** Kind of guest image; PE packages also carry [imageBlob] (the whole memory map, hash-bound in the manifest). */
    val imageKind: ImageKind = ImageKind.FX1,
    val addr32: Boolean = false,
    val imageBlob: ByteArray? = null,
    val imports: List<dev.console2android.core.pe.ImportBinding> = emptyList(),
) {
    init { require((imageKind == ImageKind.PE) == (imageBlob != null)) { "PE packages need an image blob and FX1 packages must not have one" } }
}

/** A Converted Game Package directory: artifacts + manifest (+ status after the Final Conversion Validator ran). */
class ConvertedPackage(val dir: File, val manifest: Map<String, String>) {
    val id: String get() = dir.name
    val sourceSha256: String get() = manifest.getValue("sourceSha256")
    val mode: ConversionMode get() = ConversionMode.valueOf(manifest.getValue("mode"))

    /** `status.properties` (written by the validator): fcv, status, smoke details. Empty if not validated yet. */
    fun status(): Map<String, String> = readProps(File(dir, PackageFiles.STATUS))

    fun writeStatus(values: Map<String, String>) = writeAtomic(File(dir, PackageFiles.STATUS), canonicalProps(values))

    val hasNative: Boolean get() = manifest.containsKey("nativeCodeSha256")

    /** Packages written before PE support have no `imageKind` and are FX1 packages. Unknown values are not interpreted (null). */
    val imageKind: ImageKind? get() = if (manifest.containsKey("imageKind")) ImageKind.of(manifest["imageKind"]) else ImageKind.FX1

    /** Recomputes artifact hashes. Returns the list of problems (empty = intact). */
    fun integrityProblems(): List<String> {
        val problems = ArrayList<String>()
        val expected = mapOf(
            PackageFiles.PROGRAM to "programSha256", PackageFiles.CODE to "codeSha256", PackageFiles.DATA to "dataSha256",
        ).toMutableMap()
        if (manifest.containsKey("imageSha256")) expected[PackageFiles.IMAGE] = "imageSha256"
        if (imageKind == null) problems += "unknown image kind '${manifest["imageKind"]}'"
        if (imageKind == ImageKind.PE && !manifest.containsKey("imageSha256")) problems += "PE package without image hash"
        if (hasNative) { expected[PackageFiles.NATIVE_CODE] = "nativeCodeSha256"; expected[PackageFiles.NATIVE_INDEX] = "nativeIndexSha256" }
        for ((file, key) in expected) {
            val f = File(dir, file)
            if (!f.isFile) { problems += "missing $file"; continue }
            val actual = try { sha256(f.readBytes()) } catch (e: IOException) { problems += "unreadable $file"; continue }
            if (actual != manifest[key]) problems += "$file hash differs from manifest"
        }
        return problems
    }

    companion object {
        fun open(dir: File): ConvertedPackage? {
            val m = readProps(File(dir, PackageFiles.MANIFEST))
            val required = listOf("schema", "cacheKey", "sourceSha256", "programSha256", "codeSha256", "dataSha256", "entry", "codeBase", "translator", "irFormat", "mode")
            if (m["schema"] != "1" || required.any { it !in m } || m["cacheKey"] != dir.name) return null
            if (runCatching { ConversionMode.valueOf(m.getValue("mode")) }.isFailure) return null
            return ConvertedPackage(dir, m)
        }
    }
}

internal fun canonicalProps(m: Map<String, String>): String =
    m.toSortedMap().entries.joinToString("") { (k, v) ->
        require(k.all { it.isLetterOrDigit() || it == '.' } && '\n' !in v && '\r' !in v) { "unsafe property" }
        "$k=$v\n"
    }

internal fun readProps(f: File): Map<String, String> {
    if (!f.isFile) return emptyMap()
    return try {
        val p = Properties(); p.load(StringReader(f.readText(StandardCharsets.UTF_8)))
        p.stringPropertyNames().associateWith { p.getProperty(it) }
    } catch (e: IOException) { emptyMap() } catch (e: IllegalArgumentException) { emptyMap() }
}

internal fun writeAtomic(dest: File, text: String) {
    val tmp = File(dest.parentFile, dest.name + "." + UUID.randomUUID() + ".tmp")
    try {
        tmp.writeText(text, StandardCharsets.UTF_8)
        try { Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE) }
        catch (e: AtomicMoveNotSupportedException) { Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    } finally { tmp.delete() }
}

/** Packages live in `<root>/packages/<cacheKey>/`; the cache key is the package id (content/tool/mode addressed). */
class PackageStore(root: File) {
    private companion object { const val USED_FILE = "last-used" }

    private val dir = File(root, "packages").also { it.mkdirs(); check(it.isDirectory) { "cannot create packages directory" } }

    init { dir.listFiles()?.filter { it.name.startsWith(".tmp-") }?.forEach { it.deleteRecursively() } }

    fun get(id: String): ConvertedPackage? =
        if (!Regex("^[0-9a-f]{64}$").matches(id)) null else File(dir, id).takeIf { it.isDirectory }?.let { ConvertedPackage.open(it) }

    /** Cache lookup: returns only an intact package; a corrupt one is removed (treated as a miss, never trusted). */
    fun lookupIntact(cacheKey: String): ConvertedPackage? {
        val p = get(cacheKey) ?: return null
        if (p.integrityProblems().isEmpty()) return p
        remove(cacheKey)
        return null
    }

    /** Packages whose manifest parses (cheap: no re-hash). Newest first. */
    fun list(): List<ConvertedPackage> =
        (dir.listFiles() ?: emptyArray()).filter { it.isDirectory && !it.name.startsWith(".") }.mapNotNull { ConvertedPackage.open(it) }
            .sortedWith(compareByDescending<ConvertedPackage> { it.manifest["createdAt"]?.toLongOrNull() ?: 0L }.thenBy { it.id })

    /** Bytes used by all packages. */
    fun totalBytes(): Long = dev.console2android.core.library.dirBytes(dir)

    /** Records that a package was used (run or reused by a job). Stored next to the package, outside the hash-bound files, so integrity is unaffected. */
    fun markUsed(id: String, nowMs: Long) {
        if (!Regex("^[0-9a-f]{64}$").matches(id)) return
        val d = File(dir, id)
        if (d.isDirectory) try { writeAtomic(File(d, USED_FILE), nowMs.toString()) } catch (e: IOException) { /* best effort: only affects eviction order */ }
    }

    /** Last use (ms), falling back to the creation time. */
    fun lastUsed(p: ConvertedPackage): Long = File(p.dir, USED_FILE).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: (p.manifest["createdAt"]?.toLongOrNull() ?: 0L)

    fun sizeOf(p: ConvertedPackage): Long = dev.console2android.core.library.dirBytes(p.dir)

    /**
     * Cache eviction: while the packages use more than [maxBytes], removes the least recently used one that is not in [keep]
     * (ties: larger first, then id, so the order is deterministic). Packages are a rebuildable cache (the source stays in the library).
     * Returns the evicted ids; stops when only kept packages remain, even if still above the quota.
     */
    fun enforceQuota(maxBytes: Long, keep: Set<String> = emptySet()): List<String> {
        require(maxBytes >= 0) { "negative quota" }
        val evicted = ArrayList<String>()
        val sizes = list().associate { it.id to sizeOf(it) }.toMutableMap()
        var total = sizes.values.sum()
        val order = list().filter { it.id !in keep }.sortedWith(compareBy<ConvertedPackage> { lastUsed(it) }.thenByDescending { sizes[it.id] ?: 0L }.thenBy { it.id })
        for (p in order) {
            if (total <= maxBytes) break
            if (remove(p.id)) { evicted += p.id; total -= sizes[p.id] ?: 0L }
        }
        return evicted
    }

    /** Removes every package (they are a cache: a new job rebuilds them from the library). Returns how many were removed. */
    fun clear(): Int = list().count { remove(it.id) }

    fun remove(id: String): Boolean = Regex("^[0-9a-f]{64}$").matches(id) && File(dir, id).let { !it.exists() || it.deleteRecursively() }

    /** Writes a new package atomically (temp dir then rename). An existing package is never overwritten here. */
    fun write(input: PackageInput): ConvertedPackage {
        require(Regex("^[0-9a-f]{64}$").matches(input.cacheKey)) { "bad cache key" }
        val tmp = File(dir, ".tmp-" + UUID.randomUUID())
        check(tmp.mkdirs())
        try {
            File(tmp, PackageFiles.PROGRAM).writeText(input.programText, StandardCharsets.UTF_8)
            File(tmp, PackageFiles.CODE).writeBytes(input.code)
            File(tmp, PackageFiles.DATA).writeBytes(input.data)
            input.imageBlob?.let { File(tmp, PackageFiles.IMAGE).writeBytes(it) }
            val nativeIndex = input.native?.let { NativeProgramIo.writeIndex(it) }
            if (input.native != null && nativeIndex != null) {
                File(tmp, PackageFiles.NATIVE_CODE).writeBytes(input.native.code)
                File(tmp, PackageFiles.NATIVE_INDEX).writeText(nativeIndex, StandardCharsets.UTF_8)
            }
            val manifest = linkedMapOf(
                "schema" to "1", "cacheKey" to input.cacheKey, "sourceSha256" to input.sourceSha256,
                "programSha256" to sha256(input.programText), "codeSha256" to sha256(input.code), "dataSha256" to sha256(input.data),
                "entry" to input.entry.toString(16), "codeBase" to input.codeBase.toString(16),
                "translator" to ToolVersions.TRANSLATOR, "irFormat" to ToolVersions.IR_FORMAT, "packageFormat" to ToolVersions.PACKAGE_FORMAT,
                "mode" to input.mode.name, "instructions" to input.translatedInstructions.toString(),
                "unsupported" to input.unsupportedCount.toString(), "external" to input.externalTargets.toString(),
                "createdAt" to input.createdAtEpochMs.toString(),
                "imageKind" to input.imageKind.id, "addr32" to input.addr32.toString(),
            )
            input.imageBlob?.let { manifest["imageSha256"] = sha256(it) }
            if (input.imageKind == ImageKind.PE) {
                manifest["importsTotal"] = input.imports.size.toString()
                manifest["importsResolved"] = input.imports.count { it.resolved }.toString()
                // names were validated by the PE import binder (letters, digits and _ . @ ? $ - only); capped so the manifest stays small
                manifest["importsUnresolved"] = input.imports.filter { !it.resolved }.take(32).joinToString("|") { "${it.stubId}:${it.label()}" }
            }
            if (input.native != null && nativeIndex != null) {
                manifest["nativeCodeSha256"] = sha256(input.native.code); manifest["nativeIndexSha256"] = sha256(nativeIndex)
                manifest["nativeCodegen"] = ToolVersions.NATIVE_CODEGEN; manifest["nativeSegments"] = input.native.segments.size.toString()
                manifest["nativeSteps"] = "${input.native.coverage.nativeSteps}/${input.native.coverage.totalSteps}"
            }
            File(tmp, PackageFiles.MANIFEST).writeText(canonicalProps(manifest), StandardCharsets.UTF_8)
            val dest = File(dir, input.cacheKey)
            if (dest.exists()) throw IOException("package already exists")
            try { Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE) }
            catch (e: AtomicMoveNotSupportedException) { Files.move(tmp.toPath(), dest.toPath()) }
            return checkNotNull(ConvertedPackage.open(dest)) { "written package does not reopen" }
        } finally {
            if (tmp.exists()) tmp.deleteRecursively()
        }
    }
}

/** Loads an intact package and runs it in the IR runtime (translated blocks; explicit counted interpreter fallback). */
object PackageRuntime {
    class Loaded(val program: IrProgram, val image: GuestImage, val native: NativeProgram? = null)

    sealed interface LoadResult {
        data class Ok(val loaded: Loaded) : LoadResult
        data class Failed(val reason: String) : LoadResult
    }

    fun load(pkg: ConvertedPackage): LoadResult {
        val problems = pkg.integrityProblems()
        if (problems.isNotEmpty()) return LoadResult.Failed("Package is corrupt: ${problems.joinToString("; ")}")
        val parsed = IrText.parse(File(pkg.dir, PackageFiles.PROGRAM).readText(StandardCharsets.UTF_8))
        val program = (parsed as? IrParseResult.Success)?.program
            ?: return LoadResult.Failed("Program does not parse (line ${(parsed as IrParseResult.Failure).line}: ${parsed.message}).")
        val code = File(pkg.dir, PackageFiles.CODE).readBytes()
        val data = File(pkg.dir, PackageFiles.DATA).readBytes()
        val kind = pkg.imageKind ?: return LoadResult.Failed("Unknown image kind '${pkg.manifest["imageKind"]}'.")
        if (program.codeSize != code.size) return LoadResult.Failed("Program does not match the code section.")
        val entryOffset = program.entry - program.codeBase
        if (entryOffset < 0 || entryOffset >= code.size) return LoadResult.Failed("Entry lies outside the code section.")
        val image: GuestImage = when (kind) {
            ImageKind.FX1 -> {
                if (program.codeBase != Fx1.CODE_BASE) return LoadResult.Failed("Program does not match the code section.")
                GuestImage.fromFx1(Fx1Image(entryOffset.toInt(), code, data))
            }
            ImageKind.PE -> {
                val blob = File(pkg.dir, PackageFiles.IMAGE).takeIf { it.isFile }?.readBytes() ?: return LoadResult.Failed("PE package without image file.")
                val img = GuestImage.fromBlob(blob, program.codeBase, code.size) ?: return LoadResult.Failed("Image map is inconsistent.")
                if (!img.code.contentEquals(code) || img.entry != program.entry) return LoadResult.Failed("Image map does not match the code section or entry point.")
                if (pkg.manifest["addr32"] != "true") return LoadResult.Failed("PE package without 32-bit addressing flag.")
                img
            }
        }
        var native: NativeProgram? = null
        if (pkg.hasNative) {
            native = NativeProgramIo.parse(File(pkg.dir, PackageFiles.NATIVE_INDEX).readText(StandardCharsets.UTF_8), File(pkg.dir, PackageFiles.NATIVE_CODE).readBytes())
                ?: return LoadResult.Failed("Native ARM64 index does not match the native code blob.")
        }
        return LoadResult.Ok(Loaded(program, image, native))
    }

    fun run(l: Loaded, maxSteps: Long = PpcInterpreter.DEFAULT_MAX_STEPS): ExecutionOutcome =
        IrExecutor(l.program, l.image.newMemory()).run(l.image.initialState(), maxSteps)

    /** Runs the package's generated ARM64 code (JVM A64 simulator backend); null when the package has no native code. Same observable results as [run]. */
    fun runNative(l: Loaded, maxSteps: Long = PpcInterpreter.DEFAULT_MAX_STEPS, backend: ((NativeProgram, GuestMemory) -> NativeBackend)? = null): NativeOutcome? {
        val np = l.native ?: return null
        val mem = l.image.newMemory(np.addr32)
        return NativeExecutor(np, mem, HostEnv(), backend?.invoke(np, mem)).run(l.image.initialState(), maxSteps)
    }

    fun runReference(l: Loaded, maxSteps: Long = PpcInterpreter.DEFAULT_MAX_STEPS) =
        PpcInterpreter(l.image.newMemory()).run(l.image.initialState(), maxSteps)
}
