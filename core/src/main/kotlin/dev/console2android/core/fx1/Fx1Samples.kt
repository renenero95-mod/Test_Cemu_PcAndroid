package dev.console2android.core.fx1

import dev.console2android.core.ppc.PpcAsm as A

/**
 * Built-in synthetic fixtures (our own container, hand-assembled from the documented PowerPC subset). They let the whole
 * import -> convert -> validate -> run path be exercised without any third-party content.
 */
object Fx1Samples {
    const val SUM_AND_DOUBLE_NAME = "sample-sum.c2afx1"

    /** Guest output of [sumAndDouble]: doubled sum (via bl/blr), then the sum reloaded from data memory. */
    val SUM_AND_DOUBLE_OUTPUT: List<Int> = listOf(110, 55)

    /**
     * Sums 1..10 in a loop, stores the sum to data memory, calls a subroutine that doubles it (bl/blr), prints the doubled
     * value and the value reloaded from memory, then exits with code 0.
     */
    fun sumAndDouble(): ByteArray {
        val code = A.assemble(
            A.li(3, 0),             // 0  sum = 0
            A.li(4, 1),             // 1  i = 1
            A.cmpwi(0, 4, 10),      // 2  loop: i ? 10
            A.bgt(0, 16),           // 3  if i > 10 goto 7
            A.add(3, 3, 4),         // 4  sum += i
            A.addi(4, 4, 1),        // 5  i++
            A.b(-16),               // 6  goto 2
            A.lis(5, 0x2000),       // 7  r5 = DATA_BASE
            A.stw(3, 0, 5),         // 8  [data] = sum
            A.bl(36),               // 9  call double (index 18)
            A.li(0, 1),             // 10 print r3
            A.sc(),                 // 11
            A.lwz(3, 0, 5),         // 12 r3 = [data]
            A.li(0, 1),             // 13 print r3
            A.sc(),                 // 14
            A.li(3, 0),             // 15
            A.li(0, 2),             // 16 exit(0)
            A.sc(),                 // 17
            A.add(3, 3, 3),         // 18 double: r3 *= 2
            A.blr(),                // 19
        )
        return Fx1.build(0, code, ByteArray(8))
    }

    const val CHECKSUM_NAME = "sample-checksum.c2afx1"
    private const val CHECKSUM_TEXT = "Console2Android"

    /** Reference value computed in plain Kotlin (32-bit `h = (h * 33) xor byte`, start 5381): independent of the guest program. */
    val CHECKSUM_OUTPUT: List<Int> = listOf(CHECKSUM_TEXT.toByteArray(Charsets.US_ASCII).fold(5381) { h, b -> (h * 33) xor (b.toInt() and 0xFF) })

    /** Byte-wise checksum over a data string using lbz, rlwinm (slwi), add, xor and a CTR loop; prints the checksum and exits 0. */
    fun checksum(): ByteArray {
        val text = CHECKSUM_TEXT.toByteArray(Charsets.US_ASCII)
        val code = A.assemble(
            A.lis(11, 0x2000),          // 0  r11 = DATA_BASE
            A.li(4, text.size),         // 1  count
            A.li(3, 5381),              // 2  h = 5381
            A.mtctr(4),                 // 3
            A.lbz(5, 0, 11),            // 4  loop: c = *p
            A.slwi(6, 3, 5),            // 5  t = h << 5 (low word)
            A.add(3, 3, 6),             // 6  h += t  (h * 33)
            A.xor(3, 3, 5),             // 7  h ^= c
            A.addi(11, 11, 1),          // 8  p++
            A.bdnz(-20),                // 9  --ctr != 0 -> loop
            A.li(0, 1),                 // 10 print r3 (low 32 bits)
            A.sc(),                     // 11
            A.li(3, 0),                 // 12
            A.li(0, 2),                 // 13 exit(0)
            A.sc(),                     // 14
            A.blr(),                    // 15 never reached (exit does not return); closes the static control flow so STRICT sees no open edge
        )
        return Fx1.build(0, code, text.copyOf(16))
    }
}
