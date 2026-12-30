package jp.kohaku.roomlink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.lang.ref.WeakReference
import org.json.JSONObject

/** Explicit, DUMP-protected broadcasts only. The exported launcher accepts no admin extras. */
class AdminReceiver : BroadcastReceiver() {
    companion object {
        internal var host = WeakReference<NativeApp>(null)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val app = host.get()
        val prefix = context.packageName + ".ACTION_"
        val action = intent.action.orEmpty()
        val result = try {
            when {
                !action.startsWith(prefix) -> JSONObject().put("error", "unknown_action")
                app == null -> JSONObject().put("error", "open_app_first")
                else -> app.admin(action.removePrefix(prefix), intent)
            }
        } catch (_: Exception) { JSONObject().put("error", "invalid_request") }
        val ok = !result.has("error")
        if (isOrderedBroadcast) setResult(if (ok) 0 else 1, result.put("ok", ok).toString(), null)
    }
}

// Keep the remote response free of IP addresses, account identifiers, text and media metadata.
internal fun deviceStatus(a: Main): JSONObject {
    val cm = a.getSystemService(ConnectivityManager::class.java)
    val net = cm?.getNetworkCapabilities(cm.activeNetwork)
    val rt = Runtime.getRuntime()
    val display = android.util.DisplayMetrics()
    @Suppress("DEPRECATION")
    a.windowManager.defaultDisplay.getRealMetrics(display)
    val mb = 1024L * 1024L
    return a.echo.status().apply {
        put("ram_available_mb", optLong("free"))
        put("ram_total_mb", optLong("total"))
        put("model", Build.MODEL)
        put("android", Build.VERSION.RELEASE)
        put("api", Build.VERSION.SDK_INT)
        put("width_px", display.widthPixels)
        put("height_px", display.heightPixels)
        put("foreground", a.foreground)
        put("kiosk", a.isKioskMode())
        put("default_home", a.isDefaultHome())
        put("storage_free_mb", a.filesDir.usableSpace / mb)
        put("storage_total_mb", a.filesDir.totalSpace / mb)
        put("heap_used_mb", (rt.totalMemory() - rt.freeMemory()) / mb)
        put("heap_limit_mb", rt.maxMemory() / mb)
        put("network_validated", net?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
        put("transport", when {
            net == null -> "offline"
            net.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            net.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            net.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            net.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        })
        put("mic_permission", a.has(android.Manifest.permission.RECORD_AUDIO))
        put("mic_muted", WakeService.muted(a))
        put("camera_permission", a.has(android.Manifest.permission.CAMERA))
    }
}
