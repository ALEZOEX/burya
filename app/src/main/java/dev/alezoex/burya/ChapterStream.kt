package dev.alezoex.burya

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** The MediaSession only sees the chapter identifier. Private catalog URLs stay out of metadata. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class ChapterStream(
    private val file: BookFile, private val source: BookSource,
) : BaseDataSource(true) {
    private var input: InputStream? = null
    private var uri: Uri? = null
    private var remaining = 0L

    override fun getUri() = uri

    override fun open(spec: DataSpec): Long {
        transferInitializing(spec)
        if (spec.position > file.size) throw EOFException()
        remaining = file.size - spec.position
        if (spec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining, spec.length)
        if (remaining > 0) {
            input = when {
                file.available -> file.path.inputStream().apply { channel.position(spec.position) }
                else -> file.live?.open(spec.position) ?: source.open(file.name, spec.position, file.size)
            }
        }
        uri = spec.uri
        transferStarted(spec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val count = try {
            requireNotNull(input).read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        } catch (_: IOException) {
            throw IOException()
        }
        if (count < 0) throw EOFException()
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun close() {
        try {
            input?.close()
        } finally {
            input = null
            if (uri != null) transferEnded()
            uri = null
        }
    }
}
