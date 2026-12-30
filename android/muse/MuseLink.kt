package jp.kohaku.roomlink

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import jp.nuits.muse.ble.AndroidBlePairingServer
import jp.nuits.muse.protocol.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Pure native Muse controller (WebView-free). Keeps existing token & BLE pairing storage intact. */
internal class MuseLink(private val a: Main) {
    data class State(
        val token: Boolean,
        val paired: Boolean,
        val pairing: Boolean,
        val ble: Boolean,
        val bleName: String,
        val status: String,
        val connected: Boolean,
        val provider: String,
        val voice: Boolean,
        val directCall: Boolean,
        val remote: Boolean,
        val notify: Boolean,
        val agenda: Boolean,
        val session: Int,
        val callMinutes: Int
    )

    interface Listener {
        fun onStateChanged(state: State)
        fun onCallEvent(event: String, text: String)
        suspend fun onDeviceSkill(name: String, args: JSONObject): JSONObject
    }

    private val ui = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = GadgetStateStore(File(a.noBackupFilesDir, "muse"))
    private val prefs = a.getSharedPreferences("museOptions", Context.MODE_PRIVATE)
    private var pairing: AndroidBlePairingServer? = null
    private var afterPermission = false
    private var destroyed = false
    private var active = false
    private var bleName = ""
    private var status = ""
    private var vm: String? = null
    private var service: GadgetService? = null
    private var connection: Job? = null
    private var request: Job? = null
    private var call: MuseCall? = null
    private val permissions = arrayOf("android.permission.BLUETOOTH_CONNECT", "android.permission.BLUETOOTH_ADVERTISE")

    @Volatile var listener: Listener? = null

    private fun bluetooth() = Build.VERSION.SDK_INT < 31 || permissions.all(a::has)
    private fun paired() = runCatching { store.loadPairing() }.getOrNull()

    fun currentState(): State {
        val isPaired = paired() != null
        val adapter = runCatching {
            if (bluetooth()) a.getSystemService(BluetoothManager::class.java)?.adapter else null
        }.getOrNull()
        val ble = runCatching { adapter?.isEnabled == true && adapter.bluetoothLeAdvertiser != null }.getOrDefault(false)
        return State(
            token = runCatching { store.loadSdkToken() != null }.getOrDefault(false),
            paired = isPaired,
            pairing = pairing != null,
            ble = ble,
            bleName = bleName,
            status = status,
            connected = service?.session != null && vm != null,
            provider = prefs.getString("provider", if (isPaired) "muse" else "local") ?: "local",
            voice = prefs.getBoolean("voice", true),
            directCall = prefs.getBoolean("directCall", false),
            remote = prefs.getBoolean("remote", false),
            notify = prefs.getBoolean("notify", false),
            agenda = prefs.getBoolean("agenda", false),
            session = prefs.getInt("number", 1),
            callMinutes = prefs.getInt("callMinutes", 5).coerceIn(5, 60)
        )
    }

    private fun emit() {
        if (destroyed) return
        val s = currentState()
        ui.post { if (!destroyed) listener?.onStateChanged(s) }
    }

    fun validToken(value: String) = GadgetStateStore.isValidSdkToken(value)

    @Synchronized
    fun saveToken(value: String) {
        require(validToken(value) && paired() == null)
        store.saveSdkToken(value)
        ui.post {
            if (!destroyed && pairing == null && paired() == null) {
                status = "トークンを登録しました"
                emit()
            }
        }
    }

    fun resume() {
        active = true
        if (afterPermission) onPermissionResult()
        connect()
        emit()
    }

    fun pause() {
        active = false
        endPairing()
        stopRequests()
    }

    fun muted() {
        stopRequests()
    }

    fun shutdown() {
        destroyed = true
        endPairing()
        stopRequests()
        disconnect()
        scope.cancel()
        ui.removeCallbacksAndMessages(null)
    }

    fun onPermissionResult() {
        if (!active || !afterPermission) return
        afterPermission = false
        if (bluetooth()) startPairing()
        else { status = "付近のデバイスへのアクセスを許可してください"; emit() }
    }

    fun startPairing(inlineToken: String = ""): String? {
        if (pairing != null || paired() != null) return "すでに登録中または連携済みです"
        val trimmed = inlineToken.trim()
        if (trimmed.isNotEmpty()) {
            if (!validToken(trimmed)) return "SDK トークンの形式を確認してください"
            saveToken(trimmed)
        }
        if (runCatching { store.loadSdkToken() }.getOrNull() == null) {
            status = "SDK トークンを入力してください"
            emit()
            return status
        }
        if (!bluetooth()) {
            afterPermission = true
            a.requestPermissions(permissions, 8)
            return null
        }
        status = "Bluetooth を準備中…"
        lateinit var server: AndroidBlePairingServer
        try {
            server = AndroidBlePairingServer(a, store,
                onStatusUpdate = { text ->
                    ui.post {
                        if (pairing === server) {
                            status = if (text.contains("待機中")) "スマホの Muse で追加してください" else "登録を確認中…"
                            emit()
                        }
                    }
                },
                onPairedSuccess = { ui.post { if (!destroyed) finishPairing() } },
                onClosed = { reason ->
                    ui.post {
                        if (pairing === server) {
                            pairing = null; bleName = ""
                            if (paired() != null) finishPairing()
                            else {
                                status = if (reason.contains("時間")) "受付時間が終了しました" else "登録できませんでした。もう一度お試しください"
                                emit()
                            }
                        }
                    }
                })
            pairing = server
            bleName = server.start(timeoutSeconds = 600).bleName
        } catch (_: Exception) {
            endPairing()
            status = "Bluetooth とペアリングの設定を確認してください"
        }
        emit()
        return null
    }

    fun cancelPairing() {
        endPairing()
        status = "受付を終了しました"
        if (paired() != null) finishPairing()
        emit()
    }

    fun unpair() {
        endPairing()
        stopRequests()
        disconnect()
        store.unpair()
        store.clearSdkToken()
        prefs.edit().clear().putString("provider", "local").apply()
        emit()
    }

    fun reconnect() {
        stopRequests()
        disconnect()
        connect()
    }

    fun newThread() {
        if (request != null || paired() == null) return
        prefs.edit()
            .putString("thread", UUID.randomUUID().toString())
            .putInt("number", prefs.getInt("number", 1) + 1)
            .apply()
        emit()
    }

    fun updateOptions(
        provider: String? = null,
        voice: Boolean? = null,
        directCall: Boolean? = null,
        remote: Boolean? = null,
        notify: Boolean? = null,
        agenda: Boolean? = null,
        callMinutes: Int? = null
    ) {
        val edit = prefs.edit()
        if (provider != null && provider in listOf("muse", "openai", "local")) edit.putString("provider", provider)
        if (voice != null) edit.putBoolean("voice", voice)
        if (directCall != null) edit.putBoolean("directCall", directCall)
        if (remote != null) edit.putBoolean("remote", remote)
        if (notify != null) edit.putBoolean("notify", notify)
        if (agenda != null) edit.putBoolean("agenda", agenda)
        if (callMinutes != null) edit.putInt("callMinutes", callMinutes.coerceIn(5, 60))
        edit.apply()
        emit()
    }

    private fun finishPairing() {
        val owner = paired()?.pairingId ?: return
        if (prefs.getString("owner", null) != owner) {
            prefs.edit()
                .putString("owner", owner)
                .putString("provider", "muse")
                .putBoolean("voice", true)
                .putString("thread", UUID.randomUUID().toString())
                .putInt("number", 1)
                .putBoolean("remote", false)
                .putBoolean("notify", false)
                .putBoolean("agenda", false)
                .apply()
        }
        if (active) connect()
        emit()
    }

    private fun endPairing() {
        val old = pairing
        pairing = null
        bleName = ""
        old?.stop()
    }

    private fun disconnect() {
        val old = service
        service = null
        vm = null
        old?.stop()
        status = ""
    }

    private fun connect() {
        if (destroyed || service != null || pairing != null) return
        val account = paired() ?: return
        if (prefs.getString("owner", null) != account.pairingId) {
            finishPairing()
            return
        }
        val before = connection
        val device = DeviceDescription("", "Kohaku Link", "2.0.0-native", modelName = "Echo Show 5", guide = KohakuSkills.guide)
        lateinit var current: GadgetService
        current = GadgetService(store, device,
            commands = { KohakuSkills.list { name, args -> invokeSkill(current, name, args) } },
            onEvent = { event ->
                ui.post {
                    if (service === current && !destroyed) {
                        when (event) {
                            is ServiceEvent.Registered -> { vm = event.vmId; status = "接続しました" }
                            is ServiceEvent.Connecting -> { vm = null; status = "接続中…" }
                            is ServiceEvent.TokenRefused, ServiceEvent.Unpaired -> {
                                vm = null; status = "登録を確認してください"; stopRequests(); current.stop()
                            }
                            is ServiceEvent.Disconnected, is ServiceEvent.Waiting -> {
                                vm = null; status = "再接続を待っています"; stopRequests()
                            }
                            is ServiceEvent.SdkTokenChanged -> status = "トークンが変わりました。登録を確認してください"
                            is ServiceEvent.CommandsOmitted -> status = "一部の端末操作を登録できませんでした"
                        }
                        emit()
                    }
                }
            })
        service = current
        status = "接続中…"
        connection = scope.launch {
            before?.join()
            try { current.run() }
            catch (e: Exception) {
                if (e !is CancellationException) Log.w("KohakuMuse", "Link ended: " + e.javaClass.simpleName)
            } finally {
                ui.post {
                    if (service === current) {
                        service = null; vm = null; stopRequests()
                        status = if (paired() != null) "接続できませんでした" else "登録を確認してください"
                        emit()
                    }
                }
            }
        }
        emit()
    }

    private suspend fun invokeSkill(owner: GadgetService, name: String, args: JSONObject): JSONObject {
        val allowed = service === owner && owner.session != null && active && !destroyed &&
            KohakuSkills.allowed(
                name,
                request?.isActive == true,
                prefs.getBoolean("remote", false),
                prefs.getBoolean("notify", false),
                prefs.getBoolean("agenda", false)
            )
        if (!allowed) throw CommandFailure("permission_required", "Open Kohaku and enable this control")
        val target = listener ?: throw CommandFailure("busy", "Display busy")
        return withTimeoutOrNull(8500) { target.onDeviceSkill(name, args) }
            ?: throw CommandFailure("busy", "Display busy")
    }

    fun isBusy(): Boolean = request?.isActive == true
    fun isInCall(): Boolean = call != null

    fun stopRequests() {
        call?.end()
        call = null
        request?.cancel()
        request = null
    }

    fun playedCallSpeech() {
        call?.played()
    }

    fun interruptCall() {
        call?.interrupt()
    }

    fun ask(verb: String, text: String = "", mediaBase64: String = "", callback: (reply: String, error: String) -> Unit) {
        val session = service?.session
        val account = paired()
        val thread = prefs.getString("thread", null)
        if (session == null || account == null || vm == null || thread == null) {
            ui.post { callback("", "Muse に接続できていません。スマホの Muse と通信状態を確認してください") }
            return
        }
        if (request?.isActive == true) {
            ui.post { callback("", "前の依頼を処理中です") }
            return
        }
        request = scope.launch {
            var answer = ""
            var problem = ""
            try {
                val message = KohakuSkills.message(verb, text.take(1800), mediaBase64)
                val result = session.sendAndWait(message, sessionId = thread, timeoutMs = 90000)
                problem = KohakuSkills.failure(result)
                if (problem.isEmpty()) answer = result.reply.orEmpty().take(12000)
            } catch (_: CancellationException) {
                problem = "処理を中止しました"
            } catch (e: Exception) {
                Log.w("KohakuMuse", "Request ended: " + e.javaClass.simpleName)
                problem = "Muse との通信が途切れました。履歴を確認してください"
            } finally {
                val aOut = answer
                val pOut = problem
                ui.post {
                    request = null
                    callback(aOut, pOut)
                }
            }
        }
    }

    fun startCall(minutes: Int = currentState().callMinutes, onEnded: (error: String) -> Unit) {
        val session = service?.session
        val target = vm
        val account = paired()
        val thread = prefs.getString("thread", null)
        if (session == null || account == null || target == null || thread == null) {
            ui.post { onEnded("Muse に接続できていません。スマホの Muse と通信状態を確認してください") }
            return
        }
        if (request?.isActive == true) {
            ui.post { onEnded("前の依頼を処理中です") }
            return
        }
        if (WakeService.muted(a) || !a.has(Manifest.permission.RECORD_AUDIO)) {
            ui.post { onEnded("マイクを確認してください") }
            return
        }
        val live = MuseCall(scope) { ev ->
            val what = ev.optString("event")
            val txt = ev.optString("text")
            ui.post { if (call != null) listener?.onCallEvent(what, txt) }
        }
        call = live
        request = scope.launch {
            var problem = ""
            try {
                if (!session.openSideChat(thread).exists) {
                    session.sendChat("こはく専用の音声通話を始めます。次の発話を待ってください。", sessionId = thread)
                }
                live.run(store, target, account.nodeId, thread, minutes.coerceIn(1, 60))
            } catch (_: CancellationException) {
                problem = ""
            } catch (e: Exception) {
                Log.w("KohakuMuse", "Call ended: " + e.javaClass.simpleName)
                problem = "通話できませんでした。接続とマイクを確認してください"
            } catch (_: LinkageError) {
                problem = "この端末では通話機能を読み込めませんでした"
            } finally {
                val err = problem
                ui.post {
                    call = null
                    request = null
                    onEnded(err)
                }
            }
        }
    }
}
