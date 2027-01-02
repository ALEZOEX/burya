package dev.alezoex.burya

import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException

/** A player may follow a download, but the offline library sees only the verified final file. */
internal class LiveDownload(private val file: BookFile) {
    private val monitor = Object()
    private var written = 0L
    private var finished = false

    fun advance(bytes: Long) = synchronized(monitor) {
        written = bytes
        monitor.notifyAll()
    }

    fun finish() = synchronized(monitor) {
        finished = true
        monitor.notifyAll()
    }

    private fun availableAfter(position: Long): Long = synchronized(monitor) {
        try {
            while (position >= written && !finished) monitor.wait()
        } catch (_: InterruptedException) {
            throw InterruptedIOException()
        }
        if (finished && !file.available) throw IOException()
        written - position
    }

    /** Seeking beyond the received prefix needs an independent HTTP range. */
    fun open(start: Long): InputStream? {
        if (start > 0 && synchronized(monitor) { start >= written }) return null
        availableAfter(start)
        val stream = try {
            file.partial.inputStream()
        } catch (_: FileNotFoundException) {
            file.path.inputStream()
        }
        stream.channel.position(start)
        return object : InputStream() {
            private var offset = start
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one) == -1) -1 else one[0].toInt() and 255
            }

            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (offset >= file.size) return -1
                val limit = minOf(len.toLong(), availableAfter(offset)).toInt()
                val count = stream.read(bytes, off, limit)
                if (count <= 0) throw IOException()
                offset += count
                return count
            }

            override fun close() = stream.close()
        }
    }
}
