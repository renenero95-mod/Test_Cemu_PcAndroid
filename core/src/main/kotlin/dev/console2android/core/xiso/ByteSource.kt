package dev.console2android.core.xiso

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Random-access, read-only byte source (a file, or a seekable Android document descriptor). The creator owns and closes it. */
interface ByteSource : Closeable {
    val length: Long
    /** Reads exactly [len] bytes at [pos]; throws [IOException] if the source ends first. */
    fun readFully(pos: Long, buf: ByteArray, off: Int = 0, len: Int = buf.size)
}

class FileByteSource(file: File) : ByteSource {
    private val raf = RandomAccessFile(file, "r")
    override val length: Long = raf.length()
    override fun readFully(pos: Long, buf: ByteArray, off: Int, len: Int) {
        if (pos < 0 || pos + len > length) throw IOException("read outside the source")
        raf.seek(pos); raf.readFully(buf, off, len)
    }
    override fun close() = raf.close()
}

/** Positional reads over a [FileChannel] (does not change the channel position). Closing closes the channel. */
class ChannelByteSource(private val channel: FileChannel, override val length: Long = channel.size()) : ByteSource {
    override fun readFully(pos: Long, buf: ByteArray, off: Int, len: Int) {
        if (pos < 0 || pos + len > length) throw IOException("read outside the source")
        val bb = ByteBuffer.wrap(buf, off, len)
        var p = pos
        while (bb.hasRemaining()) {
            val n = channel.read(bb, p)
            if (n < 0) throw IOException("unexpected end of source")
            p += n
        }
    }
    override fun close() = channel.close()
}

class ByteArraySource(private val bytes: ByteArray) : ByteSource {
    override val length: Long get() = bytes.size.toLong()
    override fun readFully(pos: Long, buf: ByteArray, off: Int, len: Int) {
        if (pos < 0 || pos + len > bytes.size) throw IOException("read outside the source")
        System.arraycopy(bytes, pos.toInt(), buf, off, len)
    }
    override fun close() {}
}
