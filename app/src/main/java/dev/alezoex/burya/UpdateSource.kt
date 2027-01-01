package dev.alezoex.burya

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import javax.net.ssl.HttpsURLConnection

internal class CatalogUnavailable : IOException()

/** Fixed public endpoint. No tokens, no arbitrary URLs from the JSON. */
internal object UpdateSource {
    fun latest(): Release = request(URI(CATALOG), false) { input ->
        val json = JSONObject(String(input.readNBytesLimited(512 * 1024), Charsets.UTF_8))
        require(!json.getBoolean("draft") && !json.getBoolean("prerelease"))
        val code = Release.parseCode(json.getString("tag_name"))
        val assets = json.getJSONArray("assets")
        val file = (0 until assets.length()).map { assets.getJSONObject(it) }
            .single { it.getString("name") == "burya-$code.apk" }
        require(file.getString("state") == "uploaded")
        val digest = file.getString("digest")
        require(digest.startsWith("sha256:"))
        val release = Release(code, file.getLong("size"), digest.substringAfter(':'))
        require(file.getString("browser_download_url").equals(release.url, ignoreCase = true))
        release
    }

    internal fun InputStream.readNBytesLimited(limit: Int): ByteArray {
        val bytes = ByteArray(limit + 1)
        var offset = 0
        while (offset < bytes.size) {
            val count = read(bytes, offset, bytes.size - offset)
            if (count < 0) break
            offset += count
        }
        require(offset <= limit)
        return bytes.copyOf(offset)
    }

    fun download(release: Release, cache: UpdateCache, verify: (File) -> Unit) {
        request(URI(release.url), true) { input ->
            cache.receive(release, input, verify)
        }
    }

    // The public GitHub download URL normally issues one redirect to a signed CDN URL.
    fun <T> bookFile(name: String, read: (InputStream) -> T): T {
        require(name == "book.json" || name.matches(Regex("""[0-9]{3}\.(txt|wav)""")))
        val url = URI("https://github.com/ALEZOEX/burya/releases/download/book-1/$name")
        return request(url, true, read)
    }

    private fun <T> request(uri: URI, allowRedirect: Boolean, read: (InputStream) -> T): T {
        val connection = uri.toURL().openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 15_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", "Burya-Android")
            connection.setRequestProperty("Accept-Encoding", "identity")
            when (connection.responseCode) {
                200 -> return connection.inputStream.use(read)
                301, 302, 303, 307, 308 -> {
                    require(allowRedirect)
                    val next = URI(requireNotNull(connection.getHeaderField("Location")))
                    require(trustedRedirect(next))
                    return request(next, false, read)
                }
                401, 403, 404 -> throw CatalogUnavailable()
                else -> throw IOException()
            }
        } finally {
            connection.disconnect()
        }
    }
}
