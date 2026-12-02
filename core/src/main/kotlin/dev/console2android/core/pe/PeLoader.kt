package dev.console2android.core.pe

import dev.console2android.core.ppc.GuestMemory
import dev.console2android.core.ppc.GuestRegion
import dev.console2android.core.ppc.PpcState

/**
 * A PE image mapped into guest memory: one region per section (zero-padded up to the virtual size) plus a stack.
 * The memory uses 32-bit effective addresses ([GuestMemory.addr32]); [newMemory]/[initialState] give fresh copies, so repeated runs never see earlier writes.
 */
class LoadedImage(val regions: List<GuestRegion>, val imageBase: Long, val entry: Long, val stackTop: Long, val imports: List<ImportBinding> = emptyList()) {
    fun newMemory(): GuestMemory = GuestMemory(regions.map { GuestRegion(it.base, it.bytes.copyOf(), it.writable, it.executable) }, addr32 = true)
    fun initialState(): PpcState = PpcState().also { it.pc = entry; it.gpr[1] = stackTop - 0x20 }
}

sealed interface PeLoadResult {
    data class Loaded(val image: LoadedImage) : PeLoadResult
    data class Refused(val reason: String) : PeLoadResult
}

/**
 * Static loader for a PE32 PowerPC image whose bytes are available in the clear. It only maps sections: no relocations are applied
 * (the image is mapped at its preferred base), imports are bound to stubs only (see [PeImports]), nothing is decrypted
 * or decompressed. Anything inconsistent is refused with a reason instead of being "repaired".
 *
 * Policy (documented choices): big-endian PowerPC machines only (0x1F1/0x1F2/0x1F3); a section may not be writable and executable at once
 * (the translator reads code statically); sections must not overlap and must fit below 4 GiB; at most [MAX_MAPPED] bytes in total;
 * the entry point must be a 4-byte-aligned address inside an executable section. Imports of the standard PE import directory are bound to stubs ([PeImports]);
 * only the project's own `c2a_host` services are implemented, every other import stops execution with an explicit unsupported host call when called. [memoryLayout] selects where section bytes are read from:
 * the section's virtual address inside the blob (memory-layout image, as assumed for XEX payloads) or its raw pointer (ordinary PE file).
 */
object PeLoader {
    const val MAX_MAPPED = 256L * 1024 * 1024
    const val MAX_SECTION = 128L * 1024 * 1024
    const val STACK_TOP = 0x7000_0000L
    const val STACK_SIZE = 0x10000L
    private const val IMAGE_END_LIMIT = 0x1_0000_0000L

    fun load(blob: ByteArray, memoryLayout: Boolean): PeLoadResult {
        val pe = when (val r = PeParser.parse(blob)) {
            is PeResult.NotPe -> return PeLoadResult.Refused("not a readable PE image: ${r.reason}")
            is PeResult.Success -> r.image
        }
        if (!pe.isPowerPc) return PeLoadResult.Refused("machine ${pe.machineName()} is not PowerPC")
        if (pe.machine == 0x1F0) return PeLoadResult.Refused("little-endian PowerPC is not supported (the guest is big-endian)")
        if (pe.imageBase <= 0 || pe.imageBase >= IMAGE_END_LIMIT) return PeLoadResult.Refused("image base 0x${pe.imageBase.toString(16)} is invalid")

        class Mapped(val s: PeSection, val base: Long, val size: Long)
        val mapped = ArrayList<Mapped>()
        var total = 0L
        for (s in pe.sections) {
            val size = if (s.virtualSize > 0) s.virtualSize else s.rawSize
            val label = s.name.ifEmpty { "(unnamed)" }
            if (size <= 0) return PeLoadResult.Refused("section $label has no size")
            if (size > MAX_SECTION) return PeLoadResult.Refused("section $label is larger than the ${MAX_SECTION shr 20} MiB limit")
            val base = pe.imageBase + s.virtualAddress
            if (s.virtualAddress < 0 || base + size > IMAGE_END_LIMIT) return PeLoadResult.Refused("section $label does not fit below 4 GiB")
            val exec = s.isExecutable || s.isCode
            if (exec && (s.characteristics and WRITE) != 0L) return PeLoadResult.Refused("section $label is writable and executable")
            total += size
            if (total > MAX_MAPPED) return PeLoadResult.Refused("image is larger than the ${MAX_MAPPED shr 20} MiB limit")
            mapped += Mapped(s, base, size)
        }
        val sorted = mapped.sortedBy { it.base }
        for (i in 1 until sorted.size) if (sorted[i - 1].base + sorted[i - 1].size > sorted[i].base) return PeLoadResult.Refused("sections ${sorted[i - 1].s.name} and ${sorted[i].s.name} overlap")
        if (sorted.any { it.base < STACK_TOP && it.base + it.size > STACK_TOP - STACK_SIZE }) return PeLoadResult.Refused("image overlaps the stack area")

        val regions = ArrayList<GuestRegion>()
        for (m in sorted) {
            val s = m.s
            val bytes = ByteArray(m.size.toInt())
            val n = minOf(s.rawSize, m.size)
            if (n > 0) {
                val start = if (memoryLayout) s.virtualAddress else s.rawPointer
                if (start < 0 || start + n > blob.size) return PeLoadResult.Refused("data of section ${s.name} lies outside the file")
                System.arraycopy(blob, start.toInt(), bytes, 0, n.toInt())
            }
            regions += GuestRegion(m.base, bytes, writable = (s.characteristics and WRITE) != 0L, executable = s.isExecutable || s.isCode)
        }
        val entry = pe.imageBase + pe.entryPointRva
        if (entry % 4 != 0L) return PeLoadResult.Refused("entry point 0x${entry.toString(16)} is not 4-byte aligned")
        if (regions.none { it.executable && entry >= it.base && entry < it.end }) return PeLoadResult.Refused("entry point 0x${entry.toString(16)} is not inside an executable section")
        var imports: List<ImportBinding> = emptyList()
        when (val b = PeImports.bind(pe, regions)) {
            is ImportBindResult.Refused -> return PeLoadResult.Refused(b.reason)
            is ImportBindResult.Bound -> {
                imports = b.bindings
                b.stubs?.let { st ->
                    if (regions.any { it.base < st.end && st.base < it.end }) return PeLoadResult.Refused("image overlaps the import stub area at 0x${PeImports.STUB_BASE.toString(16)}")
                    regions += st
                }
            }
        }
        regions += GuestRegion(STACK_TOP - STACK_SIZE, ByteArray(STACK_SIZE.toInt()), writable = true, executable = false)
        return PeLoadResult.Loaded(LoadedImage(regions, pe.imageBase, entry, STACK_TOP, imports))
    }

    private const val WRITE = 0x8000_0000L
}
