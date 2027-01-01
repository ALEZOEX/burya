package dev.alezoex.burya

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs

/** The book compiler writes uncompressed mono PCM, 24 kHz. Allow extra WAV metadata. */
internal fun checkChapterAudio(file: File, durationMs: Long) {
    RandomAccessFile(file, "r").use { wav ->
        fun fourChars() = ByteArray(4).also { wav.readFully(it) }.toString(Charsets.US_ASCII)
        fun number() = Integer.reverseBytes(wav.readInt()).toLong() and 0xffffffffL
        fun field() = java.lang.Short.reverseBytes(wav.readShort()).toInt()
        require(fourChars() == "RIFF" && number() + 8 == wav.length() && fourChars() == "WAVE")
        var pcm = false
        var data = false
        var chunks = 0
        while (wav.filePointer < wav.length()) {
            require(++chunks <= 256)
            val kind = fourChars()
            val size = number()
            val end = wav.filePointer + size + (size and 1)
            require(end <= wav.length())
            when (kind) {
                "fmt " -> {
                    require(!pcm && size >= 16 && field() == 1 && field() == 1)
                    require(number() == 24_000L && number() == 48_000L && field() == 2 && field() == 16)
                    pcm = true
                }
                "data" -> {
                    require(pcm && !data && size >= 48 && size % 2 == 0L)
                    require(abs(size / 48.0 - durationMs) <= 0.51)
                    data = true
                }
            }
            wav.seek(end)
        }
        require(data)
    }
}
