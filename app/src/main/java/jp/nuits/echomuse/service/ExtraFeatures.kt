package jp.nuits.echomuse.service

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.usb.UsbManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.util.Log
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import jp.nuits.muse.protocol.CommandFailure
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Extra device features (notifications, torch, QR, apps, TTS, clipboard,
 * USB, NFC/BLE status helpers). Everything runs on-device; the only data
 * leaving the device is what the user explicitly asked Muse to receive
 * through the existing chat/image channel.
 */

// ---------------------------------------------------------------------------
// Notification inbox (feature 1)
// ---------------------------------------------------------------------------

internal data class InboxNotification(
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val postedAtMs: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("package", packageName)
        .put("app", appLabel)
        .put("title", title)
        .put("text", text)
        .put("posted_at_ms", postedAtMs)
}

internal object NotificationFilter {
    /** Apps the user can whitelist in settings. Default: none enabled. */
    val WHITELIST_APPS: List<Pair<String, String>> = listOf(
        "jp.naver.line.android" to "LINE",
        "com.discord" to "Discord",
        "com.google.android.gm" to "Gmail",
        "com.twitter.android" to "X",
        "com.google.android.youtube" to "YouTube",
        "com.google.android.calendar" to "Calendar",
    )

    private val codeKeywords = listOf(
        "認証", "確認コード", "ワンタイム", "verification", "otp", "passcode",
        "security code", "認証コード", "コードは", "code is",
    )
    private val digitRun = Regex("""\d{4,8}""")
    private val longDigitRun = Regex("""\d{6,}""")

    /** True when the notification looks like it carries an auth code. */
    fun looksLikeAuthCode(title: String, text: String): Boolean {
        val body = "$title $text"
        val lower = body.lowercase()
        if (codeKeywords.any { it in lower } && digitRun.containsMatchIn(body)) return true
        // A bare 6-digit number with almost nothing else is usually a code.
        val digitsOnly = body.replace(Regex("""\D"""), "")
        return digitsOnly.length in 4..8 && body.trim().length <= 24 &&
            digitRun.containsMatchIn(body)
    }

    /** Mask long digit runs (phone numbers, codes) before storing/showing. */
    fun maskDigits(value: String): String =
        longDigitRun.replace(value) { "•".repeat(it.value.length) }

    fun sanitize(title: String, text: String): Pair<String, String> =
        maskDigits(title.trim().take(80)) to maskDigits(text.trim().take(240))
}

internal object NotificationInbox {
    private const val MAX_ENTRIES = 30
    private val entries = CopyOnWriteArrayList<InboxNotification>()

    /** Set by the runtime; called for whitelisted, non-code notifications. */
    @Volatile
    var listener: ((InboxNotification) -> Unit)? = null

    fun add(entry: InboxNotification) {
        entries.removeAll { it.packageName == entry.packageName && it.title == entry.title }
        entries.add(0, entry)
        while (entries.size > MAX_ENTRIES) entries.removeAt(entries.lastIndex)
        listener?.invoke(entry)
    }

    fun list(limit: Int = 10): List<InboxNotification> = entries.take(limit.coerceIn(1, MAX_ENTRIES))

    fun clear() = entries.clear()
}

// ---------------------------------------------------------------------------
// Power / Wi-Fi event detection (feature 2, pure logic)
// ---------------------------------------------------------------------------

internal object PowerWifiMath {
    enum class Event { CHARGE_COMPLETE, BATTERY_LOW, WIFI_LOST, WIFI_BACK }

    const val LOW_BATTERY_PERCENT = 20
    const val COOLDOWN_MS = 10 * 60 * 1000L

    fun detect(
        prevPercent: Int,
        percent: Int,
        prevCharging: Boolean,
        charging: Boolean,
        prevWifi: Boolean?,
        wifi: Boolean,
    ): List<Event> {
        val events = mutableListOf<Event>()
        if (prevPercent in 0 until 100 && percent >= 100 && charging) {
            events += Event.CHARGE_COMPLETE
        }
        if (prevPercent > LOW_BATTERY_PERCENT && percent in 0..LOW_BATTERY_PERCENT && !charging) {
            events += Event.BATTERY_LOW
        }
        if (prevWifi == true && !wifi) events += Event.WIFI_LOST
        if (prevWifi == false && wifi) events += Event.WIFI_BACK
        return events
    }
}

// ---------------------------------------------------------------------------
// Motion detection math (feature 9, pure logic)
// ---------------------------------------------------------------------------

internal object MotionMath {
    /**
     * Compares two downsampled luma frames. Returns the fraction of pixels
     * that changed beyond [pixelThreshold] after removing the mean shift,
     * so a global light change (lamp on/off) does not count as motion.
     */
    fun changedFraction(prev: IntArray, current: IntArray, pixelThreshold: Int = 24): Float {
        if (prev.isEmpty() || prev.size != current.size) return 0f
        var meanShift = 0.0
        for (i in prev.indices) meanShift += (current[i] - prev[i]).toDouble()
        meanShift /= prev.size
        var changed = 0
        for (i in prev.indices) {
            val diff = kotlin.math.abs((current[i] - prev[i]) - meanShift)
            if (diff > pixelThreshold) changed++
        }
        return changed.toFloat() / prev.size
    }

    /** Sensitivity 1=low .. 3=high -> required changed fraction. */
    fun thresholdFor(sensitivity: Int): Float = when (sensitivity.coerceIn(1, 3)) {
        1 -> 0.18f
        3 -> 0.05f
        else -> 0.10f
    }

    const val COOLDOWN_MS = 5 * 60 * 1000L
}

// ---------------------------------------------------------------------------
// Local TTS (feature 7)
// ---------------------------------------------------------------------------

internal class TtsSpeaker(private val context: Context) {
    @Volatile
    private var tts: TextToSpeech? = null
    @Volatile
    var ready: Boolean = false
        private set
    @Volatile
    var japaneseAvailable: Boolean = false
        private set

    fun ensureInit() {
        if (tts != null) return
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val result = tts?.setLanguage(Locale.JAPANESE)
                japaneseAvailable = result != TextToSpeech.LANG_MISSING_DATA &&
                    result != TextToSpeech.LANG_NOT_SUPPORTED
                if (!japaneseAvailable) tts?.language = Locale.getDefault()
                ready = true
            }
            }
        } catch (_: Exception) {
            tts = null
            ready = false
        }
    }

    /** Returns a status string for command results. */
    fun speak(text: String): String {
        ensureInit()
        val engine = tts ?: return "unavailable"
        if (!ready) return "initializing"
        val result = try {
            engine.speak(text.take(300), TextToSpeech.QUEUE_ADD, null, "echomuse-tts")
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }
        return when {
            result != TextToSpeech.SUCCESS -> "failed"
            !japaneseAvailable -> "spoken_without_japanese_voice"
            else -> "spoken"
        }
    }
}

// ---------------------------------------------------------------------------
// QR / barcode decode (feature 4, ZXing core, Apache-2.0)
// ---------------------------------------------------------------------------

internal object QrDecoder {
    fun decodeJpeg(jpeg: ByteArray): String? {
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        return try {
            val width = bitmap.width
            val height = bitmap.height
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            val source = RGBLuminanceSource(width, height, pixels)
            MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source))).text
        } catch (_: Exception) {
            null
        } finally {
            bitmap.recycle()
        }
    }
}

// ---------------------------------------------------------------------------
// Simple device commands (features 3, 5, 8, 11, 14 + status)
// ---------------------------------------------------------------------------

internal object ExtraCommands {
    val descriptions: Map<String, String> = linkedMapOf(
        "notifications.list" to "List recent whitelisted app notifications kept on the device (auth codes are filtered out).",
        "torch.set" to "Turn the camera flashlight on or off. Required: on (boolean).",
        "gadget.vibrate" to "Vibrate the device. Optional: pattern \"short\" (default), \"long\" or \"double\".",
        "gadget.find" to "Find the device: loud beeps, vibration and a standby card for about 10 seconds.",
        "app.launch" to "Launch an app by package name or known name (youtube, chrome, line, discord, settings, camera, gmail, x, calendar).",
        "browser.open" to "Open an http/https URL in the device browser.",
        "dnd.set" to "Set Do Not Disturb: mode \"off\", \"priority\" or \"all\". Needs notification-policy access on the device.",
        "tts.speak" to "Speak text aloud with the on-device text-to-speech engine. Reports if no Japanese voice data is installed.",
        "clipboard.set" to "Write text to the device clipboard.",
        "clipboard.get" to "Read the device clipboard. Android only allows this while the app is in the foreground.",
        "usb.list" to "List connected USB devices and whether USB host mode is supported.",
        "nfc.status" to "Report whether NFC hardware exists and is enabled. Tags switch study/sleep/normal modes.",
        "speech.status" to "Report whether on-device speech recognition is available for short commands.",
    )

    private val knownApps = mapOf(
        "youtube" to "com.google.android.youtube",
        "chrome" to "com.android.chrome",
        "line" to "jp.naver.line.android",
        "discord" to "com.discord",
        "settings" to "com.android.settings",
        "camera" to "com.android.camera2",
        "gmail" to "com.google.android.gm",
        "x" to "com.twitter.android",
        "twitter" to "com.twitter.android",
        "calendar" to "com.google.android.calendar",
    )

    fun execute(
        context: Context,
        name: String,
        params: JSONObject,
        tts: TtsSpeaker,
        activityResumed: Boolean,
        onFindDevice: () -> Unit,
    ): JSONObject = when (name) {
        "notifications.list" -> JSONObject()
            .put("notifications", JSONArray(NotificationInbox.list(params.optInt("limit", 10)).map { it.toJson() }))
        "torch.set" -> setTorch(context, params.optBoolean("on", true))
        "gadget.vibrate" -> vibrate(context, params.optString("pattern", "short"))
        "gadget.find" -> {
            onFindDevice()
            vibrate(context, "double")
            beep(context)
            JSONObject().put("result", "beeping and vibrating")
        }
        "app.launch" -> launchApp(context, params.optString("app").ifEmpty { params.optString("package") })
        "browser.open" -> openBrowser(context, params.optString("url"))
        "dnd.set" -> setDnd(context, params.optString("mode", "off"))
        "tts.speak" -> {
            val text = params.optString("text").trim()
            if (text.isEmpty()) throw CommandFailure("invalid_params", "text is required")
            JSONObject()
                .put("result", tts.speak(text))
                .put("japanese_voice_available", tts.japaneseAvailable)
        }
        "clipboard.set" -> {
            val text = params.optString("text")
            val clipboard = context.getSystemService(ClipboardManager::class.java)
                ?: throw CommandFailure("unavailable", "clipboard unavailable")
            clipboard.setPrimaryClip(ClipData.newPlainText("Echo Muse", text))
            JSONObject().put("result", "written").put("length", text.length)
        }
        "clipboard.get" -> {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
                ?: throw CommandFailure("unavailable", "clipboard unavailable")
            val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            JSONObject()
                .put("text", text)
                .put("foreground", activityResumed)
                .put(
                    "note",
                    if (text.isEmpty() && !activityResumed) {
                        "Android blocks clipboard reads from the background; open Echo Muse and retry"
                    } else {
                        ""
                    },
                )
        }
        "usb.list" -> usbList(context)
        "nfc.status" -> {
            val adapter = NfcAdapter.getDefaultAdapter(context)
            JSONObject()
                .put("supported", adapter != null)
                .put("enabled", adapter?.isEnabled == true)
        }
        "speech.status" -> JSONObject()
            .put(
                "recognition_available",
                android.speech.SpeechRecognizer.isRecognitionAvailable(context),
            )
            .put(
                "on_device_available",
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(context),
            )
        else -> throw CommandFailure("unsupported", "unknown command: $name")
    }

    private fun setTorch(context: Context, on: Boolean): JSONObject {
        val manager = context.getSystemService(CameraManager::class.java)
            ?: throw CommandFailure("unavailable", "camera service unavailable")
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: throw CommandFailure("unsupported", "no flashlight on this device")
        try {
            manager.setTorchMode(cameraId, on)
        } catch (e: Exception) {
            throw CommandFailure("failed", "torch failed: ${e.message}")
        }
        return JSONObject().put("torch_on", on)
    }

    internal fun vibrate(context: Context, pattern: String): JSONObject {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator?.hasVibrator() != true) {
            throw CommandFailure("unsupported", "no vibrator on this device")
        }
        val timings = when (pattern.lowercase()) {
            "long" -> longArrayOf(0, 900)
            "double" -> longArrayOf(0, 250, 150, 250, 150, 400)
            else -> longArrayOf(0, 200)
        }
        vibrator.vibrate(VibrationEffect.createWaveform(timings, -1))
        return JSONObject().put("result", "vibrated").put("pattern", pattern)
    }

    private fun beep(context: Context) {
        Thread {
            var tone: ToneGenerator? = null
            try {
                val audio = context.getSystemService(AudioManager::class.java)
                val stream = AudioManager.STREAM_ALARM
                val max = audio?.getStreamMaxVolume(stream) ?: 0
                if (max > 0) audio?.setStreamVolume(stream, max, 0)
                tone = ToneGenerator(stream, 100)
                repeat(5) {
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP, 500)
                    Thread.sleep(800)
                }
            } catch (_: Exception) {
            } finally {
                tone?.release()
            }
        }.start()
    }

    private fun launchApp(context: Context, app: String): JSONObject {
        val key = app.trim().lowercase()
        if (key.isEmpty()) throw CommandFailure("invalid_params", "app or package is required")
        val packageName = knownApps[key] ?: app.trim()
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: throw CommandFailure("not_found", "app not installed or not launchable: $packageName")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return JSONObject().put("launched", packageName)
    }

    private fun openBrowser(context: Context, url: String): JSONObject {
        val uri = Uri.parse(url.trim())
        if (uri.scheme !in listOf("http", "https")) {
            throw CommandFailure("invalid_params", "only http/https URLs can be opened")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            throw CommandFailure("failed", "could not open URL: ${e.message}")
        }
        return JSONObject().put("opened", url.trim())
    }

    private fun setDnd(context: Context, mode: String): JSONObject {
        val nm = context.getSystemService(NotificationManager::class.java)
            ?: throw CommandFailure("unavailable", "notification service unavailable")
        if (!nm.isNotificationPolicyAccessGranted) {
            throw CommandFailure(
                "permission_required",
                "Allow Do Not Disturb access for Echo Muse in Android Settings (settings screen has a shortcut)",
            )
        }
        val filter = when (mode.lowercase()) {
            "off" -> NotificationManager.INTERRUPTION_FILTER_ALL
            "priority" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
            "all" -> NotificationManager.INTERRUPTION_FILTER_NONE
            else -> throw CommandFailure("invalid_params", "mode must be off, priority or all")
        }
        nm.setInterruptionFilter(filter)
        return JSONObject().put("dnd_mode", mode.lowercase())
    }

    fun usbList(context: Context): JSONObject {
        val usb = context.getSystemService(UsbManager::class.java)
        val hostSupported = context.packageManager
            .hasSystemFeature(PackageManager.FEATURE_USB_HOST)
        val devices = JSONArray()
        usb?.deviceList?.values?.forEach { device ->
            devices.put(
                JSONObject()
                    .put("name", device.deviceName)
                    .put("product", device.productName ?: "")
                    .put("manufacturer", device.manufacturerName ?: "")
                    .put("vendor_id", device.vendorId)
                    .put("product_id", device.productId)
                    .put("permission_granted", usb.hasPermission(device))
            )
        }
        return JSONObject()
            .put("usb_host_supported", hostSupported)
            .put("devices", devices)
    }

    fun dndAccessGranted(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationPolicyAccessGranted == true

    fun logIgnored(tag: String, message: String) = Log.w(tag, message)
}
