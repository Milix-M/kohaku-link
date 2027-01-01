package jp.kohaku.roomlink

import android.Manifest
import jp.nuits.muse.audio.*
import jp.nuits.muse.rtc.VideoH264Sink
import org.json.JSONArray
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

internal fun confirmsSideChat(id: String?, result: ChatResult): Boolean =
    !id.isNullOrBlank() && result.sent == ChatSendState.ACKNOWLEDGED &&
        result.receipt?.let { it.isThread && it.sessionId == id } == true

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
        val unreachable: Boolean,
        val voice: Boolean,
        val directCall: Boolean,
        val remote: Boolean,
        val notify: Boolean,
        val chatName: String,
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
    val pc = PcControl(a)
    private var pairing: AndroidBlePairingServer? = null
    private var afterPermission = false
    private var destroyed = false
    @Volatile private var active = false
    private var bleName = ""
    private var status = ""
    private var vm: String? = null
    @Volatile private var service: GadgetService? = null
    private var connection: Job? = null
    private var backingOff = false
    private var unreachable = false
    @Volatile private var request: Job? = null
    @Volatile private var widgetRequest: Job? = null
    private data class WaitingCall(val audio: MuseCall, val owner: String, val vm: String?, val thread: String?)
    private var waiting: WaitingCall? = null
    private var call: MuseCall? = null
    private var callChat: String? = null
    private var creatingChat = false
    private val standby = CallStandby(store, scope)
    private var retryEnd: Job? = null
    @Volatile private var ending: Job? = null
    private var lastCallStart = 0L
    private var lastReadyMs = -1L
    private var registeredAt = 0L
    private var disconnects = 0
    private var lastFailure = ""
    private var isVideo = false
    private var completedRetries = 0
    private var lastEndAck = 0L
    private val sound = AndroidSoundPlayer()
    val soundPlaying get() = sound.state == SoundPlayer.State.BUSY
    fun stopSound() = sound.interrupt()
    private fun soundFor(owner: GadgetService, link: LinkSession) = object : SoundPlayer by sound {
        private fun checkAccess() {
            if (!active || widgetRequest != null || service !== owner || owner.session !== link ||
                !KohakuSkills.allowed("sound.play", isBusy(), prefs.getBoolean("remote", false), false))
                throw CommandFailure("permission_required", "Enable remote control or open a conversation")
            if (WakeService.muted(a)) throw CommandFailure("muted", "Muted")
        }
        override val state: SoundPlayer.State get() {
            checkAccess()
            return sound.state
        }
        override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int {
            checkAccess()
            return sound.play(mp3, limitMs) { checkAccess(); beforeStart() }
        }
    }
    private val permissions = arrayOf("android.permission.BLUETOOTH_CONNECT", "android.permission.BLUETOOTH_ADVERTISE")

    @Volatile var listener: Listener? = null

    private fun bluetooth() = Build.VERSION.SDK_INT < 31 || permissions.all(a::has)
    private fun paired() = runCatching { store.loadPairing() }.getOrNull()

    // Call activation needs neither a Bluetooth probe nor a second token read.
    val isConnected get() = service?.session != null && vm != null
    val canRefreshWidget get() = active && !destroyed && isConnected && request == null &&
        waiting == null && call == null && !creatingChat && pairing == null && !endingCall() && !soundPlaying
    val directCall get() = prefs.getBoolean("directCall", true)
    val callMinutes get() = prefs.getInt("callMinutes", 5).coerceIn(1, 60)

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
            connected = isConnected,
            unreachable = unreachable,
            voice = prefs.getBoolean("voice", true),
            directCall = directCall,
            remote = prefs.getBoolean("remote", false),
            notify = prefs.getBoolean("notify", false),
            chatName = selectedChat(),
            callMinutes = callMinutes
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

    fun character() = prefs.getString("character", "").orEmpty()
    fun endingCall() = WakeService.blocked(a)
    private fun pending() = PendingEnd.decode(prefs.getString("pendingEnd", null))
    fun needsConfirmation() = pending()?.let {
        it.exhausted(System.currentTimeMillis()) || it.owner != prefs.getString("owner", null) || (vm != null && it.vm != vm)
    } == true

    // Only the SDK's failed end POST is persisted. No admission or microphone action is retried.
    private fun saveEnd(owner: String, target: String, id: String, bytes: ByteArray) {
        val body = bytes.decodeToString()
        if (JSONObject(body).optString("call_id") != id || paired()?.pairingId != owner) return
        val item = PendingEnd(owner, target, body, System.currentTimeMillis())
        prefs.edit().putString("pendingEnd", item.encode()).commit()
        ui.post { maintain(); emit() }
    }

    fun confirmEnded() {
        if (!needsConfirmation()) return
        retryEnd?.cancel()
        prefs.edit().remove("pendingEnd").apply()
        maintain()
        emit()
    }

    private fun maintain() {
        WakeService.refreshState()
        if (destroyed) return
        val owner = prefs.getString("owner", null) ?: return
        val target = vm ?: return
        val link = service?.session ?: return
        if (ending != null || call != null) return
        val saved = pending()
        if (saved == null) {
            if (active && a.has(Manifest.permission.RECORD_AUDIO) && !WakeService.muted(a)) standby.prepare(owner, target)
            return
        }
        standby.stop()
        if (!saved.matches(owner, target) || retryEnd?.isActive == true) return
        retryEnd = scope.launch(Dispatchers.Main.immediate) {
            var item: PendingEnd = saved
            while (isActive && vm == target && service?.session === link && !item.exhausted(System.currentTimeMillis())) {
                delay(item.delayMs())
                if (item.exhausted(System.currentTimeMillis()) || vm != target || service?.session !== link || !link.isReadyAndOpen ||
                    prefs.getString("owner", null) != owner || pending() != item) break
                val result = try {
                    withContext(Dispatchers.IO) { link.sendEndCall(item.body.encodeToByteArray(), 8000L) }
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    EndCallResult.UNCONFIRMED
                } catch (_: Exception) { EndCallResult.UNCONFIRMED }
                if (pending() != item || prefs.getString("owner", null) != owner) break
                if (result == EndCallResult.ACKNOWLEDGED) {
                    prefs.edit().remove("pendingEnd").apply()
                    completedRetries = item.tries + 1
                    lastEndAck = android.os.SystemClock.elapsedRealtime()
                    Log.i("KohakuMuse", "End acknowledged after retry")
                    break
                }
                item = item.copy(tries = item.tries + 1, rejected = result == EndCallResult.REJECTED)
                prefs.edit().putString("pendingEnd", item.encode()).apply()
            }
            emit()
            if (pending() == null) maintain()
        }
    }

    fun diagnostics(): JSONObject {
        val now = android.os.SystemClock.elapsedRealtime()
        val end = pending()
        return JSONObject().put("sdk_version", "0.5.0")
            .put("remote_enabled", prefs.getBoolean("remote", false))
            .put("notifications_enabled", prefs.getBoolean("notify", false))
            .put("direct_call", prefs.getBoolean("directCall", true))
            .put("paired", paired() != null).put("control_connected", service?.session != null && vm != null)
            .put("connected_seconds", if (vm == null) 0 else (now - registeredAt) / 1000)
            .put("disconnects", disconnects).put("retry_waiting", backingOff)
            .put("prewarm", standby.status()).put("prewarm_failures", standby.failures)
            .put("last_call_warm", standby.lastWarm).put("last_ready_ms", lastReadyMs)
            .put("last_call_error", lastFailure)
            .put("call", when { endingCall() -> "ending"; waiting != null -> "connecting"; call == null -> "idle"; isVideo -> "video"; else -> "voice" })
            .put("last_end_retry_count", completedRetries)
            .put("last_end_retry_ack_age_seconds", if (lastEndAck == 0L) -1L else (now - lastEndAck)/1000)
            .put("end_age_seconds", end?.let { ((System.currentTimeMillis() - it.created)/1000).coerceAtLeast(0) } ?: 0)
            .put("end_retry_active", retryEnd?.isActive == true).put("end_rejected", end?.rejected == true)
            .put("pending_end", end != null).put("end_attempts", end?.tries ?: 0)
            .put("end_confirmation_needed", needsConfirmation()).put("side_chat", prefs.contains("sideThread"))
            .put("sound_playing", soundPlaying)
    }

    fun resume() {
        active = true
        if (afterPermission) onPermissionResult()
        ensureConnected()
        maintain()
        emit()
    }

    fun pause() {
        active = false
        standby.stop()
        endPairing()
        stopRequests()
    }

    fun muted() {
        standby.stop()
        stopRequests()
    }

    fun shutdown() {
        destroyed = true
        sound.close()
        endPairing()
        stopRequests()
        disconnect()
        scope.cancel()
        if (ending == null) ui.removeCallbacksAndMessages(null)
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
        emit()
        lateinit var server: AndroidBlePairingServer
        try {
            server = AndroidBlePairingServer(a, store,
                onStatusUpdate = { text ->
                    ui.post {
                        if (pairing === server) {
                            val low = text.lowercase()
                            status = when {
                                text.contains("待機") || low.contains("wait") || low.contains("advertis") || low.contains("ready") ->
                                    "Bluetooth 待機中 — スマホの Muse アプリで追加してください"
                                text.contains("接続") || text.contains("確認") || low.contains("connect") || low.contains("pair") || low.contains("exchang") ->
                                    "スマホと接続中… ペアリングを確認しています"
                                else -> "Bluetooth 待機中 — スマホの Muse アプリで追加してください"
                            }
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
                                status = if (reason.contains("時間") || reason.lowercase().contains("timeout")) {
                                    "受付時間（10分）が終了しました。もう一度お試しください"
                                } else {
                                    "登録できませんでした。もう一度お試しください"
                                }
                                emit()
                            }
                        }
                    }
                })
            pairing = server
            bleName = server.start(timeoutSeconds = 600).bleName
            status = "Bluetooth 待機中 — スマホの Muse アプリで追加してください"
        } catch (_: Exception) {
            endPairing()
            status = "Bluetooth を開始できません。端末の Bluetooth がオンか確認してください"
        }
        emit()
        return null
    }

    fun clearToken() {
        if (paired() != null) return
        endPairing()
        store.clearSdkToken()
        status = "トークンを消去しました"
        emit()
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
        unreachable = false
        store.unpair()
        pc.revoke()
        store.clearSdkToken()
        prefs.edit().clear().apply()
        WakeService.prefs(a).edit().remove("wakeReading").apply()
        MultiWake.refresh(a)
        emit()
    }

    fun prepareCall() {
        ensureConnected()
        maintain()
    }

    fun reconnect() {
        if (call != null) return
        request?.cancel()
        disconnect()
        connect()
    }

    fun retryIfWaiting(): Boolean {
        if (!active || destroyed || !backingOff || service?.session != null || call != null) return false
        disconnect()
        connect()
        return true
    }

    fun ensureConnected(): Boolean {
        if (retryIfWaiting()) return true
        if (active) connect()
        return false
    }

    private fun chats() = ChatBook(prefs.getString("chatBook", null),
        prefs.getString("sideThread", null), prefs.getInt("number", 1))
    fun chatNames() = chats().names()
    fun threadFor(name: String) = chats().id(name).orEmpty()
    fun selectedChat() = chats().label(prefs.getString("sideThread", null))
    fun newName(value: String) = chats().run { validate(value.ifBlank { proposed() }) }
    private fun select(book: ChatBook, name: String) {
        prefs.edit().putString("chatBook", book.encode()).putString("sideThread", book.id(name))
            .remove("thread").apply()
        emit()
    }
    fun selectChat(name: String) {
        if (paired() == null || creatingChat) throw CommandFailure("busy", "いまは切り替えできません")
        select(chats(), name)
    }
    private fun destinations() = JSONObject().put("names", JSONArray(chatNames()))
        .put("current_call", callChat ?: JSONObject.NULL).put("next", selectedChat())

    private suspend fun createChat(owner: GadgetService, name: String, target: Listener): JSONObject {
        val link = owner.session ?: throw CommandFailure("offline", "Disconnected")
        if (creatingChat || (request != null && call == null))
            throw CommandFailure("busy", "Chat creation already in progress")
        val label = chats().validate(name)
        creatingChat = true
        try {
            val approved = withTimeoutOrNull(30000) {
                target.onDeviceSkill("chat.confirm", JSONObject().put("name", label)).optBoolean("approved")
            } == true
            if (!approved || !active || owner !== service || link !== owner.session ||
                !KohakuSkills.allowed("chat.create", isBusy(), prefs.getBoolean("remote", false), false))
                throw CommandFailure("cancelled", "Creation not confirmed")
            val id = UUID.randomUUID().toString()
            val receipt = withContext(Dispatchers.IO) { withTimeout(15000) { link.sendChat(ChatBook.INTRO, id) } }
            if (!receipt.isThread || receipt.sessionId != id || service !== owner || link !== owner.session)
                throw CommandFailure("not_confirmed", "Chat not confirmed")
            select(chats().apply { add(label, id) }, label)
            return destinations()
        } finally {
            creatingChat = false
        }
    }

    fun updateOptions(
        voice: Boolean? = null,
        directCall: Boolean? = null,
        remote: Boolean? = null,
        notify: Boolean? = null,
        callMinutes: Int? = null
    ) {
        val edit = prefs.edit()
        if (voice != null) edit.putBoolean("voice", voice)
        if (directCall != null) edit.putBoolean("directCall", directCall)
        if (remote == false) stopSound()
        if (remote != null) edit.putBoolean("remote", remote)
        if (notify != null) edit.putBoolean("notify", notify)
        if (callMinutes != null) edit.putInt("callMinutes", callMinutes.coerceIn(1, 60))
        edit.apply()
        emit()
    }

    private fun finishPairing() {
        val owner = paired()?.pairingId ?: return
        endPairing()
        if (prefs.getString("owner", null) != owner) {
            pc.revoke()
            WakeService.prefs(a).edit().remove("wakeReading").apply()
            prefs.edit()
                .putString("owner", owner)
                .putBoolean("voice", true)
                .putBoolean("directCall", true)
                .remove("thread").remove("sideThread").remove("chatBook")
                .remove("character").remove("pendingEnd").remove("homeCards").remove("homeAuto")
                .putInt("number", 1)
                .putBoolean("remote", false)
                .putBoolean("notify", false)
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

    private fun resetTransport() {
        standby.stop()
        retryEnd?.cancel()
        retryEnd = null
    }

    private fun disconnect() {
        resetTransport()
        stopSound()
        backingOff = false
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
            commands = {
                KohakuSkills.list { name, args -> invokeSkill(current, name, args) } +
                    soundPlayCommand(soundFor(current, this))
            },
            onEvent = { event ->
                ui.post {
                    if (service === current && !destroyed) {
                        if (event is ServiceEvent.Connecting || event is ServiceEvent.Registered)
                            backingOff = false
                        when (event) {
                            is ServiceEvent.Registered -> {
                                unreachable = false
                                if (vm != event.vmId) {
                                    resetTransport()
                                    registeredAt = android.os.SystemClock.elapsedRealtime()
                                }
                                vm = event.vmId
                                event.museName?.trim()?.takeIf { it.isNotBlank() }?.let {
                                    prefs.edit().putString("character", it.take(48)).apply()
                                    MultiWake.refresh(a)
                                }
                                maintain()
                                status = "接続しました"
                                Log.i("KohakuMuse", "Control connected")
                            }
                            is ServiceEvent.Connecting -> { resetTransport(); vm = null; status = "接続中…" }
                            is ServiceEvent.TokenRefused, ServiceEvent.Unpaired -> {
                                unreachable = false
                                vm = null; status = "登録を確認してください"; lostAccess(); current.stop()
                            }
                            is ServiceEvent.Disconnected, is ServiceEvent.Waiting -> {
                                when (event) {
                                    is ServiceEvent.Waiting -> Log.i("KohakuMuse", "Control retry in ${event.delayMs} ms")
                                    is ServiceEvent.Disconnected -> {
                                        disconnects++
                                        resetTransport()
                                        unreachable = event.outcome == LinkOutcome.UNREACHABLE
                                        Log.i("KohakuMuse", "Control link: ${event.outcome}")
                                    }
                                }
                                backingOff = event is ServiceEvent.Waiting
                                vm = null
                                status = if (unreachable) "Muse サーバーに接続できません。再試行中です"
                                    else "再接続を待っています"
                                // Voice has its own transport. Do not cancel it on a control-link drop.
                                if (call == null) request?.cancel()
                            }
                            is ServiceEvent.SdkTokenChanged -> status = "トークンが変わりました。登録を確認してください"
                            is ServiceEvent.CommandsOmitted -> {
                                status = "一部の端末操作を登録できませんでした"
                                Log.w("KohakuMuse", "Some device commands were omitted")
                            }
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
                        resetTransport()
                        service = null; vm = null; backingOff = false
                        if (paired() == null) lostAccess() else if (call == null) request?.cancel()
                        status = if (paired() != null) "接続できませんでした" else "登録を確認してください"
                        emit()
                    }
                }
            }
        }
        emit()
    }

    private suspend fun invokeSkill(owner: GadgetService, name: String, args: JSONObject): JSONObject = withContext(Dispatchers.Main.immediate) {
        // A widget refresh never authorizes a command, even when remote control is enabled.
        if (widgetRequest != null) throw CommandFailure("busy", "Widget refresh is read-only")
        val diagnostics = (name == "health" || name == "status") && prefs.getBoolean("remote", false)
        val allowed = service === owner && owner.session != null && (active || diagnostics) && !destroyed &&
            KohakuSkills.allowed(
                name,
                request?.isActive == true,
                prefs.getBoolean("remote", false),
                prefs.getBoolean("notify", false),
                pc.allowed
            )
        if (!allowed) throw CommandFailure("permission_required", "Open Kohaku and enable this control")
        val target = listener ?: throw CommandFailure("busy", "Display busy")
        when (name) {
            "chat.list" -> return@withContext destinations()
            "chat.switch" -> {
                selectChat(args.getString("name").trim())
                return@withContext destinations()
            }
            "chat.create" -> return@withContext createChat(owner, args.getString("name"), target)
        }
        withTimeoutOrNull(8500) {
            if (name != "wol" && name != "device_status") return@withTimeoutOrNull target.onDeviceSkill(name, args)
            if (args.length() != 0) throw CommandFailure("invalid_arguments", "No arguments allowed")
            withContext(Dispatchers.IO) pcAction@{
                val desktop = pc.load(fromMuse = true) ?: return@pcAction PcControl.Result.DISABLED.json()
                pc.run(desktop, wake = name == "wol").json()
            }
        } ?: throw CommandFailure("busy", "Display busy")
    }

    fun isBusy(): Boolean = request?.isActive == true
    fun isInCall(): Boolean = call != null

    private fun lostAccess() {
        if (call != null || waiting != null) stopRequests() else request?.cancel()
    }

    fun stopRequests() {
        stopSound()
        waiting?.audio?.end()
        waiting = null
        val current = request
        if (call != null && current != null) {
            WakeService.finishing = true
            ending = current
            current.invokeOnCompletion {
                if (ending === current) {
                    ui.post {
                        if (ending !== current) return@post
                        WakeService.finishing = false
                        ending = null
                        maintain()
                        emit()
                    }
                }
            }
        }
        call?.end()
        callChat = null
        call = null
        request?.cancel()
        request = null
        widgetRequest = null
    }

    fun cancelWidgetRequest() {
        val job = widgetRequest ?: return
        if (request === job) {
            request = null
            job.cancel()
        }
        widgetRequest = null
    }

    fun maskReadyCue() = call?.armReadyCue() == true

    fun playedCallSpeech() {
        call?.played()
    }

    fun interruptCall() {
        call?.interrupt()
    }

    fun ask(verb: String, text: String = "", mediaBase64: String = "", newConversation: Boolean = false, chatLabel: String = "", widget: Boolean = false, callback: (reply: String, error: String) -> Unit) {
        val session = service?.session
        val account = paired()
        val name = if (newConversation) try { newName(chatLabel) } catch (e: CommandFailure) {
            callback("", e.message)
            return
        } else ""
        val thread = if (newConversation) UUID.randomUUID().toString() else prefs.getString("sideThread", null)
        if (session == null || account == null || vm == null) {
            callback("", "Muse に接続できていません。スマホの Muse と通信状態を確認してください")
            return
        }
        if (request != null || creatingChat) {
            callback("", "前の依頼を処理中です")
            return
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext.job
            var created = false
            var answer = ""
            var problem = ""
            try {
                val message = KohakuSkills.message(verb, text.take(1800), mediaBase64)
                val result = session.sendAndWait(message, sessionId = thread, timeoutMs = 90000)
                created = newConversation && confirmsSideChat(thread, result)
                problem = when {
                    newConversation && result.sent == ChatSendState.REJECTED ->
                        "Muse が新しい会話を受け付けませんでした。元の会話を続けます"
                    newConversation && !created && result.sent == ChatSendState.ACKNOWLEDGED ->
                        "新しい会話を確認できません。Muse の履歴を確認してください"
                    else -> KohakuSkills.failure(result)
                }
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
                    if (request !== owner) return@post
                    if (created && prefs.getString("owner", null) == account.pairingId) {
                        select(chats().apply { add(name, checkNotNull(thread)) }, name)
                    }
                    request = null
                    widgetRequest = null
                    callback(aOut, pOut)
                }
            }
        }
        if (widget) widgetRequest = job
        request = job
        job.start()
    }

    /** Called only after an explicit wake or call action, never for a standby prewarm. */
    fun bufferCallInput(): Boolean {
        if (!active || destroyed || waiting != null || call != null || request != null || endingCall() ||
            !a.has(Manifest.permission.RECORD_AUDIO) || WakeService.muted(a)) return false
        val owner = paired()?.pairingId ?: return false
        lateinit var audio: MuseCall
        audio = MuseCall(scope, a.assets, sound, { active && !WakeService.muted(a) }) { what, text ->
            val generation = audio.generation
            ui.post {
                if (what == "captureError") {
                    if (call === audio || waiting?.audio === audio) {
                        stopRequests()
                        listener?.onCallEvent(what, text)
                    }
                    return@post
                }
                if (call !== audio || generation != audio.generation) return@post
                if (what == "ready") {
                    lastReadyMs = android.os.SystemClock.elapsedRealtime() - lastCallStart
                    Log.i("KohakuMuse", if (isVideo) "Video ready" else "Voice ready")
                }
                listener?.onCallEvent(what, text)
                if (what == "sayCancel") audio.cancelledSpeech()
            }
        }
        waiting = WaitingCall(audio, owner, vm, prefs.getString("sideThread", null))
        audio.buffer()
        return true
    }

    fun startCall(minutes: Int = callMinutes, video: VideoH264Sink? = null, oneTimeThread: String? = null, onEnded: (error: String) -> Unit) {
        val pending = waiting
        waiting = null
        fun reject(message: String) {
            pending?.audio?.end()
            onEnded(message)
        }
        val session = service?.session
        val target = vm
        val account = paired()
        if (endingCall() || ending != null) {
            reject("前の通話の終了を確認中です")
            return
        }
        if (session == null || account == null || target == null || !active || destroyed) {
            reject("Muse に接続できていません。スマホの Muse と通信状態を確認してください")
            return
        }
        if (request != null) {
            reject("前の依頼を処理中です")
            return
        }
        if (pending == null || WakeService.muted(a) || !a.has(Manifest.permission.RECORD_AUDIO)) {
            reject("マイクを確認してください")
            return
        }
        if (pending.owner != account.pairingId || (pending.vm != null && pending.vm != target) ||
            (oneTimeThread == null && pending.thread != prefs.getString("sideThread", null))) {
            reject("接続先が変わったため通話を中止しました")
            return
        }
        val thread = (oneTimeThread ?: pending.thread)?.takeIf { it.isNotEmpty() }
        lastCallStart = android.os.SystemClock.elapsedRealtime()
        lastReadyMs = -1L
        lastFailure = ""
        isVideo = video != null
        val live = pending.audio
        stopSound()
        callChat = if (oneTimeThread == null) selectedChat() else "一時指定"
        call = live
        request = scope.launch {
            var problem = ""
            try {
                // Old "thread" values included placeholders and main-chat identifiers.
                // Use the same destination for calls and messages, and never fall back from a side chat.
                if (thread != null && !withTimeout(10_000) { session.openSideChat(thread).exists }) {
                    problem = "この会話は Muse で利用できません。新しい会話を始めてください"
                } else {
                    Log.i("KohakuMuse", "Call start, side chat=${thread != null}")
                    live.run(standby, account.pairingId, target, account.nodeId, thread, minutes.coerceIn(1, 60), video) { id, bytes ->
                        saveEnd(account.pairingId, target, id, bytes)
                    }
                }
            } catch (_: TimeoutCancellationException) {
                problem = "Muse への接続がタイムアウトしました"
            } catch (_: CancellationException) {
                problem = ""
            } catch (e: HttpStatusException) {
                Log.w("KohakuMuse", "Voice HTTP ${e.status}")
                problem = "Muse が通話を開始できませんでした（HTTP ${e.status}）"
            } catch (e: Exception) {
                Log.w("KohakuMuse", "Call ended: " + e.javaClass.simpleName)
                problem = "Muse との通話が途切れました"
            } catch (_: LinkageError) {
                problem = "この端末では通話機能を読み込めませんでした"
            } finally {
                live.end()
                val err = problem
                ui.post {
                    if (call !== live) return@post
                    call = null
                    callChat = null
                    stopSound()
                    request = null
                    lastFailure = err
                    maintain()
                    emit()
                    onEnded(err)
                }
            }
        }
    }
}
