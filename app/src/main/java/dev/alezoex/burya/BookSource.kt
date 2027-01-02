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

private val projectRoot = URI(BuildConfig.PROJECT_CATALOG)
private val releaseAsset = Regex("/github-production-release-asset/1520856670/[a-f0-9-]+")

/** Keep book.json in the first release. Only the official catalog uses numbered release groups. */
internal fun bookUrl(root: URI, name: String): URI {
    if (name == "book.json") return root.resolve(name)
    require(assetName.matches(name))
    val number = name.take(3).toInt()
    require(number in 1..999)
    if (root != projectRoot) return root.resolve(name)
    val group = (number - 1) / 450 + 1
    return projectRoot.resolve("../book-00$group/$name")
}

internal fun bookRedirect(origin: URI, destination: URI): Boolean {
    val name = origin.rawPath?.substringAfterLast('/') ?: return false
    if (name != "book.json" && (!assetName.matches(name) || name.startsWith("000"))) return false
    return origin == bookUrl(projectRoot, name) && trustedRedirect(destination) &&
        releaseAsset.matches(destination.rawPath)
}

internal fun validRange(header: String?, start: Long, total: Long) =
    start in 1 until total && header == "bytes $start-${total - 1}/$total"

internal fun validResponse(code: Int, start: Long, size: Long, range: String?,
                           length: Long, encoding: String?): Boolean {
    if (encoding != null && !encoding.equals("identity", ignoreCase = true)) return false
    if (start < 0 || (size > 0 && length >= 0 && length != size - start)) return false
    return when (code) {
        200 -> start == 0L && range == null
        206 -> validRange(range, start, size) && length == size - start
        else -> false
    }
}

internal class BookSource(app: Context, private val base: URI?) {
    private val assets = app.assets
    private val debug = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val fixture = app.filesDir.resolve("debug-book").takeIf { debug && it.isDirectory }
    val embedded = debug && assets.list("")?.contains("book.json") == true
    val configured get() = embedded || fixture != null || base != null

    fun open(name: String, start: Long = 0, size: Long = 0): InputStream {
        require(name == "book.json" || assetName.matches(name))
        require(start == 0L || start in 1 until size)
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
        return request(bookUrl(root, name), start, size, allowRedirect = root == projectRoot)
    }

    private fun request(uri: URI, start: Long, size: Long, allowRedirect: Boolean): InputStream {
        val connection = uri.toURL().openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 15000
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", "Burya-Android")
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (start > 0) connection.setRequestProperty("Range", "bytes=$start-")
            when (val code = connection.responseCode) {
                301, 302, 303, 307, 308 -> {
                    if (!allowRedirect) throw IOException()
                    val next = URI(requireNotNull(connection.getHeaderField("Location")))
                    if (!bookRedirect(uri, next)) throw IOException()
                    connection.disconnect()
                    return request(next, start, size, allowRedirect = false)
                }
                401, 403, 404 -> throw CatalogUnavailable()
                else -> if (!validResponse(code, start, size, connection.getHeaderField("Content-Range"),
                        connection.contentLengthLong, connection.contentEncoding)) throw IOException()
            }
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
