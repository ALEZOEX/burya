package dev.alezoex.burya

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal fun catalogBase(input: String): URI {
    val value = input.trim()
    require(value.length in 1..2048)
    val uri = URI.create(value.removeSuffix("/$INDEX_NAME").trimEnd('/') + "/")
    require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
        uri.rawQuery == null && uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535) &&
        uri.normalize() == uri)
    return uri
}

private val projectRoot = URI(BuildConfig.PROJECT_CATALOG)
private val projectIndex = projectRoot.resolve(INDEX_NAME)
private val releaseAsset = Regex("/github-production-release-asset/1520856670/[a-f0-9-]+")

/** All revisions of one chapter stay in the same release. */
internal fun bookUrl(root: URI, name: String): URI {
    if (name == INDEX_NAME) return root.resolve(name)
    val number = requireNotNull(chapterNumber(name))
    if (root != projectRoot) return root.resolve(name)
    val group = (number - 1) / 450 + 1
    return projectRoot.resolve("../book-00$group/$name")
}

internal fun bookRedirect(origin: URI, destination: URI): Boolean {
    val name = origin.rawPath?.substringAfterLast('/') ?: return false
    if (name != INDEX_NAME && chapterNumber(name) == null) return false
    return origin == bookUrl(projectRoot, name) && trustedRedirect(destination) &&
        releaseAsset.matches(destination.rawPath)
}

// A cached GitHub redirect can still point at an earlier release asset after reader.json changes.
// Only vary the initial index request. Keep chapter URLs and signed redirects byte-for-byte intact.
internal fun bookRequestUrl(asset: URI): URI =
    if (asset == projectIndex) URI.create("$asset?check=${UUID.randomUUID()}") else asset

internal class BookSource(private val base: URI) {
    fun open(name: String): InputStream =
        request(bookUrl(base, name), allowRedirect = base == projectRoot)

    private fun request(uri: URI, allowRedirect: Boolean): InputStream {
        val connection = bookRequestUrl(uri).toURL().openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 15000
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", "Burya-Android")
            connection.setRequestProperty("Accept-Encoding", "identity")
            when (connection.responseCode) {
                301, 302, 303, 307, 308 -> {
                    if (!allowRedirect) throw IOException()
                    val next = URI(requireNotNull(connection.getHeaderField("Location")))
                    if (!bookRedirect(uri, next)) throw IOException()
                    connection.disconnect()
                    return request(next, allowRedirect = false)
                }
                401, 403, 404 -> throw CatalogUnavailable()
                200 -> {
                    val encoding = connection.contentEncoding
                    if (connection.getHeaderField("Content-Range") != null ||
                        (encoding != null && !encoding.equals("identity", ignoreCase = true))) throw IOException()
                }
                else -> throw IOException()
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
            if (e is CatalogUnavailable) throw e
            throw IOException()
        }
    }
}
