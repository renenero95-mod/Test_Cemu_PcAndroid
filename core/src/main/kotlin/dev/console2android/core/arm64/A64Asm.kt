package dev.console2android.core.arm64

/** Tiny assembler on top of [A64]: a growing word buffer, forward/backward labels and branch fix-ups resolved by [finish]. */
class A64Asm {
    class Label { internal var pos = -1 }

    private enum class Kind { B, BCOND, CBZ, CBNZ }
    private class Fix(val at: Int, val kind: Kind, val reg: Int, val w32: Boolean, val cond: Int, val label: Label)

    private var buf = IntArray(256)
    var size = 0; private set
    private val fixes = ArrayList<Fix>()

    fun newLabel() = Label()
    fun emit(w: Int) { if (size == buf.size) buf = buf.copyOf(size * 2); buf[size++] = w }
    fun emitAll(ws: List<Int>) { for (w in ws) emit(w) }
    fun bind(l: Label) { require(l.pos < 0) { "label bound twice" }; l.pos = size }

    fun b(l: Label) { fixes += Fix(size, Kind.B, 0, false, 0, l); emit(0) }
    fun bCond(cond: Int, l: Label) { fixes += Fix(size, Kind.BCOND, 0, false, cond, l); emit(0) }
    fun cbz(rt: Int, l: Label, w32: Boolean = false) { fixes += Fix(size, Kind.CBZ, rt, w32, 0, l); emit(0) }
    fun cbnz(rt: Int, l: Label, w32: Boolean = false) { fixes += Fix(size, Kind.CBNZ, rt, w32, 0, l); emit(0) }

    /** Resolves every branch; throws when a label was never bound or a displacement does not fit the encoding. */
    fun finish(): IntArray {
        for (f in fixes) {
            require(f.label.pos >= 0) { "unbound label" }
            val off = (f.label.pos - f.at) * 4
            buf[f.at] = when (f.kind) {
                Kind.B -> A64.b(off)
                Kind.BCOND -> A64.bCond(f.cond, off)
                Kind.CBZ -> A64.cbz(f.reg, off, f.w32)
                Kind.CBNZ -> A64.cbnz(f.reg, off, f.w32)
            }
        }
        fixes.clear()
        return buf.copyOf(size)
    }
}
