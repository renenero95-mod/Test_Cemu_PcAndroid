package dev.console2android.core.pe

import dev.console2android.core.ppc.GuestRegion
import dev.console2android.core.ppc.HostCalls

/**
 * One imported symbol of a PE image after binding. [hostService] is the host-call number (`sc` with r0 = number) the stub performs, or null
 * when nothing implements the import: the stub then raises host call [stubId], which stops execution with UNSUPPORTED (never an invented result).
 */
data class ImportBinding(
    val module: String,
    /** Symbol name, or `#<ordinal>` for imports by ordinal. */
    val name: String,
    val iatAddress: Long,
    val stubAddress: Long,
    val stubId: Long,
    val hostService: Long?,
) {
    val resolved: Boolean get() = hostService != null
    fun label() = "$module!$name"
}

/** The only implemented import provider is the project's own host-service module `c2a_host` (print_int, exit). No Xbox 360 kernel/library is implemented. */
object HostImports {
    const val MODULE = "c2a_host"
    val SERVICES: Map<String, Long> = mapOf("print_int" to HostCalls.PRINT_INT, "exit" to HostCalls.EXIT)
    fun resolve(module: String, name: String): Long? {
        val m = module.lowercase().removeSuffix(".dll").removeSuffix(".exe").removeSuffix(".xex")
        return if (m == MODULE) SERVICES[name] else null
    }
}

sealed interface ImportBindResult {
    class Bound(val bindings: List<ImportBinding>, val stubs: GuestRegion?) : ImportBindResult
    class Refused(val reason: String) : ImportBindResult
}

/**
 * Binder for the standard PE import directory (IMAGE_IMPORT_DESCRIPTOR: 20 bytes; thunks of 32 bits; ordinal flag 0x80000000), read from the
 * already mapped sections in the image's header byte order. Every imported slot of the import address table (IAT) is overwritten with the address of
 * a 16-byte stub (`li r0,N ; sc ; blr`) placed in a read-only executable region at [STUB_BASE]. Anything malformed is refused, not repaired.
 * Applies to the standard PE layout only: the XEX2 import-library tables (header 0x103FF) are a different format and are NOT parsed.
 */
object PeImports {
    const val STUB_BASE = 0x7F00_0000L
    const val STUB_SIZE = 16
    const val FIRST_UNRESOLVED_ID = 0x1000L
    private const val MAX_IMPORTS = 4096
    private const val MAX_DESCRIPTORS = 256
    private const val MAX_NAME = 128

    private class Mem(val big: Boolean, val regions: List<GuestRegion>) {
        fun find(addr: Long, len: Int): GuestRegion? = regions.firstOrNull { len <= it.bytes.size && addr >= it.base && addr - it.base <= it.bytes.size - len }
        fun u32(addr: Long): Long? {
            val r = find(addr, 4) ?: return null
            val o = (addr - r.base).toInt(); var v = 0L
            for (k in 0 until 4) v = v or ((r.bytes[o + k].toLong() and 0xFF) shl (if (big) 24 - 8 * k else 8 * k))
            return v
        }
        /** Patches an IAT slot: the guest reads it with big-endian loads, so it is written big-endian even when the PE tables are little-endian. */
        fun put32(addr: Long, v: Long): Boolean {
            val r = find(addr, 4) ?: return false
            val o = (addr - r.base).toInt()
            for (k in 0 until 4) r.bytes[o + k] = (v ushr (24 - 8 * k)).toByte() // guest memory is big-endian whatever the header byte order
            return true
        }
        fun cstr(addr: Long): String? {
            val sb = StringBuilder()
            for (i in 0..MAX_NAME) {
                val r = find(addr + i, 1) ?: return null
                val c = r.bytes[(addr + i - r.base).toInt()].toInt() and 0xFF
                if (c == 0) return sb.toString().takeIf { it.isNotEmpty() }
                val ch = c.toChar()
                if (!((c < 0x80 && ch.isLetterOrDigit()) || ch in "_.@?$-")) return null
                sb.append(ch)
            }
            return null
        }
    }

    /** [sections] are the mapped image sections (the IAT is patched in place); the returned stub region still has to be added to the memory map. */
    fun bind(pe: PeImage, sections: List<GuestRegion>): ImportBindResult {
        if (pe.importDirRva == 0L) return ImportBindResult.Bound(emptyList(), null)
        val m = Mem(pe.bigEndianHeaders, sections)
        val base = pe.imageBase
        val pending = ArrayList<Triple<Long, String, String>>() // IAT slot address, module, name
        var terminated = false
        for (d in 0 until MAX_DESCRIPTORS) {
            val desc = base + pe.importDirRva + 20L * d
            val words = (0 until 5).map { m.u32(desc + 4L * it) ?: return ImportBindResult.Refused("import directory lies outside the mapped sections") }
            if (words.all { it == 0L }) { terminated = true; break }
            val oft = words[0]; val nameRva = words[3]; val ft = words[4]
            if (nameRva == 0L || ft == 0L) return ImportBindResult.Refused("import descriptor $d has no module name or no address table")
            val module = m.cstr(base + nameRva) ?: return ImportBindResult.Refused("import descriptor $d has an unreadable or unsupported module name")
            val lookup = if (oft != 0L) oft else ft
            var i = 0
            while (true) {
                val entry = m.u32(base + lookup + 4L * i) ?: return ImportBindResult.Refused("import lookup table of $module lies outside the mapped sections")
                if (entry == 0L) break
                if (pending.size >= MAX_IMPORTS) return ImportBindResult.Refused("more than $MAX_IMPORTS imports")
                val name = if (entry and 0x8000_0000L != 0L) "#${entry and 0xFFFF}"
                    else m.cstr(base + (entry and 0x7FFF_FFFFL) + 2) ?: return ImportBindResult.Refused("an import name of $module is unreadable or unsupported")
                pending += Triple(base + ft + 4L * i, module, name)
                i++
            }
        }
        if (!terminated) return ImportBindResult.Refused("more than $MAX_DESCRIPTORS import descriptors or missing terminator")
        if (pending.isEmpty()) return ImportBindResult.Bound(emptyList(), null)
        val slots = pending.map { it.first }
        if (slots.toSet().size != slots.size) return ImportBindResult.Refused("two imports share one address-table slot")

        val stubBytes = ByteArray(STUB_SIZE * pending.size)
        val bindings = ArrayList<ImportBinding>()
        for ((idx, p) in pending.withIndex()) {
            val (slot, module, name) = p
            val service = HostImports.resolve(module, name)
            val id = service ?: (FIRST_UNRESOLVED_ID + idx)
            val stub = STUB_BASE + STUB_SIZE.toLong() * idx
            // li r0,id ; sc ; blr ; (padding word = 0 is never reached)
            val words = intArrayOf(0x3800_0000 or (id.toInt() and 0xFFFF), 0x4400_0002, 0x4E80_0020, 0)
            for ((k, w) in words.withIndex()) for (b in 0 until 4) stubBytes[STUB_SIZE * idx + 4 * k + b] = (w ushr (24 - 8 * b)).toByte()
            if (!m.put32(slot, stub)) return ImportBindResult.Refused("address-table slot of ${module}!$name lies outside the mapped sections")
            bindings += ImportBinding(module, name, slot, stub, id, service)
        }
        return ImportBindResult.Bound(bindings, GuestRegion(STUB_BASE, stubBytes, writable = false, executable = true))
    }
}
