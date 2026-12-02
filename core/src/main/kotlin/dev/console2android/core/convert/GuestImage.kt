package dev.console2android.core.convert

import dev.console2android.core.fx1.Fx1
import dev.console2android.core.fx1.Fx1Image
import dev.console2android.core.pe.ImportBinding
import dev.console2android.core.pe.LoadedImage
import dev.console2android.core.ppc.GuestMemory
import dev.console2android.core.ppc.GuestRegion
import dev.console2android.core.ppc.PpcState
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

enum class ImageKind(val id: String) {
    /** The synthetic C2A-FX1 container (fixed memory map, 64-bit effective addresses). */
    FX1("fx1"),
    /** A PowerPC PE32 image mapped by [dev.console2android.core.pe.PeLoader] (sections at their preferred base, 32-bit effective addresses). */
    PE("pe");

    companion object { fun of(id: String?): ImageKind? = entries.firstOrNull { it.id == id } }
}

/**
 * What a converted package runs: the guest memory map, the entry point and the contiguous code range that is translated
 * ([codeBase] + [code]). Code outside that range (other executable sections of a PE image) is not translated; it stays reachable
 * only through the interpreter fallback and is reported as an external target. [identity] is the hash that chains the pipeline stages.
 */
class GuestImage private constructor(
    val kind: ImageKind,
    val regions: List<GuestRegion>,
    val entry: Long,
    val stackTop: Long,
    val addr32: Boolean,
    val codeBase: Long,
    val code: ByteArray,
    val data: ByteArray,
    val identity: String,
    /** Imports of the PE image (bound to stubs by the loader); empty for FX1. */
    val imports: List<ImportBinding> = emptyList(),
) {
    /** Fresh copies of every region, so repeated runs never see earlier writes. [addr32] defaults to the image's own mode. */
    fun newMemory(addr32: Boolean = this.addr32): GuestMemory =
        GuestMemory(regions.map { GuestRegion(it.base, it.bytes.copyOf(), it.writable, it.executable) }, addr32)

    fun initialState(): PpcState = PpcState().also { it.pc = entry; it.gpr[1] = stackTop - 0x20 }

    /** Serialized memory map (PE images only; the FX1 package keeps code.bin/data.bin). */
    fun regionBlob(): ByteArray? = if (kind == ImageKind.PE) ImageBlob.write(regions, entry, stackTop, addr32, imports) else null

    companion object {
        /** Largest memory map stored in a package (the blob is a copy of every mapped byte). */
        const val MAX_BLOB_BYTES = 64L * 1024 * 1024

        fun fromFx1(img: Fx1Image): GuestImage {
            val regions = buildList {
                add(GuestRegion(Fx1.CODE_BASE, img.code.copyOf(), writable = false, executable = true))
                if (img.data.isNotEmpty()) add(GuestRegion(Fx1.DATA_BASE, img.data.copyOf(), writable = true, executable = false))
                add(GuestRegion(Fx1.STACK_TOP - Fx1.STACK_SIZE, ByteArray(Fx1.STACK_SIZE), writable = true, executable = false))
            }
            return GuestImage(ImageKind.FX1, regions, Fx1.CODE_BASE + img.entryOffset, Fx1.STACK_TOP, false, Fx1.CODE_BASE, img.code, img.data,
                sha256("c2a-fx1-image/1|${img.entryOffset}|${sha256(img.code)}|${sha256(img.data)}"))
        }

        /** Null with a reason when the image cannot be packaged (too large, or the entry lies in the unreadable tail of its section). */
        fun fromPe(li: LoadedImage): Pair<GuestImage?, String?> {
            val exec = li.regions.firstOrNull { it.executable && li.entry >= it.base && li.entry < it.end }
                ?: return null to "entry point is not inside an executable section"
            val codeSize = exec.bytes.size and 3.inv()
            if (li.entry >= exec.base + codeSize) return null to "entry point lies in the incomplete last word of its section"
            val mapped = li.regions.sumOf { it.bytes.size.toLong() }
            if (mapped > MAX_BLOB_BYTES) return null to "mapped image is ${mapped shr 20} MiB, above the ${MAX_BLOB_BYTES shr 20} MiB package limit"
            return build(li.regions, li.entry, li.stackTop, exec.base, exec.bytes.copyOf(codeSize), li.imports) to null
        }

        /** Re-creates an image from a package blob; the translated code range is the first [codeSize] bytes of the executable region at [codeBase]. Strict: any inconsistency gives null. */
        fun fromBlob(blob: ByteArray, codeBase: Long, codeSize: Int): GuestImage? {
            val p = ImageBlob.parse(blob) ?: return null
            if (!p.addr32) return null // only 32-bit-address PE images are stored in this format
            val exec = p.regions.firstOrNull { it.base == codeBase && it.executable && !it.writable } ?: return null
            if (codeSize <= 0 || codeSize % 4 != 0 || exec.bytes.size < codeSize) return null
            if (p.entry < codeBase || p.entry >= codeBase + codeSize || p.entry % 4 != 0L) return null
            return build(p.regions, p.entry, p.stackTop, codeBase, exec.bytes.copyOf(codeSize), p.imports)
        }

        private fun build(regions: List<GuestRegion>, entry: Long, stackTop: Long, codeBase: Long, code: ByteArray, imports: List<ImportBinding>): GuestImage {
            val blob = ImageBlob.write(regions, entry, stackTop, true, imports)
            return GuestImage(ImageKind.PE, regions, entry, stackTop, true, codeBase, code, ByteArray(0),
                sha256("c2a-pe-image/2|${sha256(blob)}|$entry|$codeBase|${code.size}"), imports)
        }
    }
}

/**
 * Serialized memory map: `C2AIMG2\0`, then big-endian: i32 region count, per region (i64 base, i32 length, u8 flags: 1 = writable, 2 = executable, bytes),
 * then i64 entry, i64 stack top, u8 addr32, i32 import count, per import (UTF module, UTF name, i64 IAT address, i64 stub address, i64 stub id, i64 host service or -1). Strict parser: bad counts, overlapping regions, trailing bytes or truncation give null.
 */
internal object ImageBlob {
    private val MAGIC = "C2AIMG2\u0000".toByteArray(Charsets.ISO_8859_1)
    private const val MAX_REGIONS = 256

    class Parsed(val regions: List<GuestRegion>, val entry: Long, val stackTop: Long, val addr32: Boolean, val imports: List<ImportBinding>)

    fun write(regions: List<GuestRegion>, entry: Long, stackTop: Long, addr32: Boolean, imports: List<ImportBinding>): ByteArray {
        val bos = ByteArrayOutputStream()
        DataOutputStream(bos).use { o ->
            o.write(MAGIC); o.writeInt(regions.size)
            for (r in regions) {
                o.writeLong(r.base); o.writeInt(r.bytes.size)
                o.writeByte((if (r.writable) 1 else 0) or (if (r.executable) 2 else 0)); o.write(r.bytes)
            }
            o.writeLong(entry); o.writeLong(stackTop); o.writeByte(if (addr32) 1 else 0)
            o.writeInt(imports.size)
            for (i in imports) { o.writeUTF(i.module); o.writeUTF(i.name); o.writeLong(i.iatAddress); o.writeLong(i.stubAddress); o.writeLong(i.stubId); o.writeLong(i.hostService ?: -1L) }
        }
        return bos.toByteArray()
    }

    fun parse(blob: ByteArray): Parsed? = try {
        val inp = DataInputStream(blob.inputStream())
        val magic = ByteArray(MAGIC.size).also { inp.readFully(it) }
        if (!magic.contentEquals(MAGIC)) null else {
            val n = inp.readInt()
            if (n !in 1..MAX_REGIONS) null else {
                var remaining = GuestImage.MAX_BLOB_BYTES
                val regions = ArrayList<GuestRegion>()
                var ok = true
                for (i in 0 until n) {
                    val base = inp.readLong(); val len = inp.readInt(); val flags = inp.readUnsignedByte()
                    if (len < 0 || len > remaining || flags !in 0..3 || base < 0 || (flags and 1 != 0 && flags and 2 != 0)) { ok = false; break }
                    remaining -= len
                    val bytes = ByteArray(len).also { inp.readFully(it) }
                    regions += GuestRegion(base, bytes, writable = flags and 1 != 0, executable = flags and 2 != 0)
                }
                if (!ok) null else {
                    val entry = inp.readLong(); val stackTop = inp.readLong(); val a32 = inp.readUnsignedByte()
                    val nImp = inp.readInt()
                    if (a32 > 1 || nImp !in 0..4096) null else {
                        val imps = ArrayList<ImportBinding>()
                        for (i in 0 until nImp) {
                            val mod = inp.readUTF(); val name = inp.readUTF(); val iat = inp.readLong(); val stub = inp.readLong(); val id = inp.readLong(); val svc = inp.readLong()
                            imps += ImportBinding(mod, name, iat, stub, id, if (svc < 0) null else svc)
                        }
                        if (inp.available() != 0) null else {
                            GuestMemory(regions, a32 == 1) // validates non-overlap (throws IllegalArgumentException)
                            Parsed(regions, entry, stackTop, a32 == 1, imps)
                        }
                    }
                }
            }
        }
    } catch (e: IOException) { null } catch (e: IllegalArgumentException) { null }
}
