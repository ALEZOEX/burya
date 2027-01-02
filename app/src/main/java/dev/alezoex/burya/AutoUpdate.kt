package dev.alezoex.burya

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal typealias HttpsOpener = (URL) -> HttpsURLConnection

internal fun openManually(url: URL) = url.openConnection() as HttpsURLConnection

internal fun Context.updateSettings() = getSharedPreferences("updates", Context.MODE_PRIVATE)

internal enum class AutoUpdate(val wifiKey: String, val cellularKey: String) {
    BOOK("book_wifi", "book_cellular"),
    // Preserve a reader's previous choice to disable automatic app checks.
    APP("automatic", "app_cellular");

    fun allows(wifi: Boolean, cellular: Boolean, enabled: (String, Boolean) -> Boolean): Boolean {
        // A VPN can advertise multiple underlying transports. Require permission for each.
        return (wifi || cellular) && (!wifi || enabled(wifiKey, true)) &&
            (!cellular || enabled(cellularKey, false))
    }

    /** Skip the check entirely when blocked. Never let a redirect pick a disallowed network. */
    fun connection(context: Context): HttpsOpener? {
        val app = context.applicationContext
        val prefs = app.updateSettings()
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return null

        fun permittedNetwork() = manager.activeNetwork?.takeIf { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@takeIf false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                allows(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR), prefs::getBoolean)
        }

        // Keep one Network instance per check so consecutive files can reuse connections.
        var network = permittedNetwork() ?: return null
        return { url ->
            val active = permittedNetwork() ?: throw IOException("Сеть для автообновления недоступна")
            if (active != network) network = active
            network.openConnection(url) as HttpsURLConnection
        }
    }
}
