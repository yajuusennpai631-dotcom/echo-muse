package jp.nuits.echomuse.service

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject

/**
 * Android grants session access to enabled notification listeners. The same
 * listener also feeds the notification inbox: only user-whitelisted apps,
 * and anything that looks like an auth code is dropped on-device.
 */
class MediaAccessService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: android.service.notification.StatusBarNotification?) {
        try {
            onNotificationPostedGuarded(sbn)
        } catch (_: Exception) {
            // A malformed notification must never kill the listener.
        }
    }

    private fun onNotificationPostedGuarded(sbn: android.service.notification.StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val packageName = sbn.packageName ?: return
        if (packageName == this.packageName) return
        // Flood control: group summaries duplicate their children, ongoing
        // notifications are status (music/download), and low-importance
        // ones are noise. None of them reach the inbox/chat/TTS.
        if (notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY != 0) return
        if (sbn.isOngoing) return
        val importance = try {
            val ranking = android.service.notification.NotificationListenerService.Ranking()
            if (currentRanking?.getRanking(sbn.key, ranking) == true) {
                ranking.importance
            } else {
                android.app.NotificationManager.IMPORTANCE_DEFAULT
            }
        } catch (_: Exception) {
            android.app.NotificationManager.IMPORTANCE_DEFAULT
        }
        if (importance <= android.app.NotificationManager.IMPORTANCE_LOW) return
        val prefs = getSharedPreferences("echo_muse_features", Context.MODE_PRIVATE)
        val whitelist = prefs.getStringSet("notif_whitelist", emptySet()).orEmpty()
        if (packageName !in whitelist) return
        val extras = notification.extras
        val title = extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)
            ?.toString().orEmpty()
        val text = extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)
            ?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        if (NotificationFilter.looksLikeAuthCode(title, text)) return
        val (safeTitle, safeText) = NotificationFilter.sanitize(title, text)
        val appLabel = NotificationFilter.WHITELIST_APPS
            .firstOrNull { it.first == packageName }?.second ?: packageName
        NotificationInbox.add(
            InboxNotification(
                packageName = packageName,
                appLabel = appLabel,
                title = safeTitle,
                text = safeText,
                postedAtMs = sbn.postTime,
            )
        )
    }
}

internal object MediaControls {
    val descriptions = mapOf(
        "media.play" to "Play or resume the active Android media player.",
        "media.pause" to "Pause the active Android media player.",
        "media.next" to "Skip to the next track in the active player.",
        "media.previous" to "Skip to the previous track in the active player.",
        "media.now_playing" to "Get playback state, track title and artist from the active player when available.",
    )

    /** No media command takes params; declared explicitly so registration
     *  never silently drops a param a future implementation starts reading. */
    val parameters: Map<String, CommandParams> =
        descriptions.keys.associateWith { CommandParams() }

    fun hasAccess(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationListenerAccessGranted(ComponentName(context, MediaAccessService::class.java)) == true

    fun execute(context: Context, name: String): JSONObject {
        val manager = context.getSystemService(MediaSessionManager::class.java)
            ?: throw CommandFailure("unavailable", "media service unavailable")
        val controller = try {
            manager.getActiveSessions(ComponentName(context, MediaAccessService::class.java)).firstOrNull()
        } catch (_: SecurityException) {
            throw CommandFailure(CommandPermissions.REQUIRED, "Allow notification access for Echo Muse in Android Settings")
        } ?: throw CommandFailure("no_active_media_session", "no active media session")
        val state = controller.playbackState
        val payload = JSONObject().put("package", controller.packageName)
        if (name == "media.now_playing") {
            val metadata = controller.metadata
            val status = when (state?.state) {
                PlaybackState.STATE_PLAYING -> "playing"
                PlaybackState.STATE_PAUSED -> "paused"
                PlaybackState.STATE_STOPPED -> "stopped"
                PlaybackState.STATE_BUFFERING -> "buffering"
                PlaybackState.STATE_ERROR -> "error"
                else -> "unknown"
            }
            return payload.put("state", status)
                .put("title", metadata?.getString(MediaMetadata.METADATA_KEY_TITLE))
                .put("artist", metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST))
        }
        if (state == null) throw CommandFailure("unavailable", "playback state unavailable")
        if ((name == "media.play" && state.state == PlaybackState.STATE_PLAYING) ||
            (name == "media.pause" && state.state == PlaybackState.STATE_PAUSED)
        ) return payload.put("result", "already in requested state")
        val action = when (name) {
            "media.play" -> PlaybackState.ACTION_PLAY
            "media.pause" -> PlaybackState.ACTION_PAUSE
            "media.next" -> PlaybackState.ACTION_SKIP_TO_NEXT
            "media.previous" -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
            else -> throw CommandFailure("unsupported", "unknown media command")
        }
        if (state.actions and action == 0L) throw CommandFailure("unsupported", "player does not support $name")
        val controls = controller.transportControls
        when (action) {
            PlaybackState.ACTION_PLAY -> controls.play()
            PlaybackState.ACTION_PAUSE -> controls.pause()
            PlaybackState.ACTION_SKIP_TO_NEXT -> controls.skipToNext()
            PlaybackState.ACTION_SKIP_TO_PREVIOUS -> controls.skipToPrevious()
        }
        return payload.put("result", "sent")
    }
}
