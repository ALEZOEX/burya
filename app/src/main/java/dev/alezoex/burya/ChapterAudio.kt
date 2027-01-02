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

/** The publisher uses mono CBR with a 24 ms frame, optionally preceded by ID3v2. */
internal fun checkMp3(file: File, durationMs: Long) {
    file.inputStream().buffered().use { stream ->
        val input = java.io.DataInputStream(stream)
        input.mark(10)
        if (input.readUnsignedShort() == 0x4944 && input.readUnsignedByte() == 0x33) {
            require(input.skipBytes(3) == 3)
            var size = 0
            repeat(4) {
                val byte = input.readUnsignedByte()
                require(byte < 128)
                size = size * 128 + byte
            }
            require(size <= MIB && input.skipBytes(size) == size)
        } else input.reset()

        var frames = 0L
        var length = 0
        val payload = ByteArray(380)
        while (true) {
            val sync = input.read()
            if (sync == -1) break
            require(sync == 0xff)
            val pair = input.readUnsignedShort()
            val frame = when (pair) {
                0xf384 -> 192 // MPEG-2 Layer III, 64 kbps at 24 kHz
                0xfb54 -> 192 // MPEG-1 Layer III, 64 kbps at 48 kHz
                0xfb94 -> 384 // MPEG-1 Layer III, 128 kbps at 48 kHz
                else -> throw IllegalArgumentException()
            }
            require(length == 0 || length == frame)
            length = frame
            require(input.readUnsignedByte() and 0xc0 == 0xc0)
            input.readFully(payload, 0, frame - 4)
            frames++
        }
        // Allow an Info frame and encoder delay/padding.
        require(frames > 1 && frames * 24 - durationMs in 0..120)
    }
}
