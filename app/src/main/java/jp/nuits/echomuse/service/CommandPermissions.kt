package jp.nuits.echomuse.service

import android.content.Context
import jp.nuits.echomuse.R
import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONObject

// Only the resumed activity can open Settings. Only the main thread changes the pending command.
internal class CommandPermissions {
    companion object {
        const val REQUIRED = "permission_required"
        const val PENDING = "permission_pending"
        private const val MAX_WAIT_MS = 120_000L

        fun missingAccess() = CommandFailure(REQUIRED, "Permission required")
        fun pendingError() = CommandFailure(PENDING, "Return to Echo Muse after granting access. Do not retry.")
    }

    class Pending(
        val name: String,
        val percent: Int?,
        val ownerKey: String,
        val started: Long,
        val caption: String? = null,
        val facing: String? = null,
    ) {
        val brightness get() = name == "display.set_brightness"
        val camera get() = name == "camera.snapshot" || name == "qr.scan"
        val qrScan get() = name == "qr.scan"
        fun expired(now: Long) = now - started >= MAX_WAIT_MS

        private fun params(): JSONObject {
            val params = JSONObject()
            if (brightness) params.put("percent", percent)
            if (camera && caption != null) params.put("caption", caption)
            if (camera && facing != null) params.put("facing", facing)
            return params
        }

        private fun failureMessage(e: CommandFailure, context: Context?): String = when (e.code) {
            REQUIRED -> AppStrings.get(context, R.string.perm_denied, "Canceled because permission was not granted")
            "unpaired" -> AppStrings.get(context, R.string.perm_unpaired, "Canceled because pairing changed")
            "no_active_media_session" -> AppStrings.get(context, R.string.perm_no_media, "No controllable music app is active")
            else -> AppStrings.get(context, R.string.perm_failed, "Could not complete the action. Please try again")
        }

        private fun resultMessage(payload: JSONObject, context: Context?): String {
            if (payload.optString("result") == "already in requested state") {
                return if (name == "media.play") {
                    AppStrings.get(context, R.string.perm_already_playing, "Already playing")
                } else {
                    AppStrings.get(context, R.string.perm_already_paused, "Already paused")
                }
            }
            return when (name) {
                "display.set_brightness" -> AppStrings.format(context, R.string.perm_brightness_set, "Screen brightness set to %1\$d%%", percent ?: 0)
                "camera.snapshot" -> AppStrings.get(context, R.string.perm_camera_sent, "Photo taken and sent")
                "qr.scan" -> if (payload.optBoolean("found")) {
                    "QRコードを読み取ったよ"
                } else {
                    "QRコードが見つからなかったよ"
                }
                "media.now_playing" -> listOf(payload.optString("title"), payload.optString("artist"))
                    .filter { it.isNotBlank() }.joinToString("  /  ")
                    .ifEmpty { AppStrings.get(context, R.string.perm_no_track_info, "No track title or artist information") }
                "media.play" -> AppStrings.get(context, R.string.perm_play_sent, "Requested playback")
                "media.pause" -> AppStrings.get(context, R.string.perm_pause_sent, "Requested pause")
                "media.next" -> AppStrings.get(context, R.string.perm_next_sent, "Requested next track")
                "media.previous" -> AppStrings.get(context, R.string.perm_previous_sent, "Requested previous track")
                else -> error("Unexpected command: $name")
            }
        }

        fun retry(
            now: Long,
            context: Context? = null,
            execute: (String, JSONObject, String) -> JSONObject,
        ): String {
            if (expired(now)) return AppStrings.get(context, R.string.perm_expired, "Canceled because the time limit expired")
            val payload = try {
                execute(name, params(), ownerKey)
            } catch (e: CommandFailure) {
                return failureMessage(e, context)
            } catch (_: RuntimeException) {
                return AppStrings.get(context, R.string.perm_failed, "Could not complete the action. Please try again")
            }
            return resultMessage(payload, context)
        }

        suspend fun retrySuspend(
            now: Long,
            context: Context? = null,
            execute: suspend (String, JSONObject, String) -> JSONObject,
        ): String {
            if (expired(now)) return AppStrings.get(context, R.string.perm_expired, "Canceled because the time limit expired")
            val payload = try {
                execute(name, params(), ownerKey)
            } catch (e: CommandFailure) {
                return failureMessage(e, context)
            } catch (_: RuntimeException) {
                return AppStrings.get(context, R.string.perm_failed, "Could not complete the action. Please try again")
            }
            return resultMessage(payload, context)
        }
    }

    var openSettings: ((Pending) -> Boolean)? = null
    @Volatile private var pending: Pending? = null

    fun isPending(name: String, ownerKey: String, now: Long): Boolean =
        pending?.let { it.ownerKey == ownerKey && it.name == name && !it.expired(now) } == true

    fun request(name: String, params: JSONObject, ownerKey: String, now: Long): CommandFailure {
        if (pending?.let { it.ownerKey == ownerKey && !it.expired(now) } == true) return pendingError()
        val percent = if (name == "display.set_brightness") params.getInt("percent") else null
        val caption = if (name == "camera.snapshot") params.optString("caption").ifEmpty { null } else null
        val facing = if (name == "camera.snapshot") params.optString("facing").ifEmpty { null } else null
        val command = Pending(name, percent, ownerKey, now, caption, facing)
        val access = when {
            command.brightness -> "Modify system settings"
            command.camera -> "Camera"
            else -> "Notification access"
        }
        val open = openSettings ?: return CommandFailure("unavailable", "Open Echo Muse on the device and ask again. $access is required.")
        if (!open(command)) return CommandFailure("unavailable", "Could not open Android Settings. $access is required for Echo Muse.")
        pending = command
        return CommandFailure(
            REQUIRED,
            if (command.camera) {
                "Camera permission dialog opened on the device. Ask the user to allow it within two minutes. " +
                    "The device will then take and send one photo automatically. Do not repeat the command."
            } else {
                "$access settings opened. Ask the user to allow Echo Muse and return within two minutes. The device will retry once. Do not repeat the command."
            },
        )
    }

    fun takeOnReturn(): Pending? = pending.also { pending = null }
}
