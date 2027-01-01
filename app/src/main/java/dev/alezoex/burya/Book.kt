package dev.alezoex.burya

import android.content.Context
import android.content.res.AssetManager
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

data class Chapter(
    val number: Int,
    val title: String,
    val durationMs: Long,
    val audioKey: String,
    val textKey: String,
) {
    val id: String get() = number.toString().padStart(3, '0')
    val hasAudio: Boolean get() = durationMs > 0
}

/** Audio stays in the APK. Only the current chapter's text is read. */
class Book(private val assets: AssetManager) {
    private val index = JSONObject(assets.open("book.json").bufferedReader().use { it.readText() })
    val edition: String = index.getString("edition")
    val description: String = index.getString("description")
    val voice: String = index.getString("voice")
    val chapters: List<Chapter> = index.getJSONArray("chapters").let { chapters ->
        List(chapters.length()) { i ->
            val item = chapters.getJSONObject(i)
            val n = item.getInt("number")
            val duration = item.getLong("durationMs")
            val file = n.toString().padStart(3, '0') + ".wav"
            val present = duration > 0L && try {
                assets.openFd(file).use { it.length > 44L }
            } catch (_: IOException) {
                false
            }
            Chapter(n, item.getString("title"), if (present) duration else 0,
                item.getString("audioKey"), item.getString("textKey"))
        }
    }

    fun text(chapter: Chapter): String = assets.open("${chapter.id}.txt")
        .bufferedReader(Charsets.UTF_8).use { it.readText().trim() }

    fun chapter(number: Int) = chapters.firstOrNull { it.number == number } ?: chapters.first()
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
        if (c.hasAudio) prefs.edit().putInt("listen", c.number)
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
