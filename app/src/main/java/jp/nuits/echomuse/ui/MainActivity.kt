package jp.nuits.echomuse.ui

import android.Manifest
import jp.nuits.echomuse.R
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import jp.nuits.echomuse.service.ChatAction
import jp.nuits.echomuse.service.ChatTargets
import jp.nuits.muse.protocol.CommandFailure
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import jp.nuits.echomuse.service.BackgroundStatus
import jp.nuits.echomuse.service.NotificationFilter
import jp.nuits.echomuse.service.ScreenCapture
import jp.nuits.echomuse.service.SelfPairGuide
import jp.nuits.echomuse.service.CallPhase
import jp.nuits.echomuse.service.CommandPermissions
import jp.nuits.echomuse.service.EchoMuseRuntime
import jp.nuits.echomuse.service.EchoMuseService
import jp.nuits.echomuse.service.EchoMuseUiState
import jp.nuits.echomuse.service.ErrorSeverity
import jp.nuits.echomuse.service.MediaAccessService
import jp.nuits.echomuse.service.ScreenStage
import jp.nuits.echomuse.service.CardGradient
import jp.nuits.echomuse.service.NoticeMath
import jp.nuits.echomuse.service.StandbyLayoutMath
import jp.nuits.echomuse.service.TimerMath
import android.view.animation.DecelerateInterpolator
import jp.nuits.muse.protocol.AvatarAssets
import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.wakeword.WakeSensitivity
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

class PerimeterFrameView(context: android.content.Context) : View(context) {
    enum class SignalMode {
        OFF,
        CONNECTING,
        LISTENING,
        THINKING,
        SPEAKING,
        WARNING,
        ERROR,
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val strokeWidthPx = dp(9f)
    private var mode: SignalMode = SignalMode.OFF
    private var dimFactor: Float = 1f
    private var countdownEnd = 0L
    private val border = Path()
    private val remainingBorder = Path()
    private val measure = PathMeasure()
    private var phaseStartMs = System.currentTimeMillis()

    fun setCountdown(seconds: Int) {
        if (seconds == 0 && countdownEnd == 0L) return
        if (seconds > 0 && countdownEnd != 0L) return
        countdownEnd = if (seconds == 0) 0L else android.os.SystemClock.uptimeMillis() + seconds * 1000L
        invalidate()
    }

    fun setSignal(newMode: SignalMode, nightDim: Boolean) {
        val changed = mode != newMode || dimFactor != (if (nightDim) 0.55f else 1f)
        mode = newMode
        dimFactor = if (nightDim) 0.55f else 1f
        if (changed) {
            phaseStartMs = System.currentTimeMillis()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (mode == SignalMode.OFF) return

        val now = System.currentTimeMillis()
        val t = (now - phaseStartMs) / 1000.0
        val half = strokeWidthPx / 2f
        rect.set(half, half, width - half, height - half)

        val baseColor = when (mode) {
            SignalMode.OFF -> return
            SignalMode.CONNECTING -> 0xFF38BDF8.toInt()
            SignalMode.LISTENING -> 0xFF00D4FF.toInt()
            SignalMode.THINKING -> 0xFFA78BFA.toInt()
            SignalMode.SPEAKING -> 0xFF34D399.toInt()
            SignalMode.WARNING -> 0xFFF59E0B.toInt()
            SignalMode.ERROR -> 0xFFEF4444.toInt()
        }

        val pulse = when (mode) {
            SignalMode.CONNECTING -> (0.45 + 0.55 * (0.5 + 0.5 * sin(t * 2 * PI / 1.4))).toFloat()
            SignalMode.SPEAKING -> (0.65 + 0.35 * (0.5 + 0.5 * sin(t * 2 * PI / 0.9))).toFloat()
            SignalMode.THINKING -> 0.55f
            else -> 0.95f
        }
        val alpha = (255 * pulse * dimFactor).toInt().coerceIn(40, 255)
        strokePaint.strokeWidth = strokeWidthPx
        strokePaint.color = (baseColor and 0x00FFFFFF) or (alpha shl 24)
        if (countdownEnd != 0L && mode == SignalMode.LISTENING) {
            val fraction = ((countdownEnd - android.os.SystemClock.uptimeMillis()) / 5000f).coerceIn(0f, 1f)
            border.rewind()
            border.addRoundRect(rect, dp(10f), dp(10f), Path.Direction.CW)
            measure.setPath(border, true)
            remainingBorder.rewind()
            measure.getSegment(0f, measure.length * fraction, remainingBorder, true)
            strokePaint.color = 0x40FFD38A
            canvas.drawPath(border, strokePaint)
            strokePaint.color = 0xFFFFD38A.toInt()
            canvas.drawPath(remainingBorder, strokePaint)
            if (fraction > 0f) postInvalidateDelayed(33L)
            return
        }
        canvas.drawRoundRect(rect, dp(10f), dp(10f), strokePaint)

        if (mode == SignalMode.THINKING) {
            val cycle = ((t % 1.2) / 1.2).toFloat()
            val pos = if (cycle < 0.5f) cycle * 2f else (1f - cycle) * 2f
            val bandW = width * 0.28f
            val left = pos * (width - bandW)
            sweepPaint.color = (0xFFC4B5FD.toInt() and 0x00FFFFFF) or ((240 * dimFactor).toInt() shl 24)
            canvas.drawRoundRect(left, 0f, left + bandW, strokeWidthPx * 1.15f, dp(4f), dp(4f), sweepPaint)
        }

        if (mode == SignalMode.CONNECTING || mode == SignalMode.THINKING || mode == SignalMode.SPEAKING) {
            postInvalidateDelayed(33L)
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}

class StageVisualizerView(context: android.content.Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var phase: CallPhase = CallPhase.LISTENING
    private var smoothedLevel = 0.15f

    fun updateState(callPhase: CallPhase, micRms: Int) {
        phase = callPhase
        val norm = (micRms / 1800f).coerceIn(0.08f, 1.0f)
        smoothedLevel = smoothedLevel * 0.55f + norm * 0.45f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val t = System.currentTimeMillis() / 1000.0

        when (phase) {
            CallPhase.LISTENING -> {
                paint.color = Color.WHITE
                val barW = dp(9f)
                val gap = dp(9f)
                val maxH = dp(112f).coerceAtMost(height * 0.78f)
                val minH = dp(22f)
                val weights = floatArrayOf(0.55f, 0.85f, 1.0f, 0.82f, 0.52f)
                val totalW = weights.size * barW + (weights.size - 1) * gap
                var x = cx - totalW / 2f
                for (i in weights.indices) {
                    val wave = (0.85 + 0.15 * sin(t * 7.0 + i * 0.9)).toFloat()
                    val h = (minH + (maxH - minH) * smoothedLevel * weights[i] * wave).coerceIn(minH, maxH)
                    canvas.drawRoundRect(x, cy - h / 2f, x + barW, cy + h / 2f, barW / 2f, barW / 2f, paint)
                    x += barW + gap
                }
                postInvalidateDelayed(40L)
            }
            CallPhase.THINKING -> {
                val r = dp(12f)
                val gap = dp(34f)
                for (i in -1..1) {
                    val pulse = (0.35 + 0.65 * (0.5 + 0.5 * sin(t * 5.0 - i * 0.85))).toFloat()
                    val alpha = (255 * pulse).toInt().coerceIn(60, 255)
                    paint.color = (0xFFA78BFA.toInt() and 0x00FFFFFF) or (alpha shl 24)
                    val radius = r * (0.8f + 0.3f * pulse)
                    canvas.drawCircle(cx + i * gap, cy, radius, paint)
                }
                postInvalidateDelayed(40L)
            }
            else -> {
                val r = dp(24f)
                val pulse = (0.45 + 0.55 * (0.5 + 0.5 * sin(t * 4.0))).toFloat()
                paint.color = (0xFF38BDF8.toInt() and 0x00FFFFFF) or ((220 * pulse).toInt() shl 24)
                canvas.drawCircle(cx, cy, r * (0.85f + 0.2f * pulse), paint)
                postInvalidateDelayed(40L)
            }
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}

class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var clockJob: Job? = null

    private lateinit var rootFrame: FrameLayout
    private var commandBanner: TextView? = null
    private lateinit var perimeterView: PerimeterFrameView
    private lateinit var dimScrimView: View

    private lateinit var standbyContainer: FrameLayout
    private lateinit var suspendedPanel: FrameLayout
    private lateinit var callContainer: FrameLayout
    private lateinit var setupContainer: FrameLayout
    private lateinit var settingsOverlay: FrameLayout

    private lateinit var micState: TextView
    private lateinit var talk: TextView
    private lateinit var walk: StandbyMotion
    private lateinit var clockTextView: TextView
    private lateinit var dateTextView: TextView
    private lateinit var pinnedNoticeView: TextView
    private lateinit var batteryView: TextView
    private lateinit var cameraWatchView: TextView
    private lateinit var waveBubble: TextView
    private lateinit var standbyCards: LinearLayout
    private lateinit var noticeCard: LinearLayout
    private lateinit var noticeTitle: TextView
    private lateinit var noticeBody: TextView
    private lateinit var timerCard: LinearLayout
    private lateinit var timerText: TextView
    private lateinit var dashboardCard: LinearLayout
    private lateinit var dashboardTitle: TextView
    private lateinit var dashboardLines: TextView
    private var cardsHeightDp: Int = 0
    private var lastNoticeKey: String = ""
    private var lastDashboardKey: String = ""
    private var lastWaveTick: Long = 0L
    private var waveAnimator: android.animation.ValueAnimator? = null
    private lateinit var standbyNightBtn: TextView
    private lateinit var standbyPrimaryCard: FrameLayout
    private lateinit var standbyAvatarImage: ImageView
    private lateinit var standbyAvatarVideo: TextureView
    private lateinit var standbyPrimaryTitle: TextView

    private lateinit var callHeaderText: TextView
    private lateinit var callLiveVideoView: TextureView
    private lateinit var callLiveVideoCover: View
    private lateinit var callAvatarImage: ImageView
    private lateinit var stageVisualizer: StageVisualizerView
    private lateinit var captionScrollView: ScrollView
    private lateinit var captionTextView: TextView
    private lateinit var jumpLatestBtn: TextView
    private lateinit var bargeInBtn: TextView
    private lateinit var callName: TextView
    private lateinit var callMode: TextView

    private var loadedStillKey: String? = null
    private var loadedStillBitmap: Bitmap? = null
    private lateinit var callAvatarVideo: TextureView
    private var clipPlayer: MediaPlayer? = null
    private var clipTarget: TextureView? = null
    private var playingClip: File? = null
    private var playingAssets: AvatarAssets? = null
    private var resumed = false
    private var callLiveSurface: Surface? = null
    private var lastLiveVideoW: Int = 0
    private var lastLiveVideoH: Int = 0

    private lateinit var setupStepHeader: TextView
    private lateinit var setupCloseBtn: TextView
    private lateinit var setupTitle: TextView
    private lateinit var setupStatus: TextView
    private lateinit var setupPrimaryBtn: TextView
    private lateinit var setupSecondaryBtn: TextView
    private lateinit var setupTertiaryBtn: TextView
    private lateinit var setupHelpTitle: TextView
    private lateinit var setupHelp: TextView

    private lateinit var tokenStatus: TextView
    private lateinit var pairStatus: TextView
    private lateinit var wakeSwitch: android.widget.Switch
    private lateinit var faceSwitch: android.widget.Switch
    private lateinit var autoBrightnessSwitch: android.widget.Switch
    private lateinit var reducedMotionSwitch: android.widget.Switch
    private lateinit var keepAwakeSwitch: android.widget.Switch
    private lateinit var batteryOptStatus: TextView
    private lateinit var batteryOptButton: TextView
    private lateinit var notificationStatus: TextView
    private lateinit var notificationButton: TextView
    private lateinit var notifCardSwitch: android.widget.Switch
    private lateinit var notifForwardSwitch: android.widget.Switch
    private lateinit var powerReportSwitch: android.widget.Switch
    private lateinit var sensorSwitch: android.widget.Switch
    private lateinit var ttsReadoutSwitch: android.widget.Switch
    private lateinit var motionSwitch: android.widget.Switch
    private lateinit var bleSwitch: android.widget.Switch
    private lateinit var notifAppButtons: Map<String, TextView>
    private lateinit var motionSensitivityButton: TextView
    private lateinit var bleTargetStatus: TextView
    private lateinit var nfcStatus: TextView
    private lateinit var nfcSwitch: android.widget.Switch
    private lateinit var homeStatus: TextView
    private lateinit var usbStatus: TextView
    private lateinit var dndStatus: TextView
    private lateinit var dndButton: TextView
    private lateinit var speechStatus: TextView
    private lateinit var accessibilityStatus: TextView
    private lateinit var featureStatus: TextView
    private var speechRecognizer: android.speech.SpeechRecognizer? = null
    private lateinit var chatButton: TextView
    private lateinit var chatLabel: TextView
    private var chatDialog: AlertDialog? = null
    private lateinit var modeButtons: List<TextView>
    private lateinit var backgroundButtons: Map<BackgroundMode, TextView>
    private lateinit var standbyBackground: RoomBackgroundView
    private lateinit var callBackground: RoomBackgroundView
    private lateinit var standbyLake: ImageView
    private lateinit var callAvatarFrame: FrameLayout
    private var callSwayAnimator: android.animation.ValueAnimator? = null
    private var backgroundMode: BackgroundMode = BackgroundMode.AUTO
    private var appliedBackgroundHour: Int = -1
    private lateinit var sensitivityButtons: Map<WakeSensitivity, TextView>

    private var userScrolledUp = false
    private var lastAutoScrollResetJob: Job? = null
    private var lastRenderedTranscript = ""

    companion object {
        private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm")
        private const val REQ_PERMISSIONS = 2001
        private const val REQ_CAMERA_PERMISSION = 2002
        private const val REQ_SCREEN_CAPTURE = 2003
        private const val REQ_HOME_ROLE = 2004
        private const val PREFS_NAME = "echo_muse_ui"
        private const val PREF_BACKGROUND = "background_mode"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureScreenUnlockedAndAwake()

        EchoMuseRuntime.initialize(this)
        // A refused foreground-service start must not take the UI down
        // with it; the screen still opens and shows the current state.
        try {
            EchoMuseService.start(this)
        } catch (e: Exception) {
            android.util.Log.w("EchoMuse", "resident service start refused: ${e.message}")
        }

        backgroundMode = BackgroundMode.fromName(
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREF_BACKGROUND, null),
        )
        buildLayout()
        applyBackground(force = true)
        applyImmersiveFullscreen()
        window.decorView.post { applyImmersiveFullscreen() }
        requestRuntimePermissionsIfNeeded()
        handleExtraIntent(intent)

        uiScope.launch {
            EchoMuseRuntime.state.collect { st ->
                renderState(st)
            }
        }
        clockJob = uiScope.launch {
            while (isActive) {
                updateClockText()
                applyBackground()
                if (::standbyCards.isInitialized && standbyContainer.isShown) {
                    renderStandbyCards(EchoMuseRuntime.state.value)
                }
                walk.tick(standbyContainer.isShown && hasWindowFocus() && settingsOverlay.visibility != View.VISIBLE &&
                    !EchoMuseRuntime.state.value.reducedMotionEnabled,
                    EchoMuseRuntime.state.value.nightDimEnabled)
                delay(1000L)
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        ensureScreenUnlockedAndAwake()
        applyImmersiveFullscreen()
        ensureResidentService()
        handleExtraIntent(intent)
    }

    /**
     * Idempotently (re)start the resident service from the foreground:
     * resume-notification taps and returning after granting the mic
     * permission both land here. Without mic permission the microphone
     * FGS type would be refused, so wait for the grant.
     */
    private fun ensureResidentService() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            EchoMuseService.start(this)
        } catch (e: Exception) {
            android.util.Log.w("EchoMuse", "resident service start refused: ${e.message}")
        }
    }

    /**
     * Screen-capture consent and local speech recognition entry points.
     * MainActivity is exported, so extras are honoured only with a
     * one-time nonce minted in-process (or a pending internal command);
     * other apps cannot trigger consent dialogs or speech recognition.
     * Extras are removed after handling so rotation/relaunch cannot
     * replay them.
     */
    private fun handleExtraIntent(intent: Intent?) {
        if (intent == null) return
        val wantsCapture = intent.getBooleanExtra(ScreenCapture.EXTRA_REQUEST, false)
        val wantsSpeech = intent.getBooleanExtra(ScreenCapture.EXTRA_SPEECH, false)
        if (!wantsCapture && !wantsSpeech) return
        val nonceOk = ScreenCapture.consumeNonce(
            intent.getStringExtra(ScreenCapture.EXTRA_NONCE),
        )
        intent.removeExtra(ScreenCapture.EXTRA_REQUEST)
        intent.removeExtra(ScreenCapture.EXTRA_SPEECH)
        intent.removeExtra(ScreenCapture.EXTRA_NONCE)
        if (!nonceOk) return
        if (wantsCapture) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(ScreenCapture.consentIntent(this), REQ_SCREEN_CAPTURE)
            } catch (_: Exception) {
                ScreenCapture.storeConsent(RESULT_CANCELED, null)
            }
        }
        if (wantsSpeech) {
            startLocalSpeechRecognition()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SCREEN_CAPTURE) {
            ScreenCapture.storeConsent(resultCode, data)
            // The consent flow brought Echo Muse to the front; step back
            // so the capture shows the app the user was actually using
            // (e.g. Discord), not this standby screen.
            moveTaskToBack(true)
        }
    }

    /** Short on-device speech command; the result goes to the selected chat. */
    private fun startLocalSpeechRecognition() {
        if (speechRecognizer != null) return
        if (!android.speech.SpeechRecognizer.isRecognitionAvailable(this)) {
            EchoMuseRuntime.showNoticeCard(
                "speech", getString(R.string.settings_row_speech),
                getString(R.string.settings_speech_ng),
            )
            return
        }
        val recognizer = android.speech.SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty()
                if (text.isNotBlank()) {
                    EchoMuseRuntime.showNoticeCard("speech", "聞き取ったよ", text)
                    EchoMuseRuntime.sendChatToSelected("端末で聞き取ったよ: $text")
                }
                recognizer.destroy()
                if (speechRecognizer === recognizer) speechRecognizer = null
            }
            override fun onError(error: Int) {
                EchoMuseRuntime.showNoticeCard(
                    "speech", getString(R.string.settings_row_speech),
                    "聞き取れなかったよ (error $error)",
                )
                recognizer.destroy()
                if (speechRecognizer === recognizer) speechRecognizer = null
            }
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
            putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try {
            recognizer.startListening(intent)
        } catch (_: Exception) {
            recognizer.destroy()
            if (speechRecognizer === recognizer) speechRecognizer = null
        }
    }

    /** NFC reader mode: tags switch study/sleep/normal modes. */
    private fun enableNfcReader() {
        val adapter = android.nfc.NfcAdapter.getDefaultAdapter(this) ?: return
        try {
            adapter.enableReaderMode(
                this,
                { tag ->
                    val ndef = android.nfc.tech.Ndef.get(tag)
                    var text: String? = null
                    try {
                        ndef?.connect()
                        val message = ndef?.ndefMessage
                        val record = message?.records?.firstOrNull()
                        if (record != null) {
                            val payload = record.payload
                            text = if (payload.isNotEmpty() && record.tnf == android.nfc.NdefRecord.TNF_WELL_KNOWN) {
                                val langLen = payload[0].toInt() and 0x3F
                                String(payload, 1 + langLen, payload.size - 1 - langLen, Charsets.UTF_8)
                            } else {
                                String(payload, Charsets.UTF_8)
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        try {
                            ndef?.close()
                        } catch (_: Exception) {
                        }
                    }
                    val tagId = tag.id.joinToString("") { "%02x".format(it) }
                    runOnUiThread { EchoMuseRuntime.onNfcTag(text, tagId) }
                },
                android.nfc.NfcAdapter.FLAG_READER_NFC_A or
                    android.nfc.NfcAdapter.FLAG_READER_NFC_B or
                    android.nfc.NfcAdapter.FLAG_READER_NFC_F or
                    android.nfc.NfcAdapter.FLAG_READER_NFC_V or
                    android.nfc.NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK,
                null,
            )
        } catch (_: Exception) {
        }
    }

    private fun ensureScreenUnlockedAndAwake() {
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        getSystemService(KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        EchoMuseRuntime.activityResumed = true
        enableNfcReader()
        renderState(EchoMuseRuntime.state.value)
        applyImmersiveFullscreen()
        EchoMuseRuntime.refreshPermissions()
        ensureResidentService()
        val permissions = EchoMuseRuntime.commandPermissions
        permissions.openSettings = ::openCommandSettings
        val command = permissions.takeOnReturn() ?: return
        uiScope.launch {
            val message = withContext(Dispatchers.IO) {
                if (command.qrScan) {
                    command.retrySuspend(SystemClock.elapsedRealtime(), this@MainActivity) { _, _, owner ->
                        EchoMuseRuntime.executeQrScanCommand(owner)
                    }
                } else if (command.camera) {
                    command.retrySuspend(SystemClock.elapsedRealtime(), this@MainActivity) { _, params, owner ->
                        EchoMuseRuntime.executeCameraSnapshotCommand(owner, params.optString("caption"), params.optString("facing", "front"))
                    }
                } else {
                    command.retry(SystemClock.elapsedRealtime(), this@MainActivity) { name, params, owner ->
                        EchoMuseRuntime.executeDeviceCommand(name, params, owner)
                    }
                }
            }
            showCommandResult(message)
        }
    }

    private fun openCommandSettings(command: CommandPermissions.Pending): Boolean {
        if (command.camera) {
            // Runtime permission dialog; onResume retries the snapshot once after the answer.
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_PERMISSION)
            return true
        }
        val intent = if (command.brightness) {
            Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
        } else {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                ComponentName(this, MediaAccessService::class.java).flattenToString(),
            )
        }
        return try {
            startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun showCommandResult(message: String) {
        commandBanner?.let { rootFrame.removeView(it) }
        val banner = label(message, 18, true).apply {
            setTextColor(ink)
            background = roundedBg(mint, dp(25).toFloat())
            setPadding(dp(20), dp(10), dp(20), dp(10))
            maxWidth = resources.displayMetrics.widthPixels - dp(40)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        commandBanner = banner
        val layout = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        layout.bottomMargin = dp(32)
        rootFrame.addView(banner, layout)
        banner.postDelayed({
            if (commandBanner === banner) {
                rootFrame.removeView(banner)
                commandBanner = null
            }
        }, 5_000L)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyImmersiveFullscreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::settingsOverlay.isInitialized && settingsOverlay.visibility == View.VISIBLE) {
            settingsOverlay.visibility = View.GONE
            return
        }
        val st = EchoMuseRuntime.state.value
        when (st.effectiveStage) {
            ScreenStage.CALL -> {
                EchoMuseRuntime.hangupCall("back_button")
                return
            }
            ScreenStage.SETUP -> {
                if (st.setupOverrideStep != null && st.hasSdkToken && st.isPaired) {
                    EchoMuseRuntime.openSetupStep(null)
                    return
                }
            }
            ScreenStage.STANDBY -> {
                // Ignore Back on STANDBY so the resident display never leaves the screen.
                return
            }
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onPause() {
        EchoMuseRuntime.commandPermissions.openSettings = null
        resumed = false
        EchoMuseRuntime.activityResumed = false
        try {
            android.nfc.NfcAdapter.getDefaultAdapter(this)?.disableReaderMode(this)
        } catch (_: Exception) {
        }
        super.onPause()
        walk.stop()
        stopCallSway()
        releaseClip()
    }

    override fun onDestroy() {
        releaseClip()
        EchoMuseRuntime.attachVideoSurface(null)
        callLiveSurface?.release()
        callLiveSurface = null
        clockJob?.cancel()
        chatDialog?.dismiss()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun applyImmersiveFullscreen() {
        window.insetsController?.let { ctrl ->
            ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val required = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
        }
        val needed = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_PERMISSIONS)
        } else {
            EchoMuseRuntime.refreshPermissions()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        EchoMuseRuntime.refreshPermissions()
        ensureResidentService()
    }

    private fun buildLayout() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(0xFF11172E.toInt())
        }

        standbyContainer = buildStandbyLayout()
        callContainer = buildCallLayout()
        setupContainer = buildSetupLayout()
        suspendedPanel = buildSuspendedLayout()
        settingsOverlay = buildSettingsOverlay()

        perimeterView = PerimeterFrameView(this)
        dimScrimView = View(this).apply {
            setBackgroundColor(0x66000000)
            visibility = View.GONE
            isClickable = false
        }

        rootFrame.addView(standbyContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(callContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(setupContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(suspendedPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(settingsOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(perimeterView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(dimScrimView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        setContentView(rootFrame)
        updateClockText()
    }

    private val mint = 0xFF9AF4E3.toInt()
    private val ink = 0xFF072E36.toInt()

    private fun label(value: String, size: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, size.toFloat())
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        includeFontPadding = false
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun TextView.icon(id: Int, size: Int, color: Int = Color.WHITE) {
        val image = getDrawable(id)!!.mutate()
        image.setTint(color)
        image.setBounds(0, 0, dp(size), dp(size))
        compoundDrawablePadding = dp(6)
        setCompoundDrawables(image, null, null, null)
    }

    // Portrait phone layout: positions are computed from the actual display size.
    private fun FrameLayout.place(view: View, x: Int, y: Int, w: Int, h: Int) {
        addView(view, FrameLayout.LayoutParams(w, h).apply { leftMargin = x; topMargin = y })
    }

    private fun roundButton(id: Int, description: String, action: () -> Unit) = label("", 1).apply {
        background = roundedBg(0x12FFFFFF, dp(27).toFloat(), 0x2BFFFFFF, 1)
        icon(id, 26)
        setPadding(dp(14), 0, dp(14), 0)
        contentDescription = description
        setOnClickListener { action() }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) walk.touch(true)
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            walk.touch(false)
        }
        return handled
    }

    private fun buildSuspendedLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        val margin = dp(20)
        addView(ImageView(context).apply {
            setImageResource(R.drawable.lake)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }, MATCH_PARENT, MATCH_PARENT)
        addView(View(context).apply { setBackgroundColor(0xB509152D.toInt()) }, MATCH_PARENT, MATCH_PARENT)
        place(label(getString(R.string.app_name), 22, true).apply {
            icon(R.drawable.ic_wave, 30, mint)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
        }, margin, dp(24), w - margin * 2 - dp(66), dp(54))
        place(roundButton(R.drawable.ic_gear, getString(R.string.cd_settings)) {
            renderSettings(EchoMuseRuntime.state.value)
            settingsOverlay.visibility = View.VISIBLE
        }, w - margin - dp(54), dp(24), dp(54), dp(54))
        val top = (h * 0.26f).toInt()
        place(label(getString(R.string.suspended_title), 36, true).apply { maxLines = 2 },
            margin, top, w - margin * 2, dp(104))
        place(label(getString(R.string.suspended_subtitle), 22).apply { maxLines = 2 },
            margin, top + dp(112), w - margin * 2, dp(76))
        place(label("muse.ai", 64, true).apply { setTextColor(mint) },
            margin, top + dp(204), w - margin * 2, dp(96))
        place(label(getString(R.string.suspended_footer), 18).apply { maxLines = 2 },
            margin, h - dp(104), w - margin * 2, dp(64))
    }

    private fun buildStandbyLayout() = FrameLayout(this).apply {
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        val margin = dp(20)
        val lake = ImageView(context).apply {
            setImageResource(R.drawable.lake)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        standbyLake = lake
        addView(lake, MATCH_PARENT, MATCH_PARENT)
        standbyBackground = RoomBackgroundView(context)
        addView(standbyBackground, MATCH_PARENT, MATCH_PARENT)
        val shade = View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x660A1536, 0x000A1536, 0x990B1639.toInt()))
            alpha = 0f
        }
        addView(shade, MATCH_PARENT, MATCH_PARENT)
        val panel = FrameLayout(context).apply { clipChildren = false }
        addView(panel, MATCH_PARENT, MATCH_PARENT)
        val brand = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            chatLabel = label(getString(R.string.app_name), 22, true).apply {
                icon(R.drawable.ic_wave, 30, mint)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(chatLabel, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            micState = label("", 15, true).apply { setPadding(dp(8), 0, 0, 0) }
            addView(micState)
            batteryView = label("", 15, true).apply {
                setPadding(dp(8), 0, 0, 0)
                setTextColor(0xFFB4C1DF.toInt())
            }
            addView(batteryView)
        }
        panel.place(brand, margin, dp(24), w - margin * 2 - dp(124), dp(54))
        standbyNightBtn = roundButton(R.drawable.ic_moon, getString(R.string.cd_night_mode)) { EchoMuseRuntime.toggleNightDim() }
        panel.place(standbyNightBtn, w - margin - dp(118), dp(24), dp(54), dp(54))
        val gear = roundButton(R.drawable.ic_gear, getString(R.string.cd_settings)) {
            walk.stop()
            renderSettings(EchoMuseRuntime.state.value)
            settingsOverlay.visibility = View.VISIBLE
        }
        panel.place(gear, w - margin - dp(54), dp(24), dp(54), dp(54))
        // Smaller than before so the avatar has a stage to wander around in,
        // and so the dashboard/notice/timer cards fit below the clock.
        val portraitSize = minOf(w - margin * 2 - dp(72), (h * 0.30f).toInt(), dp(280))
        val portraitY = dp(96)
        val portrait = FrameLayout(context).apply {
            background = roundedBg(0x17FFFFFF, portraitSize / 2f)
        }
        panel.place(portrait, (w - portraitSize) / 2, portraitY, portraitSize, portraitSize)
        val rim = View(context).apply { background = roundedBg(0x75FFFFFF, (portraitSize - dp(16)) / 2f) }
        portrait.place(rim, dp(8), dp(8), portraitSize - dp(16), portraitSize - dp(16))
        val cardSize = portraitSize - dp(24)
        standbyPrimaryCard = object : FrameLayout(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                    kotlin.math.hypot(event.x - width / 2f, event.y - height / 2f) > width / 2f) return false
                return super.dispatchTouchEvent(event)
            }
        }.apply {
            background = roundedBg(Color.WHITE, cardSize / 2f)
            outlineProvider = roundedOutline(cardSize / 2f)
            clipToOutline = true
            contentDescription = getString(R.string.cd_talk_with_muse)
        }
        portrait.place(standbyPrimaryCard, dp(12), dp(12), cardSize, cardSize)
        val inner = (cardSize * 0.88f).toInt()
        val innerOffset = (cardSize - inner) / 2
        standbyAvatarImage = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        standbyPrimaryCard.place(standbyAvatarImage, innerOffset, innerOffset, inner, inner)
        standbyAvatarVideo = avatarVideo()
        standbyPrimaryCard.place(standbyAvatarVideo, innerOffset, innerOffset, inner, inner)
        standbyPrimaryTitle = label("", 21, true).apply {
            setTextColor(ink)
            setPadding(dp(36), 0, dp(36), 0)
        }
        standbyPrimaryCard.addView(standbyPrimaryTitle, MATCH_PARENT, MATCH_PARENT)
        val stageBottom = portraitY + portraitSize + dp(24)
        val clockY = stageBottom + dp(8)
        val clock = FrameLayout(context).apply {
            clockTextView = label("", 68).apply {
                typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                letterSpacing = -0.04f
                gravity = Gravity.CENTER
            }
            place(clockTextView, 0, 0, w - margin * 2, dp(88))
            dateTextView = label("", 19).apply { gravity = Gravity.CENTER }
            place(dateTextView, 0, dp(88), w - margin * 2, dp(28))
            pinnedNoticeView = label("", 15).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            place(pinnedNoticeView, 0, dp(116), w - margin * 2, dp(24))
        }
        panel.place(clock, margin, clockY, w - margin * 2, dp(144))
        // Cards (notice, timer, dashboard) between clock and talk button,
        // on the 8dp grid from the design-learning preferences.
        val cardsY = clockY + dp(152)
        // Reserve the apps button row (h-164..h-116) and talk button
        // below: cards must end above the apps button, not under it.
        val cardsBottom = h - dp(172)
        cardsHeightDp = ((cardsBottom - cardsY) / resources.displayMetrics.density).toInt()
        standbyCards = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        panel.place(standbyCards, margin, cardsY, w - margin * 2, (cardsBottom - cardsY).coerceAtLeast(0))
        fun card(): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            visibility = View.GONE
        }
        fun cardTitle(size: Int) = label("", size, true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        noticeCard = card()
        noticeTitle = cardTitle(18)
        noticeBody = label("", 15).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        noticeCard.addView(noticeTitle)
        noticeCard.addView(noticeBody)
        standbyCards.addView(noticeCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = dp(StandbyLayoutMath.CARD_GAP_DP)
        })
        timerCard = card()
        timerText = cardTitle(20)
        timerCard.addView(timerText)
        standbyCards.addView(timerCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = dp(StandbyLayoutMath.CARD_GAP_DP)
        })
        dashboardCard = card()
        dashboardTitle = cardTitle(17)
        dashboardLines = label("", 15).apply {
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        dashboardCard.addView(dashboardTitle)
        dashboardCard.addView(dashboardLines)
        standbyCards.addView(dashboardCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        // Camera-watching indicator and wave greeting bubble.
        cameraWatchView = label(getString(R.string.standby_camera_watching), 13, true).apply {
            setTextColor(0xFFFFD38A.toInt())
            background = roundedBg(0x66000000, dp(16).toFloat())
            setPadding(dp(12), dp(4), dp(12), dp(4))
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        panel.place(cameraWatchView, margin, dp(88), dp(160), dp(32))
        waveBubble = label(getString(R.string.standby_wave_greeting), 17, true).apply {
            setTextColor(ink)
            background = roundedBg(Color.WHITE, dp(20).toFloat())
            setPadding(dp(16), dp(8), dp(16), dp(8))
            gravity = Gravity.CENTER
            visibility = View.GONE
            alpha = 0f
        }
        panel.place(waveBubble, w - margin - dp(168), portraitY + dp(8), dp(168), dp(48))
        talk = label("", 22, true).apply {
            setTextColor(ink)
            maxLines = 1
            setOnClickListener { standbyPrimaryCard.performClick() }
        }
        panel.place(talk, margin, h - dp(104), w - margin * 2, dp(64))
        val appsButton = label(getString(R.string.standby_apps), 15, true).apply {
            background = roundedBg(0x12FFFFFF, dp(24).toFloat(), 0x2BFFFFFF, 1)
            setPadding(dp(18), 0, dp(18), 0)
            gravity = Gravity.CENTER
            setOnClickListener { showAppList() }
        }
        panel.place(appsButton, margin, h - dp(164), dp(110), dp(48))
        // Wander bounds keep the portrait inside the stage: clear of the
        // header above, the clock below, and the screen edges sideways.
        val maxDx = ((w - portraitSize) / 2 - dp(10)).coerceAtLeast(0).toFloat()
        val minDy = (dp(92) - portraitY).toFloat()
        val maxDy = (stageBottom - portraitSize - portraitY).coerceAtLeast(0).toFloat()
        walk = StandbyMotion(panel, standbyBackground, shade, portrait, clock, talk,
            listOf(gear, standbyNightBtn, brand), maxDx, minDy, maxDy)
    }

    private fun buildCallLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        setBackgroundColor(0xFF11172E.toInt())
        callBackground = RoomBackgroundView(context)
        addView(callBackground, MATCH_PARENT, MATCH_PARENT)
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        val margin = dp(20)
        callName = label("", 22, true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            icon(R.drawable.ic_wave, 30, mint)
        }
        place(callName, margin, dp(24), (w * 0.58f).toInt(), dp(54))
        callMode = label("", 16).apply {
            setTextColor(0xFFB4C1DF.toInt())
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 1
        }
        place(callMode, w - margin - (w * 0.34f).toInt(), dp(24), (w * 0.34f).toInt(), dp(54))
        val orb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = dp(200).toFloat()
            setGradientCenter(.65f, .28f)
            colors = intArrayOf(0xFFD3FFF7.toInt(), 0xFF47C9D6.toInt(), 0xFF6158C7.toInt(), 0xFFFFABAF.toInt())
        }
        val avatarSize = minOf(w - margin * 2, (h * 0.36f).toInt(), dp(340))
        val avatarY = dp(92)
        val callBodyFrame = FrameLayout(context).apply {
            callAvatarFrame = this
            outlineProvider = roundedOutline(avatarSize / 2f)
            clipToOutline = true
        }
        place(callBodyFrame, (w - avatarSize) / 2, avatarY, avatarSize, avatarSize)
        callLiveVideoView = TextureView(context).apply {
            visibility = View.GONE
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, vw: Int, vh: Int) {
                    callLiveSurface?.release()
                    val surf = Surface(st)
                    callLiveSurface = surf
                    EchoMuseRuntime.attachVideoSurface(surf)
                    if (lastLiveVideoW > 0 && lastLiveVideoH > 0) {
                        applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
                    }
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, vw: Int, vh: Int) {
                    if (lastLiveVideoW > 0 && lastLiveVideoH > 0) {
                        applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
                    }
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    EchoMuseRuntime.attachVideoSurface(null)
                    callLiveSurface?.release()
                    callLiveSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        val videoBackdrop = View(context).apply { setBackgroundColor(Color.WHITE) }
        callBodyFrame.addView(videoBackdrop, MATCH_PARENT, MATCH_PARENT)
        val liveInset = (avatarSize * 0.10f).toInt()
        callBodyFrame.place(callLiveVideoView, liveInset, liveInset, avatarSize - liveInset * 2, avatarSize - liveInset * 2)
        callLiveVideoCover = View(context).apply { setBackgroundColor(Color.WHITE) }
        callBodyFrame.addView(callLiveVideoCover, MATCH_PARENT, MATCH_PARENT)
        val inner = (avatarSize * 0.88f).toInt()
        val innerOffset = (avatarSize - inner) / 2
        callAvatarImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
        }
        callBodyFrame.place(callAvatarImage, innerOffset, innerOffset, inner, inner)
        callAvatarVideo = avatarVideo()
        callBodyFrame.place(callAvatarVideo, innerOffset, innerOffset, inner, inner)
        stageVisualizer = StageVisualizerView(context).apply { background = orb }
        callBodyFrame.addView(stageVisualizer, MATCH_PARENT, MATCH_PARENT)
        val headerY = avatarY + avatarSize + dp(12)
        callHeaderText = label("", 21, true).apply {
            gravity = Gravity.CENTER
            setTextColor(mint)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        place(callHeaderText, margin, headerY, w - margin * 2, dp(42))
        val captionY = headerY + dp(48)
        val captionH = (h - captionY - dp(116)).coerceAtLeast(dp(80))
        captionScrollView = ScrollView(context).apply {
            setPadding(0, dp(4), 0, dp(4))
            isVerticalScrollBarEnabled = true
            setOnTouchListener { _, ev ->
                if (ev.action == MotionEvent.ACTION_MOVE || ev.action == MotionEvent.ACTION_DOWN) {
                    userScrolledUp = true
                    jumpLatestBtn.visibility = View.VISIBLE
                    scheduleAutoScrollResume()
                }
                false
            }
            captionTextView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setLineSpacing(dp(6).toFloat(), 1.15f)
                setTextColor(0xFFFFFFFF.toInt())
            }
            addView(captionTextView, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        place(captionScrollView, margin, captionY, w - margin * 2, captionH)
        jumpLatestBtn = TextView(context).apply {
            text = getString(R.string.call_jump_latest)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF0B0E14.toInt())
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedBg(0xFF38BDF8.toInt(), dp(20).toFloat())
            visibility = View.GONE
            setOnClickListener {
                userScrolledUp = false
                visibility = View.GONE
                captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
            }
        }
        place(jumpLatestBtn, w - margin - dp(150), captionY + captionH - dp(58), dp(150), dp(48))
        val buttonW = (w - margin * 2 - dp(12)) / 2
        val buttonY = h - dp(96)
        bargeInBtn = label(getString(R.string.call_barge_in), 20, true).apply {
            setTextColor(ink)
            background = roundedBg(mint, dp(32).toFloat())
            maxLines = 1
            setOnClickListener {
                if (EchoMuseRuntime.state.value.callPhase == CallPhase.SPEAKING) EchoMuseRuntime.bargeInCall()
            }
        }
        place(bargeInBtn, margin, buttonY, buttonW, dp(64))
        val hangup = label(getString(R.string.call_hangup), 21, true).apply {
            background = roundedBg(0xFFFA686D.toInt(), dp(32).toFloat())
            setTextColor(0xFF240D14.toInt())
            icon(R.drawable.ic_phone, 24, 0xFF240D14.toInt())
            setPadding(dp(16), 0, dp(16), 0)
            maxLines = 1
            setOnClickListener { EchoMuseRuntime.hangupCall() }
        }
        place(hangup, margin + buttonW + dp(12), buttonY, buttonW, dp(64))
    }

    private fun buildSetupLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        val margin = dp(20)
        setupStepHeader = label("", 26, true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        place(setupStepHeader, margin, dp(24), w - margin * 2 - dp(66), dp(54))
        setupCloseBtn = roundButton(R.drawable.ic_close, getString(R.string.cd_back_to_standby)) { EchoMuseRuntime.openSetupStep(null) }
        place(setupCloseBtn, w - margin - dp(54), dp(24), dp(54), dp(54))
        setupTitle = label("", 24, true).apply { maxLines = 2 }
        place(setupTitle, margin, dp(96), w - margin * 2, dp(72))
        setupStatus = label("", 18).apply {
            setTextColor(mint)
            maxLines = 4
        }
        place(setupStatus, margin, dp(176), w - margin * 2, dp(96))
        setupHelpTitle = label("", 19, true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
        }
        place(setupHelpTitle, margin, dp(284), w - margin * 2, dp(36))
        setupHelp = label("", 17).apply {
            setTextColor(0xFFD4DAEF.toInt())
            setLineSpacing(dp(5).toFloat(), 1f)
            gravity = Gravity.START or Gravity.TOP
        }
        place(setupHelp, margin, dp(324), w - margin * 2, (h - dp(324) - dp(244)).coerceAtLeast(dp(80)))
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        setupPrimaryBtn = label("", 19, true).apply {
            setTextColor(ink)
            setPadding(dp(20), 0, dp(20), 0)
            maxLines = 2
        }
        actions.addView(setupPrimaryBtn, LinearLayout.LayoutParams(MATCH_PARENT, dp(60)).apply { bottomMargin = dp(12) })
        setupSecondaryBtn = label("", 18, true).apply {
            background = roundedBg(0x12FFFFFF, dp(28).toFloat(), 0x2BFFFFFF, 1)
            setPadding(dp(20), 0, dp(20), 0)
            maxLines = 2
        }
        actions.addView(
            setupSecondaryBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, dp(56)).apply { bottomMargin = dp(12) },
        )
        setupTertiaryBtn = label("", 18, true).apply {
            background = roundedBg(0x12FFFFFF, dp(28).toFloat(), 0x2BFFFFFF, 1)
            setPadding(dp(20), 0, dp(20), 0)
            maxLines = 2
            visibility = View.GONE
        }
        actions.addView(setupTertiaryBtn, LinearLayout.LayoutParams(MATCH_PARENT, dp(56)))
        place(actions, margin, h - dp(236), w - margin * 2, dp(208))
    }

    /** Minimal app drawer for kiosk/home use; launching stays optional. */
    private fun showAppList() {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = try {
            packageManager.queryIntentActivities(intent, 0)
                .filter { it.activityInfo.packageName != packageName }
                .sortedBy { it.loadLabel(packageManager).toString() }
                .take(40)
        } catch (_: Exception) {
            emptyList()
        }
        if (apps.isEmpty()) return
        val labels = apps.map { it.loadLabel(packageManager).toString() }.toTypedArray()
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.standby_apps))
            .setItems(labels) { _, which ->
                val info = apps[which].activityInfo
                try {
                    startActivity(
                        Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_LAUNCHER)
                            .setClassName(info.packageName, info.name)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: Exception) {
                }
            }
            .show()
    }

    private fun buildSettingsOverlay() = FrameLayout(this).apply {
        val overlay = this
        setBackgroundColor(0xFF11172E.toInt())
        visibility = View.GONE
        isClickable = true
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        val margin = dp(20)
        place(label(getString(R.string.settings_title), 26, true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }, margin, dp(24), w - margin * 2 - dp(66), dp(54))
        place(roundButton(R.drawable.ic_close, getString(R.string.cd_close)) { overlay.visibility = View.GONE },
            w - margin - dp(54), dp(24), dp(54), dp(54))
        val scroll = ScrollView(context).apply {
            setPadding(margin, 0, margin, dp(28))
            clipToPadding = false
        }
        place(scroll, 0, dp(88), w, h - dp(88))
        val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(container, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        var firstRow = true
        fun row(title: String): LinearLayout {
            if (!firstRow) {
                container.addView(View(context).apply { setBackgroundColor(0x21FFFFFF) },
                    LinearLayout.LayoutParams(MATCH_PARENT, 1))
            }
            firstRow = false
            val block = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(16), 0, dp(16))
            }
            block.addView(label(title, 20).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(34)))
            val controls = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            block.addView(controls, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
            container.addView(block, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            return controls
        }
        fun LinearLayout.option(name: String, action: () -> Unit): TextView {
            val button = label(name, 17, true).apply {
                setPadding(dp(18), 0, dp(18), 0)
                background = roundedBg(0x12FFFFFF, dp(24).toFloat(), 0x2BFFFFFF, 1)
                maxLines = 1
                setOnClickListener { action() }
            }
            addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)).apply { marginEnd = dp(10) })
            return button
        }
        chatButton = row(getString(R.string.settings_row_chat)).option("") { showChatPicker() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val modes = row(getString(R.string.settings_row_call_mode))
        modeButtons = listOf(getString(R.string.settings_mode_voice), getString(R.string.settings_mode_video)).mapIndexed { index, name ->
            modes.option(name) {
                if (EchoMuseRuntime.state.value.videoCallEnabled != (index == 1)) EchoMuseRuntime.toggleVideoCallMode()
            }
        }
        val backgrounds = row(getString(R.string.settings_row_background))
        // Five choices do not fit one row on a phone, so allow wrapping rows.
        backgrounds.orientation = LinearLayout.VERTICAL
        val backgroundRow1 = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val backgroundRow2 = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        backgrounds.addView(backgroundRow1)
        backgrounds.addView(backgroundRow2, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        backgroundButtons = listOf(
            BackgroundMode.AUTO to getString(R.string.settings_background_auto),
            BackgroundMode.ROOM to getString(R.string.settings_background_room),
            BackgroundMode.NIGHT to getString(R.string.settings_background_night),
            BackgroundMode.SAKURA to getString(R.string.settings_background_sakura),
            BackgroundMode.LAKE to getString(R.string.settings_background_lake),
        ).mapIndexed { index, (mode, name) ->
            val parent = if (index < 3) backgroundRow1 else backgroundRow2
            mode to parent.option(name) { setBackgroundMode(mode) }
        }.toMap()
        wakeSwitch = android.widget.Switch(context).apply {
            contentDescription = getString(R.string.cd_wake_listening)
            thumbTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(mint, Color.LTGRAY))
            switchMinWidth = dp(56)
            setOnClickListener { EchoMuseRuntime.setWakeWordEnabled(isChecked) }
        }
        row(getString(R.string.settings_row_wake)).addView(wakeSwitch, dp(72), dp(52))
        val sensitivity = row(getString(R.string.settings_row_sensitivity))
        sensitivityButtons = mapOf(
            WakeSensitivity.LOW to getString(R.string.settings_sensitivity_low),
            WakeSensitivity.DEFAULT to getString(R.string.settings_sensitivity_default),
            WakeSensitivity.HIGH to getString(R.string.settings_sensitivity_high),
        ).mapValues { (level, name) ->
            sensitivity.option(name) { EchoMuseRuntime.setWakeSensitivity(level) }
        }
        fun featureSwitch(description: String, action: (Boolean) -> Unit): android.widget.Switch =
            android.widget.Switch(context).apply {
                contentDescription = description
                thumbTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(mint, Color.LTGRAY))
                switchMinWidth = dp(56)
                setOnClickListener { action(isChecked) }
            }
        faceSwitch = featureSwitch(getString(R.string.settings_row_face)) {
            EchoMuseRuntime.setFaceReactionEnabled(it)
        }
        row(getString(R.string.settings_row_face)).addView(faceSwitch, dp(72), dp(52))
        autoBrightnessSwitch = featureSwitch(getString(R.string.settings_row_auto_brightness)) {
            EchoMuseRuntime.setAutoBrightnessEnabled(it)
        }
        row(getString(R.string.settings_row_auto_brightness)).addView(autoBrightnessSwitch, dp(72), dp(52))
        reducedMotionSwitch = featureSwitch(getString(R.string.settings_row_reduced_motion)) {
            EchoMuseRuntime.setReducedMotionEnabled(it)
        }
        row(getString(R.string.settings_row_reduced_motion)).addView(reducedMotionSwitch, dp(72), dp(52))
        // Background residency: battery-optimization exemption, notification
        // permission, and the screen-off wake lock. Status text and its
        // action stack vertically so a portrait phone stays uncrowded.
        fun statusBlock(
            titleRes: Int,
            actionRes: Int,
            action: () -> Unit,
        ): Pair<TextView, TextView> {
            val controls = row(getString(titleRes))
            controls.orientation = LinearLayout.VERTICAL
            controls.gravity = Gravity.START
            val status = label("", 15).apply {
                setTextColor(0xFFB4C1DF.toInt())
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                maxLines = 3
            }
            controls.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            val button = controls.option(getString(actionRes)) { action() }.apply {
                (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10)
            }
            return status to button
        }
        val batteryBlock = statusBlock(
            R.string.settings_row_background_resident,
            R.string.settings_background_battery_action,
        ) {
            try {
                startActivity(BackgroundStatus.batteryOptimizationRequestIntent(this@MainActivity))
            } catch (_: Exception) {
                try {
                    startActivity(BackgroundStatus.batteryOptimizationListIntent())
                } catch (_: Exception) {
                }
            }
        }
        batteryOptStatus = batteryBlock.first
        batteryOptButton = batteryBlock.second
        val notificationBlock = statusBlock(
            R.string.settings_row_notifications,
            R.string.settings_notifications_action,
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_PERMISSIONS,
                )
            } else {
                try {
                    startActivity(BackgroundStatus.notificationSettingsIntent(this@MainActivity))
                } catch (_: Exception) {
                }
            }
        }
        notificationStatus = notificationBlock.first
        notificationButton = notificationBlock.second
        keepAwakeSwitch = featureSwitch(getString(R.string.settings_row_keep_awake)) {
            EchoMuseRuntime.setBackgroundKeepAwakeEnabled(it)
        }
        val keepAwakeControls = row(getString(R.string.settings_row_keep_awake))
        keepAwakeControls.orientation = LinearLayout.VERTICAL
        keepAwakeControls.gravity = Gravity.START
        keepAwakeControls.addView(keepAwakeSwitch, dp(72), dp(52))
        keepAwakeControls.addView(
            label(getString(R.string.settings_keep_awake_note), 14).apply {
                setTextColor(0xFFB4C1DF.toInt())
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                maxLines = 3
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) },
        )
        // --- Extra features section ---
        val notifApps = row(getString(R.string.settings_row_notif_apps))
        notifApps.orientation = LinearLayout.VERTICAL
        notifApps.gravity = Gravity.START
        val notifAppRow1 = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val notifAppRow2 = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        notifApps.addView(notifAppRow1)
        notifApps.addView(
            notifAppRow2,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) },
        )
        notifAppButtons = NotificationFilter.WHITELIST_APPS.mapIndexed { index, (pkg, label) ->
            val parent = if (index < 3) notifAppRow1 else notifAppRow2
            pkg to parent.option(label) {
                val current = EchoMuseRuntime.state.value.notifWhitelist
                EchoMuseRuntime.setNotifWhitelistApp(pkg, pkg !in current)
            }
        }.toMap()
        notifCardSwitch = featureSwitch(getString(R.string.settings_row_notif_card)) {
            EchoMuseRuntime.setNotifCardEnabled(it)
        }
        row(getString(R.string.settings_row_notif_card)).addView(notifCardSwitch, dp(72), dp(52))
        notifForwardSwitch = featureSwitch(getString(R.string.settings_row_notif_forward)) {
            EchoMuseRuntime.setNotifForwardEnabled(it)
        }
        row(getString(R.string.settings_row_notif_forward)).addView(notifForwardSwitch, dp(72), dp(52))
        powerReportSwitch = featureSwitch(getString(R.string.settings_row_power_report)) {
            EchoMuseRuntime.setPowerReportEnabled(it)
        }
        row(getString(R.string.settings_row_power_report)).addView(powerReportSwitch, dp(72), dp(52))
        sensorSwitch = featureSwitch(getString(R.string.settings_row_sensor)) {
            EchoMuseRuntime.setSensorReactionEnabled(it)
        }
        row(getString(R.string.settings_row_sensor)).addView(sensorSwitch, dp(72), dp(52))
        ttsReadoutSwitch = featureSwitch(getString(R.string.settings_row_tts_readout)) {
            EchoMuseRuntime.setTtsReadoutEnabled(it)
        }
        row(getString(R.string.settings_row_tts_readout)).addView(ttsReadoutSwitch, dp(72), dp(52))
        motionSwitch = featureSwitch(getString(R.string.settings_row_motion)) {
            EchoMuseRuntime.setMotionWatchEnabled(it)
        }
        val motionControls = row(getString(R.string.settings_row_motion))
        motionControls.addView(motionSwitch, dp(72), dp(52))
        motionSensitivityButton = motionControls.option("") {
            EchoMuseRuntime.cycleMotionSensitivity()
        }
        bleSwitch = featureSwitch(getString(R.string.settings_row_ble)) {
            EchoMuseRuntime.setBlePresenceEnabled(it)
        }
        val bleControls = row(getString(R.string.settings_row_ble))
        bleControls.orientation = LinearLayout.VERTICAL
        bleControls.gravity = Gravity.START
        bleControls.addView(bleSwitch, dp(72), dp(52))
        bleTargetStatus = label("", 15).apply {
            setTextColor(0xFFB4C1DF.toInt())
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 2
        }
        bleControls.addView(
            bleTargetStatus,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) },
        )
        bleControls.option(getString(R.string.settings_ble_target_action)) {
            val input = android.widget.EditText(context).apply {
                setText(EchoMuseRuntime.state.value.bleTarget)
                hint = "Pixel / AA:BB:CC:DD:EE:FF"
                setTextColor(Color.WHITE)
            }
            AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(getString(R.string.settings_ble_target_action))
                .setView(input)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    EchoMuseRuntime.setBleTarget(input.text.toString())
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(10)
        }
        val nfcBlock = statusBlock(R.string.settings_row_nfc, R.string.settings_dnd_action) {
            try {
                startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
            } catch (_: Exception) {
            }
        }
        nfcStatus = nfcBlock.first
        nfcSwitch = featureSwitch(getString(R.string.settings_row_nfc_mode)) {
            EchoMuseRuntime.setNfcModeEnabled(it)
        }
        row(getString(R.string.settings_row_nfc_mode)).addView(nfcSwitch, dp(72), dp(52))
        val nfcRegister = row(getString(R.string.settings_row_nfc_register))
        nfcRegister.option(getString(R.string.settings_nfc_register_study)) {
            EchoMuseRuntime.registerLastNfcTag("study")
        }
        nfcRegister.option(getString(R.string.settings_nfc_register_sleep)) {
            EchoMuseRuntime.registerLastNfcTag("sleep")
        }
        nfcRegister.option(getString(R.string.settings_nfc_register_normal)) {
            EchoMuseRuntime.registerLastNfcTag("normal")
        }
        val usbBlock = statusBlock(R.string.settings_row_usb, R.string.settings_dnd_action) {
            try {
                startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
            } catch (_: Exception) {
            }
        }
        usbStatus = usbBlock.first
        val dndBlock = statusBlock(
            R.string.settings_row_dnd,
            R.string.settings_dnd_action,
        ) {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            } catch (_: Exception) {
            }
        }
        dndStatus = dndBlock.first
        dndButton = dndBlock.second
        val homeBlock = statusBlock(
            R.string.settings_row_home,
            R.string.settings_home_action,
        ) {
            try {
                val roleManager = getSystemService(android.app.role.RoleManager::class.java)
                if (roleManager?.isRoleAvailable(android.app.role.RoleManager.ROLE_HOME) == true &&
                    roleManager.isRoleHeld(android.app.role.RoleManager.ROLE_HOME) != true
                ) {
                    @Suppress("DEPRECATION")
                    startActivityForResult(
                        roleManager.createRequestRoleIntent(android.app.role.RoleManager.ROLE_HOME),
                        REQ_HOME_ROLE,
                    )
                }
            } catch (_: Exception) {
            }
        }
        homeStatus = homeBlock.first
        homeStatus.text = getString(R.string.settings_home_status)
        val speechBlock = statusBlock(
            R.string.settings_row_speech,
            R.string.settings_speech_action,
        ) {
            overlay.visibility = View.GONE
            startLocalSpeechRecognition()
        }
        speechStatus = speechBlock.first
        val accessibilityBlock = statusBlock(
            R.string.settings_row_accessibility,
            R.string.settings_accessibility_action,
        ) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
            }
        }
        accessibilityStatus = accessibilityBlock.first.apply { maxLines = 6 }
        val featureRow = row("機能の状態")
        featureRow.orientation = LinearLayout.VERTICAL
        featureRow.gravity = Gravity.START
        featureStatus = label("", 14).apply {
            setTextColor(0xFFFFC9A3.toInt())
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 4
        }
        featureRow.addView(featureStatus, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val pairing = row(getString(R.string.settings_row_pairing))
        pairStatus = label("", 15).apply {
            setTextColor(0xFFB4C1DF.toInt())
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 2
        }
        pairing.addView(pairStatus, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        pairing.option(getString(R.string.settings_action_repair)) {
            overlay.visibility = View.GONE
            EchoMuseRuntime.openSetupStep(2)
        }
        val token = row(getString(R.string.settings_row_token))
        tokenStatus = label("", 15).apply {
            setTextColor(0xFFB4C1DF.toInt())
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 2
        }
        token.addView(tokenStatus, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        token.option(getString(R.string.settings_action_change)) {
            overlay.visibility = View.GONE
            showTokenInputDialog()
        }
    }

    private fun AlertDialog.Builder.showChatDialog() {
        chatDialog = show().apply {
            getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(mint)
            getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(Color.WHITE)
            getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(mint)
            setOnDismissListener { if (chatDialog === it) chatDialog = null }
        }
    }

    private fun showChatPicker() {
        val state = EchoMuseRuntime.state.value
        val chats = state.chats ?: return
        val keys = listOf(ChatTargets.MAIN) + chats.threads.keys
        val labels = (listOf(getString(R.string.chat_main)) + chats.threads.keys).toTypedArray()
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_chat_picker_title))
            .setSingleChoiceItems(labels, keys.indexOf(chats.selected)) { dialog, index ->
                dialog.dismiss()
                applyChat(state.pairedOwnerKey, keys[index])
            }
            .setNeutralButton(getString(R.string.dialog_chat_new_button)) { _, _ -> showNewChat(state.pairedOwnerKey) }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .showChatDialog()
    }

    private fun showNewChat(owner: String) {
        val input = EditText(this).apply {
            hint = getString(R.string.dialog_new_chat_hint)
            setSingleLine()
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_new_chat_title))
            .setMessage(getString(R.string.dialog_new_chat_message, getString(R.string.chat_first_message)))
            .setView(FrameLayout(this).apply {
                setPadding(24, 8, 24, 0)
                addView(input, MATCH_PARENT, WRAP_CONTENT)
            })
            .setPositiveButton(getString(R.string.dialog_new_chat_confirm)) { _, _ -> applyChat(owner, input.text.toString(), ChatAction.CREATE_AND_SELECT) }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .showChatDialog()
    }

    private fun applyChat(owner: String, name: String, action: ChatAction = ChatAction.SELECT) {
        uiScope.launch {
            try {
                EchoMuseRuntime.changeChat(owner, name, action)
            } catch (e: CommandFailure) {
                Toast.makeText(this@MainActivity, e.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showTokenInputDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(6))
        }
        val counterText = TextView(this).apply {
            text = getString(R.string.dialog_token_counter_initial)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xFF94A3B8.toInt())
        }
        val input = EditText(this).apply {
            hint = "mgst_..."
            setText("mgst_")
            setSelection(text.length)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val str = s?.toString()?.trim() ?: ""
                    val ok = GadgetStateStore.isValidSdkToken(str)
                    counterText.text = getString(
                        if (ok) R.string.dialog_token_counter_valid else R.string.dialog_token_counter_progress,
                        str.length,
                    )
                    counterText.setTextColor(if (ok) 0xFF34D399.toInt() else 0xFF94A3B8.toInt())
                }
            })
        }
        container.addView(counterText)
        container.addView(input)

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_token_title))
            .setView(container)
            .setPositiveButton(getString(R.string.dialog_save)) { _, _ ->
                val res = EchoMuseRuntime.setSdkToken(input.text.toString())
                if (res.isFailure) {
                    val errMsg = when (val ex = res.exceptionOrNull()) {
                        is IllegalArgumentException, null -> getString(R.string.dialog_token_error_fallback)
                        else -> ex.message ?: getString(R.string.dialog_token_error_fallback)
                    }
                    AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle(getString(R.string.dialog_token_error_title))
                        .setMessage(errMsg)
                        .setPositiveButton(getString(R.string.dialog_retry_input)) { _, _ -> showTokenInputDialog() }
                        .setNegativeButton(getString(R.string.dialog_cancel), null)
                        .show()
                }
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show()
    }

    private fun updateClockText() {
        if (!::clockTextView.isInitialized) return
        val now = LocalDateTime.now()
        val timeText = TIME_FMT.format(now)
        val dateText = DateTimeFormatter.ofPattern(getString(R.string.standby_date_pattern), Locale.getDefault()).format(now)
        if (clockTextView.text.toString() != timeText) {
            clockTextView.text = timeText
        }
        if (dateTextView.text.toString() != dateText) {
            dateTextView.text = dateText
        }
    }

    private fun scheduleAutoScrollResume() {
        lastAutoScrollResetJob?.cancel()
        lastAutoScrollResetJob = uiScope.launch {
            delay(4000L)
            userScrolledUp = false
            jumpLatestBtn.visibility = View.GONE
            captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private var lastAppliedBrightness: Float? = null
    private var lastRenderedStage: ScreenStage? = null

    private fun renderState(st: EchoMuseUiState) {
        val stage = st.effectiveStage
        if (stage != ScreenStage.STANDBY || !st.isPaired) chatDialog?.dismiss()
        if (stage != lastRenderedStage) {
            lastRenderedStage = stage
            applyImmersiveFullscreen()
            if (stage == ScreenStage.CALL) {
                settingsOverlay.visibility = View.GONE
                userScrolledUp = false
                jumpLatestBtn.visibility = View.GONE
                lastLiveVideoW = 0
                lastLiveVideoH = 0
            }
        }
        val applyLowBrightness = st.nightDimEnabled && stage != ScreenStage.CALL
        dimScrimView.visibility = if (applyLowBrightness) View.VISIBLE else View.GONE
        // Manual display.set_brightness sets the system level; auto brightness
        // only overrides this window on standby, so the two never fight.
        val windowBrightness = when {
            applyLowBrightness -> 0.02f
            stage == ScreenStage.STANDBY && st.autoBrightnessEnabled &&
                st.autoBrightnessFraction >= 0f -> st.autoBrightnessFraction
            else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        if (lastAppliedBrightness == null ||
            kotlin.math.abs((lastAppliedBrightness ?: 0f) - windowBrightness) > 0.01f
        ) {
            lastAppliedBrightness = windowBrightness
            val lp = window.attributes
            lp.screenBrightness = windowBrightness
            window.attributes = lp
        }

        val sig = when {
            st.callPhase == CallPhase.CONNECTING || st.callPhase == CallPhase.WAKING_VM ->
                PerimeterFrameView.SignalMode.CONNECTING
            st.callPhase == CallPhase.LISTENING -> PerimeterFrameView.SignalMode.LISTENING
            st.callPhase == CallPhase.THINKING -> PerimeterFrameView.SignalMode.THINKING
            st.callPhase == CallPhase.SPEAKING -> PerimeterFrameView.SignalMode.SPEAKING
            st.errorSeverity == ErrorSeverity.AUTH_REQUIRED -> PerimeterFrameView.SignalMode.ERROR
            st.errorSeverity == ErrorSeverity.NETWORK_WARNING -> PerimeterFrameView.SignalMode.WARNING
            else -> PerimeterFrameView.SignalMode.OFF
        }
        perimeterView.setSignal(sig, applyLowBrightness)
        perimeterView.setCountdown(if (sig == PerimeterFrameView.SignalMode.LISTENING) st.hangupSeconds else 0)

        val showSuspended = stage == ScreenStage.STANDBY && st.suspendedVmId != null
        suspendedPanel.visibility = if (showSuspended) View.VISIBLE else View.GONE
        standbyContainer.visibility = if (stage == ScreenStage.STANDBY && !showSuspended) View.VISIBLE else View.GONE
        callContainer.visibility = if (stage == ScreenStage.CALL) View.VISIBLE else View.GONE
        setupContainer.visibility = if (stage == ScreenStage.SETUP) View.VISIBLE else View.GONE

        if (stage != ScreenStage.STANDBY || showSuspended) walk.stop()
        if (stage == ScreenStage.CALL && !st.reducedMotionEnabled) startCallSway() else stopCallSway()
        // Live H.264 and avatar clips share the hardware decoder, so release the clip first.
        if (stage == ScreenStage.SETUP || (stage == ScreenStage.CALL && st.videoCallEnabled)) releaseClip()
        ensureStillBitmapLoaded(st.avatarAssets)

        when (stage) {
            ScreenStage.STANDBY -> if (!showSuspended) renderStandby(st) else releaseClip()
            ScreenStage.CALL -> renderCall(st)
            ScreenStage.SETUP -> renderSetup(st)
        }
        if (settingsOverlay.visibility == View.VISIBLE) renderSettings(st)
    }

    private fun setBackgroundMode(mode: BackgroundMode) {
        backgroundMode = mode
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(PREF_BACKGROUND, mode.name).apply()
        applyBackground(force = true)
        if (settingsOverlay.visibility == View.VISIBLE) renderSettings(EchoMuseRuntime.state.value)
    }

    /** Applies the chosen background; AUTO re-tints itself as the hour changes. */
    private fun applyBackground(force: Boolean = false) {
        if (!::standbyBackground.isInitialized) return
        val hour = LocalDateTime.now().hour
        if (!force && hour == appliedBackgroundHour) return
        appliedBackgroundHour = hour
        val lakePhoto = backgroundMode == BackgroundMode.LAKE
        standbyLake.visibility = if (lakePhoto) View.VISIBLE else View.GONE
        standbyBackground.visibility = if (lakePhoto) View.GONE else View.VISIBLE
        standbyBackground.setScene(backgroundMode, hour)
        // On the call screen the same scene sits under a dark scrim so
        // captions and buttons stay readable; the lake photo stays standby-only.
        callBackground.setScene(if (lakePhoto) BackgroundMode.ROOM else backgroundMode, hour, true)
    }

    /** Gentle bob and tilt on the call screen; small enough to never reach the caption. */
    private fun startCallSway() {
        if (callSwayAnimator?.isStarted == true || !::callAvatarFrame.isInitialized) return
        callSwayAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 3_200L
            repeatCount = android.animation.ValueAnimator.INFINITE
            repeatMode = android.animation.ValueAnimator.REVERSE
            addUpdateListener {
                val t = it.animatedFraction
                val wave = kotlin.math.sin(t * kotlin.math.PI).toFloat()
                callAvatarFrame.translationY = -dp(7) * wave
                callAvatarFrame.translationX = dp(5) * (t - 0.5f) * 2f
                callAvatarFrame.rotation = 1.6f * (t - 0.5f) * 2f
            }
            start()
        }
    }

    private fun stopCallSway() {
        callSwayAnimator?.cancel()
        callSwayAnimator = null
        if (::callAvatarFrame.isInitialized) {
            callAvatarFrame.translationX = 0f
            callAvatarFrame.translationY = 0f
            callAvatarFrame.rotation = 0f
        }
    }

    private fun renderStandby(st: EchoMuseUiState) {
        val label = when (val selected = st.chats?.selected) {
            ChatTargets.MAIN -> getString(R.string.app_name)
            null -> getString(R.string.standby_chat_load_error)
            else -> selected
        }
        if (chatLabel.text != label) chatLabel.text = label
        val muted = st.hardwareMicMuted
        val blocked = muted && st.errorSeverity == ErrorSeverity.NONE
        standbyPrimaryCard.isEnabled = !blocked
        talk.isEnabled = !blocked
        val action = when (st.errorSeverity) {
            ErrorSeverity.AUTH_REQUIRED -> getString(R.string.standby_action_repair)
            ErrorSeverity.NETWORK_WARNING -> getString(R.string.standby_action_reconnect)
            else -> if (blocked) getString(R.string.standby_action_unmute_top) else getString(R.string.standby_action_tap_to_talk)
        }
        if (talk.text != action) {
            talk.text = action
            val inset = if (blocked || st.errorSeverity != ErrorSeverity.NONE) dp(16) else dp(48)
            talk.setPadding(inset, 0, inset, 0)
            talk.background = roundedBg(if (blocked) 0x20FFFFFF else mint, dp(32).toFloat())
            talk.setTextColor(if (blocked) Color.WHITE else ink)
            if (blocked || st.errorSeverity != ErrorSeverity.NONE) talk.setCompoundDrawables(null, null, null, null)
            else talk.icon(R.drawable.ic_mic, 28, ink)
        }
        if (micState.tag != muted) {
            micState.tag = muted
            micState.text = if (muted) getString(R.string.standby_mic_off) else ""
            micState.contentDescription = if (muted) getString(R.string.cd_mic_off) else getString(R.string.cd_mic_on)
            micState.setTextColor(0xFFFF949A.toInt())
            micState.icon(if (muted) R.drawable.ic_muted else R.drawable.ic_mic, 22,
                if (muted) 0xFFFF949A.toInt() else mint)
        }
        if (standbyNightBtn.tag != st.nightDimEnabled) {
            standbyNightBtn.tag = st.nightDimEnabled
            standbyNightBtn.icon(if (st.nightDimEnabled) R.drawable.ic_sun else R.drawable.ic_moon, 26)
            standbyNightBtn.contentDescription = if (st.nightDimEnabled) getString(R.string.cd_normal_brightness) else getString(R.string.cd_night_mode)
        }
        batteryView.text = if (st.batteryPercent >= 0) {
            getString(
                if (st.batteryCharging) R.string.standby_battery_charging else R.string.standby_battery,
                st.batteryPercent,
            )
        } else {
            ""
        }
        cameraWatchView.visibility =
            if (st.cameraWatching || st.motionWatching) View.VISIBLE else View.GONE
        if (st.pressureHpa > 0f && batteryView.text.isNotEmpty()) {
            batteryView.text = batteryView.text.toString() + "  " +
                getString(R.string.standby_pressure, st.pressureHpa.toInt())
        }
        if (st.faceWaveTick != lastWaveTick) {
            lastWaveTick = st.faceWaveTick
            if (st.faceWaveTick > 0L) playWave(st.reducedMotionEnabled)
        }
        renderStandbyCards(st)
        pinnedNoticeView.text = st.cameraStatusText.ifEmpty { st.pinnedNotice.ifEmpty { if (!st.linkConnected) st.linkStatusText else "" } }
        val hasAvatar = st.errorSeverity == ErrorSeverity.NONE && st.avatarAssets.hasAnyMedia
        standbyPrimaryTitle.visibility = if (hasAvatar) View.GONE else View.VISIBLE
        if (hasAvatar) {
            if (loadedStillBitmap != null) {
                standbyAvatarImage.setImageBitmap(loadedStillBitmap)
                standbyAvatarImage.visibility = View.VISIBLE
            } else {
                standbyAvatarImage.visibility = View.GONE
            }
            showClip(standbyAvatarVideo, st.avatarAssets.idleClip, st.avatarAssets)
            standbyPrimaryCard.setOnClickListener {
                EchoMuseRuntime.startVoiceCall()
            }
            standbyPrimaryCard.setOnLongClickListener(null)
        } else {
            releaseClip()
            standbyAvatarVideo.visibility = View.GONE
            standbyAvatarImage.visibility = View.GONE
            standbyPrimaryTitle.text = st.errorMessage.ifEmpty { st.museName } +
                if (st.errorSeverity == ErrorSeverity.NETWORK_WARNING) getString(R.string.standby_long_press_wifi) else ""
            standbyPrimaryCard.setOnClickListener {
                when (st.errorSeverity) {
                    ErrorSeverity.AUTH_REQUIRED -> EchoMuseRuntime.openSetupStep(2)
                    ErrorSeverity.NETWORK_WARNING -> EchoMuseRuntime.reconnectNow()
                    else -> EchoMuseRuntime.startVoiceCall()
                }
            }
            standbyPrimaryCard.setOnLongClickListener(null)
            if (st.errorSeverity == ErrorSeverity.NETWORK_WARNING) {
                standbyPrimaryCard.setOnLongClickListener {
                    startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                    true
                }
            }
        }
    }


    private fun cardBackground(highPriority: Boolean = false): GradientDrawable {
        // Calm time-of-day gradient (dynamic-gradient study), quiet texture
        // over flashy glow per mk's design preferences.
        val colors = CardGradient.colorsForHour(LocalDateTime.now().hour, highPriority)
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(24).toFloat()
            setStroke(1, 0x2BFFFFFF)
        }
    }

    private fun animateCardIn(view: View, reducedMotion: Boolean) {
        view.animate().cancel()
        if (reducedMotion) {
            view.alpha = 1f
            view.translationY = 0f
            return
        }
        // ui_motion / gsap_motion translated: short ease-out, transform+alpha.
        view.alpha = 0f
        view.translationY = dp(16).toFloat()
        view.animate().alpha(1f).translationY(0f)
            .setDuration(320L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun renderStandbyCards(st: EchoMuseUiState) {
        if (!::standbyCards.isInitialized) return
        val now = System.currentTimeMillis()
        var usedDp = 0

        // Notice card first: it outranks the dashboard.
        val notice = NoticeMath.top(st.notices, now)
        val noticeKey = notice?.let { "${it.id}|${it.title}|${it.body}|${it.priority}" } ?: ""
        if (notice == null) {
            noticeCard.visibility = View.GONE
            lastNoticeKey = ""
        } else {
            noticeCard.visibility = View.VISIBLE
            noticeCard.background = cardBackground(notice.priority >= 2)
            noticeTitle.text = notice.title
            noticeBody.text = notice.body
            noticeBody.visibility = if (notice.body.isEmpty()) View.GONE else View.VISIBLE
            usedDp += StandbyLayoutMath.noticeCardHeightDp(notice.body.isNotEmpty()) +
                StandbyLayoutMath.CARD_GAP_DP
            if (noticeKey != lastNoticeKey) {
                lastNoticeKey = noticeKey
                animateCardIn(noticeCard, st.reducedMotionEnabled)
            }
        }

        // Timer / alarm card: nearest entry, or the just-fired alert.
        val nextTimer = st.timers.minByOrNull { it.triggerAtMs }
        if (st.timerAlertText.isNotEmpty()) {
            timerCard.visibility = View.VISIBLE
            timerCard.background = cardBackground(highPriority = true)
            timerText.text = getString(R.string.standby_timer_done, st.timerAlertText)
            usedDp += StandbyLayoutMath.TIMER_CARD_DP + StandbyLayoutMath.CARD_GAP_DP
        } else if (nextTimer != null) {
            timerCard.visibility = View.VISIBLE
            timerCard.background = cardBackground()
            val remaining = TimerMath.formatRemaining(nextTimer.remainingMs(now))
            timerText.text = if (nextTimer.label.isEmpty()) {
                remaining
            } else {
                "$remaining  ${nextTimer.label}"
            }
            usedDp += StandbyLayoutMath.TIMER_CARD_DP + StandbyLayoutMath.CARD_GAP_DP
        } else {
            timerCard.visibility = View.GONE
        }

        // Dashboard card with as many lines as the remaining height allows.
        val dashboard = st.dashboard
        if (dashboard.isEmpty) {
            dashboardCard.visibility = View.GONE
            lastDashboardKey = ""
        } else {
            val available = cardsHeightDp - usedDp
            val maxLines = StandbyLayoutMath.maxDashboardLines(available, dashboard.title.isNotEmpty())
            if (maxLines <= 0 && dashboard.title.isEmpty()) {
                dashboardCard.visibility = View.GONE
            } else {
                dashboardCard.visibility = View.VISIBLE
                dashboardCard.background = cardBackground()
                dashboardTitle.text = dashboard.title
                dashboardTitle.visibility = if (dashboard.title.isEmpty()) View.GONE else View.VISIBLE
                val displayLines = jp.nuits.echomuse.service.StandbyLayoutMath
                    .dashboardDisplayLines(dashboard.lines, maxLines)
                dashboardLines.maxLines = maxLines.coerceAtLeast(1)
                dashboardLines.ellipsize = TextUtils.TruncateAt.END
                dashboardLines.text = displayLines.joinToString("\n")
                dashboardLines.visibility = if (maxLines <= 0) View.GONE else View.VISIBLE
                val key = dashboard.title + "|" + dashboard.lines.joinToString("|") + "|" + maxLines
                if (key != lastDashboardKey) {
                    lastDashboardKey = key
                    animateCardIn(dashboardCard, st.reducedMotionEnabled)
                }
            }
        }
    }

    /** Avatar wave-back: a gentle rock of the portrait plus a greeting bubble. */
    private fun playWave(reducedMotion: Boolean) {
        waveBubble.visibility = View.VISIBLE
        waveBubble.animate().cancel()
        if (reducedMotion) {
            waveBubble.alpha = 1f
            waveBubble.postDelayed({ waveBubble.visibility = View.GONE }, 2_500L)
            return
        }
        waveBubble.alpha = 0f
        waveBubble.translationY = dp(8).toFloat()
        waveBubble.animate().alpha(1f).translationY(0f)
            .setDuration(280L).setInterpolator(DecelerateInterpolator())
            .withEndAction {
                waveBubble.postDelayed({
                    waveBubble.animate().alpha(0f).setDuration(300L)
                        .withEndAction { waveBubble.visibility = View.GONE }.start()
                }, 2_200L)
            }.start()
        waveAnimator?.cancel()
        waveAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_100L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedFraction
                val envelope = sin(t * PI).toFloat()
                standbyPrimaryCard.rotation = 7f * sin(t * PI * 4).toFloat() * envelope
                val scale = 1f + 0.04f * envelope
                standbyPrimaryCard.scaleX = scale
                standbyPrimaryCard.scaleY = scale
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    standbyPrimaryCard.rotation = 0f
                    standbyPrimaryCard.scaleX = 1f
                    standbyPrimaryCard.scaleY = 1f
                }
            })
            start()
        }
    }

    private fun renderCall(st: EchoMuseUiState) {
        callName.text = st.museName
        callMode.text = when {
            st.cameraStatusText.isNotEmpty() -> st.cameraStatusText
            !st.videoCallEnabled -> getString(R.string.call_mode_voice)
            st.liveVideoActive -> getString(R.string.call_mode_video_live)
            else -> getString(R.string.call_mode_video)
        }
        val countdown = st.callPhase == CallPhase.LISTENING && st.hangupSeconds > 0
        callHeaderText.setTextColor(if (countdown) 0xFFFFD38A.toInt() else mint)
        callHeaderText.text = when (st.callPhase) {
            CallPhase.CONNECTING -> getString(R.string.call_phase_connecting)
            CallPhase.WAKING_VM -> getString(R.string.call_phase_waking)
            CallPhase.LISTENING -> if (countdown) getString(R.string.call_phase_countdown, st.hangupSeconds) else getString(R.string.call_phase_listening)
            CallPhase.THINKING -> getString(R.string.call_phase_thinking)
            CallPhase.SPEAKING -> getString(R.string.call_phase_speaking, st.museName)
            CallPhase.IDLE -> ""
        }
        // TextureView only creates its surface while VISIBLE, so a cover hides it until live video starts.
        val live = st.videoCallEnabled && st.liveVideoActive
        callLiveVideoView.visibility = if (st.videoCallEnabled) View.VISIBLE else View.GONE
        callLiveVideoCover.visibility = if (live) View.GONE else View.VISIBLE
        if (live && st.liveVideoWidth > 0 && st.liveVideoHeight > 0 &&
            (st.liveVideoWidth != lastLiveVideoW || st.liveVideoHeight != lastLiveVideoH)) {
            lastLiveVideoW = st.liveVideoWidth
            lastLiveVideoH = st.liveVideoHeight
            applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
        }
        val assets = st.avatarAssets
        val clip = if (st.videoCallEnabled) null else when (st.callPhase) {
            CallPhase.CONNECTING, CallPhase.WAKING_VM -> assets.wakingClip
            CallPhase.THINKING -> assets.workingClip
            else -> assets.idleClip
        }
        showClip(callAvatarVideo, clip, assets)
        val still = !live && loadedStillBitmap != null
        if (still) callAvatarImage.setImageBitmap(loadedStillBitmap)
        callAvatarImage.visibility = if (still) View.VISIBLE else View.GONE
        val visualize = !live && !still && clip == null
        stageVisualizer.visibility = if (visualize) View.VISIBLE else View.GONE
        if (visualize) stageVisualizer.updateState(st.callPhase, st.micRms)
        val transcript = st.transcriptText.ifBlank {
            if (st.callPhase == CallPhase.LISTENING) getString(R.string.call_prompt_speak) else ""
        }
        if (transcript != lastRenderedTranscript) {
            lastRenderedTranscript = transcript
            captionTextView.text = transcript
            if (!userScrolledUp) captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
        }
        bargeInBtn.visibility = if (st.callPhase == CallPhase.SPEAKING) View.VISIBLE else View.GONE
    }

    private fun renderSetup(st: EchoMuseUiState) {
        val step = st.effectiveSetupStep
        setupCloseBtn.visibility = if (st.hasSdkToken && st.isPaired) View.VISIBLE else View.GONE

        setupPrimaryBtn.background = roundedBg(if (step == 2 && st.pairingWindowOpen) 0xFFF59E0B.toInt() else mint, dp(30).toFloat())
        when (step) {
            1 -> {
                setupStepHeader.text = getString(R.string.setup_step1_header)
                setupTitle.text = getString(R.string.setup_step1_title)
                setupStatus.text = if (st.hasSdkToken) {
                    getString(R.string.setup_step1_registered, st.sdkTokenFingerprint)
                } else {
                    getString(R.string.setup_step1_prompt)
                }
                if (st.hasSdkToken) {
                    setupPrimaryBtn.text = getString(R.string.setup_step1_next)
                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.openSetupStep(2) }
                    setupSecondaryBtn.visibility = View.VISIBLE
                    setupSecondaryBtn.text = getString(R.string.settings_action_change)
                    setupSecondaryBtn.setOnClickListener { showTokenInputDialog() }
                } else {
                    setupPrimaryBtn.text = getString(R.string.setup_step1_enter_on_screen)
                    setupPrimaryBtn.setOnClickListener { showTokenInputDialog() }
                    setupSecondaryBtn.visibility = View.GONE
                }

                setupTertiaryBtn.visibility = View.GONE
                setupHelpTitle.text = getString(R.string.setup_step1_help_title)
                setupHelp.text = getString(R.string.setup_step1_help_body)
            }
            2 -> {
                setupStepHeader.text = getString(R.string.setup_step2_header)
                setupTitle.text = "${st.bleName}"
                if (st.pairingWindowOpen) {
                    val mm = st.pairingRemainingSec / 60
                    val ss = st.pairingRemainingSec % 60
                    setupStatus.text = getString(R.string.setup_step2_open_status, mm, ss, st.pairingStatusText)
                    setupPrimaryBtn.text = getString(R.string.setup_step2_stop)

                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.stopBlePairing() }
                } else {
                    setupStatus.text = st.pairingStatusText.ifEmpty {
                        if (st.needsPairingRepair) getString(R.string.setup_step2_repair_notice)
                        else getString(R.string.setup_step2_idle_notice)
                    }
                    setupPrimaryBtn.text = getString(
                        if (st.isPaired || st.needsPairingRepair) R.string.setup_step2_start_repair else R.string.setup_step2_start,
                    )
                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.startBlePairing(force = st.isPaired) }
                }
                setupSecondaryBtn.visibility = View.VISIBLE
                setupSecondaryBtn.text = getString(R.string.setup_step2_back_token)
                setupSecondaryBtn.setOnClickListener {
                    EchoMuseRuntime.stopBlePairing()
                    EchoMuseRuntime.openSetupStep(1)
                }
                // Same-phone shortcut: open the pairing window (it keeps
                // running in the resident service) and jump into the Muse
                // app. See SelfPairGuide for why this cannot fully
                // self-pair and why another phone is the reliable path.
                setupTertiaryBtn.visibility = View.VISIBLE
                setupTertiaryBtn.text = getString(R.string.setup_step2_self_pair)
                setupTertiaryBtn.setOnClickListener {
                    if (SelfPairGuide.shouldStartPairingWindow(st.pairingWindowOpen)) {
                        EchoMuseRuntime.startBlePairing(force = st.isPaired)
                    }
                    openMuseAppForPairing()
                }

                setupHelpTitle.text = getString(R.string.setup_step2_help_title)
                setupHelp.text = getString(R.string.setup_step2_help_body)
            }
            else -> {
                setupStepHeader.text = getString(R.string.setup_step3_header)
                setupTitle.text = getString(R.string.setup_step3_title, st.museName)
                setupStatus.text = getString(R.string.setup_step3_status, st.nodeId, st.linkStatusText)
                setupPrimaryBtn.text = getString(R.string.setup_step3_start)

                setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.openSetupStep(null) }
                setupSecondaryBtn.visibility = View.GONE
                setupTertiaryBtn.visibility = View.GONE

                setupHelpTitle.text = getString(R.string.setup_step3_help_title)
                setupHelp.text = getString(R.string.setup_step3_help_body)
            }
        }
    }

    /**
     * Opens the Muse app so the user can go to Settings → Devices → Add
     * Device while the BLE pairing window stays open in the background.
     * Falls back to a toast when the Muse app is not installed.
     */
    private fun openMuseAppForPairing() {
        val installed = SelfPairGuide.MUSE_APP_PACKAGES.filter { pkg ->
            packageManager.getLaunchIntentForPackage(pkg) != null
        }.toSet()
        val pkg = SelfPairGuide.pickMuseAppPackage(installed)
        val intent = pkg?.let { packageManager.getLaunchIntentForPackage(it) }
        if (intent == null) {
            Toast.makeText(this, R.string.setup_step2_muse_app_not_found, Toast.LENGTH_LONG).show()
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.setup_step2_muse_app_not_found, Toast.LENGTH_LONG).show()
        }
    }

    private fun renderSettings(st: EchoMuseUiState) {
        fun TextView.selectOption(selected: Boolean) {
            if (tag == selected) return
            tag = selected
            isSelected = selected
            setTextColor(if (selected) ink else Color.WHITE)
            background = if (selected) roundedBg(mint, dp(24).toFloat()) else roundedBg(0x12FFFFFF, dp(24).toFloat(), 0x2BFFFFFF, 1)
        }
        val selectedChat = st.chats?.selected
        chatButton.text = when (selectedChat) {
            null -> getString(R.string.settings_chat_load_error)
            ChatTargets.MAIN -> getString(R.string.chat_main) + "  ▾"
            else -> selectedChat + "  ▾"
        }
        chatButton.isEnabled = st.isPaired && st.chats != null
        wakeSwitch.isChecked = st.wakeWordEnabled
        if (::faceSwitch.isInitialized) faceSwitch.isChecked = st.faceReactionEnabled
        if (::autoBrightnessSwitch.isInitialized) autoBrightnessSwitch.isChecked = st.autoBrightnessEnabled
        if (::reducedMotionSwitch.isInitialized) reducedMotionSwitch.isChecked = st.reducedMotionEnabled
        if (::keepAwakeSwitch.isInitialized) keepAwakeSwitch.isChecked = st.backgroundKeepAwakeEnabled
        if (::batteryOptStatus.isInitialized) {
            batteryOptStatus.text = getString(
                if (st.batteryOptimizationIgnored) {
                    R.string.settings_background_battery_ok
                } else {
                    R.string.settings_background_battery_ng
                }
            )
            batteryOptButton.visibility =
                if (st.batteryOptimizationIgnored) View.GONE else View.VISIBLE
        }
        if (::notificationStatus.isInitialized) {
            notificationStatus.text = getString(
                if (st.notificationsEnabled) {
                    R.string.settings_notifications_ok
                } else {
                    R.string.settings_notifications_ng
                }
            )
            notificationButton.visibility =
                if (st.notificationsEnabled) View.GONE else View.VISIBLE
        }
        sensitivityButtons.forEach { (level, button) -> button.selectOption(level == st.wakeSensitivity) }
        modeButtons.forEachIndexed { i, button -> button.selectOption((i == 1) == st.videoCallEnabled) }
        backgroundButtons.forEach { (mode, button) -> button.selectOption(mode == backgroundMode) }
        if (::notifCardSwitch.isInitialized) notifCardSwitch.isChecked = st.notifCardEnabled
        if (::notifForwardSwitch.isInitialized) notifForwardSwitch.isChecked = st.notifForwardEnabled
        if (::powerReportSwitch.isInitialized) powerReportSwitch.isChecked = st.powerReportEnabled
        if (::sensorSwitch.isInitialized) sensorSwitch.isChecked = st.sensorReactionEnabled
        if (::ttsReadoutSwitch.isInitialized) ttsReadoutSwitch.isChecked = st.ttsReadoutEnabled
        if (::motionSwitch.isInitialized) motionSwitch.isChecked = st.motionWatchEnabled
        if (::bleSwitch.isInitialized) bleSwitch.isChecked = st.blePresenceEnabled
        if (::notifAppButtons.isInitialized) {
            notifAppButtons.forEach { (pkg, button) -> button.selectOption(pkg in st.notifWhitelist) }
        }
        if (::motionSensitivityButton.isInitialized) {
            motionSensitivityButton.text =
                getString(R.string.settings_motion_sensitivity) + " " + st.motionSensitivity
        }
        if (::bleTargetStatus.isInitialized) {
            bleTargetStatus.text = (if (st.bleTarget.isBlank()) {
                getString(R.string.settings_ble_target_none)
            } else {
                st.bleTarget + if (st.blePresent) " (present)" else ""
            }) + "\n" + getString(
                when {
                    !st.bleScanPermissionGranted -> R.string.settings_ble_no_permission
                    !st.bleBluetoothEnabled -> R.string.settings_ble_bluetooth_off
                    st.bleLastScanFailed -> R.string.settings_ble_scan_failed
                    else -> R.string.settings_ble_ok
                },
            )
        }
        if (::nfcStatus.isInitialized) {
            nfcStatus.text = getString(
                when {
                    !st.nfcSupported -> R.string.settings_nfc_unsupported
                    !st.nfcEnabled -> R.string.settings_nfc_off
                    else -> R.string.settings_nfc_on
                }
            ) + if (st.lastNfcTagId.isNotEmpty()) {
                "\n" + getString(R.string.settings_nfc_last_tag, st.lastNfcTagId.take(8))
            } else {
                ""
            }
        }
        if (::nfcSwitch.isInitialized) nfcSwitch.isChecked = st.nfcModeEnabled
        if (::homeStatus.isInitialized) {
            homeStatus.text = getString(
                if (st.homeRoleHeld) R.string.settings_home_held
                else R.string.settings_home_status,
            )
        }
        if (::usbStatus.isInitialized) {
            usbStatus.text = if (!st.usbHostSupported) {
                getString(R.string.settings_usb_unsupported)
            } else {
                val count = try {
                    (getSystemService(android.hardware.usb.UsbManager::class.java)
                        ?.deviceList?.size ?: 0)
                } catch (_: Exception) {
                    0
                }
                if (count == 0) getString(R.string.settings_usb_none) else "USB: $count"
            }
        }
        if (::dndStatus.isInitialized) {
            dndStatus.text = getString(
                if (st.dndAccessGranted) R.string.settings_dnd_ok else R.string.settings_dnd_ng
            )
            dndButton.visibility = if (st.dndAccessGranted) View.GONE else View.VISIBLE
        }
        if (::speechStatus.isInitialized) {
            speechStatus.text = getString(
                if (android.speech.SpeechRecognizer.isRecognitionAvailable(this)) {
                    R.string.settings_speech_ok
                } else {
                    R.string.settings_speech_ng
                }
            )
        }
        if (::accessibilityStatus.isInitialized) {
            val enabled = jp.nuits.echomuse.service.GomaAccessibilityService
                .isEnabledInSettings(this)
            val recent = jp.nuits.echomuse.service.AppControlLog.recent(this, 3)
            val logText = if (recent.isEmpty()) {
                ""
            } else {
                "\n直近の操作: " + recent.joinToString(" / ") {
                    "${it.optString("at")} ${it.optString("command")}"
                }
            }
            accessibilityStatus.text = getString(
                if (enabled) {
                    R.string.settings_accessibility_ok
                } else {
                    R.string.settings_accessibility_ng
                },
            ) + "\n対象外: " +
                jp.nuits.echomuse.service.AppControlGuard.BLOCKED_DESCRIPTION + logText
        }
        if (::featureStatus.isInitialized) {
            val parts = listOfNotNull(
                st.featureErrorText.takeIf { it.isNotBlank() },
                st.lastCrashText.takeIf { it.isNotBlank() }?.let { "前回のクラッシュ: $it" },
            )
            featureStatus.text = if (parts.isEmpty()) "問題なし" else parts.joinToString("\n")
        }
        tokenStatus.text = if (st.hasSdkToken) getString(R.string.settings_token_registered) else getString(R.string.settings_token_unregistered)
        pairStatus.text = st.bleName + " • " + if (st.isPaired) st.linkStatusText else getString(R.string.settings_pair_disconnected)
    }

    private fun stillCacheKey(assets: AvatarAssets): String? {
        val file = assets.stillFile?.takeIf { it.isFile } ?: return null
        return "${assets.ownerKey}|${file.absolutePath}|${assets.revision}|${assets.stillVersion}|${file.lastModified()}|${file.length()}"
    }

    private fun ensureStillBitmapLoaded(assets: AvatarAssets) {
        val key = stillCacheKey(assets)
        if (key == loadedStillKey) return
        loadedStillKey = key
        val path = assets.stillFile?.takeIf { it.isFile }?.absolutePath
        loadedStillBitmap = if (path != null) {
            try {
                BitmapFactory.decodeFile(path)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
    }

    private fun avatarVideo() = TextureView(this).apply {
        visibility = View.GONE
        isOpaque = false
        val view = this
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (resumed && view.isShown) renderState(EchoMuseRuntime.state.value)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                if (view === clipTarget) clipPlayer?.let { applyAspectFitMatrix(view, it.videoWidth, it.videoHeight) }
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                if (view === clipTarget) releaseClip()
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun showClip(view: TextureView, file: File?, assets: AvatarAssets) {
        view.visibility = if (file == null) View.GONE else View.VISIBLE
        if (view === clipTarget && playingClip == file && playingAssets == assets) return
        releaseClip()
        if (!resumed || file == null) return
        val texture = view.surfaceTexture ?: return
        val player = MediaPlayer()
        clipPlayer = player
        clipTarget = view
        playingClip = file
        playingAssets = assets
        try {
            player.setDataSource(file.absolutePath)
            val surface = Surface(texture)
            try {
                player.setSurface(surface)
            } finally {
                surface.release()
            }
            player.setVolume(0f, 0f)
            player.isLooping = true
            player.setOnVideoSizeChangedListener { mp, w, h ->
                if (mp === clipPlayer) applyAspectFitMatrix(view, w, h)
            }
            player.setOnPreparedListener { if (it === clipPlayer) it.start() }
            player.setOnErrorListener { mp, _, _ ->
                if (mp === clipPlayer) releaseClip()
                true
            }
            player.prepareAsync()
        } catch (_: Exception) {
            releaseClip()
        }
    }

    private fun releaseClip() {
        val player = clipPlayer
        clipPlayer = null
        clipTarget = null
        playingClip = null
        playingAssets = null
        player?.release()
    }

    private fun applyAspectFitMatrix(view: TextureView, videoW: Int, videoH: Int) {
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoW <= 0 || videoH <= 0) return
        val videoAspect = videoW.toFloat() / videoH.toFloat()
        val viewAspect = vw / vh
        val scaleX: Float
        val scaleY: Float
        if (videoAspect > viewAspect) {
            scaleX = 1f
            scaleY = viewAspect / videoAspect
        } else {
            scaleX = videoAspect / viewAspect
            scaleY = 1f
        }
        val m = Matrix()
        m.setScale(scaleX, scaleY, vw / 2f, vh / 2f)
        view.setTransform(m)
    }

    private fun roundedOutline(radiusPx: Float): ViewOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    private fun roundedBg(
        fillColor: Int,
        radiusPx: Float,
        strokeColor: Int = 0,
        strokeWidthPx: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fillColor)
        if (strokeWidthPx > 0) setStroke(strokeWidthPx, strokeColor)
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
