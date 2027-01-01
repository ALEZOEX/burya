package dev.alezoex.burya

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import java.io.File

class UpdateProvider : FileProvider()

@Suppress("DEPRECATION")
internal class UpdateArchive(context: Context) {
    private val pm = context.packageManager
    private val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                        else PackageManager.GET_SIGNATURES
    private val installed = pm.getPackageInfo(context.packageName, flags)
    val version = PackageInfoCompat.getLongVersionCode(installed)

    private fun signer(info: PackageInfo) = requireNotNull(
        if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners?.singleOrNull()
        else info.signatures?.singleOrNull()
    )

    fun verify(file: File, release: Release) {
        val candidate = requireNotNull(pm.getPackageArchiveInfo(file.path, flags))
        require(candidate.packageName == installed.packageName)
        require(candidate.splitNames.isNullOrEmpty())
        require(PackageInfoCompat.getLongVersionCode(candidate) == release.code.toLong())
        require(release.code > version && signer(candidate) == signer(installed))
        val app = requireNotNull(candidate.applicationInfo)
        require(app.minSdkVersion <= Build.VERSION.SDK_INT)
        require(app.flags and ApplicationInfo.FLAG_TEST_ONLY == 0)
        // A release build must never be replaced by a debuggable build.
        require((app.flags xor requireNotNull(installed.applicationInfo).flags) and
            ApplicationInfo.FLAG_DEBUGGABLE == 0)
    }
}
