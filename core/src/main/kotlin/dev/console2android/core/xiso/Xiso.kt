package dev.console2android.core.xiso

import java.io.File
import java.io.IOException
import java.io.InputStream

/** One file found in the disc image's directory tree. [path] uses '/' and printable characters only. */
data class XisoFile(val path: String, val startSector: Long, val size: Long)

class XisoInfo(
    /** Byte offset of the game partition inside the image (0 for trimmed/redump-style images). */
    val partitionOffset: Long,
    val rootSector: Long,
    val rootSize: Long,
    val fileCount: Int,
    val directoryCount: Int,
    val totalFileBytes: Long,
    /** `.xex` files (any depth, at most [Xiso.MAX_LISTED]), root `default.xex` first when present. */
    val xexFiles: List<XisoFile>,
    /** The directory walk stopped at a safety bound; counts are lower bounds. */
    val truncated: Boolean,
    val warnings: List<String>,
) {
    val defaultXex: XisoFile? get() = xexFiles.firstOrNull { it.path.equals("default.xex", ignoreCase = true) }
}

sealed interface XisoResult {
    data class Success(val info: XisoInfo) : XisoResult
    /** The file has no XDVDFS volume descriptor at any known partition offset. */
    data class NotXiso(val reason: String) : XisoResult
    /** A descriptor was found but the directory structure is damaged or exceeds the safety bounds. */
    data class Malformed(val reason: String) : XisoResult
}

/**
 * Read-only reader for the XDVDFS file-system metadata of Xbox 360/Xbox disc images (layout from public format descriptions;
 * validated against synthetic images only, NOT against real discs in this repository's tests).
 *
 * Scope: it reads the volume descriptor and directory trees, and can stream the bytes of a named file out of the image.
 * It does not decrypt, descramble, patch or execute anything, and every read is bounds-checked against the image length.
 */
object Xiso {
    const val SECTOR = 2048
    const val MAGIC = "MICROSOFT*XBOX*MEDIA"
    /** The volume descriptor lives in sector 32 of the game partition. */
    const val DESCRIPTOR_OFFSET = 32L * SECTOR
    /** Partition start offsets used by known image layouts (0 = trimmed/game-partition-only image). */
    val KNOWN_PARTITION_OFFSETS = longArrayOf(0L, 0x0FD90000L, 0x89D80000L, 0x02080000L)

    const val MAX_DIR_BYTES = 4 * 1024 * 1024
    const val MAX_DIRECTORIES = 20_000
    const val MAX_ENTRIES = 300_000
    const val MAX_DEPTH = 32
    const val MAX_LISTED = 64
    private const val ENTRY_FIXED = 14
    private const val ATTR_DIRECTORY = 0x10

    fun inspect(file: File, offsets: LongArray = KNOWN_PARTITION_OFFSETS): XisoResult = try {
        FileByteSource(file).use { inspect(it, offsets) }
    } catch (e: IOException) {
        XisoResult.Malformed("I/O error while reading the image (${e.javaClass.simpleName}).")
    }

    /** Inspects any random-access [source]; the caller keeps ownership (it is not closed). */
    fun inspect(source: ByteSource, offsets: LongArray = KNOWN_PARTITION_OFFSETS): XisoResult = try {
        inspectSource(source, offsets)
    } catch (e: IOException) {
        XisoResult.Malformed("I/O error while reading the image (${e.javaClass.simpleName}).")
    }

    private fun inspectSource(raf: ByteSource, offsets: LongArray): XisoResult {
        val length = raf.length
        for (off in offsets) {
            if (off + DESCRIPTOR_OFFSET + SECTOR > length) continue
            val d = ByteArray(SECTOR)
            raf.readFully(off + DESCRIPTOR_OFFSET, d)
            val magic = MAGIC.toByteArray(Charsets.US_ASCII)
            val head = d.copyOfRange(0, magic.size); val tail = d.copyOfRange(SECTOR - magic.size, SECTOR)
            if (!head.contentEquals(magic) || !tail.contentEquals(magic)) continue
            val rootSector = u32(d, 20); val rootSize = u32(d, 24)
            return walk(raf, length, off, rootSector, rootSize)
        }
        return XisoResult.NotXiso("No Xbox volume descriptor found at the known partition offsets.")
    }

    private class Dir(val sector: Long, val size: Long, val path: String, val depth: Int)

    private fun walk(raf: ByteSource, length: Long, part: Long, rootSector: Long, rootSize: Long): XisoResult {
        val warnings = ArrayList<String>()
        val xex = ArrayList<XisoFile>()
        var files = 0; var dirs = 0; var bytes = 0L; var truncated = false
        val seen = HashSet<Long>()
        val stack = ArrayDeque<Dir>()
        stack.addLast(Dir(rootSector, rootSize, "", 0))
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            if (!seen.add(dir.sector)) { warnings += "Directory loop or shared directory ignored."; continue }
            if (++dirs > MAX_DIRECTORIES) { truncated = true; break }
            if (dir.size == 0L) continue
            if (dir.size > MAX_DIR_BYTES || dir.size < ENTRY_FIXED) return XisoResult.Malformed("A directory has an implausible size.")
            val start = part + dir.sector * SECTOR
            if (start < 0 || start + dir.size > length) return XisoResult.Malformed("A directory lies outside the image.")
            val buf = ByteArray(dir.size.toInt())
            raf.readFully(start, buf)
            if (u16(buf, 0) == 0xFFFF && u16(buf, 2) == 0xFFFF) continue // empty directory marker

            // Binary search tree stored as 4-byte-unit offsets: iterate with an explicit stack, each node visited once.
            val visited = HashSet<Int>()
            val nodes = ArrayDeque<Int>()
            nodes.addLast(0)
            while (nodes.isNotEmpty()) {
                val pos = nodes.removeLast()
                if (pos < 0 || pos + ENTRY_FIXED > buf.size) return XisoResult.Malformed("A directory entry points outside its directory.")
                if (!visited.add(pos)) return XisoResult.Malformed("A directory tree contains a cycle.")
                val left = u16(buf, pos) * 4; val right = u16(buf, pos + 2) * 4
                val sector = u32(buf, pos + 4); val size = u32(buf, pos + 8)
                val attr = buf[pos + 12].toInt() and 0xFF; val nameLen = buf[pos + 13].toInt() and 0xFF
                if (nameLen == 0 || pos + ENTRY_FIXED + nameLen > buf.size) return XisoResult.Malformed("A directory entry has an invalid name length.")
                val name = cleanName(buf, pos + ENTRY_FIXED, nameLen)
                if (u16(buf, pos) != 0 && left < buf.size) nodes.addLast(left)
                if (u16(buf, pos + 2) != 0 && right < buf.size) nodes.addLast(right)
                if (u16(buf, pos) * 4 >= buf.size || u16(buf, pos + 2) * 4 >= buf.size) return XisoResult.Malformed("A directory entry points outside its directory.")
                if (++files + dirs > MAX_ENTRIES) { truncated = true; nodes.clear(); stack.clear(); break }
                val path = if (dir.path.isEmpty()) name else dir.path + "/" + name
                if (attr and ATTR_DIRECTORY != 0) {
                    files-- // counted as a directory when visited
                    if (dir.depth + 1 > MAX_DEPTH) { truncated = true; warnings += "A directory nesting level exceeded $MAX_DEPTH and was skipped." }
                    else stack.addLast(Dir(sector, size, path, dir.depth + 1))
                } else {
                    bytes += size
                    if (part + sector * SECTOR + size > length) warnings += "A file extends beyond the end of the image (truncated dump?)."
                    if (name.endsWith(".xex", ignoreCase = true) && xex.size < MAX_LISTED) xex += XisoFile(path, sector, size)
                }
            }
        }
        val ordered = xex.sortedWith(compareBy({ !it.path.equals("default.xex", ignoreCase = true) }, { it.path.lowercase() }))
        return XisoResult.Success(XisoInfo(part, rootSector, rootSize, files, dirs, bytes, ordered, truncated, warnings.distinct().take(8)))
    }

    /**
     * Streams exactly the bytes of [f] out of the image file (read-only, bounds-checked). The caller closes the stream.
     * Throws [IOException] when the file lies outside the image.
     */
    fun open(image: File, info: XisoInfo, f: XisoFile): InputStream {
        val src = FileByteSource(image)
        return try { open(src, info, f, closeSource = true) } catch (e: IOException) { src.close(); throw e }
    }

    /** Same as above over any [ByteSource]; the source is closed with the stream only when [closeSource] is true. */
    fun open(source: ByteSource, info: XisoInfo, f: XisoFile, closeSource: Boolean = false): InputStream {
        val start = info.partitionOffset + f.startSector * SECTOR
        if (f.size < 0 || start < 0 || start + f.size > source.length) throw IOException("file lies outside the image")
        return object : InputStream() {
            private var pos = start
            private var left = f.size
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) return -1
                if (len == 0) return 0
                val n = minOf(len.toLong(), left, 1L shl 20).toInt()
                source.readFully(pos, b, off, n)
                pos += n; left -= n
                return n
            }
            override fun close() { if (closeSource) source.close() }
        }
    }

    private fun cleanName(b: ByteArray, off: Int, len: Int): String {
        val sb = StringBuilder(len)
        for (i in 0 until len) {
            val c = b[off + i].toInt() and 0xFF
            sb.append(if (c in 0x20..0x7E && c != '/'.code && c != '\\'.code) c.toChar() else '_')
        }
        return sb.toString()
    }

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, o: Int) =
        (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)
}
