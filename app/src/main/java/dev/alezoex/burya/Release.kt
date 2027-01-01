package dev.alezoex.burya

import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest

internal const val CATALOG = "https://api.github.com/repos/ALEZOEX/burya/releases/latest"
internal const val MAX_APK = 512L * 1024 * 1024

/** The release tag and the APK name carry the integer Android versionCode. */
internal data class Release(val code: Int, val size: Long, val sha: String) {
    init {
        require(code in 1..2_100_000_000 && size in 1..MAX_APK)
        require(sha.matches(Regex("[0-9a-f]{64}")))
    }

    val url get() = "https://github.com/ALEZOEX/burya/releases/download/android-v$code/burya-$code.apk"
    val filename get() = "$code-$size-$sha.apk"

    companion object {
        fun parseCode(tag: String): Int {
            val code = tag.removePrefix("android-v").toInt()
            require(tag == "android-v$code" && code in 1..2_100_000_000)
            return code
        }


        fun fromName(name: String): Release? {
            val parts = name.removeSuffix(".apk").split('-')
            if (parts.size != 3) return null
            return try {
                Release(parts[0].toInt(), parts[1].toLong(), parts[2]).takeIf { it.filename == name }
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

internal fun trustedRedirect(url: URI) = url.scheme == "https" &&
    url.rawAuthority == "release-assets.githubusercontent.com" &&
    url.rawPath.startsWith("/github-production-release-asset/") && url.rawFragment == null

internal fun checkDue(now: Long, last: Long) = last <= 0 || now < last || now - last >= 86_400_000L

/** The digest comes from GitHub. The installed package provides the independent trust anchor. */
internal fun Release.checkBytes(input: InputStream, write: (ByteArray, Int) -> Unit = { _, _ -> }) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var count = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        count += read
        require(count <= size)
        digest.update(buffer, 0, read)
        write(buffer, read)
    }
    require(count == size && digest.digest().joinToString("") {
        (it.toInt() and 255).toString(16).padStart(2, '0')
    } == sha)
}

/** Only this private directory is owned by the updater. Never traverse any entry. */
internal class UpdateCache(val dir: File) {
    private val partial get() = dir.resolve("download.part.apk")

    fun clean(installed: Long, latest: Release? = null): Release? {
        if (Files.isSymbolicLink(dir.toPath())) {
            dir.delete()
            return null
        }
        val files = dir.listFiles() ?: return null
        val valid = files.mapNotNull { file ->
            if (Files.isSymbolicLink(file.toPath()) || !file.isFile) return@mapNotNull null
            Release.fromName(file.name)?.takeIf {
                it.code > installed && file.length() == it.size && (latest == null || latest == it)
            }
        }.maxByOrNull { it.code }
        files.filter { it.name != valid?.filename }.forEach { it.delete() }
        return valid
    }

    fun discard(release: Release) {
        if (!Files.isSymbolicLink(dir.toPath())) dir.resolve(release.filename).delete()
    }

    fun receive(release: Release, input: InputStream, verify: (File) -> Unit): File {
        check(!Files.isSymbolicLink(dir.toPath()) && (dir.isDirectory || dir.mkdirs()))
        val target = dir.resolve(release.filename)
        check(!Files.isSymbolicLink(partial.toPath()) && !Files.isSymbolicLink(target.toPath()))
        try {
            partial.outputStream().use { out ->
                release.checkBytes(input) { buffer, count -> out.write(buffer, 0, count) }
                out.fd.sync()
            }
            verify(partial)
            check(partial.renameTo(target))
            return target
        } finally {
            partial.delete()
        }
    }
}
