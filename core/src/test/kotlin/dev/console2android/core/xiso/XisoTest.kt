package dev.console2android.core.xiso

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/** Builds small synthetic XDVDFS images (our own writer of the documented layout) to exercise the reader. */
private class Node(val name: String, val data: ByteArray? = null, val children: List<Node> = emptyList()) {
    val isDir get() = data == null
    var sector = 0L; var size = 0L
}

private object XisoBuilder {
    private fun entrySize(n: Node) = (14 + n.name.length + 3) and 3.inv()

    private fun dirSize(children: List<Node>): Int =
        if (children.isEmpty()) 0 else ((children.sumOf { entrySize(it) } + Xiso.SECTOR - 1) / Xiso.SECTOR) * Xiso.SECTOR

    private fun put16(b: ByteArray, o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v ushr 8).toByte() }
    private fun put32(b: ByteArray, o: Int, v: Long) { for (i in 0..3) b[o + i] = (v ushr (8 * i)).toByte() }

    fun build(root: Node, partitionOffset: Long = 0, shuffleTree: Boolean = false): ByteArray {
        var next = 33L
        fun assign(d: Node) {
            d.sector = next; d.size = dirSize(d.children).toLong()
            next += d.size / Xiso.SECTOR
            for (c in d.children) if (c.isDir) assign(c) else { c.sector = next; c.size = c.data!!.size.toLong(); next += (c.size + Xiso.SECTOR - 1) / Xiso.SECTOR }
        }
        assign(root)
        val img = ByteArray((partitionOffset + next * Xiso.SECTOR).toInt())
        val magic = Xiso.MAGIC.toByteArray(Charsets.US_ASCII)
        val v = (partitionOffset + Xiso.DESCRIPTOR_OFFSET).toInt()
        magic.copyInto(img, v); magic.copyInto(img, v + Xiso.SECTOR - magic.size)
        put32(img, v + 20, root.sector); put32(img, v + 24, root.size)
        fun write(d: Node) {
            val base = (partitionOffset + d.sector * Xiso.SECTOR).toInt()
            java.util.Arrays.fill(img, base, base + d.size.toInt(), 0xFF.toByte())
            val sorted = d.children.sortedBy { it.name.lowercase() }
            var cur = 0
            fun emit(lo: Int, hi: Int): Int {
                if (lo > hi) return 0
                val mid = (lo + hi) / 2
                val n = sorted[mid]; val pos = cur; cur += entrySize(n)
                val l = emit(lo, mid - 1); val r = emit(mid + 1, hi)
                val o = base + pos
                put16(img, o, l / 4); put16(img, o + 2, r / 4); put32(img, o + 4, n.sector); put32(img, o + 8, n.size)
                img[o + 12] = (if (n.isDir) 0x10 else 0x20).toByte(); img[o + 13] = n.name.length.toByte()
                n.name.toByteArray(Charsets.US_ASCII).copyInto(img, o + 14)
                return pos
            }
            if (sorted.isNotEmpty()) emit(0, sorted.size - 1)
            for (c in d.children) if (c.isDir) write(c) else c.data!!.copyInto(img, (partitionOffset + c.sector * Xiso.SECTOR).toInt())
        }
        write(root)
        return img
    }
}

class XisoTest {
    private lateinit var dir: File
    @Before fun setUp() { dir = Files.createTempDirectory("c2a-xiso").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun file(bytes: ByteArray): File = File(dir, "img.iso").also { it.writeBytes(bytes) }
    private val xex = "XEX2".toByteArray() + ByteArray(5000) { (it % 251).toByte() }
    private fun tree() = Node("", children = listOf(
        Node("default.xex", xex), Node("Media", children = listOf(Node("intro.bik", ByteArray(3000) { 1 }), Node("Sub", children = listOf(Node("Other.XEX", ByteArray(10)))))),
        Node("a.txt", ByteArray(1)), Node("z.dat", ByteArray(2049)), Node("empty", children = emptyList()),
    ))

    private fun ok(r: XisoResult) = (r as XisoResult.Success).info

    @Test fun readsTreeAndFindsDefaultXex() {
        val info = ok(Xiso.inspect(file(XisoBuilder.build(tree()))))
        assertEquals(0L, info.partitionOffset)
        assertEquals(5, info.fileCount)                 // default.xex, intro.bik, Other.XEX, a.txt, z.dat
        assertEquals(4, info.directoryCount)            // root, Media, Sub, empty
        assertEquals(5000L + 4 + 3000 + 10 + 1 + 2049, info.totalFileBytes)
        assertEquals(listOf("default.xex", "Media/Sub/Other.XEX"), info.xexFiles.map { it.path })
        assertEquals(xex.size.toLong(), info.defaultXex!!.size)
        assertFalse(info.truncated)
    }

    @Test fun extractedBytesAreExactlyTheFilesContent() {
        val f = file(XisoBuilder.build(tree())); val info = ok(Xiso.inspect(f))
        val got = Xiso.open(f, info, info.defaultXex!!).use { it.readBytes() }
        assertTrue(got.contentEquals(xex))
        val other = info.xexFiles[1]
        assertEquals(10, Xiso.open(f, info, other).use { it.readBytes() }.size)
    }

    @Test fun honoursPartitionOffsets() {
        val off = 0x40000L
        val img = file(XisoBuilder.build(tree(), partitionOffset = off))
        assertTrue(Xiso.inspect(img) is XisoResult.NotXiso)                        // not at a known offset
        val info = ok(Xiso.inspect(img, longArrayOf(0, off)))
        assertEquals(off, info.partitionOffset)
        assertTrue(Xiso.open(img, info, info.defaultXex!!).use { it.readBytes() }.contentEquals(xex))
    }

    @Test fun knownLargeOffsetWorksOnASparseImage() {
        val off = 0x02080000L
        val f = File(dir, "big.iso")
        val body = XisoBuilder.build(tree(), partitionOffset = 0)
        RandomAccessFile(f, "rw").use { it.setLength(off); it.seek(off); it.write(body) }
        assertEquals(off, ok(Xiso.inspect(f)).partitionOffset)
    }

    @Test fun nonXisoFilesAreReportedAsSuch() {
        assertTrue(Xiso.inspect(file(ByteArray(10))) is XisoResult.NotXiso)
        assertTrue(Xiso.inspect(file(ByteArray(0x20000))) is XisoResult.NotXiso)
        val noTail = XisoBuilder.build(tree()); noTail[(Xiso.DESCRIPTOR_OFFSET + Xiso.SECTOR - 1).toInt()] = 0
        assertTrue(Xiso.inspect(file(noTail)) is XisoResult.NotXiso)               // both magics are required
    }

    @Test fun damagedStructuresAreRejectedNotFollowed() {
        val good = XisoBuilder.build(tree())
        val rootOff = 33 * Xiso.SECTOR
        // root directory size implausibly large -> rejected
        val a = good.copyOf(); a[(Xiso.DESCRIPTOR_OFFSET + 24 + 3).toInt()] = 0x7F
        assertTrue(Xiso.inspect(file(a)) is XisoResult.Malformed)
        // root directory sector beyond the image
        val s2 = good.copyOf(); s2[(Xiso.DESCRIPTOR_OFFSET + 20 + 3).toInt()] = 0x7F
        assertTrue(Xiso.inspect(file(s2)) is XisoResult.Malformed)
        // a node whose left pointer points outside the directory
        val b = good.copyOf(); b[rootOff] = 0xFF.toByte(); b[rootOff + 1] = 0x7F
        assertTrue(Xiso.inspect(file(b)) is XisoResult.Malformed)
        // a cycle: one child node's left pointer refers to its own position
        val d = good.copyOf()
        val l = (d[rootOff].toInt() and 0xFF) or ((d[rootOff + 1].toInt() and 0xFF) shl 8)
        val r = (d[rootOff + 2].toInt() and 0xFF) or ((d[rootOff + 3].toInt() and 0xFF) shl 8)
        val child = (if (l != 0) l else r) * 4
        d[rootOff + child] = (child / 4).toByte(); d[rootOff + child + 1] = (child / 4 shr 8).toByte()
        assertTrue(Xiso.inspect(file(d)) is XisoResult.Malformed)
    }

    @Test fun hugeAndEmptyDirectoriesAreHandled() {
        val emptyRoot = ok(Xiso.inspect(file(XisoBuilder.build(Node("", children = emptyList())))))
        assertEquals(0, emptyRoot.fileCount); assertEquals(1, emptyRoot.directoryCount)
        val big = Node("", children = (0 until 1500).map { Node("f%04d.bin".format(it), ByteArray(1)) })
        val info = ok(Xiso.inspect(file(XisoBuilder.build(big))))
        assertEquals(1500, info.fileCount)
    }

    @Test fun deepNestingIsBounded() {
        var n = Node("leaf.xex", ByteArray(4))
        repeat(40) { n = Node("d$it", children = listOf(n)) }
        val info = ok(Xiso.inspect(file(XisoBuilder.build(Node("", children = listOf(n))))))
        assertTrue(info.truncated); assertTrue(info.xexFiles.isEmpty())
    }

    @Test fun openRefusesFilesOutsideTheImage() {
        val f = file(XisoBuilder.build(tree())); val info = ok(Xiso.inspect(f))
        var failed = false
        try { Xiso.open(f, info, XisoFile("x.xex", 1_000_000, 10)) } catch (e: java.io.IOException) { failed = true }
        assertTrue(failed)
    }

    @Test fun namesAreSanitised() {
        val n = Node("", children = listOf(Node("we\u0001ird\\na/me.xex", ByteArray(4))))
        val info = ok(Xiso.inspect(file(XisoBuilder.build(n))))
        assertEquals("we_ird_na_me.xex", info.xexFiles.single().path)
    }

    @Test fun channelAndArraySourcesGiveTheSameResultAsAFile() {
        val bytes = XisoBuilder.build(tree())
        val f = file(bytes)
        val viaFile = ok(Xiso.inspect(f))
        val viaChannel = java.io.RandomAccessFile(f, "r").use { raf -> ok(Xiso.inspect(ChannelByteSource(raf.channel))) }
        val viaArray = ok(Xiso.inspect(ByteArraySource(bytes)))
        for (i in listOf(viaChannel, viaArray)) {
            assertEquals(viaFile.fileCount, i.fileCount); assertEquals(viaFile.totalFileBytes, i.totalFileBytes)
            assertEquals(viaFile.xexFiles, i.xexFiles)
        }
        java.io.RandomAccessFile(f, "r").use { raf ->
            val src = ChannelByteSource(raf.channel)
            val got = Xiso.open(src, viaChannel, viaChannel.defaultXex!!).use { it.readBytes() }
            assertTrue(got.contentEquals(xex))
            assertTrue(src.length > 0) // the stream did not close the caller's source
            src.readFully(0, ByteArray(4))
        }
    }

    @Test fun streamReadsSingleBytesAndEnforcesTheFileEnd() {
        val src = ByteArraySource(XisoBuilder.build(tree())); val info = ok(Xiso.inspect(src))
        val s = Xiso.open(src, info, info.defaultXex!!)
        assertEquals('X'.code, s.read()); assertEquals('E'.code, s.read())
        assertEquals(xex.size - 2, s.readBytes().size)
        assertEquals(-1, s.read())
    }

    @Test fun sourceRefusesReadsOutsideItsLength() {
        val src = ByteArraySource(ByteArray(10))
        var failed = 0
        try { src.readFully(8, ByteArray(4)) } catch (e: java.io.IOException) { failed++ }
        try { src.readFully(-1, ByteArray(1)) } catch (e: java.io.IOException) { failed++ }
        assertEquals(2, failed)
    }
}
