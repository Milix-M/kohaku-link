package jp.kohaku.roomlink

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject

// Authorization for getActiveSessions only. Never subscribe to notification content.
class PlaybackAccess : NotificationListenerService()

internal class PlaybackControls(private val context: Context) {
    private val listener = ComponentName(context, PlaybackAccess::class.java)
    fun authorized() = context.getSystemService(NotificationManager::class.java)
        .isNotificationListenerAccessGranted(listener)

    private fun permission(): Nothing = throw CommandFailure("permission_required",
        "こはくの「音楽」から通知へのアクセスを許可してください")

    fun perform(action: String): JSONObject {
        if (!authorized()) permission()
        try {
            val sessions = context.getSystemService(MediaSessionManager::class.java)
                .getActiveSessions(listener).filter {
                    val state = it.playbackState?.state
                    it.packageName != context.packageName && state != null &&
                        state != PlaybackState.STATE_NONE && state != PlaybackState.STATE_ERROR
                }
            val player = sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                ?: sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PAUSED }
                ?: sessions.firstOrNull()
                ?: throw CommandFailure("no_session", "音楽アプリで曲を開いてください")
            return dispatch(player, action)
        } catch (_: SecurityException) {
            permission()
        }
    }

    private fun dispatch(player: MediaController, action: String): JSONObject {
        val state = player.playbackState
        val flags = state?.actions ?: 0L
        val playing = state?.state == PlaybackState.STATE_PLAYING
        val controls = player.transportControls
        fun supported(flag: Long) = flags and flag != 0L
        fun unsupported(): Nothing = throw CommandFailure("unsupported", "この音楽アプリでは操作できません")
        when (action) {
            "status" -> {
                val meta = player.metadata
                fun field(key: String) = meta?.getText(key)?.toString()?.trim()?.take(160).orEmpty()
                val title = field(MediaMetadata.METADATA_KEY_TITLE).ifBlank {
                    field(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                }
                return JSONObject().put("title", title).put("playing", playing)
                    .put("artist", field(MediaMetadata.METADATA_KEY_ARTIST))
            }
            "play" -> if (!playing) {
                if (!supported(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE)) unsupported()
                controls.play()
            }
            "pause" -> {
                if (!supported(PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)) unsupported()
                controls.pause()
            }
            "stop" -> when {
                supported(PlaybackState.ACTION_STOP) -> controls.stop()
                supported(PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE) ->
                    return dispatch(player, "pause")
                else -> unsupported()
            }
            "next" -> {
                if (!supported(PlaybackState.ACTION_SKIP_TO_NEXT)) unsupported()
                controls.skipToNext()
            }
            "previous" -> {
                if (!supported(PlaybackState.ACTION_SKIP_TO_PREVIOUS)) unsupported()
                controls.skipToPrevious()
            }
            else -> throw CommandFailure("invalid_params", "Unknown playback action")
        }
        // Transport controls are asynchronous. Do not present the old track as the new one.
        return JSONObject().put("requested", action)
    }
}
