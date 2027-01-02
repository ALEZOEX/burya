package dev.alezoex.burya

import android.content.Context
import androidx.core.content.edit
import org.json.JSONException
import org.json.JSONObject

/** Independent entries keep an offline note intact when the book or another note changes. */
internal class Corrections(context: Context) {
    private val prefs = context.getSharedPreferences("corrections", Context.MODE_PRIVATE)
    val count get() = prefs.all.size

    fun get(id: String): Correction? {
        val raw = prefs.getString(id, null) ?: return null
        return try {
            with(JSONObject(raw)) {
                Correction(getInt("chapter"), getInt("revision"), getString("text"),
                    getInt("paragraph"), getInt("offset"), getString("quote"), getString("comment"))
            }.takeIf { it.id == id }
        } catch (_: JSONException) {
            null
        }
    }

    fun all() = prefs.all.keys.mapNotNull(::get)
        .sortedWith(compareBy(Correction::chapter, Correction::offset))

    fun save(item: Correction) {
        val record = JSONObject()
            .put("chapter", item.chapter)
            .put("revision", item.revision)
            .put("text", item.textKey)
            .put("paragraph", item.paragraph)
            .put("offset", item.offset)
            .put("quote", item.quote)
            .put("comment", item.comment)
        prefs.edit { putString(item.id, record.toString()) }
    }

    fun remove(items: List<Correction>) = prefs.edit {
        items.forEach { remove(it.id) }
    }
}
