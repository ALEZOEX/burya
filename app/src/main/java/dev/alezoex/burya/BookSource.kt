package dev.alezoex.burya

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import javax.net.ssl.HttpsURLConnection

/** Only an explicit user action or the build can select a source, never a field of book.json. */
internal fun catalogBase(input: String): URI {
    val value = input.trim()
    require(value.length in 1..2048)
    val uri = URI.create(value.removeSuffix("/book.json").trimEnd('/') + "/")
    require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
        uri.rawQuery == null && uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535) &&
        uri.normalize() == uri)
    return uri
}

internal fun validRange(header: String?, start: Long, total: Long) =
    start in 1 until total && header == "bytes $start-${total - 1}/$total"

internal class BookSource(app: Context, private val base: URI?) {
    private val assets = app.assets
    private val debug = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val fixture = app.filesDir.resolve("debug-book").takeIf { debug && it.isDirectory }
    val embedded = debug && assets.list("")?.contains("book.json") == true
    val configured get() = embedded || fixture != null || base != null

    fun open(name: String, start: Long = 0, size: Long = 0): InputStream {
        require(name == "book.json" || assetName.matches(name))
        if (embedded || fixture != null) {
            val stream = if (embedded) assets.open(name) else requireNotNull(fixture).resolve(name).inputStream()
            return stream.apply {
                if (start > 0 && skip(start) != start) {
                    close()
                    throw IOException()
                }
            }
        }
        val root = base ?: throw CatalogUnavailable()
        val connection = root.resolve(name).toURL().openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 15000
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", "Burya-Android")
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (start > 0) connection.setRequestProperty("Range", "bytes=$start-")
            when (connection.responseCode) {
                200 -> if (start != 0L) throw IOException()
                206 -> if (!validRange(connection.getHeaderField("Content-Range"), start, size)) throw IOException()
                401, 403, 404 -> throw CatalogUnavailable()
                else -> throw IOException()
            }
            val length = connection.contentLengthLong
            if (size > 0 && length >= 0 && length != size - start) throw IOException()
            return object : FilterInputStream(connection.inputStream) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        connection.disconnect()
                    }
                }
            }
        } catch (e: Exception) {
            connection.disconnect()
            // Network exception messages may include a private URL. Do not propagate it to Media3.
            if (e is CatalogUnavailable) throw e
            throw IOException()
        }
    }
}
