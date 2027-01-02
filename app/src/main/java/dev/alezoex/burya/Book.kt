package dev.alezoex.burya

import android.content.Context
import java.util.Locale

data class Chapter(
    val number: Int,
    val title: String,
    val durationMs: Long,
    val text: BookFile,
    val audio: BookFile?,
) {
    val id get() = number.toString().padStart(3, '0')
    val audioKey get() = audio?.sha?.take(16).orEmpty()
    val textKey get() = text.sha.take(16)
    val hasAudio get() = audio?.available == true
    val hasText get() = text.available
    val accessible get() = audio != null || hasText
    val files get() = listOfNotNull(text, audio)
}

data class Book(
    val title: String = "",
    val author: String = "",
    val edition: String = "",
    val description: String = "",
    val voice: String = "",
    val chapters: List<Chapter> = emptyList(),
) {
    val files = chapters.flatMap { it.files }
    fun text(chapter: Chapter): String = chapter.text.path.readText(Charsets.UTF_8).trim()
    fun chapter(number: Int) = chapters.getOrNull(number - 1) ?: chapters.first()
}

/** Text anchors survive a re-recording. An edited text gets a fresh anchor. */
class Progress(context: Context) {
    private val prefs = context.getSharedPreferences("burya", Context.MODE_PRIVATE)

    var openChapter: Int
        get() = prefs.getInt("open", 0)
        set(value) = prefs.edit().putInt("open", value).apply()
    val lastRead get() = prefs.getInt("read", 1)
    val lastListened get() = prefs.getInt("listen", 1)

    var fontSize: Int
        get() = prefs.getInt("size", 20).coerceIn(16, 32)
        set(value) = prefs.edit().putInt("size", value.coerceIn(16, 32)).apply()
    var serif: Boolean
        get() = prefs.getBoolean("serif", true)
        set(value) = prefs.edit().putBoolean("serif", value).apply()
    var speed: Float
        get() = prefs.getFloat("speed", 1f).coerceIn(0.75f, 2f)
        set(value) = prefs.edit().putFloat("speed", value.coerceIn(0.75f, 2f)).apply()

    fun anchor(c: Chapter) = prefs.getInt("char.${c.number}.${c.textKey}", 0)
    fun saveReading(c: Chapter, offset: Int) {
        prefs.edit().putInt("read", c.number)
            .putInt("char.${c.number}.${c.textKey}", offset).apply()
    }

    fun position(c: Chapter) =
        prefs.getLong("audio.${c.number}.${c.audioKey}", 0).coerceIn(0, c.durationMs)

    fun saveAudio(c: Chapter, position: Long) {
        if (c.audio != null) prefs.edit().putInt("listen", c.number)
            .putLong("audio.${c.number}.${c.audioKey}", position.coerceIn(0, c.durationMs)).apply()
    }
}

fun formatTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0L) / 1000
    return if (seconds >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d",
        seconds / 3600, seconds / 60 % 60, seconds % 60)
    else String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
}

fun playbackStart(position: Long, duration: Long) = if (position in 0 until duration) position else 0L

fun speedLabel(speed: Float) = speed.toString().removeSuffix(".0").replace('.', ',') + "×"
