package dev.alezoex.burya

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.CheckBox
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.isVisible
import dev.alezoex.burya.databinding.UpdateSettingsBinding
import java.io.File
import java.lang.ref.WeakReference
import kotlin.concurrent.thread

/** One serialized update operation per process. All UI state is confined to the main thread. */
internal object Updates {
    private val main = Handler(Looper.getMainLooper())
    private var activity = WeakReference<Activity>(null)
    private var refresh: (() -> Unit)? = null
    private var busy = false
    private var inspected = false
    private var offered: Release? = null
    private var ready = false

    private fun cache(context: Context) = UpdateCache(File(context.cacheDir, "burya-updates"))

    fun attach(screen: Activity, render: () -> Unit) {
        activity = WeakReference(screen)
        refresh = render
        render()
        if (busy) return
        val last = screen.updateSettings().getLong("attempt", 0)
        val connect = if (checkDue(System.currentTimeMillis(), last)) AutoUpdate.APP.connection(screen) else null
        if (!inspected || connect != null) checkForUpdates(screen, manual = false, connect)
    }

    fun detach(screen: Activity) {
        if (activity.get() === screen) {
            activity.clear()
            refresh = null
        }
    }

    fun bindNotice(button: View) {
        button.visibility = if (offered != null) View.VISIBLE else View.GONE
    }

    fun show(screen: Activity) {
        val prefs = screen.updateSettings()
        val installed = UpdateArchive(screen).version
        val panel = UpdateSettingsBinding.inflate(screen.layoutInflater)
        fun bind(box: CheckBox, key: String, default: Boolean) {
            box.isChecked = prefs.getBoolean(key, default)
            box.setOnCheckedChangeListener { _, enabled -> prefs.edit { putBoolean(key, enabled) } }
        }
        panel.bookSettings.isVisible = LibrarySession.hasSource
        bind(panel.bookWifi, AutoUpdate.BOOK.wifiKey, true)
        bind(panel.bookCellular, AutoUpdate.BOOK.cellularKey, false)
        bind(panel.appWifi, AutoUpdate.APP.wifiKey, true)
        bind(panel.appCellular, AutoUpdate.APP.cellularKey, false)
        val builder = AlertDialog.Builder(screen)
            .setTitle(screen.getString(R.string.updates_title, installed))
            .setView(panel.root)
            .setNegativeButton(R.string.done, null)
            .setNeutralButton(R.string.update_check) { _, _ -> checkForUpdates(screen, true, ::openManually) }
        offered?.let { release ->
            builder.setPositiveButton(if (ready) R.string.update_install else R.string.update_download) { _, _ ->
                confirm(screen, release)
            }
        }
        builder.show()
    }

    private fun confirm(screen: Activity, release: Release) {
        val cached = ready
        val message = if (cached) screen.getString(R.string.update_ready, release.code)
            else screen.getString(R.string.update_found, release.code, release.size / 1_048_576.0)
        AlertDialog.Builder(screen).setTitle(R.string.updates)
            .setMessage(message)
            .setNegativeButton(R.string.later, null)
            .setPositiveButton(if (cached) R.string.update_install else R.string.update_download) { _, _ ->
                if (offered == release && ready == cached) transfer(screen, release, cached)
            }.show()
    }

    private fun checkForUpdates(screen: Activity, manual: Boolean, connect: HttpsOpener?) {
        if (busy) {
            if (manual) toast(screen, R.string.update_busy)
            return
        }
        busy = true
        if (manual) toast(screen, R.string.update_checking)
        val app = screen.applicationContext
        val origin = WeakReference(screen)
        thread(name = "BuryaUpdates", priority = Thread.MIN_PRIORITY) {
            val store = cache(app)
            var error = 0
            var local: Release? = null
            var latest: Release? = null
            try {
                val installed = UpdateArchive(app).version
                local = store.clean(installed)
                if (connect != null) {
                    app.updateSettings().edit { putLong("attempt", System.currentTimeMillis()) }
                    val found = UpdateSource.latest(connect)
                    local = store.clean(installed, found)
                    latest = found.takeIf { it.code > installed }
                }
            } catch (_: CatalogUnavailable) {
                error = R.string.update_private
            } catch (_: Exception) {
                error = R.string.update_unavailable
            }
            main.post {
                inspected = true
                busy = false
                ready = local != null
                offered = local ?: latest
                refresh?.invoke()
                val current = activity.get() ?: return@post
                if (!manual || current !== origin.get()) return@post
                val release = offered
                if (error != 0) toast(current, error)
                else if (release == null) toast(current, R.string.update_current)
                else confirm(current, release)
            }
        }
    }

    private fun transfer(screen: Activity, release: Release, cached: Boolean) {
        if (busy) {
            toast(screen, R.string.update_busy)
            return
        }
        busy = true
        toast(screen, if (cached) R.string.update_verifying else R.string.update_downloading)
        val app = screen.applicationContext
        val origin = WeakReference(screen)
        thread(name = "BuryaUpdates", priority = Thread.MIN_PRIORITY) {
            val store = cache(app)
            val file = store.dir.resolve(release.filename)
            val valid = try {
                val archive = UpdateArchive(app)
                if (store.clean(archive.version, release) == release) {
                    file.inputStream().use { release.checkBytes(it) }
                    archive.verify(file, release)
                } else {
                    require(!cached && release.code > archive.version)
                    UpdateSource.download(release, store) { archive.verify(it, release) }
                }
                true
            } catch (_: Exception) {
                store.discard(release)
                false
            }
            main.post {
                busy = false
                ready = valid
                if (!valid) offered = null
                refresh?.invoke()
                val current = activity.get() ?: return@post
                if (!valid) toast(current, R.string.update_invalid)
                else if (current !== origin.get()) return@post
                else if (!cached) confirm(current, release)
                else install(current, file)
            }
        }
    }

    private fun install(screen: Activity, file: File) {
        try {
            if (!screen.packageManager.canRequestPackageInstalls()) {
                screen.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${screen.packageName}".toUri()))
                toast(screen, R.string.update_allow)
                return
            }
            val uri = FileProvider.getUriForFile(screen, "${screen.packageName}.updates", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            screen.startActivity(intent)
        } catch (_: Exception) {
            toast(screen, R.string.update_failed)
        }
    }

    private fun toast(screen: Activity, message: Int) =
        Toast.makeText(screen, message, Toast.LENGTH_LONG).show()
}
