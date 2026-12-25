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
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.Parameter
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
        "認証", "確認コード", "確認番号", "ワンタイム", "パスコード",
        "認証コード", "コードは", "暗証番号", "セキュリティコード",
        "verification", "otp", "passcode", "security code", "code is",
        "login code", "one-time password", "one time password",
        "one-time code", "one time code", "pin code", "pinコード",
        "authentication code", "confirmation code", "access code",
    )

    /**
     * Full-width digits/letters -> half-width, zero-width characters
     * removed. "１２３４５６" and "12\u200B3456" are codes too.
     */
    fun normalizeDigits(value: String): String = buildString(value.length) {
        for (ch in value) {
            when {
                ch in '０'..'９' -> append('0' + (ch - '０'))
                ch in 'Ａ'..'Ｚ' -> append('A' + (ch - 'Ａ'))
                ch in 'ａ'..'ｚ' -> append('a' + (ch - 'ａ'))
                ch == '\u200B' || ch == '\u200C' || ch == '\u200D' ||
                    ch == '\uFEFF' || ch == '\u00AD' -> Unit
                else -> append(ch)
            }
        }
    }

    // Digit groups joined by spaces/hyphens/dots: "123 456", "12-34-56".
    private val separatedDigits = Regex("""\d(?:[ \-.]?\d)+""")
    private val digitRun = Regex("""\d{4,8}""")

    /** Digit counts of every (possibly separated) digit sequence. */
    private fun digitSequenceLengths(normalized: String): List<Int> =
        separatedDigits.findAll(normalized)
            .map { match -> match.value.count { it.isDigit() } }
            .toList()

    /** True when the notification looks like it carries an auth code. */
    fun looksLikeAuthCode(title: String, text: String): Boolean {
        // ISO dates are not codes; strip them before digit analysis.
        val body = normalizeDigits("$title $text")
            .replace(Regex("""\d{4}-\d{1,2}-\d{1,2}"""), " ")
        val lower = body.lowercase()
        val sequences = digitSequenceLengths(body)
        val hasKeyword = codeKeywords.any { it in lower } ||
            Regex("""(^|[^a-z])pin([^a-z]|$)""").containsMatchIn(lower)
        if (hasKeyword && sequences.any { it in 4..10 }) return true
        // A bare 4-8 digit number (separators included) with almost
        // nothing else is usually a code.
        val digitsOnly = body.replace(Regex("""\D"""), "")
        return digitsOnly.length in 4..8 && body.trim().length <= 28 &&
            sequences.any { it in 4..8 }
    }

    /**
     * Mask digit sequences totalling 6+ digits (separators included) and
     * 4-5 digit sequences near an auth keyword, before any truncation.
     */
    fun maskDigits(value: String): String {
        val normalized = normalizeDigits(value)
        val lower = normalized.lowercase()
        val keywordRanges = codeKeywords.flatMap { keyword ->
            generateSequence(lower.indexOf(keyword)) { from ->
                if (from < 0) null else lower.indexOf(keyword, from + 1)
            }.takeWhile { it >= 0 }
                .map { it until it + keyword.length }
                .toList()
        }
        return separatedDigits.replace(normalized) { match ->
            val digitCount = match.value.count { it.isDigit() }
            val nearKeyword = keywordRanges.any { range ->
                kotlin.math.abs(range.first - match.range.last) <= 24 ||
                    kotlin.math.abs(match.range.first - range.last) <= 24
            }
            val isDate = Regex("""\d{4}-\d{1,2}-\d{1,2}""").matches(match.value)
            if (!isDate && (digitCount >= 6 || (digitCount in 4..5 && nearKeyword))) {
                "•".repeat(match.value.length)
            } else {
                match.value
            }
        }
    }

    fun sanitize(title: String, text: String): Pair<String, String> =
        // Mask first, truncate after: cutting first could split a code
        // into a harmless-looking fragment that then leaks.
        maskDigits(title.trim()).take(80) to maskDigits(text.trim()).take(240)
}

internal object NotificationInbox {
    private const val MAX_ENTRIES = 30
    private val entries = CopyOnWriteArrayList<InboxNotification>()

    /** Set by the runtime; called for whitelisted, non-code notifications. */
    @Volatile
    var listener: ((InboxNotification) -> Unit)? = null

    /**
     * Adds [entry]; returns false (and does not call the listener) when an
     * identical package+title+text notification is already the latest for
     * that app, so re-posted/updated notifications cannot flood the chat,
     * cards or TTS.
     */
    fun add(entry: InboxNotification): Boolean {
        val duplicate = entries.any {
            it.packageName == entry.packageName &&
                it.title == entry.title && it.text == entry.text
        }
        entries.removeAll { it.packageName == entry.packageName && it.title == entry.title }
        entries.add(0, entry)
        while (entries.size > MAX_ENTRIES) entries.removeAt(entries.lastIndex)
        if (duplicate) return false
        listener?.invoke(entry)
        return true
    }

    fun list(limit: Int = 10): List<InboxNotification> = entries.take(limit.coerceIn(1, MAX_ENTRIES))

    /** Drop everything from one app (whitelist removal). */
    fun removePackage(packageName: String) {
        entries.removeAll { it.packageName == packageName }
    }

    fun clear() = entries.clear()
}

/**
 * Sliding-window rate limiter for notification forwarding: at most
 * [maxPerWindow] forwards per [windowMs] across all apps combined.
 */
internal class ForwardRateLimiter(
    private val maxPerWindow: Int = 6,
    private val windowMs: Long = 60_000L,
) {
    private val stamps = ArrayDeque<Long>()

    @Synchronized
    fun tryAcquire(nowMs: Long): Boolean {
        while (stamps.isNotEmpty() && nowMs - stamps.first() >= windowMs) {
            stamps.removeFirst()
        }
        if (stamps.size >= maxPerWindow) return false
        stamps.addLast(nowMs)
        return true
    }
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

/**
 * Pure gate for TTS: cooldown between utterances, duplicate suppression
 * and a small queue cap, so a notification flood cannot turn into a
 * speech flood. Unit-tested without an engine.
 */
internal class TtsGate(
    private val cooldownMs: Long = 4_000L,
    private val maxQueue: Int = 3,
    private val duplicateWindowMs: Long = 60_000L,
) {
    private var lastSpokenAtMs = Long.MIN_VALUE / 2
    private var queued = 0
    private val recent = ArrayDeque<Pair<String, Long>>()

    /** Returns true when [text] may be spoken/queued now. */
    @Synchronized
    fun tryAccept(text: String, nowMs: Long, engineBusy: Boolean): Boolean {
        while (recent.isNotEmpty() && nowMs - recent.first().second >= duplicateWindowMs) {
            recent.removeFirst()
        }
        if (recent.any { it.first == text }) return false
        if (engineBusy) {
            if (queued >= maxQueue) return false
            queued++
        } else {
            if (nowMs - lastSpokenAtMs < cooldownMs) return false
            lastSpokenAtMs = nowMs
        }
        recent.addLast(text to nowMs)
        return true
    }

    @Synchronized
    fun onUtteranceDone(nowMs: Long) {
        if (queued > 0) queued--
        lastSpokenAtMs = nowMs
    }
}

internal class TtsSpeaker(private val context: Context) {
    @Volatile
    private var tts: TextToSpeech? = null
    @Volatile
    var ready: Boolean = false
        private set
    @Volatile
    var japaneseAvailable: Boolean = false
        private set
    @Volatile
    private var initFailed: Boolean = false
    @Volatile
    private var pendingText: String? = null
    private val gate = TtsGate()

    fun ensureInit() {
        if (tts != null && !initFailed) return
        if (initFailed) {
            // A failed engine must not wedge TTS forever: drop it so the
            // next speak() retries initialization from scratch.
            try {
                tts?.shutdown()
            } catch (_: Exception) {
            }
            tts = null
            initFailed = false
            ready = false
        }
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val result = tts?.setLanguage(Locale.JAPANESE)
                    japaneseAvailable = result != TextToSpeech.LANG_MISSING_DATA &&
                        result != TextToSpeech.LANG_NOT_SUPPORTED
                    if (!japaneseAvailable) tts?.language = Locale.getDefault()
                    ready = true
                    // Speak the most recent text that arrived while the
                    // engine was initializing instead of dropping it.
                    pendingText?.let { pending ->
                        pendingText = null
                        speakNow(pending)
                    }
                } else {
                    ready = false
                    initFailed = true
                }
            }
        } catch (_: Exception) {
            tts = null
            ready = false
            initFailed = true
        }
    }

    private fun speakNow(text: String): String {
        val engine = tts ?: return "unavailable"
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

    /** Returns a status string for command results. */
    fun speak(text: String): String {
        val trimmed = text.trim().take(300)
        if (trimmed.isEmpty()) return "empty"
        ensureInit()
        if (tts == null) {
            pendingText = trimmed
            return "unavailable"
        }
        if (!ready) {
            // Keep only the latest utterance for when init completes.
            pendingText = trimmed
            return "initializing"
        }
        val busy = try {
            tts?.isSpeaking == true
        } catch (_: Exception) {
            false
        }
        if (!gate.tryAccept(trimmed, System.currentTimeMillis(), busy)) {
            return "suppressed_duplicate_or_cooldown"
        }
        val result = speakNow(trimmed)
        if (result == "failed") {
            gate.onUtteranceDone(System.currentTimeMillis())
            // Engine may have died; allow re-init on the next call.
            initFailed = true
            ready = false
        }
        return result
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

/** QR payloads that carry secrets must never be shown/stored verbatim. */
internal object QrSensitivity {
    private val sensitivePrefixes = listOf(
        "wifi:", "otpauth://", "bitcoin:", "ethereum:", "begin:vcard",
        "smsto:", "sms:", "tel:", "mailto:",
    )

    fun isSensitive(text: String): Boolean {
        val lower = text.trim().lowercase()
        return sensitivePrefixes.any { lower.startsWith(it) } ||
            "password" in lower || "secret=" in lower
    }

    /** Masked form safe for chat/cards: kind only, no payload. */
    fun masked(text: String): String {
        val lower = text.trim().lowercase()
        val kind = when {
            lower.startsWith("wifi:") -> "Wi-Fi設定"
            lower.startsWith("otpauth://") -> "認証アプリ設定"
            lower.startsWith("begin:vcard") -> "連絡先"
            else -> "機微な内容"
        }
        return "（${kind}のQRコードのため内容は伏せたよ）"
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

    /**
     * Param schema per command. The SDK only forwards declared params, so
     * every key execute() reads must appear here (CommandSchemaTest checks).
     * Params whose absence would cause an unintended action (torch on,
     * DND off, clipboard wipe) are required, never defaulted.
     */
    val parameters: Map<String, CommandParams> = linkedMapOf(
        "notifications.list" to CommandParams(
            optional = mapOf(
                "limit" to Parameter(JsonType.INTEGER, "Maximum notifications to return. Default 10."),
            ),
        ),
        "torch.set" to CommandParams(
            required = mapOf(
                "on" to Parameter(JsonType.BOOLEAN, "True turns the flashlight on, false turns it off."),
            ),
        ),
        "gadget.vibrate" to CommandParams(
            optional = mapOf(
                "pattern" to Parameter(JsonType.STRING, "\"short\" (default), \"long\" or \"double\"."),
            ),
        ),
        "gadget.find" to CommandParams(),
        "app.launch" to CommandParams(
            optional = mapOf(
                "app" to Parameter(
                    JsonType.STRING,
                    "Known app name: youtube, chrome, line, discord, settings, camera, gmail, x, calendar.",
                ),
                "package" to Parameter(
                    JsonType.STRING,
                    "Android package name, e.g. com.discord. Give app or package.",
                ),
            ),
        ),
        "browser.open" to CommandParams(
            required = mapOf(
                "url" to Parameter(JsonType.STRING, "http/https URL to open."),
            ),
        ),
        "dnd.set" to CommandParams(
            required = mapOf(
                "mode" to Parameter(JsonType.STRING, "\"off\", \"priority\" or \"all\"."),
            ),
        ),
        "tts.speak" to CommandParams(
            required = mapOf(
                "text" to Parameter(JsonType.STRING, "Text to speak aloud."),
            ),
        ),
        "clipboard.set" to CommandParams(
            required = mapOf(
                "text" to Parameter(JsonType.STRING, "Text to write to the clipboard."),
            ),
        ),
        "clipboard.get" to CommandParams(),
        "usb.list" to CommandParams(),
        "nfc.status" to CommandParams(),
        "speech.status" to CommandParams(),
    )

    private const val MAX_CLIPBOARD_CHARS = 4_000
    private const val MAX_URL_CHARS = 2_048

    internal val knownApps = mapOf(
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
        "torch.set" -> setTorch(context, parseTorchOn(params))
        "gadget.vibrate" -> vibrate(context, params.optString("pattern", "short"))
        "gadget.find" -> {
            onFindDevice()
            vibrate(context, "double")
            beep(context)
            JSONObject().put("result", "beeping and vibrating")
        }
        "app.launch" -> launchApp(context, params.optString("app").ifEmpty { params.optString("package") })
        "browser.open" -> openBrowser(context, params.optString("url"))
        "dnd.set" -> setDnd(context, parseDndMode(params))
        "tts.speak" -> {
            val text = params.optString("text").trim()
            if (text.isEmpty()) throw CommandFailure("invalid_params", "text is required")
            JSONObject()
                .put("result", tts.speak(text))
                .put("japanese_voice_available", tts.japaneseAvailable)
        }
        "clipboard.set" -> {
            val text = parseClipboardText(params)
            if (text.length > MAX_CLIPBOARD_CHARS) {
                throw CommandFailure(
                    "invalid_params",
                    "clipboard text is limited to $MAX_CLIPBOARD_CHARS characters",
                )
            }
            val clipboard = context.getSystemService(ClipboardManager::class.java)
                ?: throw CommandFailure("unavailable", "clipboard unavailable")
            val clip = ClipData.newPlainText("Echo Muse", text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Mark as sensitive so the system clipboard preview hides it.
                clip.description.extras = android.os.PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
            }
            clipboard.setPrimaryClip(clip)
            JSONObject().put("result", "written").put("length", text.length)
        }
        "clipboard.get" -> {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
                ?: throw CommandFailure("unavailable", "clipboard unavailable")
            val rawText = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            // Cap length and mask auth-code-like digit runs before the
            // clipboard content leaves the device.
            val text = NotificationFilter.maskDigits(rawText).take(MAX_CLIPBOARD_CHARS)
            JSONObject()
                .put("text", text)
                .put("truncated", rawText.length > MAX_CLIPBOARD_CHARS)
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

    // -- param parsing (fail closed: a missing param must never turn into
    //    an unintended action such as torch on, DND off or clipboard wipe)

    internal fun parseTorchOn(params: JSONObject): Boolean {
        if (!params.has("on")) {
            throw CommandFailure("invalid_params", "on (boolean) is required")
        }
        return params.optBoolean("on")
    }

    internal fun parseDndMode(params: JSONObject): String {
        val mode = params.optString("mode").trim().lowercase()
        if (mode !in setOf("off", "priority", "all")) {
            throw CommandFailure("invalid_params", "mode must be off, priority or all")
        }
        return mode
    }

    internal fun parseClipboardText(params: JSONObject): String {
        if (!params.has("text")) {
            throw CommandFailure("invalid_params", "text is required")
        }
        return params.optString("text")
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

    private val findRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun beep(context: Context) {
        // One find-me session at a time; repeats do not stack volume changes.
        if (!findRunning.compareAndSet(false, true)) return
        Thread {
            var tone: ToneGenerator? = null
            val audio = context.getSystemService(AudioManager::class.java)
            val stream = AudioManager.STREAM_ALARM
            var previousVolume: Int? = null
            try {
                val max = audio?.getStreamMaxVolume(stream) ?: 0
                if (max > 0 && audio != null) {
                    previousVolume = audio.getStreamVolume(stream)
                    audio.setStreamVolume(stream, max, 0)
                }
                tone = ToneGenerator(stream, 100)
                repeat(5) {
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP, 500)
                    Thread.sleep(800)
                }
            } catch (_: Exception) {
            } finally {
                tone?.release()
                // Always restore the alarm volume we borrowed.
                try {
                    previousVolume?.let { audio?.setStreamVolume(stream, it, 0) }
                } catch (_: Exception) {
                }
                findRunning.set(false)
            }
        }.start()
    }

    private fun launchApp(context: Context, app: String): JSONObject {
        val key = app.trim().lowercase()
        if (key.isEmpty()) throw CommandFailure("invalid_params", "app or package is required")
        val packageName = knownApps[key] ?: app.trim()
        val intent = resolveLaunchIntent(context, packageName)
            ?: throw CommandFailure("not_found", "app not installed or not launchable: $packageName")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            throw CommandFailure("failed", "could not launch $packageName: ${e.message}")
        }
        return JSONObject().put("launched", packageName)
    }

    /**
     * getLaunchIntentForPackage returns null when the package is not
     * visible to us (Android 11+ package visibility) even if installed.
     * The manifest declares the known apps in <queries><package>, and as a
     * fallback we resolve the launcher activity explicitly by component.
     */
    private fun resolveLaunchIntent(context: Context, packageName: String): Intent? {
        val pm = context.packageManager
        pm.getLaunchIntentForPackage(packageName)?.let { return it }
        val probe = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(packageName)
        val resolved = try {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(probe, 0)
        } catch (_: Exception) {
            emptyList()
        }
        val activity = resolved.firstOrNull()?.activityInfo ?: return null
        return Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(activity.packageName, activity.name)
    }

    private fun openBrowser(context: Context, url: String): JSONObject {
        val trimmed = url.trim()
        if (trimmed.length > MAX_URL_CHARS) {
            throw CommandFailure("invalid_params", "URL is too long")
        }
        val uri = Uri.parse(trimmed)
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank()) {
            throw CommandFailure("invalid_params", "only http/https URLs with a host can be opened")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            throw CommandFailure("failed", "could not open URL: ${e.message}")
        }
        return JSONObject().put("opened", trimmed)
    }

    private fun setDnd(context: Context, mode: String): JSONObject {
        // Validate arguments before touching permission state, so a bad
        // mode is reported as bad input rather than a permission problem.
        val filter = when (mode.lowercase()) {
            "off" -> NotificationManager.INTERRUPTION_FILTER_ALL
            "priority" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
            "all" -> NotificationManager.INTERRUPTION_FILTER_NONE
            else -> throw CommandFailure("invalid_params", "mode must be off, priority or all")
        }
        val nm = context.getSystemService(NotificationManager::class.java)
            ?: throw CommandFailure("unavailable", "notification service unavailable")
        if (!nm.isNotificationPolicyAccessGranted) {
            throw CommandFailure(
                "permission_required",
                "Allow Do Not Disturb access for Echo Muse in Android Settings (settings screen has a shortcut)",
            )
        }
        try {
            nm.setInterruptionFilter(filter)
        } catch (e: Exception) {
            throw CommandFailure("failed", "could not set Do Not Disturb: ${e.message}")
        }
        val applied = nm.currentInterruptionFilter == filter
        return JSONObject()
            .put("dnd_mode", mode.lowercase())
            .put("applied", applied)
    }

    /** Result of a DND change for NFC mode switches: null on success. */
    fun trySetDnd(context: Context, mode: String): String? = try {
        val result = setDnd(context, mode)
        if (result.optBoolean("applied", false)) null
        else "おやすみモード（DND）の切り替えが反映されなかったよ"
    } catch (e: CommandFailure) {
        "おやすみモード（DND）を切り替えられなかったよ: ${e.message}"
    } catch (_: Exception) {
        "おやすみモード（DND）を切り替えられなかったよ"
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
