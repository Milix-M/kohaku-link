package jp.kohaku.roomlink

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.DatagramSocket
import java.net.NetworkInterface
import org.json.JSONObject

/** The setup page is served over HTTP. Keep the full saved MAC on the Echo. */
internal data class PcRegistration(val target: PcTarget?, val allowMuse: Boolean) {
    fun snapshot() = JSONObject()
        .put("suffix", target?.mac?.takeLast(5).orEmpty())
        .put("ip", target?.address?.hostAddress.orEmpty())
        .put("tcp", target?.port?.takeIf { it != 0 }?.toString().orEmpty())
        .put("allow", target != null && allowMuse)

    fun propose(value: JSONObject): PcRegistration {
        if (value.length() == 1 && value.opt("remove") == true) {
            require(target != null)
            return PcRegistration(null, false)
        }
        require(value.length() == 4 && value.get("allow") is Boolean)
        fun field(key: String) = (value.get(key) as String).trim()
        val mac = field("mac").ifEmpty { requireNotNull(target).mac }
        return PcRegistration(PcTarget(mac, field("ip"), field("tcp")), value.getBoolean("allow"))
    }

    fun summary(): String {
        val pc = target ?: return "PCの登録を解除（Museの操作許可もオフ）"
        return buildString {
            append("PCの起動　").append(pc.mac)
            append("\n状態確認　").append(pc.address?.hostAddress ?: "使用しない")
            if (pc.port != 0) append("（TCP ").append(pc.port).append("）")
            append("\nMuseからPC操作を許可　").append(if (allowMuse) "オン" else "オフ")
        }
    }
}

internal class PcControl(context: Context) {
    private val prefs = context.getSharedPreferences("pcTarget", Context.MODE_PRIVATE)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    val allowed get() = prefs.getBoolean("allowMuse", false)

    fun revoke() = prefs.edit().putBoolean("allowMuse", false).apply()

    fun registration() = PcRegistration(load(), allowed)

    fun save(registration: PcRegistration) {
        val (pc, allow) = registration
        val edit = prefs.edit().clear()
        if (pc != null) {
            edit.putString("mac", pc.mac).putString("ip", pc.address?.hostAddress.orEmpty())
                .putString("tcp", if (pc.port == 0) "" else pc.port.toString())
                .putBoolean("allowMuse", allow)
        }
        edit.apply()
    }

    fun load(fromMuse: Boolean = false): PcTarget? {
        val values = prefs.all
        if (fromMuse && values["allowMuse"] != true) return null
        val mac = values["mac"] as? String ?: return null
        val ip = values["ip"] as? String ?: return null
        val tcp = values["tcp"] as? String ?: return null
        return try { PcTarget(mac, ip, tcp) } catch (_: IllegalArgumentException) { null }
    }

    enum class Result(val message: String) {
        SENT("起動信号を送りました。起動は未確認です"),
        RESPONDED("登録したIPアドレスから応答がありました"),
        UNKNOWN("応答がありません。電源の状態は不明です"),
        NO_LAN("PCと同じLANに接続し、IPv4アドレスを確認してください"),
        FAILED("起動信号を送信できませんでした"),
        NO_ADDRESS("状態確認にはスマホ設定でPCのIPv4アドレスを登録してください"),
        DISABLED("PCの登録とMuseの操作許可を確認してください");

        fun json() = JSONObject().put("result", name).put("message", message)
    }

    /** Called only on an IO worker. No automatic retry, including after network changes. */
    fun run(pc: PcTarget, wake: Boolean): Result {
        if (!wake && pc.address == null) return Result.NO_ADDRESS
        val cm = connectivity ?: return Result.NO_LAN
        try {
            val network = cm.activeNetwork ?: return Result.NO_LAN
            val caps = cm.getNetworkCapabilities(network) ?: return Result.NO_LAN
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                  caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return Result.NO_LAN
            val link = cm.getLinkProperties(network) ?: return Result.NO_LAN
            val broadcast = link.linkAddresses.firstNotNullOfOrNull {
                pc.broadcastFor(it.address, it.prefixLength)
            } ?: return Result.NO_LAN
            if (wake) {
                DatagramSocket().use {
                    network.bindSocket(it)
                    pc.wake(it, broadcast)
                }
                return Result.SENT
            }
            if (pc.port != 0) {
                network.socketFactory.createSocket().use { pc.checkTcp(it) }
                return Result.RESPONDED
            }
            val iface = NetworkInterface.getByName(link.interfaceName ?: return Result.NO_LAN)
                ?: return Result.NO_LAN
            return if (pc.address.isReachable(iface, 1, PcTarget.PROBE_TIMEOUT_MS))
                Result.RESPONDED else Result.UNKNOWN
        } catch (_: IOException) {
            return if (wake) Result.FAILED else Result.UNKNOWN
        } catch (_: SecurityException) {
            return Result.NO_LAN
        }
    }
}
