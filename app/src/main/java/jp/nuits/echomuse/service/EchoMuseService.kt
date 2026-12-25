package jp.nuits.echomuse.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.ToneGenerator
import android.os.BatteryManager
import android.content.res.Configuration
import android.media.AudioManager
import android.media.AudioRecord
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Surface
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import jp.nuits.echomuse.BuildConfig
import jp.nuits.echomuse.R
import jp.nuits.echomuse.audio.AndroidMic24kCapture
import jp.nuits.echomuse.audio.AttenuatingPcmSink
import jp.nuits.echomuse.audio.CallAudio
import jp.nuits.echomuse.audio.EarconPlayer
import jp.nuits.echomuse.ui.MainActivity
import jp.nuits.muse.audio.AndroidPcm24kTrack
import jp.nuits.muse.audio.AndroidSoundPlayer
import jp.nuits.muse.audio.SoundPlayer
import jp.nuits.muse.audio.soundPlayCommand
import jp.nuits.muse.ble.AndroidBlePairingServer
import jp.nuits.muse.protocol.AuthRejectionGate
import jp.nuits.muse.protocol.AvatarAssets
import jp.nuits.muse.protocol.AvatarSync
import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.Command
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.CommandSlots
import jp.nuits.muse.protocol.DeviceDescription
import jp.nuits.muse.protocol.GadgetIdentity
import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.LinkOutcome
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.MuseApi
import jp.nuits.muse.protocol.MuseVmEntry
import jp.nuits.muse.protocol.NoiseHeader
import jp.nuits.muse.protocol.Parameter
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.SavedPairing
import jp.nuits.muse.protocol.ServerHosts
import jp.nuits.muse.protocol.VoiceCallEvent
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.protocol.isEndCallAcknowledged
import jp.nuits.muse.protocol.sendChat
import jp.nuits.muse.protocol.sendImage
import jp.nuits.muse.rtc.RealtimeVideoCall
import jp.nuits.muse.rtc.VideoCallEvent
import jp.nuits.muse.video.AndroidH264SurfaceDecoder
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import jp.nuits.muse.wakeword.WakeSensitivity
import jp.nuits.muse.wakeword.WakeWordBacklogException
import jp.nuits.muse.wakeword.WakeWordDetector
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.time.LocalDateTime
import java.time.ZoneId

enum class ScreenStage {
    SETUP,
    STANDBY,
    CALL,
}

enum class CallPhase {
    IDLE,
    CONNECTING,
    WAKING_VM,
    LISTENING,
    THINKING,
    SPEAKING,
}

enum class ErrorSeverity {
    NONE,
    NETWORK_WARNING,
    AUTH_REQUIRED,
}

data class EchoMuseUiState(
    val initialized: Boolean = false,
    val hasMicPermission: Boolean = false,
    val bleName: String = "MuseGadget------",
    val nodeId: String = "gadget-------",
    val hasSdkToken: Boolean = false,
    val sdkTokenFingerprint: String = "Not set",
    val sdkTokenMasked: String = "",
    val isPaired: Boolean = false,
    val needsPairingRepair: Boolean = false,
    val pairedOwnerKey: String = "",
    val chats: ChatTargets? = ChatTargets(),
    val activeChatName: String = "",
    val pairedUsername: String = "",
    val museName: String = "Muse",
    val linkConnected: Boolean = false,
    val suspendedVmId: String? = null,
    val linkStatusText: String = "Unpaired",
    val pairingWindowOpen: Boolean = false,
    val pairingRemainingSec: Int = 0,
    val pairingStatusText: String = "",
    val wakeWordEnabled: Boolean = true,
    val wakeSensitivity: WakeSensitivity = WakeSensitivity.DEFAULT,
    val wakeListeningActive: Boolean = false,
    val hardwareMicMuted: Boolean = false,
    val micRms: Int = 0,
    val lastWakeScore: Float = 0f,
    val callPhase: CallPhase = CallPhase.IDLE,
    val transcriptText: String = "",
    val hangupSeconds: Int = 0,
    val pinnedNotice: String = "",
    val cameraStatusText: String = "",
    val dashboard: DashboardState = DashboardState(),
    val notices: List<NoticeState> = emptyList(),
    val timers: List<TimerEntry> = emptyList(),
    val batteryPercent: Int = -1,
    val batteryCharging: Boolean = false,
    val faceReactionEnabled: Boolean = false,
    val autoBrightnessEnabled: Boolean = true,
    val reducedMotionEnabled: Boolean = false,
    val backgroundKeepAwakeEnabled: Boolean = true,
    val batteryOptimizationIgnored: Boolean = false,
    val notificationsEnabled: Boolean = false,
    val notifWhitelist: Set<String> = emptySet(),
    val notifCardEnabled: Boolean = true,
    val notifForwardEnabled: Boolean = false,
    val powerReportEnabled: Boolean = false,
    val sensorReactionEnabled: Boolean = false,
    val ttsReadoutEnabled: Boolean = false,
    val motionWatchEnabled: Boolean = false,
    val motionWatching: Boolean = false,
    val motionSensitivity: Int = 2,
    val blePresenceEnabled: Boolean = false,
    val bleTarget: String = "",
    val blePresent: Boolean = false,
    val pressureHpa: Float = -1f,
    val nfcSupported: Boolean = false,
    val nfcEnabled: Boolean = false,
    val nfcModeEnabled: Boolean = true,
    val lastNfcTagId: String = "",
    val bleScanPermissionGranted: Boolean = false,
    val bleBluetoothEnabled: Boolean = false,
    val bleLastScanFailed: Boolean = false,
    val homeRoleHeld: Boolean = false,
    val usbHostSupported: Boolean = false,
    val dndAccessGranted: Boolean = false,
    val latestNotificationText: String = "",
    val ambientLux: Float = -1f,
    val autoBrightnessFraction: Float = -1f,
    val cameraWatching: Boolean = false,
    val faceWaveTick: Long = 0L,
    val timerAlertText: String = "",
    val nightDimEnabled: Boolean = false,
    val videoCallEnabled: Boolean = false,
    val avatarAssets: AvatarAssets = AvatarAssets(),
    val liveVideoActive: Boolean = false,
    val liveVideoWidth: Int = 0,
    val liveVideoHeight: Int = 0,
    val videoTransport: String = "",
    val errorSeverity: ErrorSeverity = ErrorSeverity.NONE,
    val errorMessage: String = "",
    /** Last feature that failed and was switched off automatically. */
    val featureErrorText: String = "",
    /** Summary of the previous process crash, if one was recorded. */
    val lastCrashText: String = "",
    val setupOverrideStep: Int? = null,
    val postHangupGuardUntilElapsedMs: Long = 0L,
) {
    internal fun observeVm(owner: String, vmId: String, suspended: Boolean): EchoMuseUiState {
        if (!isPaired || pairedOwnerKey != owner || linkConnected) return this
        // Keep the notice until the control link registers, even if the VM is already starting.
        if (suspendedVmId == vmId) return this
        if (!suspended) return copy(suspendedVmId = null)
        return copy(suspendedVmId = vmId, errorSeverity = ErrorSeverity.NONE, errorMessage = "")
    }

    val effectiveStage: ScreenStage
        get() = when {
            callPhase != CallPhase.IDLE -> ScreenStage.CALL
            setupOverrideStep != null -> ScreenStage.SETUP
            !hasSdkToken || !isPaired -> ScreenStage.SETUP
            else -> ScreenStage.STANDBY
        }

    val effectiveSetupStep: Int
        get() = setupOverrideStep ?: if (!hasSdkToken) 1 else if (!isPaired) 2 else 3
}

internal class CallInput(
    private val buffer: PreRollFrameBuffer,
    private val active: () -> Boolean,
) : VoicePcmSource {
    override val realtime = true
    // Both entry points rely on CallSilenceTimer. The independent wake guard can reject quiet speech.
    override val wakePreRollBytes: Int? get() = null
    override fun backlogBytes() = buffer.backlogBytes()

    override suspend fun nextFrame(): ByteArray? {
        while (active()) {
            buffer.pollTriggeredFrame()?.let { return it }
            delay(10L)
        }
        return null
    }
}

@SuppressLint("StaticFieldLeak")
object EchoMuseRuntime {
    private const val TAG = "EchoMuse"
    private val runtimeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled background coroutine exception", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + runtimeExceptionHandler)
    private val _state = MutableStateFlow(EchoMuseUiState())
    val state: StateFlow<EchoMuseUiState> = _state.asStateFlow()
    internal val commandPermissions = CommandPermissions()

    private var appContext: Context? = null

    private fun s(resId: Int, fallback: String): String = AppStrings.get(appContext, resId, fallback)

    private fun sf(resId: Int, fallback: String, vararg args: Any): String =
        AppStrings.format(appContext, resId, fallback, *args)

    private fun mainChatNames(): Set<String> =
        setOfNotNull(appContext?.getString(R.string.chat_main), appContext?.getString(R.string.chat_main_full))

    private var store: GadgetStateStore? = null
    private var storeDir: File? = null
    private val soundPlayerLock = Any()
    private val soundInterruptions = AtomicLong()
    private val commandSlots = CommandSlots()
    private var soundPlayer: SoundPlayer? = null
    internal var soundPlayerFactory: () -> SoundPlayer = ::AndroidSoundPlayer
    private var bleServer: AndroidBlePairingServer? = null
    private var pairingCountdownJob: Job? = null
    private val nextControlSessionSeq = AtomicLong(0L)
    private data class OwnedControlSession(
        val ownerKey: String,
        val session: LinkSession,
        val seq: Long,
    )

    private fun GadgetStateStore.matchesPairing(pairingId: String): Boolean =
        loadPairing()?.pairingId == pairingId

    private fun obtainSoundPlayer(): SoundPlayer = synchronized(soundPlayerLock) {
        val current = soundPlayer
        if (current != null && current.state != SoundPlayer.State.CLOSED) {
            current
        } else {
            soundPlayerFactory().also { soundPlayer = it }
        }
    }

    internal val runtimeSoundPlayer: SoundPlayer = object : SoundPlayer {
        override val interruptions get() = soundInterruptions.get()
        override val state: SoundPlayer.State
            get() {
                if (isCallActive) return SoundPlayer.State.BUSY
                if (isMediaMuted()) return SoundPlayer.State.MUTED
                return synchronized(soundPlayerLock) {
                    soundPlayer?.state?.takeIf { it != SoundPlayer.State.CLOSED } ?: SoundPlayer.State.IDLE
                }
            }

        override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int =
            obtainSoundPlayer().play(mp3, limitMs) {
                if (isCallActive) throw CommandFailure("interrupted", "Call started")
                if (isMediaMuted()) throw CommandFailure("muted", "Sound is muted")
                beforeStart()
            }
    }

    private fun isMediaMuted(): Boolean {
        val audio = appContext?.getSystemService(AudioManager::class.java) ?: return false
        return audio.isStreamMute(AudioManager.STREAM_MUSIC) || audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
    }

    internal fun closeSoundPlayer() {
        val current = synchronized(soundPlayerLock) {
            soundInterruptions.incrementAndGet()
            soundPlayer.also { soundPlayer = null }
        }
        try {
            (current as? Closeable)?.close()
        } catch (_: Exception) {
        }
    }

    private var linkLoopJob: Job? = null
    private var linkStopDeferred: CompletableDeferred<Unit>? = null
    private val activeControlLink = AtomicReference<OwnedControlSession?>(null)

    /**
     * What to do once the user answers the screen-capture consent dialog:
     * one still (`screen.capture`) or a frames burst (`screen.frames`).
     * Latest command wins; cleared when the dialog is answered.
     */
    private sealed interface PendingScreenRequest {
        object Single : PendingScreenRequest
        data class Frames(val request: ScreenFrames.Request) : PendingScreenRequest
    }

    private val pendingScreenRequest =
        AtomicReference<PendingScreenRequest>(PendingScreenRequest.Single)
    @Volatile
    private var activeLinkOwnerKey: String = ""
    @Volatile
    private var avatarSyncOwnerKey: String = ""
    private var tokenRotateJob: Job? = null
    private var featureLoopJob: Job? = null
    private var lightListener: SensorEventListener? = null
    private var faceWatcher: FacePresenceWatcher? = null
    private var standbyWakeLock: PowerManager.WakeLock? = null

    internal val standbyWakeLockHeld: Boolean
        get() = standbyWakeLock?.isHeld == true
    private var smoothedBrightness: Float? = null
    @Volatile private var timerAlertUntilMs: Long = 0L
    private var audioLoopJob: Job? = null

    private val callLock = Any()
    private var nextCallGen: Long = 0L
    @Volatile
    private var activeCallGen: Long = 0L
    @Volatile
    private var activeCallOwnerKey: String = ""
    private var activeCallJob: Job? = null
    @Volatile
    private var closingCallJob: Job? = null

    internal data class PendingEndCall(
        val ownerKey: String,
        val vmId: String,
        val callId: String,
        val bodyBytes: ByteArray,
        val createdAtElapsedMs: Long,
        var attempts: Int = 0,
    )
    private val pendingEndCallsLock = Any()
    // Text as shown, so the warning is still recognized after a device locale change.
    @Volatile
    private var endWarningText: String = ""
    private val wakePausedForEnd = AtomicReference<PendingEndCall?>(null)
    private val pendingEndCalls = ArrayDeque<PendingEndCall>()
    private val endCallFlushMutex = Mutex()

    private data class CachedVmTarget(
        val ownerKey: String,
        val vmId: String,
        val vmAuthToken: String,
        val noiseHost: String,
        val apiRoot: String,
        val cachedAtElapsedMs: Long,
    )

    private class PrewarmedVoiceLink(
        val target: CachedVmTarget,
        val session: LinkSession,
        val stopSignal: CompletableDeferred<Unit>,
        val job: Job,
        val createdAtElapsedMs: Long,
    )

    private const val FEATURE_PREFS = "echo_muse_features"
    private const val STANDBY_WAKE_LOCK_TIMEOUT_MS = 120_000L
    private const val CALL_WAKE_LOCK_TIMEOUT_MS = 310_000L
    private const val CALL_WAKE_LOCK_RENEW_MS = 240_000L
    private const val VM_CACHE_MAX_AGE_MS = 25 * 60_000L
    private const val PREWARM_MAX_AGE_MS = 25 * 60_000L
    private const val POST_HANGUP_GUARD_MS = 1_000L
    private const val WAKE_CHIME_MUTE_MS = 340L
    private const val READY_CHIME_MUTE_MS = 190L
    private const val PENDING_END_CALL_TTL_MS = 10 * 60_000L
    private const val AVATAR_SYNC_INTERVAL_MS = 10_000L
    private const val CALL_AVATAR_SYNC_INTERVAL_MS = 2_000L

    private val prewarmLock = Any()
    @Volatile
    private var cachedVmTarget: CachedVmTarget? = null
    private var prewarmedVoiceLink: PrewarmedVoiceLink? = null
    private var prewarmLauncherJob: Job? = null

    @Volatile
    private var currentVoiceCall: RealtimeVoiceCall? = null
    @Volatile
    private var currentVideoCall: RealtimeVideoCall? = null
    private var avatarSyncJob: Job? = null
    private var avatarSyncLoopJob: Job? = null
    private val h264Decoder = AndroidH264SurfaceDecoder(
        onFirstFrameRendered = { w, h ->
            Log.i(TAG, "First live H.264 character frame rendered (${w}x${h})")
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoActive = true, liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
        onVideoSizeChanged = { w, h ->
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
    )
    private val preRollBuffer = PreRollFrameBuffer()
    private val detectorResetRequested = AtomicBoolean(false)

    private val isCallActive: Boolean
        get() = activeCallGen != 0L

    private fun isCallGenActive(gen: Long): Boolean =
        gen != 0L && activeCallGen == gen

    private fun deviceGuide(firstMsg: String): String = """# Amazon Echo Show 5 (2nd Gen)

A smart display / spare phone running Echo Muse with local Hey Muse wake-word detection.

- Supports hands-free realtime voice conversations and live captions on screen.
- Echo Muse can start realtime voice and video calls in side chats. The first text message creates the chat. Echo Muse then targets it by thread ID when starting a call. Users do not need to supply IDs. Never speak IDs.
- When asked to use a side chat for calls, check `chat.list` for local names. For an existing name use `chat.switch`. To return to main, switch to Main. Use `chat.current` to distinguish the active call from the next one.
- For a new side chat, ask for any missing local name and whether to use it for future calls. Explain that creation sends "$firstMsg" to the new chat and ask permission. If declined, stop. Only after explicit consent call `chat.create` with confirmed=true and select=true for a requested switch (select=false for creation only).
- "Use a side chat called X from next time" means select X for future calls. Report success only from the result; never retry a failed creation automatically.
- Changing destination keeps the live call in its original chat; tell the user to end the call and say "Hey Muse" for the next one. Selection persists; history is not copied.
- Supports `echomuse.health` to inspect `sdk_version`, uptime, memory, and wake-word status.
- Resident: Hey Muse continues screen-off/after recents swipe if screen-off listening is on and battery optimization is off. After reboot it restarts or posts a tap-to-reopen notice. Force-stop stops all until reopened.
- `display.card` pins a short note; `display.dashboard` sets title + up to 6 lines (schedule/homework); `display.notice`/`display.notice.clear` manage expiring notice cards (priority 0-2, ttl_minutes, id).
- `timer.set`/`alarm.set` (HH:mm)/`timer.list`/`timer.cancel` manage standby timers; they persist and ring on device.
- Supports `sound.play` to play an MP3 file stored on this VM (up to 512 KiB and 30 seconds).
- `camera.snapshot` takes one still photo and sends it as an image message to the selected chat. facing="front" (default) faces the user; facing="back" reads homework or a QR code held up to the device. Only when the user asks or agrees; one photo per call, optional caption. First use may return permission_required; after the user allows access the photo is sent automatically, so do not repeat.
- Use `audio.set_volume` for media volume and `display.set_brightness` for system brightness. Both take an integer percent (0-100).
- `media.play`/`media.pause`/`media.next`/`media.previous`/`media.now_playing` control the active player (cannot launch one).
- Extra: `notifications.list` (whitelisted apps, auth codes filtered), `torch.set`, `gadget.vibrate`, `gadget.find`, `qr.scan` (back camera, text to chat), `app.launch`, `browser.open`, `dnd.set`, `tts.speak`, `clipboard.set`/`clipboard.get` (foreground only), `usb.list`, `nfc.status`, `speech.status`.
- App control (only when asked, e.g. Discord): if `accessibility_enabled` in health is false, ask user to enable Echo Muse in accessibility settings. `ui.elements` (passwords masked, banking refused), `ui.tap`, `ui.input` (never sends), `ui.swipe`/`ui.scroll`/`ui.global`. Before Send/buy/delete/pay/allow/install, confirm exact text with user, then `ui.tap` confirm=true; refused otherwise. Logged (`ui.log`).
- Seeing the screen: `ui.elements` is exact for text/coordinates, so operate from it. `screen.capture` (one still) and `screen.frames` (count 1-8, interval_ms 500-5000, one labelled contact sheet) show appearance/motion. Both need on-device consent every time, then auto-send; do not repeat. Banking apps refused when foreground is known.
- On permission_required, explain the requested access and ask the user to allow it and return to Echo Muse. On permission_pending, wait for the user. Do not repeat the command or claim success. The device retries once on return and displays the result locally."""

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        try {
            initializeGuarded(ctx)
        } catch (e: Exception) {
            // Degraded operation: a broken store/prefs file must not take
            // the whole resident service down with it.
            Log.e(TAG, "initialize failed, continuing degraded", e)
            _state.update {
                it.copy(
                    initialized = true,
                    featureErrorText = "初期化の一部に失敗したよ: ${e.javaClass.simpleName}",
                )
            }
            try {
                ensureFeatureLoop()
            } catch (_: Exception) {
            }
        }
    }

    private fun initializeGuarded(ctx: Context) {
        CrashLog.install(ctx)
        val crashSummary = CrashLog.summary(ctx)
        if (crashSummary.isNotEmpty() && _state.value.lastCrashText != crashSummary) {
            _state.update { it.copy(lastCrashText = crashSummary) }
        }
        synchronized(this) {
            if (appContext == null) {
                appContext = ctx
                val dir = File(ctx.filesDir, "musegadget")
                storeDir = dir
                store = GadgetStateStore(dir)
            }
        }
        loadFeatureState()
        NotificationInbox.listener = { entry -> onInboxNotification(entry) }
        ScreenCapture.onConsentResult = { granted ->
            val pending = pendingScreenRequest.getAndSet(PendingScreenRequest.Single)
            if (granted) {
                scope.launch {
                    try {
                        when (pending) {
                            is PendingScreenRequest.Single -> captureScreenAndSend()
                            is PendingScreenRequest.Frames ->
                                captureFramesAndSend(pending.request)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        showNoticeCard("screen-capture", "画面キャプチャ", "失敗したよ: ${e.message}", priority = 2)
                    }
                }
            } else {
                showNoticeCard("screen-capture", "画面キャプチャ", "同意されなかったので撮らなかったよ")
            }
        }
        refreshStateFromDisk()
        ensureBackgroundLoops()
        ensureFeatureLoop()
    }

    internal fun onConfigurationChanged() = refreshStateFromDisk()

    fun refreshPermissions() {
        val ctx = appContext ?: return
        val hasMic = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        _state.update { it.copy(hasMicPermission = hasMic) }
        if (hasMic) {
            ensureAudioLoop()
        }
    }

    fun attachVideoSurface(surface: Surface?) {
        h264Decoder.attachSurface(surface)
        if (surface != null) {
            currentVideoCall?.requestKeyframe()
        }
    }

    fun toggleVideoCallMode() {
        _state.update { it.copy(videoCallEnabled = !it.videoCallEnabled) }
        persistFeatures()
    }

    internal fun attachStoreForTest(
        testStore: GadgetStateStore?,
        testStoreDir: File? = null,
        initialState: EchoMuseUiState? = null,
    ) {
        closeSoundPlayer()
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        avatarSyncJob?.cancel()
        avatarSyncJob = null
        clearPrewarmedVoiceLink(clearVmCache = true)
        clearPendingEndCalls()
        activeControlLink.set(null)
        activeLinkOwnerKey = ""
        avatarSyncOwnerKey = ""
        activeCallOwnerKey = ""
        store = testStore
        storeDir = testStoreDir
        if (initialState != null) {
            _state.value = initialState
        }
    }

    fun refreshStateFromDisk() = refreshStateFromDiskInternal(null)

    internal fun refreshStateFromDiskInternal(
        onDuringDiskLoadForTest: (() -> Unit)? = null,
        onBeforeAvatarReconcileForTest: (() -> Unit)? = null,
    ) {
        val st = store ?: return
        val baseDir = storeDir
        val ident = st.loadOrCreateIdentity()
        val token = try { st.loadSdkToken() } catch (_: Exception) { null }
        val initialPairing = st.loadPairing()
        onBeforeAvatarReconcileForTest?.invoke()
        val (reconciledOwner, cachedAvatar) = if (baseDir != null) {
            AvatarSync.reconcileAndLoadCache(baseDir) {
                st.loadPairing()?.pairingId ?: ""
            }
        } else {
            (st.loadPairing()?.pairingId ?: "") to AvatarAssets()
        }
        val pairing = if ((initialPairing?.pairingId ?: "") == reconciledOwner) {
            initialPairing
        } else {
            st.loadPairing()
        }
        val ownerKey = pairing?.pairingId ?: ""
        val effectiveCachedAvatar = if (cachedAvatar.ownerKey == ownerKey) cachedAvatar else AvatarAssets()
        val hasMic = appContext?.let {
            it.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } ?: _state.value.hasMicPermission
        // Never surface any part of the token itself; the fingerprint is
        // enough to tell whether the registered token changed.
        val masked = ""
        onDuringDiskLoadForTest?.invoke()

        _state.update { prev ->
            if ((st.loadPairing()?.pairingId ?: "") != ownerKey) {
                return@update prev
            }
            val sameOwner = ownerKey.isNotEmpty() && prev.pairedOwnerKey == ownerKey
            val hasLiveSession = ownerKey.isNotEmpty() && hasLiveControlSession(ownerKey)
            val effectiveConnected = sameOwner && hasLiveSession && prev.linkConnected
            val effectiveName = if (sameOwner) prev.museName else "Muse"
            prev.copy(
                initialized = true,
                hasMicPermission = hasMic,
                bleName = ident.bleName,
                nodeId = ident.nodeId,
                hasSdkToken = !token.isNullOrBlank(),
                sdkTokenFingerprint = if (token.isNullOrBlank()) {
                    s(R.string.token_not_set, "Not set")
                } else {
                    GadgetStateStore.sdkTokenFingerprint(token)
                },
                sdkTokenMasked = masked,
                isPaired = pairing != null,
                needsPairingRepair = pairing == null && st.hasUnreadablePairing(),
                pairedOwnerKey = ownerKey,
                chats = if (sameOwner) prev.chats else ChatTargets.load(baseDir, ownerKey, mainChatNames()),
                pairedUsername = pairing?.username ?: "",
                museName = effectiveName,
                linkConnected = effectiveConnected,
                suspendedVmId = if (sameOwner) prev.suspendedVmId else null,
                avatarAssets = if (!sameOwner) {
                    effectiveCachedAvatar
                } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                    prev.avatarAssets
                } else if (effectiveCachedAvatar.hasAnyMedia) {
                    effectiveCachedAvatar
                } else {
                    prev.avatarAssets
                },
                pinnedNotice = if (sameOwner) prev.pinnedNotice else "",
                transcriptText = if (sameOwner) prev.transcriptText else "",
                linkStatusText = if (pairing == null) {
                    s(R.string.status_unpaired, "Unpaired")
                } else if (effectiveConnected) {
                    sf(R.string.status_connected, "%1\$s connected", effectiveName)
                } else {
                    sf(R.string.status_waiting_connection, "%1\$s waiting to connect", effectiveName)
                },
                errorSeverity = if (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED) ErrorSeverity.NONE else prev.errorSeverity,
                errorMessage = if (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED) "" else prev.errorMessage,
            )
        }
    }

    fun setSdkToken(rawToken: String): Result<Unit> {
        val st = store ?: return Result.failure(IllegalStateException("Not initialized"))
        return try {
            st.saveSdkToken(rawToken)
            refreshStateFromDisk()
            _state.update {
                it.copy(
                    setupOverrideStep = if (!it.isPaired) 2 else it.setupOverrideStep,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun openSetupStep(step: Int?) {
        _state.update { it.copy(setupOverrideStep = step) }
        if (step == null && _state.value.pairingWindowOpen) {
            stopBlePairing()
        }
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        if (enabled) wakePausedForEnd.set(null)
        _state.update { it.copy(wakeWordEnabled = enabled).clearEndWarning() }
        persistFeatures()
        detectorResetRequested.set(true)
    }

    fun setWakeSensitivity(next: WakeSensitivity) {
        if (_state.value.wakeSensitivity == next) return
        _state.update { it.copy(wakeSensitivity = next) }
        persistFeatures()
        restartAudioLoop()
    }

    fun toggleNightDim() {
        _state.update { it.copy(nightDimEnabled = !it.nightDimEnabled) }
        persistFeatures()
    }

    fun setNightDimEnabled(enabled: Boolean) {
        _state.update { it.copy(nightDimEnabled = enabled) }
        persistFeatures()
    }

    fun setNfcModeEnabled(enabled: Boolean) {
        _state.update { it.copy(nfcModeEnabled = enabled) }
        persistFeatures()
    }

    @Volatile
    private var lastCameraWatchEnabled: CameraWatchOwner = CameraWatchOwner.NONE

    /**
     * Runs one feature's start/stop work. A failure switches only that
     * feature off and records the reason for the settings screen, instead
     * of taking the whole app down.
     */
    private fun safeFeature(name: String, disable: (EchoMuseUiState) -> EchoMuseUiState, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "feature $name failed, disabling it", e)
            _state.update {
                disable(it).copy(
                    featureErrorText = "$name を止めたよ: ${e.message ?: e.javaClass.simpleName}",
                )
            }
            persistFeatures()
        }
    }

    fun setFaceReactionEnabled(enabled: Boolean) {
        if (enabled) lastCameraWatchEnabled = CameraWatchOwner.FACE
        _state.update {
            it.copy(
                faceReactionEnabled = enabled,
                // Face and motion share the front camera; last enabled wins.
                motionWatchEnabled = if (enabled) false else it.motionWatchEnabled,
            )
        }
        persistFeatures()
        safeFeature("顔反応", { it.copy(faceReactionEnabled = false) }) {
            if (enabled) motionWatcher?.stop() else faceWatcher?.stop()
        }
    }

    fun setAutoBrightnessEnabled(enabled: Boolean) {
        _state.update { it.copy(autoBrightnessEnabled = enabled) }
        persistFeatures()
        safeFeature("自動調光", { it.copy(autoBrightnessEnabled = false) }) {
            if (!enabled) unregisterLightSensor()
        }
    }

    fun setReducedMotionEnabled(enabled: Boolean) {
        _state.update { it.copy(reducedMotionEnabled = enabled) }
        persistFeatures()
    }

    fun setBackgroundKeepAwakeEnabled(enabled: Boolean) {
        _state.update { it.copy(backgroundKeepAwakeEnabled = enabled) }
        persistFeatures()
        safeFeature("画面オフ常駐", { it.copy(backgroundKeepAwakeEnabled = false) }) {
            if (!enabled) releaseStandbyWakeLock()
        }
    }

    // --- Extra features: notifications, power/wifi, sensors, motion, BLE ---

    @Volatile
    var activityResumed: Boolean = false

    private var ttsSpeaker: TtsSpeaker? = null
    private var motionWatcher: MotionWatcher? = null
    private var sensorReactions: SensorReactions? = null
    private var blePresence: BlePresence? = null
    private var lastMotionSentMs = 0L
    private const val MOTION_RETRY_MS = 30_000L
    private var prevBatteryPercent = -1
    private var prevCharging = false
    private var prevWifi: Boolean? = null
    private val powerEventCooldown = mutableMapOf<PowerWifiMath.Event, Long>()
    private var bleDimmedScreen = false

    private fun tts(ctx: Context): TtsSpeaker =
        ttsSpeaker ?: TtsSpeaker(ctx).also { ttsSpeaker = it }

    fun setNotifWhitelistApp(packageName: String, enabled: Boolean) {
        _state.update {
            it.copy(
                notifWhitelist = if (enabled) {
                    it.notifWhitelist + packageName
                } else {
                    it.notifWhitelist - packageName
                }
            )
        }
        if (!enabled) {
            // Removing an app also removes what it already left behind:
            // inbox entries and its notice card.
            NotificationInbox.removePackage(packageName)
            _state.update { st ->
                st.copy(notices = st.notices.filter { it.id != "notif-$packageName" })
            }
        }
        persistFeatures()
    }

    fun setNotifCardEnabled(enabled: Boolean) {
        _state.update { it.copy(notifCardEnabled = enabled) }
        persistFeatures()
    }

    fun setNotifForwardEnabled(enabled: Boolean) {
        _state.update { it.copy(notifForwardEnabled = enabled) }
        persistFeatures()
    }

    fun setPowerReportEnabled(enabled: Boolean) {
        _state.update { it.copy(powerReportEnabled = enabled) }
        persistFeatures()
    }

    fun setSensorReactionEnabled(enabled: Boolean) {
        _state.update { it.copy(sensorReactionEnabled = enabled) }
        persistFeatures()
        safeFeature("センサー反応", { it.copy(sensorReactionEnabled = false) }) {
            if (!enabled) {
                sensorReactions?.stop()
                // Clear the stale pressure readout when sensors go off.
                _state.update { it.copy(pressureHpa = -1f) }
            }
        }
    }

    fun setTtsReadoutEnabled(enabled: Boolean) {
        _state.update { it.copy(ttsReadoutEnabled = enabled) }
        persistFeatures()
        if (enabled) {
            safeFeature("読み上げ", { it.copy(ttsReadoutEnabled = false) }) {
                appContext?.let { tts(it).ensureInit() }
            }
        }
    }

    fun setMotionWatchEnabled(enabled: Boolean) {
        if (enabled) lastCameraWatchEnabled = CameraWatchOwner.MOTION
        _state.update {
            it.copy(
                motionWatchEnabled = enabled,
                faceReactionEnabled = if (enabled) false else it.faceReactionEnabled,
            )
        }
        persistFeatures()
        safeFeature("動体検知", { it.copy(motionWatchEnabled = false) }) {
            if (enabled) faceWatcher?.stop() else motionWatcher?.stop()
        }
    }

    fun cycleMotionSensitivity() {
        _state.update { it.copy(motionSensitivity = it.motionSensitivity % 3 + 1) }
        persistFeatures()
    }

    fun setBlePresenceEnabled(enabled: Boolean) {
        _state.update { it.copy(blePresenceEnabled = enabled) }
        persistFeatures()
        safeFeature("BLE在室検知", { it.copy(blePresenceEnabled = false) }) {
            if (!enabled) {
                blePresence?.stop()
                resetBlePresenceState()
            }
        }
    }

    /** Presence + BLE-caused dimming back to neutral (feature off). */
    private fun resetBlePresenceState() {
        val wasDimmedByBle = bleDimmedScreen
        bleDimmedScreen = false
        _state.update {
            it.copy(
                blePresent = false,
                nightDimEnabled = if (wasDimmedByBle) false else it.nightDimEnabled,
            )
        }
        if (wasDimmedByBle) persistFeatures()
    }

    fun setBleTarget(target: String) {
        _state.update { it.copy(bleTarget = target.trim().take(64)) }
        persistFeatures()
    }

    /** True when a chat send would actually be dispatched right now. */
    internal fun canSendChatToSelected(): Boolean {
        val owned = activeControlLink.get() ?: return false
        return owned.session.isReadyAndOpen
    }

    /**
     * Sends a short message to the currently selected chat, if connected.
     * Returns whether the send was dispatched, so callers only consume
     * cooldowns/rate limits on an actual send.
     */
    internal fun sendChatToSelected(text: String): Boolean {
        val owned = activeControlLink.get() ?: return false
        if (!owned.session.isReadyAndOpen) return false
        val chats = try {
            chatsFor(owned.ownerKey, owned.session)
        } catch (_: Exception) {
            return false
        }
        scope.launch {
            try {
                owned.session.sendChat(text.take(500), sessionId = chats.threadId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "sendChat failed: ${e.message}")
            }
        }
        return true
    }

    internal fun showNoticeCard(id: String, title: String, body: String, priority: Int = 1) {
        val notice = NoticeState.sanitize(
            id = id,
            title = title,
            body = body,
            priority = priority,
            ttlMinutes = 60,
            nowMs = System.currentTimeMillis(),
        )
        _state.update { it.copy(notices = NoticeMath.upsert(it.notices, notice, System.currentTimeMillis())) }
        persistFeaturesDebounced()
    }

    private val persistScheduled = AtomicBoolean(false)

    /** Coalesce notice-card persistence; settings/timers persist at once. */
    private fun persistFeaturesDebounced() {
        if (!persistScheduled.compareAndSet(false, true)) return
        scope.launch {
            delay(2_000L)
            persistScheduled.set(false)
            persistFeatures()
        }
    }

    private fun onInboxNotification(entry: InboxNotification) {
        val st = _state.value
        _state.update {
            it.copy(latestNotificationText = "${entry.appLabel}: ${entry.title}".take(120))
        }
        if (st.notifCardEnabled) {
            showNoticeCard(
                id = "notif-${entry.packageName}",
                title = "${entry.appLabel} ${entry.title}".trim(),
                body = entry.text,
            )
        }
        if (st.notifForwardEnabled && canSendChatToSelected() &&
            notificationForwardAllowed(entry.packageName) &&
            forwardRateLimiter.tryAcquire(System.currentTimeMillis())
        ) {
            // Cooldowns above are only consumed when a send can dispatch.
            sendChatToSelected(
                "端末に通知が来たよ。${entry.appLabel}: ${entry.title} ${entry.text}".trim()
            )
        }
        if (st.ttsReadoutEnabled) {
            appContext?.let { tts(it).speak("${entry.appLabel}から通知です。${entry.title}") }
        }
    }

    private val lastNotifForwardMs = mutableMapOf<String, Long>()
    private val forwardRateLimiter = ForwardRateLimiter(maxPerWindow = 6, windowMs = 60_000L)

    /** At most one forwarded notification per app per 30s, to avoid floods. */
    private fun notificationForwardAllowed(packageName: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(lastNotifForwardMs) {
            if (now - (lastNotifForwardMs[packageName] ?: 0L) < 30_000L) return false
            lastNotifForwardMs[packageName] = now
            return true
        }
    }

    private val wifiDebounce = WifiDebounce(requiredSamples = 3)
    private var batteryLowNotified = false

    private fun onPowerWifiEvents(ctx: Context, st: EchoMuseUiState) {
        // Wi-Fi state from *all* networks, debounced; on any exception
        // skip Wi-Fi judgement entirely instead of reporting a loss.
        val wifiSample: Boolean? = try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm == null) {
                null
            } else {
                cm.allNetworks.any { network ->
                    cm.getNetworkCapabilities(network)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }
            }
        } catch (_: Exception) {
            null
        }
        val wifiChangedTo = wifiSample?.let { wifiDebounce.sample(it) }
        val wifi = wifiDebounce.stableState()
        val events = PowerWifiMath.detect(
            prevPercent = prevBatteryPercent,
            percent = st.batteryPercent,
            prevCharging = prevCharging,
            charging = st.batteryCharging,
            prevWifi = null,
            wifi = wifi ?: false,
        ).toMutableList()
        if (wifiChangedTo == false) events += PowerWifiMath.Event.WIFI_LOST
        if (wifiChangedTo == true) events += PowerWifiMath.Event.WIFI_BACK
        // State-based low-battery warning: also fires when the device was
        // already low at startup / after a restart (no crossing edge).
        if (st.batteryPercent in 0..PowerWifiMath.LOW_BATTERY_PERCENT && !st.batteryCharging) {
            if (!batteryLowNotified && PowerWifiMath.Event.BATTERY_LOW !in events) {
                events += PowerWifiMath.Event.BATTERY_LOW
            }
            batteryLowNotified = true
        } else if (st.batteryPercent > PowerWifiMath.LOW_BATTERY_PERCENT + 5 || st.batteryCharging) {
            batteryLowNotified = false
        }
        prevBatteryPercent = st.batteryPercent
        prevCharging = st.batteryCharging
        prevWifi = wifi
        if (!st.powerReportEnabled) return
        val now = System.currentTimeMillis()
        for (event in events) {
            if (now - (powerEventCooldown[event] ?: 0L) < PowerWifiMath.COOLDOWN_MS) continue
            val (title, body) = when (event) {
                PowerWifiMath.Event.CHARGE_COMPLETE -> "充電完了" to "電池が100%になったよ"
                PowerWifiMath.Event.BATTERY_LOW ->
                    "電池が少なくなってきた" to "残り${st.batteryPercent}%だよ"
                PowerWifiMath.Event.WIFI_LOST -> "Wi-Fiが切れた" to "接続を確認してね"
                PowerWifiMath.Event.WIFI_BACK -> "Wi-Fiが戻った" to "接続が復帰したよ"
            }
            showNoticeCard("power-${event.name}", title, body)
            // Only consume the cooldown when the report actually went out
            // (or there is nowhere to send it and the card is the report).
            val sent = sendChatToSelected("端末の状態だよ。$title。$body")
            if (sent) powerEventCooldown[event] = now
        }
    }

    private var lastMotionAttemptMs = 0L

    private fun onMotionDetected() {
        val now = System.currentTimeMillis()
        // Full cooldown only after a successful send; failures retry on a
        // short interval instead of going blind for five minutes.
        if (now - lastMotionSentMs < MotionMath.COOLDOWN_MS) return
        if (now - lastMotionAttemptMs < MOTION_RETRY_MS) return
        lastMotionAttemptMs = now
        val owned = activeControlLink.get() ?: return
        if (!owned.session.isReadyAndOpen) return
        showNoticeCard("motion", "動きを検知したよ", "写真を1枚送るね", priority = 2)
        scope.launch {
            try {
                // Stop the watcher so the snapshot can open the camera.
                motionWatcher?.stop()
                delay(400)
                cameraSnapshot(owned.session, owned.ownerKey, "動体検知で撮った写真だよ。", "front")
                lastMotionSentMs = System.currentTimeMillis()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "motion snapshot failed: ${e.message}")
            }
        }
    }

    private fun onBlePresenceChanged(present: Boolean) {
        _state.update { it.copy(blePresent = present) }
        if (present) {
            if (bleDimmedScreen) {
                bleDimmedScreen = false
                _state.update { it.copy(nightDimEnabled = false) }
            }
            _state.update { it.copy(faceWaveTick = it.faceWaveTick + 1) }
            showNoticeCard("ble-presence", "おかえり、mk", "近くにいるのを検知したよ")
            sendChatToSelected("mkが近くに帰ってきたみたいだよ。")
        } else {
            if (!_state.value.nightDimEnabled) {
                bleDimmedScreen = true
                _state.update { it.copy(nightDimEnabled = true) }
            }
            showNoticeCard("ble-presence", "不在みたいだね", "画面を暗くしておくよ", priority = 0)
        }
    }

    // Registered NFC tag id (hex) -> mode. Persisted in feature prefs.
    private val nfcTagModes = mutableMapOf<String, String>()

    /** Register the most recently touched unknown tag for [mode]. */
    fun registerLastNfcTag(mode: String) {
        val tagId = _state.value.lastNfcTagId
        if (tagId.isEmpty() || mode !in listOf("study", "sleep", "normal")) return
        nfcTagModes[tagId] = mode
        persistFeatures()
        showNoticeCard("nfc-mode", "タグを登録したよ", "次からこのタグで切り替えるね")
    }

    /**
     * NFC tag -> mode switch (study / sleep / normal). Only tags with an
     * explicit mode text or a registered id switch anything; unknown
     * tags are ignored (with a notice so they can be registered), never
     * hashed into a random mode. The dashboard is left untouched.
     */
    fun onNfcTag(text: String?, tagIdHex: String) {
        if (!_state.value.nfcModeEnabled) return
        val normalizedText = text?.trim()?.lowercase().orEmpty()
        val mode = when {
            normalizedText == "study" || normalizedText == "勉強" ||
                normalizedText == "勉強モード" -> "study"
            normalizedText == "sleep" || normalizedText == "おやすみ" ||
                normalizedText == "おやすみモード" -> "sleep"
            normalizedText == "normal" || normalizedText == "通常" ||
                normalizedText == "通常モード" -> "normal"
            else -> nfcTagModes[tagIdHex.lowercase()]
        }
        if (mode == null) {
            _state.update { it.copy(lastNfcTagId = tagIdHex.lowercase()) }
            showNoticeCard(
                "nfc-unknown",
                "未登録のNFCタグだよ",
                "設定画面からこのタグを登録できるよ",
                priority = 0,
            )
            return
        }
        val ctx = appContext
        when (mode) {
            "study" -> {
                _state.update { it.copy(nightDimEnabled = false) }
                val dndError = ctx?.let { ExtraCommands.trySetDnd(it, "priority") }
                showNoticeCard(
                    "nfc-mode", "勉強モード",
                    dndError ?: "お知らせを控えめにしたよ",
                )
            }
            "sleep" -> {
                _state.update { it.copy(nightDimEnabled = true) }
                showNoticeCard("nfc-mode", "おやすみモード", "画面を暗くしたよ", priority = 0)
            }
            else -> {
                _state.update { it.copy(nightDimEnabled = false) }
                val dndError = ctx?.let { ExtraCommands.trySetDnd(it, "off") }
                showNoticeCard(
                    "nfc-mode", "通常モード",
                    dndError ?: "いつもの待機画面に戻したよ",
                )
            }
        }
        persistFeatures()
    }

    /** Per-second upkeep for the extra watchers. */
    private val featureBackoff = FeatureBackoff()

    /** Runs one tick section; failures back off that section only. */
    private fun tickSection(name: String, block: () -> Unit) {
        val now = System.currentTimeMillis()
        if (!featureBackoff.shouldRun(name, now)) return
        try {
            block()
            featureBackoff.onSuccess(name)
        } catch (e: Exception) {
            val delay = featureBackoff.onFailure(name, now)
            Log.w(TAG, "feature tick section $name failed, retry in ${delay}ms", e)
        }
    }

    private fun extraFeatureTickGuarded(ctx: Context, st: EchoMuseUiState) {
        tickSection("hardware-status") {
            val nfc = android.nfc.NfcAdapter.getDefaultAdapter(ctx)
            val usbHost = ctx.packageManager.hasSystemFeature(
                android.content.pm.PackageManager.FEATURE_USB_HOST
            )
            val dnd = ExtraCommands.dndAccessGranted(ctx)
            val blePerm = blePresence?.hasScanPermission()
                ?: (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
                    ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) ==
                    PackageManager.PERMISSION_GRANTED)
            val bleEnabled = try {
                ctx.getSystemService(android.bluetooth.BluetoothManager::class.java)
                    ?.adapter?.isEnabled == true
            } catch (_: Exception) {
                false
            }
            val bleFailed = blePresence?.lastScanFailed == true
            val homeHeld = try {
                val roleManager = ctx.getSystemService(android.app.role.RoleManager::class.java)
                roleManager?.isRoleHeld(android.app.role.RoleManager.ROLE_HOME) == true
            } catch (_: Exception) {
                false
            }
            if (st.nfcSupported != (nfc != null) || st.nfcEnabled != (nfc?.isEnabled == true) ||
                st.usbHostSupported != usbHost || st.dndAccessGranted != dnd ||
                st.bleScanPermissionGranted != blePerm ||
                st.bleBluetoothEnabled != bleEnabled ||
                st.bleLastScanFailed != bleFailed ||
                st.homeRoleHeld != homeHeld
            ) {
                _state.update {
                    it.copy(
                        nfcSupported = nfc != null,
                        nfcEnabled = nfc?.isEnabled == true,
                        usbHostSupported = usbHost,
                        dndAccessGranted = dnd,
                        bleScanPermissionGranted = blePerm,
                        bleBluetoothEnabled = bleEnabled,
                        bleLastScanFailed = bleFailed,
                        homeRoleHeld = homeHeld,
                    )
                }
            }
        }
        tickSection("power-wifi") { onPowerWifiEvents(ctx, st) }
        tickSection("sensors") {
            if (st.sensorReactionEnabled) {
                if (sensorReactions == null) {
                    sensorReactions = SensorReactions(
                        ctx,
                        onHandWave = {
                            _state.update { it.copy(faceWaveTick = it.faceWaveTick + 1) }
                            showNoticeCard("sensor-wave", "やあ、mk", "手かざしに気づいたよ", priority = 0)
                            pulseScreenWake()
                        },
                        onShake = {
                            _state.update { it.copy(faceWaveTick = it.faceWaveTick + 1) }
                            showNoticeCard("sensor-shake", "持ち上げたね", "どうしたの、mk", priority = 0)
                        },
                        onPressure = { hpa ->
                            _state.update {
                                if (kotlin.math.abs(it.pressureHpa - hpa) < 0.5f) it
                                else it.copy(pressureHpa = hpa)
                            }
                        },
                    )
                }
                sensorReactions?.start()
            } else {
                sensorReactions?.stop()
                if (st.pressureHpa > 0f) {
                    _state.update { it.copy(pressureHpa = -1f) }
                }
            }
        }
        tickSection("motion") {
            val shouldMotionWatch = CameraWatchArbiter.resolve(
                st.faceReactionEnabled, st.motionWatchEnabled, lastCameraWatchEnabled,
            ) == CameraWatchOwner.MOTION &&
                st.effectiveStage == ScreenStage.STANDBY &&
                st.isPaired &&
                !cameraMutex.isLocked &&
                ctx.checkSelfPermission(android.Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (shouldMotionWatch) {
                if (motionWatcher == null) {
                    motionWatcher = MotionWatcher(
                        ctx,
                        sensitivity = { _state.value.motionSensitivity },
                        onMotion = { onMotionDetected() },
                        onWatchingChanged = { watching ->
                            _state.update { it.copy(motionWatching = watching) }
                        },
                    )
                }
                motionWatcher?.start()
            } else {
                motionWatcher?.stop()
            }
        }
        tickSection("ble") {
            if (st.blePresenceEnabled && st.bleTarget.isNotBlank()) {
                if (blePresence == null) {
                    blePresence = BlePresence(
                        ctx,
                        target = { _state.value.bleTarget },
                        onPresenceChanged = { onBlePresenceChanged(it) },
                    )
                }
                blePresence?.tick()
            } else {
                blePresence?.stop()
                if (st.blePresent || bleDimmedScreen) resetBlePresenceState()
            }
        }
    }

    private fun pulseScreenWake() {
        val ctx = appContext ?: return
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            @Suppress("DEPRECATION")
            val pulse = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:hand-wave",
            )
            pulse.acquire(3_000L)
        } catch (_: Exception) {
        }
    }

    // --- Standby features: dashboard, notices, timers, battery, light, face ---

    private fun featurePrefs() =
        appContext?.getSharedPreferences(FEATURE_PREFS, Context.MODE_PRIVATE)

    private fun loadFeatureState() {
        val prefs = featurePrefs() ?: return
        val dashboard = try {
            DashboardState.fromJson(prefs.getString("dashboard", null)?.let { JSONObject(it) })
        } catch (_: Exception) {
            DashboardState()
        }
        val notices = try {
            prefs.getString("notices", null)?.let { JSONArray(it).toNoticeList() }.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val timers = try {
            prefs.getString("timers", null)?.let { JSONArray(it).toTimerList() }.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        _state.update {
            it.copy(
                dashboard = dashboard,
                notices = NoticeMath.prune(notices, System.currentTimeMillis()),
                timers = timers.sortedBy { t -> t.triggerAtMs },
                faceReactionEnabled = prefs.getBoolean("face_reaction", false) &&
                    !prefs.getBoolean("motion_watch", false),
                autoBrightnessEnabled = prefs.getBoolean("auto_brightness", true),
                reducedMotionEnabled = prefs.getBoolean("reduced_motion", false),
                backgroundKeepAwakeEnabled = prefs.getBoolean("background_keep_awake", true),
                notifWhitelist = prefs.getStringSet("notif_whitelist", emptySet()).orEmpty(),
                notifCardEnabled = prefs.getBoolean("notif_card", true),
                notifForwardEnabled = prefs.getBoolean("notif_forward", false),
                powerReportEnabled = prefs.getBoolean("power_report", false),
                sensorReactionEnabled = prefs.getBoolean("sensor_reaction", false),
                ttsReadoutEnabled = prefs.getBoolean("tts_readout", false),
                // Legacy prefs may have face+motion both on; motion wins so
                // the two never fight over the front camera after an update.
                motionWatchEnabled = prefs.getBoolean("motion_watch", false),
                motionSensitivity = prefs.getInt("motion_sensitivity", 2),
                blePresenceEnabled = prefs.getBoolean("ble_presence", false),
                bleTarget = prefs.getString("ble_target", "").orEmpty(),
                wakeWordEnabled = prefs.getBoolean("wake_word", true),
                wakeSensitivity = try {
                    WakeSensitivity.valueOf(
                        prefs.getString("wake_sensitivity", WakeSensitivity.DEFAULT.name)
                            ?: WakeSensitivity.DEFAULT.name,
                    )
                } catch (_: Exception) {
                    WakeSensitivity.DEFAULT
                },
                nightDimEnabled = prefs.getBoolean("night_dim", false),
                videoCallEnabled = prefs.getBoolean("video_call", false),
                nfcModeEnabled = prefs.getBoolean("nfc_mode", true),
            )
        }
        try {
            val raw = prefs.getString("nfc_tag_modes", null)
            if (raw != null) {
                val json = JSONObject(raw)
                nfcTagModes.clear()
                json.keys().forEach { key -> nfcTagModes[key] = json.optString(key) }
            }
        } catch (_: Exception) {
        }
        // Timers restored from disk get the restore treatment on the
        // first tick (ring if recently due, notice-only if long overdue),
        // and future ones are re-registered with AlarmManager.
        timersRestoredPending = true
        appContext?.let { TimerAlarmScheduler.scheduleAll(it, _state.value.timers) }
    }

    @Volatile
    private var timersRestoredPending = false

    private fun persistFeatures() {
        val prefs = featurePrefs() ?: return
        val st = _state.value
        try {
            prefs.edit()
                .putString("dashboard", st.dashboard.toJson().toString())
                .putString("notices", JSONArray(st.notices.map { it.toJson() }).toString())
                .putString("timers", JSONArray(st.timers.map { it.toJson() }).toString())
                .putBoolean("face_reaction", st.faceReactionEnabled)
                .putBoolean("auto_brightness", st.autoBrightnessEnabled)
                .putBoolean("reduced_motion", st.reducedMotionEnabled)
                .putBoolean("background_keep_awake", st.backgroundKeepAwakeEnabled)
                .putStringSet("notif_whitelist", st.notifWhitelist)
                .putBoolean("notif_card", st.notifCardEnabled)
                .putBoolean("notif_forward", st.notifForwardEnabled)
                .putBoolean("power_report", st.powerReportEnabled)
                .putBoolean("sensor_reaction", st.sensorReactionEnabled)
                .putBoolean("tts_readout", st.ttsReadoutEnabled)
                .putBoolean("motion_watch", st.motionWatchEnabled)
                .putInt("motion_sensitivity", st.motionSensitivity)
                .putBoolean("ble_presence", st.blePresenceEnabled)
                .putString("ble_target", st.bleTarget)
                .putBoolean("wake_word", st.wakeWordEnabled)
                .putString("wake_sensitivity", st.wakeSensitivity.name)
                .putBoolean("night_dim", st.nightDimEnabled)
                .putBoolean("video_call", st.videoCallEnabled)
                .putBoolean("nfc_mode", st.nfcModeEnabled)
                .putString("nfc_tag_modes", JSONObject(nfcTagModes as Map<*, *>).toString())
                .apply()
        } catch (_: Exception) {
        }
    }

    private fun ensureFeatureLoop() {
        if (featureLoopJob?.isActive == true) return
        featureLoopJob = scope.launch {
            while (isActive) {
                try {
                    featureTick()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "feature tick failed", e)
                }
                delay(1_000L)
            }
        }
    }

    private fun featureTick() {
        val ctx = appContext ?: return
        val now = System.currentTimeMillis()
        // Watchdog: revive background loops that died (exception, OEM
        // kill of a coroutine) instead of staying silently disconnected.
        tickSection("watchdog") {
            if (linkLoopJob?.isActive != true) ensureLinkLoop()
            if (tokenRotateJob?.isActive != true) ensureTokenRotationLoop()
            if (avatarSyncLoopJob?.isActive != true) ensureAvatarSyncLoop()
            if (_state.value.hasMicPermission && audioLoopJob?.isActive != true) {
                ensureAudioLoop()
            }
        }
        // Battery for the standby dashboard.
        try {
            val battery = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (battery != null) {
                val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                val status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                _state.update {
                    if (it.batteryPercent == percent && it.batteryCharging == charging) it
                    else it.copy(batteryPercent = percent, batteryCharging = charging)
                }
            }
        } catch (_: Exception) {
        }
        // Expire notices and fire due timers/alarms.
        val st = _state.value
        val pruned = NoticeMath.prune(st.notices, now)
        if (pruned.size != st.notices.size) {
            _state.update { it.copy(notices = pruned) }
            persistFeatures()
        }
        val due = st.timers.filter { it.isDue(now) }
        if (due.isNotEmpty()) {
            val restored = timersRestoredPending
            timersRestoredPending = false
            // Restored long-overdue timers only notify; recently due or
            // normally-due timers ring. See TimerMath.restoreAction.
            val ringing = if (restored) {
                due.filter { TimerMath.restoreAction(it, now) == TimerMath.RestoreAction.RING }
            } else {
                due
            }
            val notifyOnly = due - ringing.toSet()
            _state.update { current ->
                current.copy(
                    timers = current.timers.filter { t -> due.none { it.id == t.id } },
                    timerAlertText = if (ringing.isEmpty()) {
                        current.timerAlertText
                    } else {
                        ringing.joinToString(" / ") { it.label.ifEmpty { "Timer" } }
                    },
                )
            }
            due.forEach { TimerAlarmScheduler.cancel(ctx, it.id) }
            if (notifyOnly.isNotEmpty()) {
                showNoticeCard(
                    "timer-overdue",
                    "過ぎていたタイマーがあるよ",
                    notifyOnly.joinToString(" / ") {
                        it.label.ifEmpty { "タイマー" }
                    },
                )
            }
            if (ringing.isNotEmpty()) {
                timerAlertUntilMs = now + 60_000L
                scope.launch { ringTimerAlert() }
                if (st.ttsReadoutEnabled) {
                    val label = ringing.joinToString("、") { it.label.ifEmpty { "タイマー" } }
                    tts(ctx).speak("$label の時間です")
                }
            }
            persistFeatures()
        } else if (st.timerAlertText.isNotEmpty() && now >= timerAlertUntilMs) {
            _state.update { it.copy(timerAlertText = "") }
        }
        // Background residency: wake lock + battery/notification status.
        updateBackgroundResident(ctx, st)
        safeFeature("追加機能", { it }) { extraFeatureTickGuarded(ctx, st) }
        // Ambient-light sensor follows its setting.
        if (st.autoBrightnessEnabled && lightListener == null) registerLightSensor(ctx)
        if (!st.autoBrightnessEnabled && lightListener != null) unregisterLightSensor()
        // Face watch only on standby, only when enabled, never during a call
        // or while a snapshot is using the camera.
        val cameraOwner = CameraWatchArbiter.resolve(
            st.faceReactionEnabled, st.motionWatchEnabled, lastCameraWatchEnabled,
        )
        val shouldWatch = cameraOwner == CameraWatchOwner.FACE &&
            st.effectiveStage == ScreenStage.STANDBY &&
            st.isPaired &&
            !cameraMutex.isLocked &&
            ctx.checkSelfPermission(android.Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (shouldWatch) {
            if (faceWatcher == null) {
                faceWatcher = FacePresenceWatcher(
                    ctx,
                    onWave = { _state.update { it.copy(faceWaveTick = it.faceWaveTick + 1) } },
                    onWatchingChanged = { watching ->
                        _state.update { it.copy(cameraWatching = watching) }
                    },
                )
            }
            faceWatcher?.start()
        } else {
            faceWatcher?.stop()
        }
    }

    /**
     * Keeps wake-word listening alive with the screen off: a partial wake
     * lock holds the CPU only while standby listening needs it (a call has
     * its own wake lock). Also mirrors battery-optimization / notification
     * state into the UI state for the settings screen and health output.
     */
    private fun updateBackgroundResident(ctx: Context, st: EchoMuseUiState) {
        val batteryIgnored = BackgroundStatus.isIgnoringBatteryOptimizations(ctx)
        val notifications = BackgroundStatus.notificationsEnabled(ctx)
        if (st.batteryOptimizationIgnored != batteryIgnored ||
            st.notificationsEnabled != notifications
        ) {
            _state.update {
                it.copy(
                    batteryOptimizationIgnored = batteryIgnored,
                    notificationsEnabled = notifications,
                )
            }
        }
        val shouldHold = BackgroundMath.shouldHoldWakeLock(
            keepAwakeEnabled = st.backgroundKeepAwakeEnabled,
            isPaired = st.isPaired,
            wakeWordEnabled = st.wakeWordEnabled,
            inCall = isCallActive,
            hasMicPermission = st.hasMicPermission,
            wakeListeningActive = st.wakeListeningActive,
        )
        if (shouldHold) {
            // Timeout-bounded acquire, refreshed by this per-second tick:
            // a wedged holder can never keep the CPU awake forever.
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            try {
                val lock = standbyWakeLock ?: pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "echomuse:standby-wake-word",
                ).apply { setReferenceCounted(false) }
                    .also { standbyWakeLock = it }
                lock.acquire(STANDBY_WAKE_LOCK_TIMEOUT_MS)
            } catch (e: Exception) {
                Log.w(TAG, "standby wake lock acquire failed", e)
                standbyWakeLock = null
            }
        } else {
            releaseStandbyWakeLock()
        }
    }

    internal fun releaseStandbyWakeLockForDestroy() = releaseStandbyWakeLock()

    private fun releaseStandbyWakeLock() {
        try {
            if (standbyWakeLock?.isHeld == true) standbyWakeLock?.release()
        } catch (_: Exception) {
        }
        standbyWakeLock = null
    }

    /** AlarmManager delivery: fire due timers now, even after process death. */
    internal fun onTimerAlarmFired(timerId: String?) {
        try {
            featureTick()
        } catch (e: Exception) {
            Log.w(TAG, "timer alarm tick failed", e)
        }
    }

    private suspend fun ringTimerAlert() {
        // Vibrate alongside the tone so the timer is noticed in a pocket
        // or with the alarm stream turned down.
        appContext?.let { ctx ->
            try {
                ExtraCommands.vibrate(ctx, "double")
            } catch (_: Exception) {
            }
        }
        var tone: ToneGenerator? = null
        try {
            tone = ToneGenerator(AudioManager.STREAM_ALARM, 80)
            repeat(3) {
                tone.startTone(ToneGenerator.TONE_PROP_BEEP, 400)
                delay(650L)
            }
        } catch (_: Exception) {
        } finally {
            try {
                tone?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun registerLightSensor(ctx: Context) {
        val manager = ctx.getSystemService(SensorManager::class.java) ?: return
        val sensor = manager.getDefaultSensor(Sensor.TYPE_LIGHT) ?: return
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val lux = event.values.firstOrNull() ?: return
                val fraction = AmbientLightMath.smooth(
                    smoothedBrightness,
                    AmbientLightMath.brightnessFraction(lux),
                )
                smoothedBrightness = fraction
                _state.update {
                    if (kotlin.math.abs(it.autoBrightnessFraction - fraction) < 0.01f &&
                        kotlin.math.abs(it.ambientLux - lux) < 1f
                    ) {
                        it
                    } else {
                        it.copy(ambientLux = lux, autoBrightnessFraction = fraction)
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)) {
            lightListener = listener
        }
    }

    private fun unregisterLightSensor() {
        val listener = lightListener ?: return
        lightListener = null
        smoothedBrightness = null
        try {
            appContext?.getSystemService(SensorManager::class.java)?.unregisterListener(listener)
        } catch (_: Exception) {
        }
        _state.update { it.copy(ambientLux = -1f, autoBrightnessFraction = -1f) }
    }

    fun startBlePairing(timeoutSec: Int = 600, force: Boolean = false) {
        val ctx = appContext ?: return
        val st = store ?: return
        stopBlePairing()

        val server = AndroidBlePairingServer(
            context = ctx,
            store = st,
            onStatusUpdate = { msg ->
                _state.update { it.copy(pairingStatusText = msg) }
            },
            onProvisionCommitted = {
                handleProvisionCommitted()
            },
            onPairedSuccess = { saved ->
                handlePairingCompleted(expectedOwnerKey = saved.pairingId)
            },
            onClosed = ::handleBleServerClosed,
        )
        try {
            val ident: GadgetIdentity = server.start(timeoutSec, force = force)
            bleServer = server
            _state.update {
                it.copy(
                    bleName = ident.bleName,
                    pairingWindowOpen = true,
                    pairingRemainingSec = timeoutSec,
                    pairingStatusText = s(R.string.ble_starting, "Starting BLE advertising…"),
                )
            }
            pairingCountdownJob?.cancel()
            pairingCountdownJob = scope.launch {
                var rem = timeoutSec
                while (rem > 0 && isActive && _state.value.pairingWindowOpen) {
                    delay(1000L)
                    rem -= 1
                    _state.update { s -> if (s.pairingWindowOpen) s.copy(pairingRemainingSec = rem) else s }
                }
            }
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    pairingWindowOpen = false,
                    pairingStatusText = sf(R.string.ble_start_error, "BLE start error: %1\$s", e.message ?: e.javaClass.simpleName),
                )
            }
        }
    }

    internal fun handleBleServerClosed(reason: String) {
        pairingCountdownJob?.cancel()
        _state.update {
            it.copy(
                pairingWindowOpen = false,
                pairingRemainingSec = 0,
                pairingStatusText = if (reason.isNotEmpty()) reason else it.pairingStatusText,
            )
        }
    }

    fun stopBlePairing() {
        pairingCountdownJob?.cancel()
        bleServer?.stop()
        bleServer = null
        _state.update { it.copy(pairingWindowOpen = false, pairingRemainingSec = 0) }
    }

    private fun prunePendingEndCallsLocked(now: Long = SystemClock.elapsedRealtime()): String {
        val st = store
        if (st != null) {
            val liveOwner = st.loadPairing()?.pairingId ?: ""
            if (liveOwner.isEmpty()) {
                pendingEndCalls.clear()
            } else {
                pendingEndCalls.removeIf {
                    now - it.createdAtElapsedMs > PENDING_END_CALL_TTL_MS || it.ownerKey != liveOwner
                }
            }
            return liveOwner
        }
        pendingEndCalls.removeIf { now - it.createdAtElapsedMs > PENDING_END_CALL_TTL_MS }
        return ""
    }

    internal fun pendingEndCallsFor(ownerKey: String, vmId: String): List<PendingEndCall> =
        synchronized(pendingEndCallsLock) {
            val liveOwner = prunePendingEndCallsLocked()
            if (store != null && liveOwner != ownerKey) emptyList()
            else pendingEndCalls.filter { it.ownerKey == ownerKey && it.vmId == vmId }
        }

    private fun evictStaleOwnerResources(newOwnerKey: String) {
        wakePausedForEnd.updateAndGet { it?.takeIf { item -> item.ownerKey == newOwnerKey } }
        if (newOwnerKey.isEmpty() || (activeLinkOwnerKey.isNotEmpty() && activeLinkOwnerKey != newOwnerKey)) {
            closeSoundPlayer()
        }
        if (newOwnerKey.isEmpty() || (avatarSyncOwnerKey.isNotEmpty() && avatarSyncOwnerKey != newOwnerKey)) {
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
        }
        if (isCallActive && activeCallOwnerKey != newOwnerKey) {
            hangupCall("owner_switched")
        }
        synchronized(pendingEndCallsLock) {
            if (store != null) {
                prunePendingEndCallsLocked()
            } else if (newOwnerKey.isEmpty()) {
                pendingEndCalls.clear()
            } else {
                pendingEndCalls.removeIf { it.ownerKey != newOwnerKey }
            }
        }
        val liveOwner = store?.loadPairing()?.pairingId ?: newOwnerKey
        val cachedOwner = cachedVmTarget?.ownerKey
        val prewarmOwner = synchronized(prewarmLock) { prewarmedVoiceLink?.target?.ownerKey }
        if (liveOwner.isEmpty() ||
            (cachedOwner != null && cachedOwner != liveOwner) ||
            (prewarmOwner != null && prewarmOwner != liveOwner)
        ) {
            clearPrewarmedVoiceLink(clearVmCache = true)
        }
    }

    private fun hasLiveControlSession(ownerKey: String? = null): Boolean {
        val cur = activeControlLink.get() ?: return false
        if (!cur.session.isReadyAndOpen) {
            activeControlLink.compareAndSet(cur, null)
            return false
        }
        return ownerKey == null || cur.ownerKey == ownerKey
    }

    internal fun handleProvisionCommitted() {
        val ownerKey = store?.loadPairing()?.pairingId ?: return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = store?.loadPairing()?.pairingId ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDisk()
        if (store?.matchesPairing(ownerKey) != true) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected && (activeLinkOwnerKey != ownerKey || linkLoopJob?.isActive != true)) {
            restartLinkLoop(forOwnerKey = ownerKey, clearVmCache = cachedVmTarget?.ownerKey != ownerKey)
        }
    }

    internal fun handlePairingCompleted(
        expectedOwnerKey: String? = null,
        onDuringDiskLoadForTest: (() -> Unit)? = null,
    ) {
        val st = store
        val current = st?.loadPairing() ?: return
        val ownerKey = current.pairingId
        if (ownerKey.isEmpty() || (expectedOwnerKey != null && expectedOwnerKey != ownerKey)) return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = st.loadPairing()?.pairingId ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDiskInternal(onDuringDiskLoadForTest)
        if (!st.matchesPairing(ownerKey)) return
        _state.update { prev ->
            if (!prev.isPaired || prev.pairedOwnerKey != ownerKey || !st.matchesPairing(ownerKey)) {
                prev
            } else {
                prev.copy(
                    pairingWindowOpen = false,
                    pairingRemainingSec = 0,
                    setupOverrideStep = 3,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        if (!st.matchesPairing(ownerKey)) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected && (activeLinkOwnerKey != ownerKey || linkLoopJob?.isActive != true)) {
            restartLinkLoop(forOwnerKey = ownerKey, clearVmCache = cachedVmTarget?.ownerKey != ownerKey)
        }
    }

    /**
     * Erase owner-scoped local content on unpair: dashboard, notices,
     * pinned card, notification inbox, app-control log, BLE target and
     * registered NFC tags. Timers/alarms are the user's own and stay.
     */
    private fun clearOwnerLocalData() {
        NotificationInbox.clear()
        blePresence?.stop()
        resetBlePresenceState()
        nfcTagModes.clear()
        _state.update {
            it.copy(
                dashboard = DashboardState(),
                notices = emptyList(),
                pinnedNotice = "",
                latestNotificationText = "",
                bleTarget = "",
                blePresent = false,
                lastNfcTagId = "",
            )
        }
        appContext?.let { ctx ->
            try {
                ctx.getSharedPreferences("app_control_log", Context.MODE_PRIVATE)
                    .edit().clear().apply()
            } catch (_: Exception) {
            }
        }
        persistFeatures()
    }

    fun unpairDevice() {
        hangupCall("unpair")
        clearOwnerLocalData()
        stopBlePairing()
        closeSoundPlayer()
        activeControlLink.set(null)
        activeLinkOwnerKey = ""
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        avatarSyncJob?.cancel()
        avatarSyncJob = null
        avatarSyncOwnerKey = ""
        val st = store
        st?.unpair()
        val baseDir = storeDir ?: appContext?.let { File(it.filesDir, "musegadget") }
        if (st != null) {
            synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
            if (baseDir != null) {
                AvatarSync.reconcileAndLoadCache(baseDir) { st.loadPairing()?.pairingId ?: "" }
            }
        } else {
            clearPendingEndCalls()
            if (baseDir != null) AvatarSync.clearCache(baseDir)
        }
        clearPrewarmedVoiceLink(clearVmCache = true)
        refreshStateFromDisk()
        _state.update { prev ->
            if (st != null && st.loadPairing() != null) prev
            else prev.copy(
                isPaired = false,
                pairedOwnerKey = "",
                chats = ChatTargets(),
                activeChatName = "",
                pairedUsername = "",
                linkConnected = false,
                suspendedVmId = null,
                linkStatusText = s(R.string.status_unpaired, "Unpaired"),
                museName = "Muse",
                avatarAssets = AvatarAssets(),
                pinnedNotice = "",
                transcriptText = "",
                setupOverrideStep = 2,
            )
        }
    }

    fun reconnectNow() {
        _state.update { it.copy(errorSeverity = ErrorSeverity.NONE, errorMessage = "") }
        restartLinkLoop()
    }

    fun applyUiPreview(mode: String) {
        when (mode) {
            "standby" -> {
                hangupCall("ui_preview")
                _state.update {
                    it.copy(
                        hasSdkToken = true,
                        isPaired = true,
                        linkConnected = true,
                        linkStatusText = sf(R.string.status_connected, "%1\$s connected", "Muse"),
                        wakeWordEnabled = true,
                        callPhase = CallPhase.IDLE,
                        hangupSeconds = 0,
                        setupOverrideStep = null,
                        errorSeverity = ErrorSeverity.NONE,
                    )
                }
            }
            "speaking" -> _state.update {
                it.copy(
                    callPhase = CallPhase.SPEAKING,
                    transcriptText = s(R.string.preview_transcript, "Good morning. It's sunny today with a high of 14°C. You have a design review scheduled at 10:00 AM. Are there any notes or items you'd like to prepare?"),
                )
            }
            "listening" -> _state.update {
                it.copy(
                    callPhase = CallPhase.LISTENING,
                    transcriptText = "",
                    micRms = 1100,
                )
            }
            "reset" -> {
                hangupCall("ui_preview")
                _state.update {
                    it.copy(
                        callPhase = CallPhase.IDLE,
                        hangupSeconds = 0,
                        transcriptText = "",
                        setupOverrideStep = null,
                        errorSeverity = ErrorSeverity.NONE,
                        errorMessage = "",
                    )
                }
                refreshStateFromDisk()
            }
        }
    }

    fun startVoiceCall(threadId: String? = null, fromWakeWord: Boolean = false): Boolean {
        if (threadId != null && threadId.isBlank()) return false
        if (_state.value.suspendedVmId != null) return false
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed < _state.value.postHangupGuardUntilElapsedMs) {
            return false
        }
        val st = store ?: return false
        val pairing = st.loadPairing()
        if (pairing == null) {
            _state.update { it.copy(setupOverrideStep = if (it.hasSdkToken) 2 else 1) }
            return false
        }
        if (!_state.value.hasMicPermission) {
            _state.update {
                it.copy(
                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                    errorMessage = s(R.string.error_mic_permission, "Microphone permission is not granted"),
                )
            }
            return false
        }

        // Capture once, before any connection work. Changes while dialing apply to the next call.
        val state = _state.value
        if (state.pairedOwnerKey != pairing.pairingId) return false
        val chats = state.chats
        if (threadId == null && chats == null) {
            _state.update { it.copy(errorMessage = s(R.string.error_cannot_load_chats, "Cannot start call because chat destinations could not be loaded")) }
            return false
        }
        val destination = threadId ?: chats?.threadId
        val callGen: Long
        synchronized(callLock) {
            if (activeCallGen != 0L || closingCallJob?.isCompleted == false) {
                return false
            }
            if (SystemClock.elapsedRealtime() < _state.value.postHangupGuardUntilElapsedMs) {
                return false
            }
            callGen = ++nextCallGen
            activeCallGen = callGen
            activeCallOwnerKey = pairing.pairingId
        }

        closeSoundPlayer()

        CallDiagnostics.record("call", if (fromWakeWord) "wake" else "manual")
        // Discard pre-wake audio so the spoken "Hey Muse" wake phrase (and local wake chime)
        // is never transmitted to Muse as a user chat utterance.
        preRollBuffer.startCapture(
            includePreRoll = false,
            muteUntilElapsedMs = SystemClock.elapsedRealtime() + WAKE_CHIME_MUTE_MS,
        )
        detectorResetRequested.set(true)
        wakeDisplayAndBringToFront()
        EarconPlayer.playWakeChime()

        _state.update { s ->
            if (isCallGenActive(callGen)) {
                s.copy(
                    callPhase = CallPhase.CONNECTING,
                    activeChatName = if (threadId != null) s(R.string.chat_temporary, "Temporary") else requireNotNull(chats).selected,
                    hangupSeconds = 0,
                    transcriptText = "",
                    liveVideoActive = false,
                    videoTransport = "",
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            } else s
        }

        val launchedJob = scope.launch {
            val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager
            // Wake-lock acquisition must never wedge call state: failures
            // are logged and the call proceeds without the lock.
            fun acquireLock(level: Int, tag: String): PowerManager.WakeLock? = try {
                pm?.newWakeLock(level, tag)?.apply {
                    setReferenceCounted(false)
                    acquire(CALL_WAKE_LOCK_TIMEOUT_MS)
                }
            } catch (e: Exception) {
                Log.w(TAG, "call wake lock acquire failed ($tag)", e)
                null
            }
            val wl = acquireLock(PowerManager.PARTIAL_WAKE_LOCK, "echomuse:voicecall")
            @Suppress("DEPRECATION")
            val screenWl = acquireLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:callscreen",
            )
            // Renew before the timeout so a long call does not lose its
            // locks at 310s and get suspended mid-conversation.
            val wakeRenewJob = scope.launch {
                while (isActive && isCallGenActive(callGen)) {
                    delay(CALL_WAKE_LOCK_RENEW_MS)
                    if (!isCallGenActive(callGen)) break
                    try {
                        wl?.acquire(CALL_WAKE_LOCK_TIMEOUT_MS)
                    } catch (_: Exception) {
                    }
                    try {
                        screenWl?.acquire(CALL_WAKE_LOCK_TIMEOUT_MS)
                    } catch (_: Exception) {
                    }
                }
            }
            var track: AndroidPcm24kTrack? = null
            var voiceLinkStop: CompletableDeferred<Unit>? = null
            val callStartMs = SystemClock.elapsedRealtime()
            try {
                val ownerKey = pairing.pairingId
                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                flushPendingEndCalls(ownerKey)

                suspend fun openFreshVoiceSession(allowCache: Boolean): Pair<LinkSession, CompletableDeferred<Unit>>? {
                    if (!isCallGenActive(callGen)) return null
                    var targetVmId = ""
                    var targetToken = ""
                    var targetNoiseHost = ServerHosts.noiseHost(pairing.noiseHost)

                    val connectedVm = activeControlLink.get()?.takeIf { it.ownerKey == ownerKey }?.session?.vmId
                    val cached = cachedVmTarget
                    if (allowCache &&
                        cached != null &&
                        cached.ownerKey == ownerKey &&
                        (connectedVm == null || cached.vmId == connectedVm) &&
                        (SystemClock.elapsedRealtime() - cached.cachedAtElapsedMs) < VM_CACHE_MAX_AGE_MS
                    ) {
                        targetVmId = cached.vmId
                        targetToken = cached.vmAuthToken
                        targetNoiseHost = cached.noiseHost
                        Log.i(TAG, "startVoiceCall: using cached VM target $targetVmId (skip GET /vms)")
                    } else {
                        var (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                        if (!isCallGenActive(callGen)) return null
                        if (status == 401) {
                            val (updated, _) = rotateDeviceTokenWithStatus(pairing)
                            if (!isCallGenActive(callGen) || !st.matchesPairing(ownerKey)) return null
                            if (!updated) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen)) s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = s(R.string.error_token_refresh_failed, "Could not refresh token. Please try again shortly."),
                                    ) else s
                                }
                                return null
                            }
                            val refreshed = st.loadPairing()?.takeIf { it.pairingId == ownerKey } ?: return null
                            val retry = MuseApi.fetchVmsWithStatus(refreshed.accessToken, apiRoot)
                            vms = retry.first
                            status = retry.second
                        }
                        if (!isCallGenActive(callGen)) return null
                        if (vms.isEmpty()) {
                            _state.update { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = if (isNetworkOnline()) {
                                            sf(
                                                R.string.error_fetch_vms_failed,
                                                "Could not fetch Muse VMs (HTTP %1\$s)",
                                                status ?: s(R.string.error_connection_failed_short, "connection failed"),
                                            )
                                        } else {
                                            s(R.string.error_wifi_disconnected, "Wi-Fi is disconnected")
                                        },
                                    )
                                } else s
                            }
                            return null
                        }
                        val targetVm: MuseVmEntry = if (connectedVm != null) MuseApi.requireVm(vms, connectedVm)
                            else requireNotNull(MuseApi.selectVm(vms, pairing.preferredVmId))
                        targetVmId = MuseApi.vmSessionId(targetVm)
                        targetToken = targetVm.vmAuthToken
                        if (targetVmId.isEmpty()) {
                            _state.update { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = s(R.string.error_vm_id_unresolved, "Could not resolve target Muse VM ID"),
                                    )
                                } else s
                            }
                            return null
                        }
                        cacheVmTarget(ownerKey, targetVmId, targetToken, targetNoiseHost, apiRoot)
                    }

                    val dummyDesc = buildDeviceDescription(pairing.nodeId)
                    for (attempt in 1..2) {
                        if (!isCallGenActive(callGen)) return null
                        val stopDef = CompletableDeferred<Unit>()
                        val candidate = LinkSession(
                            noiseHost = targetNoiseHost,
                            vmId = targetVmId,
                            vmAuthToken = targetToken,
                            device = dummyDesc,
                            registerDevice = false,
                            appId = "hatch-web",
                            ownerGuard = { st.matchesPairing(ownerKey) },
                        )
                        val sessJob = launch {
                            val outcome = candidate.run(stopDef)
                            if (outcome == LinkOutcome.UNREACHABLE && attempt == 1 && isCallGenActive(callGen)) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                st.wake(pairing, targetVmId)
                            }
                        }
                        try {
                            candidate.waitTransportReady(20_000L)
                            if (!isCallGenActive(callGen)) {
                                stopDef.complete(Unit)
                                sessJob.cancel()
                                return null
                            }
                            return candidate to stopDef
                        } catch (e: CancellationException) {
                            stopDef.complete(Unit)
                            sessJob.cancel()
                            throw e
                        } catch (_: Exception) {
                            stopDef.complete(Unit)
                            sessJob.join()
                            if (!isCallGenActive(callGen)) return null
                            if (attempt == 1) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                delay(4000L)
                                if (!isCallGenActive(callGen)) return null
                                val latestAccess = st.loadPairing()?.takeIf { it.pairingId == ownerKey }?.accessToken ?: return null
                                val refreshedVms = MuseApi.fetchVmsWithStatus(latestAccess, apiRoot).first
                                val updated = MuseApi.requireVm(refreshedVms, targetVmId)
                                targetToken = updated.vmAuthToken
                                cacheVmTarget(ownerKey, targetVmId, targetToken, targetNoiseHost, apiRoot)
                            }
                        }
                    }
                    _state.update { s ->
                        if (isCallGenActive(callGen)) {
                            s.copy(
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = s(R.string.error_vm_connect_timeout, "Timed out connecting to Muse VM. Please try again shortly."),
                            )
                        } else s
                    }
                    return null
                }

                if (!isCallGenActive(callGen)) return@launch
                val nativeRate = appContext?.getSystemService(AudioManager::class.java)
                    ?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()
                val deviceRate = CallAudio.deviceRateForNative(nativeRate)
                Log.i(TAG, "Call audio track rate=$deviceRate (native=$nativeRate)")
                val createdTrack = AndroidPcm24kTrack(deviceRate)
                synchronized(callLock) {
                    if (!isCallGenActive(callGen)) {
                        createdTrack.close()
                        return@launch
                    }
                    track = createdTrack
                }

                val pcmSource = CallInput(preRollBuffer) { isCallGenActive(callGen) }

                val silenceTimer = CallSilenceTimer { seconds ->
                    if (isCallGenActive(callGen)) {
                        _state.update { if (isCallGenActive(callGen)) it.copy(hangupSeconds = seconds) else it }
                        Log.i(TAG, "Silence countdown: $seconds")
                    }
                }
                var activeRespId: String? = null
                val transcriptBuilder = StringBuilder()
                var admissionSent = false

                fun buildCall(session: LinkSession, usedPrewarmed: Boolean): RealtimeVoiceCall =
                    RealtimeVoiceCall(
                        session = session,
                        deviceId = pairing.nodeId,
                        threadId = destination,
                        screen = true,
                        halfDuplex = true,
                        silenceTimer = silenceTimer,
                        overallTimeoutSec = 300.0,
                        onRemoteCleanupFailed = { failedCallId, bodyBytes ->
                            enqueuePendingEndCall(ownerKey, session.vmId, failedCallId, bodyBytes)
                        },
                        onEvent = { ev ->
                            if (!isCallGenActive(callGen)) return@RealtimeVoiceCall
                            when (ev) {
                                is VoiceCallEvent.Ready -> {
                                    val elapsed = SystemClock.elapsedRealtime() - callStartMs
                                    CallDiagnostics.record("call", "voice_ready")
                                    Log.i(TAG, "VoiceCall READY in ${elapsed}ms (prewarmed=$usedPrewarmed)")
                                    preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + READY_CHIME_MUTE_MS)
                                    EarconPlayer.playReadyChime()
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.LISTENING)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.WorkingChanged -> {
                                    _state.update { s ->
                                        if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                        else if (ev.working && s.callPhase != CallPhase.SPEAKING) s.copy(callPhase = CallPhase.THINKING)
                                        else if (!ev.working && s.callPhase == CallPhase.THINKING) s.copy(callPhase = CallPhase.LISTENING)
                                        else s
                                    }
                                }
                                is VoiceCallEvent.TranscriptDelta -> {
                                    val cleaned = sanitizeDisplayText(ev.text)
                                    if (ev.responseId != activeRespId) {
                                        activeRespId = ev.responseId
                                        if (transcriptBuilder.isNotEmpty()) transcriptBuilder.append("\n\n")
                                    }
                                    transcriptBuilder.append(cleaned)
                                    silenceTimer.reply(transcriptBuilder.takeLast(32).toString())
                                    val textNow = transcriptBuilder.toString().takeLast(2400)
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.SPEAKING, transcriptText = textNow)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.TranscriptDone -> {
                                    val cleaned = sanitizeDisplayText(ev.text)
                                    if (cleaned.isNotEmpty()) {
                                        silenceTimer.reply(cleaned)
                                        if (transcriptBuilder.isEmpty()) {
                                            transcriptBuilder.append(cleaned)
                                        }
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                                s.copy(transcriptText = transcriptBuilder.toString().takeLast(2400))
                                            } else s
                                        }
                                    }
                                }
                                is VoiceCallEvent.AudioLevel -> {
                                    _state.update { s ->
                                        if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                        else {
                                            val nextPhase = when {
                                                ev.speaking -> CallPhase.SPEAKING
                                                s.callPhase == CallPhase.SPEAKING -> CallPhase.LISTENING
                                                else -> s.callPhase
                                            }
                                            s.copy(micRms = ev.micRms, callPhase = nextPhase)
                                        }
                                    }
                                }
                                is VoiceCallEvent.PlaybackFlushed -> {
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.LISTENING)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.ResponseStarted,
                                is VoiceCallEvent.ResponseDone,
                                is VoiceCallEvent.AudioChunk,
                                VoiceCallEvent.InputSuppressed -> Unit
                            }
                        },
                    )

                val useVideoCall = _state.value.videoCallEnabled
                h264Decoder.resetSession()

                suspend fun runOnSession(session: LinkSession, usedPrewarmed: Boolean) {
                    if (!isCallGenActive(callGen)) return
                    val control = activeControlLink.get()
                    check(control == null || control.ownerKey == ownerKey && control.session.vmId == session.vmId) {
                        "Call aborted because connection target changed"
                    }
                    if (threadId == null && destination != null) {
                        check(chats?.vmId == session.vmId) { "Call aborted because chat destination Muse changed" }
                    }
                    if (useVideoCall) {
                        val vcall = RealtimeVideoCall(
                            session = session,
                            deviceId = pairing.nodeId,
                            videoSink = h264Decoder,
                            threadId = destination,
                            halfDuplex = true,
                            silenceTimer = silenceTimer,
                            overallTimeoutSec = 300.0,
                            onRemoteCleanupFailed = { failedCallId, bodyBytes ->
                                enqueuePendingEndCall(ownerKey, session.vmId, failedCallId, bodyBytes)
                            },
                            onEvent = { ev ->
                                if (!isCallGenActive(callGen)) return@RealtimeVideoCall
                                when (ev) {
                                    is VideoCallEvent.Connected -> {
                                        val elapsed = SystemClock.elapsedRealtime() - callStartMs
                                        CallDiagnostics.record("call", "video_ready")
                                        Log.i(TAG, "VideoCall READY in ${elapsed}ms via ${ev.transport} (prewarmed=$usedPrewarmed)")
                                        preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + READY_CHIME_MUTE_MS)
                                        EarconPlayer.playReadyChime()
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                                s.copy(callPhase = CallPhase.LISTENING, videoTransport = ev.transport)
                                            } else s
                                        }
                                    }
                                    is VideoCallEvent.VideoFrame -> {
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) &&
                                                s.callPhase != CallPhase.IDLE &&
                                                (s.liveVideoWidth != ev.width || s.liveVideoHeight != ev.height)
                                            ) {
                                                s.copy(liveVideoWidth = ev.width, liveVideoHeight = ev.height)
                                            } else s
                                        }
                                    }
                                    is VideoCallEvent.AudioLevel -> {
                                        _state.update { s ->
                                            if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                            else {
                                                val nextPhase = if (ev.speaking) CallPhase.SPEAKING else CallPhase.LISTENING
                                                s.copy(micRms = ev.micRms, callPhase = nextPhase)
                                            }
                                        }
                                    }
                                }
                            },
                        )
                        synchronized(callLock) {
                            if (!isCallGenActive(callGen)) return
                            currentVideoCall = vcall
                        }
                        val reason = try {
                            vcall.run(pcmSource, AttenuatingPcmSink(track!!))
                        } finally {
                            admissionSent = vcall.admissionSent
                        }
                        CallDiagnostics.record("call", reason)
                    } else {
                        val vcall = buildCall(session, usedPrewarmed)
                        synchronized(callLock) {
                            if (!isCallGenActive(callGen)) return
                            currentVoiceCall = vcall
                        }
                        val reason = try {
                            vcall.run(pcmSource, AttenuatingPcmSink(track!!))
                        } finally {
                            admissionSent = vcall.admissionSent
                        }
                        CallDiagnostics.record("call", reason)
                    }
                }

                val prewarmed = takePrewarmedVoiceLink(ownerKey)
                if (prewarmed != null) {
                    voiceLinkStop = prewarmed.stopSignal
                    Log.i(TAG, "startVoiceCall: fast-path prewarmed Noise session (${SystemClock.elapsedRealtime() - callStartMs}ms, video=$useVideoCall)")
                    try {
                        runOnSession(prewarmed.session, usedPrewarmed = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (admissionSent || !isCallGenActive(callGen)) throw e
                        Log.w(TAG, "Prewarmed transport failed before admission, reopening")
                        synchronized(callLock) {
                            if (isCallGenActive(callGen)) {
                                currentVoiceCall = null
                                currentVideoCall = null
                            }
                        }
                        voiceLinkStop?.complete(Unit)
                        voiceLinkStop = null
                        cachedVmTarget = null
                        val fresh = openFreshVoiceSession(allowCache = false) ?: return@launch
                        voiceLinkStop = fresh.second
                        runOnSession(fresh.first, usedPrewarmed = false)
                    }
                } else {
                    val fresh = openFreshVoiceSession(allowCache = true) ?: return@launch
                    voiceLinkStop = fresh.second
                    Log.i(TAG, "startVoiceCall: fresh Noise transport ready in ${SystemClock.elapsedRealtime() - callStartMs}ms (video=$useVideoCall)")
                    runOnSession(fresh.first, usedPrewarmed = false)
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                CallDiagnostics.record("call", "timeout")
                if (isCallGenActive(callGen)) _state.update {
                    if (it.showsEndWarning()) it else it.copy(
                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                        errorMessage = s(R.string.error_call_timeout, "Call processing timed out"),
                    )
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                CallDiagnostics.record("call", "failed")
                if (isCallGenActive(callGen)) {
                    _state.update {
                        if (it.showsEndWarning()) it else it.copy(
                            errorSeverity = ErrorSeverity.NETWORK_WARNING,
                            errorMessage = sf(R.string.error_call_failed, "Call error: %1\$s", e.message ?: s(R.string.error_disconnected_short, "disconnected")),
                        )
                    }
                }
            } finally {
                var endedAsActiveCall = false
                synchronized(callLock) {
                    if (activeCallGen == callGen) {
                        endedAsActiveCall = true
                        activeCallGen = 0L
                        activeCallOwnerKey = ""
                        closingCallJob = activeCallJob
                        activeCallJob = null
                        currentVoiceCall = null
                        currentVideoCall = null
                    }
                }
                voiceLinkStop?.complete(Unit)
                try {
                    track?.close()
                } catch (_: Exception) {
                }
                if (endedAsActiveCall) {
                    h264Decoder.resetSession()
                    preRollBuffer.reset()
                    detectorResetRequested.set(true)
                    EarconPlayer.playEndChime()
                    _state.update {
                        it.copy(
                            callPhase = CallPhase.IDLE,
                            hangupSeconds = 0,
                            micRms = 0,
                            liveVideoActive = false,
                            videoTransport = "",
                            postHangupGuardUntilElapsedMs = SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS,
                        )
                    }
                    if (_state.value.isPaired && _state.value.linkConnected) {
                        ensurePrewarmedVoiceLink(delayMs = 500L)
                        triggerAvatarSync(delayMs = 1_500L)
                    }
                }
                wakeRenewJob.cancel()
                try {
                    if (screenWl?.isHeld == true) screenWl.release()
                } catch (_: Exception) {
                }
                try {
                    if (wl?.isHeld == true) wl.release()
                } catch (_: Exception) {
                }
            }
        }
        synchronized(callLock) {
            if (activeCallGen == callGen) {
                activeCallJob = launchedJob
            } else {
                launchedJob.cancel()
            }
        }
        return true
    }

    private fun wakeDisplayAndBringToFront() {
        val ctx = appContext ?: return
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            val pulse = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:wakeword_wakeup",
            )
            pulse?.acquire(10_000L)
        } catch (_: Exception) {
        }
        try {
            val launch = Intent(ctx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            ctx.startActivity(launch)
        } catch (_: Exception) {
        }
    }

    fun bargeInCall() {
        val voice = currentVoiceCall
        val video = currentVideoCall
        if (voice == null && video == null) return
        scope.launch {
            try {
                voice?.bargeIn()
                video?.bargeIn()
            } catch (_: Exception) {
            }
        }
    }

    fun hangupCall(reason: String = "user_hangup") {
        var jobToCancel: Job? = null
        var voiceToStop: RealtimeVoiceCall? = null
        var videoToStop: RealtimeVideoCall? = null
        var wasActive = false
        val guardUntil = SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS

        synchronized(callLock) {
            if (activeCallGen != 0L || _state.value.callPhase != CallPhase.IDLE) {
                wasActive = true
                activeCallGen = 0L
                activeCallOwnerKey = ""
                jobToCancel = activeCallJob
                activeCallJob = null
                voiceToStop = currentVoiceCall
                currentVoiceCall = null
                videoToStop = currentVideoCall
                currentVideoCall = null
                closingCallJob = jobToCancel
            }
        }

        preRollBuffer.reset()
        detectorResetRequested.set(true)
        h264Decoder.resetSession()

        _state.update {
            it.copy(
                callPhase = CallPhase.IDLE,
                hangupSeconds = 0,
                micRms = 0,
                liveVideoActive = false,
                videoTransport = "",
                postHangupGuardUntilElapsedMs = guardUntil,
            )
        }

        if (wasActive) {
            EarconPlayer.playEndChime()
        }

        // Leave the transport and playback owner alive until end-call completes.
        voiceToStop?.requestHangup(reason)
        videoToStop?.requestHangup(reason)
        if (voiceToStop == null && videoToStop == null) jobToCancel?.cancel()

        if (wasActive && _state.value.isPaired && _state.value.linkConnected) {
            ensurePrewarmedVoiceLink(delayMs = 700L)
            triggerAvatarSync(delayMs = 1_500L)
        }
    }

    private fun EchoMuseUiState.showsEndWarning() =
        errorMessage.isNotEmpty() && errorMessage == endWarningText

    private fun EchoMuseUiState.clearEndWarning() =
        if (showsEndWarning()) copy(errorSeverity = ErrorSeverity.NONE, errorMessage = "") else this

    private fun clearPendingEndCalls() {
        synchronized(pendingEndCallsLock) {
            pendingEndCalls.clear()
            wakePausedForEnd.set(null)
        }
    }

    internal fun enqueuePendingEndCall(
        ownerKey: String,
        vmId: String,
        callId: String,
        bodyBytes: ByteArray,
        autoFlush: Boolean = true,
    ) {
        if (ownerKey.isEmpty() || vmId.isBlank()) return
        val st = store
        if (st != null && !st.matchesPairing(ownerKey)) return
        val now = SystemClock.elapsedRealtime()
        val queued = synchronized(pendingEndCallsLock) {
            if (st != null && !st.matchesPairing(ownerKey)) {
                pendingEndCalls.removeIf { it.ownerKey != (st.loadPairing()?.pairingId ?: "") }
                false
            } else {
                pendingEndCalls.removeIf {
                    now - it.createdAtElapsedMs > PENDING_END_CALL_TTL_MS ||
                        it.ownerKey != ownerKey ||
                        it.callId == callId
                }
                while (pendingEndCalls.size >= 4) {
                    pendingEndCalls.removeFirst()
                }
                pendingEndCalls.addLast(
                    PendingEndCall(
                        ownerKey = ownerKey,
                        vmId = vmId,
                        callId = callId,
                        bodyBytes = bodyBytes,
                        createdAtElapsedMs = now,
                    ).also(wakePausedForEnd::set)
                )
                true
            }
        }
        if (!queued) return
        Log.w(TAG, "Waiting for end-call acknowledgement")
        val warning = s(R.string.error_end_call_pending, "Could not confirm call end; wake-word listening is paused")
        endWarningText = warning
        _state.update { s ->
            if (s.pairedOwnerKey != ownerKey) s else s.copy(
                wakeListeningActive = false, errorSeverity = ErrorSeverity.NETWORK_WARNING,
                errorMessage = warning,
            )
        }
        if (autoFlush) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
    }

    internal suspend fun flushPendingEndCalls(
        ownerKey: String,
        onBeforeSnapshotLockForTest: (() -> Unit)? = null,
        requestTimeoutMs: Long = 5_000L,
    ) = endCallFlushMutex.withLock {
        if (ownerKey.isEmpty()) return@withLock
        val st = store
        if (st != null && !st.matchesPairing(ownerKey)) {
            synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
            return@withLock
        }
        val link = activeControlLink.get() ?: return@withLock
        if (link.ownerKey != ownerKey) return@withLock
        val ctrlSession = link.session
        if (!ctrlSession.isReadyAndOpen) return@withLock
        onBeforeSnapshotLockForTest?.invoke()
        for (item in pendingEndCallsFor(ownerKey, ctrlSession.vmId)) {
            if (item.ownerKey != link.ownerKey) continue
            if (st != null && !st.matchesPairing(ownerKey)) break
            if (activeControlLink.get() !== link || !ctrlSession.isReadyAndOpen) break
            var done = false
            try {
                val (status, resp) = ctrlSession.request(
                    method = "POST",
                    path = "/voice/end-call",
                    body = item.bodyBytes,
                    headers = listOf(NoiseHeader("Content-Type", "application/json")),
                    timeoutMs = requestTimeoutMs,
                )
                if (isEndCallAcknowledged(status, resp)) {
                    done = true
                    if (wakePausedForEnd.compareAndSet(item, null)) {
                        detectorResetRequested.set(true)
                        _state.update { if (it.pairedOwnerKey == ownerKey) it.clearEndWarning() else it }
                    }
                    Log.i(TAG, "End-call acknowledged")
                } else if (status in 400..499) {
                    done = true
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Fallback /voice/end-call timed out for call_id=${item.callId}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Fallback /voice/end-call retry failed for call_id=${item.callId}: ${e.message}")
            }
            synchronized(pendingEndCallsLock) {
                prunePendingEndCallsLocked()
                val match = pendingEndCalls.firstOrNull { it === item }
                if (match != null) {
                    if (done || match.attempts + 1 >= 3) {
                        pendingEndCalls.remove(match)
                    } else {
                        match.attempts += 1
                    }
                }
            }
        }
    }

    private fun sanitizeDisplayText(raw: String): String =
        buildString(raw.length) {
            for (ch in raw) {
                if (ch == '\n' || ch == '\t' || ch.code >= 0x20) append(ch)
            }
        }

    private fun ensureBackgroundLoops() {
        ensureLinkLoop()
        ensureTokenRotationLoop()
        ensureAvatarSyncLoop()
        if (_state.value.hasMicPermission) {
            ensureAudioLoop()
        }
    }

    private fun ensureAvatarSyncLoop() {
        if (avatarSyncLoopJob?.isActive == true) return
        avatarSyncLoopJob = scope.launch {
            // Interrupt the standby delay on call entry, not on every mic level or phase change.
            state.map { it.callPhase != CallPhase.IDLE }.distinctUntilChanged().collectLatest { inCall ->
                val interval = if (inCall) CALL_AVATAR_SYNC_INTERVAL_MS else AVATAR_SYNC_INTERVAL_MS
                while (isActive) {
                    delay(interval)
                    val current = state.value
                    if (current.isPaired && current.linkConnected) triggerAvatarSync()
                }
            }
        }
    }

    @Synchronized
    private fun triggerAvatarSync(delayMs: Long = 0L) {
        val st = store ?: return
        val baseDir = storeDir ?: return
        if (appContext == null) return
        if (avatarSyncJob?.isActive == true) return
        avatarSyncJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            val pairing = st.loadPairing() ?: return@launch
            val link = activeControlLink.get() ?: return@launch
            val ownerKey = pairing.pairingId
            val session = link.session
            if (link.ownerKey != ownerKey || !session.isReadyAndOpen) return@launch
            avatarSyncOwnerKey = ownerKey
            // The standby portrait and the call avatar both use a white background.
            val synced = AvatarSync.sync(session, baseDir, ownerKey, preferLight = true) { updated ->
                if (st.matchesPairing(ownerKey)) {
                    _state.update { s ->
                        if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) s.copy(avatarAssets = updated) else s
                    }
                }
            }
            if (st.matchesPairing(ownerKey) && _state.value.avatarAssets != synced) {
                _state.update { s ->
                    if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) s.copy(avatarAssets = synced) else s
                }
            }
        }
    }

    private fun restartLinkLoop(forOwnerKey: String = store?.loadPairing()?.pairingId ?: "", clearVmCache: Boolean = false) {
        clearPrewarmedVoiceLink(clearVmCache = clearVmCache)
        val oldStop = linkStopDeferred
        linkStopDeferred = null
        oldStop?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        activeControlLink.set(null)
        _state.update { s ->
            if (s.isPaired && s.linkConnected) {
                s.copy(
                    linkConnected = false,
                    linkStatusText = sf(R.string.status_reconnecting, "%1\$s reconnecting…", s.museName),
                )
            } else {
                s
            }
        }
        activeLinkOwnerKey = forOwnerKey
        ensureLinkLoop()
    }

    private fun cacheVmTarget(
        ownerKey: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
        apiRoot: String,
    ) {
        cachedVmTarget = CachedVmTarget(
            ownerKey = ownerKey,
            vmId = vmId,
            vmAuthToken = vmAuthToken,
            noiseHost = noiseHost,
            apiRoot = apiRoot,
            cachedAtElapsedMs = SystemClock.elapsedRealtime(),
        )
    }

    private fun clearPrewarmedVoiceLink(clearVmCache: Boolean) {
        synchronized(prewarmLock) {
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = null
            prewarmedVoiceLink?.let { link ->
                link.stopSignal.complete(Unit)
                link.job.cancel()
            }
            prewarmedVoiceLink = null
            if (clearVmCache) {
                cachedVmTarget = null
            }
        }
    }

    private fun takePrewarmedVoiceLink(ownerKey: String): PrewarmedVoiceLink? {
        synchronized(prewarmLock) {
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = null
            val existing = prewarmedVoiceLink ?: return null
            prewarmedVoiceLink = null
            val ageMs = SystemClock.elapsedRealtime() - existing.createdAtElapsedMs
            if (existing.target.ownerKey == ownerKey &&
                ageMs < PREWARM_MAX_AGE_MS &&
                existing.session.isReadyAndOpen
            ) {
                return existing
            }
            existing.stopSignal.complete(Unit)
            existing.job.cancel()
            return null
        }
    }

    private fun ensurePrewarmedVoiceLink(delayMs: Long = 0L) {
        val st = store ?: return
        val pairing = st.loadPairing() ?: return
        val target = cachedVmTarget ?: return
        if (isCallActive || !isNetworkOnline()) return
        if (target.ownerKey != pairing.pairingId) return

        synchronized(prewarmLock) {
            val existing = prewarmedVoiceLink
            if (existing != null &&
                existing.target.ownerKey == target.ownerKey &&
                existing.target.vmId == target.vmId &&
                existing.job.isActive &&
                (SystemClock.elapsedRealtime() - existing.createdAtElapsedMs) < PREWARM_MAX_AGE_MS
            ) {
                return
            }
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                if (isCallActive || !isNetworkOnline()) return@launch
                val curTarget = cachedVmTarget ?: return@launch
                val curPairing = st.loadPairing() ?: return@launch
                val ownerKey = curPairing.pairingId
                if (curTarget.ownerKey != ownerKey) return@launch

                val stopDef = CompletableDeferred<Unit>()
                val candidate = LinkSession(
                    noiseHost = curTarget.noiseHost,
                    vmId = curTarget.vmId,
                    vmAuthToken = curTarget.vmAuthToken,
                    device = buildDeviceDescription(curPairing.nodeId),
                    registerDevice = false,
                    appId = "hatch-web",
                    ownerGuard = { st.matchesPairing(ownerKey) },
                )
                val startedAt = SystemClock.elapsedRealtime()
                lateinit var holder: PrewarmedVoiceLink
                val runJob = scope.launch(start = CoroutineStart.LAZY) {
                    val outcome = candidate.run(stopDef)
                    var shouldRewarm = false
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                            shouldRewarm = outcome == LinkOutcome.CLOSED &&
                                _state.value.linkConnected &&
                                !isCallActive &&
                                (SystemClock.elapsedRealtime() - startedAt) >= 15_000L
                        }
                    }
                    if (shouldRewarm) {
                        ensurePrewarmedVoiceLink(delayMs = 5_000L)
                    }
                }
                holder = PrewarmedVoiceLink(
                    target = curTarget,
                    session = candidate,
                    stopSignal = stopDef,
                    job = runJob,
                    createdAtElapsedMs = startedAt,
                )
                synchronized(prewarmLock) {
                    prewarmedVoiceLink?.let { prev ->
                        prev.stopSignal.complete(Unit)
                        prev.job.cancel()
                    }
                    prewarmedVoiceLink = holder
                }
                runJob.start()
                try {
                    candidate.waitTransportReady(20_000L)
                    Log.i(TAG, "Voice Noise session prewarmed in ${SystemClock.elapsedRealtime() - startedAt}ms (vm=${curTarget.vmId})")
                } catch (e: CancellationException) {
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                        }
                    }
                    stopDef.complete(Unit)
                    runJob.cancel()
                    throw e
                } catch (_: Exception) {
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                        }
                    }
                    stopDef.complete(Unit)
                    runJob.cancel()
                }
            }
        }
    }

    internal fun handleControlRegistered(
        ownerKey: String,
        pairingUsername: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
        apiRoot: String,
        session: LinkSession,
        resolvedMuseName: String?,
        sessionSeq: Long = nextControlSessionSeq.incrementAndGet(),
    ) {
        val st = store
        if (ownerKey.isEmpty() || !session.isReadyAndOpen) return
        if (st != null && !st.matchesPairing(ownerKey)) return
        val link = activeControlLink.updateAndGet { cur ->
            when {
                cur == null -> OwnedControlSession(ownerKey, session, sessionSeq)
                cur.ownerKey == ownerKey && cur.session === session -> cur
                cur.ownerKey == ownerKey && cur.session.isReadyAndOpen && cur.seq > sessionSeq -> cur
                else -> OwnedControlSession(ownerKey, session, sessionSeq)
            }
        }
        if (link == null || link.session !== session || !session.isReadyAndOpen) {
            if (link?.session === session && !session.isReadyAndOpen) {
                activeControlLink.compareAndSet(link, null)
            }
            return
        }
        if (st != null && !st.matchesPairing(ownerKey)) {
            activeControlLink.compareAndSet(link, null)
            return
        }
        cacheVmTarget(ownerKey, vmId, vmAuthToken, noiseHost, apiRoot)
        val baseDir = storeDir
        val diskAvatar = if (st != null && baseDir != null) {
            val (liveOwner, loaded) = AvatarSync.reconcileAndLoadCache(baseDir) {
                st.loadPairing()?.pairingId ?: ""
            }
            if (liveOwner == ownerKey) loaded else return
        } else {
            AvatarAssets()
        }
        val name = resolvedMuseName?.takeIf { it.isNotBlank() } ?: "Muse"
        _state.update { prev ->
            if (activeControlLink.get() !== link || !session.isReadyAndOpen || (st != null && !st.matchesPairing(ownerKey))) {
                prev
            } else {
                val sameOwner = prev.pairedOwnerKey == ownerKey
                prev.copy(
                    isPaired = true,
                    pairedOwnerKey = ownerKey,
                    chats = if (sameOwner) prev.chats else ChatTargets.load(baseDir, ownerKey, mainChatNames()),
                    pairedUsername = pairingUsername,
                    museName = name,
                    linkConnected = true,
                    linkStatusText = sf(R.string.status_connected, "%1\$s connected", name),
                    suspendedVmId = null,
                    avatarAssets = if (!sameOwner) {
                        diskAvatar
                    } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                        prev.avatarAssets
                    } else {
                        diskAvatar
                    },
                    pinnedNotice = if (sameOwner) prev.pinnedNotice else "",
                    transcriptText = if (sameOwner) prev.transcriptText else "",
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        val hasPendingEndCalls = synchronized(pendingEndCallsLock) {
            pendingEndCalls.any { it.ownerKey == ownerKey }
        }
        if (hasPendingEndCalls) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
        if (!isCallActive) ensurePrewarmedVoiceLink()
        triggerAvatarSync()
    }

    private fun ensureLinkLoop() {
        if (appContext == null) return
        if (linkLoopJob?.isActive == true) return
        linkLoopJob = scope.launch {
            var backoffMs = 2000L
            val authGate = AuthRejectionGate()
            while (isActive) {
                try {
                    val st = store
                    val pairing = st?.loadPairing()
                    if (st == null || pairing == null) {
                        activeLinkOwnerKey = ""
                        _state.update { it.copy(linkConnected = false, linkStatusText = s(R.string.status_unpaired, "Unpaired")) }
                        delay(3000L)
                        continue
                    }
                    val ownerKey = pairing.pairingId
                    activeLinkOwnerKey = ownerKey
                    if (!isNetworkOnline()) {
                        if (st.matchesPairing(ownerKey)) {
                            _state.update {
                                it.copy(
                                    linkConnected = false,
                                    linkStatusText = s(R.string.status_wifi_disconnected, "Wi-Fi disconnected"),
                                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                    errorMessage = s(R.string.error_wifi_disconnected, "Wi-Fi is disconnected"),
                                )
                            }
                        }
                        delay(4000L)
                        continue
                    }

                    val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                    val (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                    if (!isActive || !st.matchesPairing(ownerKey)) continue
                    if (authGate.onFetchStatus(ownerKey, status)) {
                        val rotResult = rotateDeviceTokenWithStatus(pairing)
                        val waitMs = authGate.delayAfterRefreshMs(ownerKey, rotResult.first, rotResult.second)
                        if (isActive && waitMs > 0L && st.matchesPairing(ownerKey)) {
                            _state.update {
                                it.copy(
                                    linkConnected = false,
                                    linkStatusText = s(R.string.status_waiting_auth_refresh, "Waiting to refresh auth"),
                                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                    errorMessage = if (rotResult.first) {
                                        s(R.string.error_token_rejected_retry, "Token rejected by server. Retrying shortly.")
                                    } else {
                                        s(R.string.error_token_refresh_temp, "Temporary token refresh failure. Retrying.")
                                    },
                                )
                            }
                            delay(waitMs)
                        }
                        continue
                    }
                    val chosen = MuseApi.selectVm(vms, pairing.preferredVmId)
                    val vmId = chosen?.let { MuseApi.vmSessionId(it) } ?: ""
                    if (chosen == null || vmId.isEmpty()) {
                        if (st.matchesPairing(ownerKey)) {
                            _state.update { it.copy(linkConnected = false, linkStatusText = s(R.string.status_waiting_vm, "Waiting for VM")) }
                        }
                        delay(backoffMs)
                        backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                        continue
                    }

                    _state.update { it.observeVm(ownerKey, vmId, chosen.suspended) }
                    val stopDef = CompletableDeferred<Unit>()
                    linkStopDeferred = stopDef
                    val noiseHost = ServerHosts.noiseHost(pairing.noiseHost)
                    val sessionStartMs = SystemClock.elapsedRealtime()
                    val sessionSeq = nextControlSessionSeq.incrementAndGet()
                    lateinit var session: LinkSession
                    session = LinkSession(
                        noiseHost = noiseHost,
                        vmId = vmId,
                        vmAuthToken = chosen.vmAuthToken,
                        device = buildDeviceDescription(pairing.nodeId),
                        registerDevice = true,
                        commandSlots = commandSlots,
                        onCommandEvent = CallDiagnostics::record,
                        ownerGuard = { st.matchesPairing(ownerKey) },
                        onRegistered = { resolvedMuseName ->
                            CallDiagnostics.record("control", "registered")
                            handleControlRegistered(
                                ownerKey = ownerKey,
                                pairingUsername = pairing.username,
                                vmId = vmId,
                                vmAuthToken = chosen.vmAuthToken,
                                noiseHost = noiseHost,
                                apiRoot = apiRoot,
                                session = session,
                                resolvedMuseName = resolvedMuseName,
                                sessionSeq = sessionSeq,
                            )
                        },
                        commands = { buildDeviceCommands(this, ownerKey, runtimeSoundPlayer) },
                        crashReports = st.crashReports,
                    )

                    val outcome = runControlSession(ownerKey, session, stopDef)
                    if (!isActive) break
                    if (!st.matchesPairing(ownerKey)) continue

                    when (outcome) {
                        LinkOutcome.UNPAIRED -> {
                            if (st.unpairIfOwner(ownerKey)) {
                                handleAuthUnpaired("remote_unpair", s(R.string.error_remote_unpaired, "Unpaired from Muse"))
                            }
                        }
                        LinkOutcome.UNREACHABLE -> {
                            st.wake(pairing, vmId)
                            delay(5000L)
                        }
                        LinkOutcome.STOPPED -> delay(500L)
                        else -> {
                            val livedMs = SystemClock.elapsedRealtime() - sessionStartMs
                            backoffMs = if (livedMs >= 30_000L) 1500L else (backoffMs * 2).coerceAtMost(60_000L)
                            delay(backoffMs)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // One bad iteration (disk, network, SDK) must not kill
                    // the link loop; back off and retry. The feature-tick
                    // watchdog also revives the loop if it ever dies.
                    Log.w(TAG, "link loop iteration failed", e)
                    backoffMs = LoopBackoff.nextDelayMs(backoffMs)
                    delay(backoffMs)
                }
            }
        }
    }

    private fun ensureTokenRotationLoop() {
        if (tokenRotateJob?.isActive == true) return
        tokenRotateJob = scope.launch {
            var backoffMs = 60_000L
            while (isActive) {
                try {
                    delay(backoffMs)
                    val pairing = store?.loadPairing() ?: continue
                    val ageSec = (System.currentTimeMillis() / 1000L) - pairing.accessTokenSavedAt
                    if (ageSec >= 3 * 3600L && isNetworkOnline()) {
                        rotateDeviceTokenWithStatus(pairing)
                    }
                    backoffMs = 60_000L
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "token rotation failed", e)
                    backoffMs = LoopBackoff.nextDelayMs(backoffMs, baseMs = 60_000L, maxMs = 15 * 60_000L)
                }
            }
        }
    }

    internal suspend fun runControlSession(
        ownerKey: String,
        session: LinkSession,
        stopDef: CompletableDeferred<Unit>,
    ): LinkOutcome {
        val st = store
        val outcome = try {
            session.run(stopDef)
        } finally {
            closeSoundPlayer()
            activeControlLink.updateAndGet { cur ->
                if (cur != null && (cur.session === session || !cur.session.isReadyAndOpen)) null else cur
            }
        }
        if (!currentCoroutineContext().isActive) return outcome
        if (st != null && !st.matchesPairing(ownerKey)) return outcome
        _state.update { s ->
            if (hasLiveControlSession(ownerKey)) s
            else s.copy(
                linkConnected = false,
                linkStatusText = if (s.isPaired) {
                    sf(R.string.status_reconnecting, "%1\$s reconnecting…", s.museName)
                } else {
                    s(R.string.status_unpaired, "Unpaired")
                },
            )
        }
        return outcome
    }

    internal fun handleAuthUnpaired(hangupReason: String, message: String) {
        val st = store
        val stillPaired = st?.loadPairing() != null
        if (!stillPaired) {
            clearOwnerLocalData()
            stopBlePairing()
            closeSoundPlayer()
            linkStopDeferred?.complete(Unit)
            activeControlLink.set(null)
            val baseDir = storeDir ?: appContext?.let { File(it.filesDir, "musegadget") }
            if (st != null) {
                synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
                if (baseDir != null) {
                    AvatarSync.reconcileAndLoadCache(baseDir) { st.loadPairing()?.pairingId ?: "" }
                }
            } else {
                clearPendingEndCalls()
                if (baseDir != null) AvatarSync.clearCache(baseDir)
            }
            clearPrewarmedVoiceLink(clearVmCache = true)
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
            hangupCall(hangupReason)
        }
        refreshStateFromDisk()
        _state.update { s ->
            if (s.isPaired || st?.loadPairing() != null) s else s.copy(
                pairedOwnerKey = "",
                chats = ChatTargets(),
                activeChatName = "",
                pairedUsername = "",
                linkConnected = false,
                linkStatusText = s(R.string.status_unpaired, "Unpaired"),
                avatarAssets = AvatarAssets(),
                museName = "Muse",
                pinnedNotice = "",
                transcriptText = "",
                setupOverrideStep = if (s.hasSdkToken) 2 else 1,
                errorSeverity = ErrorSeverity.AUTH_REQUIRED,
                pairingStatusText = message,
                errorMessage = message,
            )
        }
    }

    private suspend fun rotateDeviceTokenWithStatus(pairing: SavedPairing): Pair<Boolean, Int?> {
        val st = store ?: return false to null
        val result = st.refresh(pairing)
        if (result.first || result.second == 401) clearPrewarmedVoiceLink(clearVmCache = true)
        if (result.second == 401 && st.loadPairing() == null) {
            handleAuthUnpaired("refresh_rejected", s(R.string.error_device_token_rejected, "Device token rejected. Please pair again."))
        }
        return result
    }

    internal fun levelForPercent(percent: Int, max: Int): Int = (percent * max / 100.0).roundToInt()

    internal fun buildDeviceDescription(nodeId: String): DeviceDescription =
        DeviceDescription(
            nodeId = nodeId,
            displayName = "Echo Show 5",
            version = MuseApi.APP_VERSION,
            modelId = "echo-show-5-cronos",
            modelName = "Amazon Echo Show 5 2nd Gen",
            guide = deviceGuide(s(R.string.chat_first_message, ChatTargets.FIRST_MESSAGE)),
        )

    private val chatEdit = Mutex()

    private fun chatsFor(owner: String, session: LinkSession?): ChatTargets {
        val state = _state.value
        if (owner.isEmpty() || state.pairedOwnerKey != owner || store?.matchesPairing(owner) != true) {
            throw CommandFailure("unpaired", s(R.string.chat_error_unpaired, "Pairing has changed."))
        }
        if (session != null && (activeControlLink.get()?.session !== session || !session.isReadyAndOpen)) {
            throw CommandFailure("disconnected", s(R.string.chat_error_disconnected, "Connect to Muse and try again."))
        }
        return state.chats ?: throw CommandFailure("invalid_chats", s(R.string.chat_error_invalid_chats, "Could not load chat destination settings."))
    }

    private inline fun localizedChatErrors(block: () -> ChatTargets): ChatTargets = try {
        block()
    } catch (e: CommandFailure) {
        throw when (e.code) {
            "unknown_chat" -> CommandFailure(e.code, s(R.string.chat_error_unknown, "That chat destination is not registered on this device."))
            "invalid_name" -> CommandFailure(e.code, s(R.string.chat_error_invalid_name, "Enter a name other than Main (1–32 characters)."))
            "duplicate_chat" -> CommandFailure(e.code, s(R.string.chat_error_duplicate, "A chat destination with that name already exists."))
            "vm_changed" -> CommandFailure(e.code, s(R.string.chat_error_vm_changed, "The connected Muse has changed."))
            else -> e
        }
    }

    internal suspend fun changeChat(
        owner: String,
        name: String,
        action: ChatAction,
        session: LinkSession? = activeControlLink.get()?.session,
    ): ChatTargets = withContext(Dispatchers.IO) {
        if (!chatEdit.tryLock()) throw CommandFailure("busy", s(R.string.chat_error_busy, "A chat destination change is already in progress."))
        try {
            val current = chatsFor(owner, session)
            val dir = storeDir ?: throw CommandFailure("unpaired", s(R.string.chat_error_unpaired, "Pairing has changed."))
            val next = if (action == ChatAction.SELECT) {
                localizedChatErrors { current.select(name, mainChatNames()) }
            } else {
                if (session == null) throw CommandFailure("disconnected", s(R.string.chat_error_disconnected, "Connect to Muse and try again."))
                localizedChatErrors {
                    current.create(
                        name = name,
                        switch = action == ChatAction.CREATE_AND_SELECT,
                        vm = session.vmId,
                        firstMessage = s(R.string.chat_first_message, ChatTargets.FIRST_MESSAGE),
                        reservedNames = mainChatNames(),
                    ) { message, id ->
                        try {
                            session.sendChat(message, sessionId = id)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            throw CommandFailure("create_unconfirmed", s(R.string.chat_error_create_unconfirmed, "Could not confirm creation. Please check in Muse."))
                        }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            chatsFor(owner, session)
            if (next != current) {
                try {
                    next.save(dir, owner)
                } catch (_: IOException) {
                    throw CommandFailure("storage_error", s(R.string.chat_error_storage, "Could not save the chat destination on this device."))
                }
                _state.update { if (it.pairedOwnerKey == owner) it.copy(chats = next) else it }
            }
            next
        } finally {
            chatEdit.unlock()
        }
    }

    private fun chatCommands(session: LinkSession, owner: String): List<Command> {
        val firstMsg = s(R.string.chat_first_message, ChatTargets.FIRST_MESSAGE)
        val name = Parameter(JsonType.STRING, "Exact local chat name, up to 32 characters.")
        fun status(chats: ChatTargets): JSONObject {
            val state = _state.value
            return JSONObject().put("next", chats.selected)
                .put("active", if (state.callPhase == CallPhase.IDLE) JSONObject.NULL else state.activeChatName)
        }
        return listOf(
            Command(
                "chat.current",
                "Get the active and next voice and video call destinations on Echo Muse, including side chats.",
            ) {
                status(chatsFor(owner, session))
            },
            Command(
                "chat.list",
                "List main and side chats available for voice and video calls on this Echo Muse. Check before creating or switching.",
            ) {
                val chats = chatsFor(owner, session)
                status(chats).put("names", JSONArray(listOf(ChatTargets.MAIN) + chats.threads.keys))
            },
            Command(
                "chat.switch",
                "Select a listed side chat or Main for future voice and video calls on Echo Muse. The current call stays in place.",
                required = mapOf("name" to name),
            ) {
                status(changeChat(owner, it.getString("name"), ChatAction.SELECT, session))
            },
            Command(
                "chat.create",
                "Create a side chat for voice and video calls on Echo Muse. " +
                    "Set select=true to use it from the next call. " +
                    "Ask permission before sending \"$firstMsg\" to a new chat. Never retry automatically.",
                required = mapOf(
                    "name" to name,
                    "select" to Parameter(JsonType.BOOLEAN, "Use for future calls if true."),
                    "confirmed" to Parameter(JsonType.BOOLEAN, "User confirmed sending the initial message."),
                ),
            ) {
                if (!it.getBoolean("confirmed")) throw CommandFailure("confirmation_required", s(R.string.chat_error_confirmation_required, "Confirmation is required before creating a chat."))
                val action = if (it.getBoolean("select")) ChatAction.CREATE_AND_SELECT else ChatAction.CREATE
                status(changeChat(owner, it.getString("name"), action, session))
            },
        )
    }

    internal fun buildDeviceCommands(
        session: LinkSession,
        ownerKey: String,
        player: SoundPlayer,
    ): List<Command> {
        suspend fun invokeGuarded(cmdName: String, params: JSONObject): JSONObject {
            if (store?.matchesPairing(ownerKey) != true) {
                throw CommandFailure("unpaired", "unpaired")
            }
            return dispatchDeviceCommand(cmdName, params, ownerKey)
        }
        val percentParam = mapOf(
            "percent" to Parameter(JsonType.INTEGER, "Absolute percentage from 0 to 100 inclusive."),
        )
        return listOf(
            session.soundPlayCommand(player),
            Command(
                name = "echomuse.health",
                description = "Report muse-gadget-android sdk_version, uptime, JVM memory usage, and Hey Muse wake-word status on Echo Show 5.",
            ) { params -> invokeGuarded("echomuse.health", params) },
            Command(
                name = "display.card",
                description = "Show or clear a short text note on the Echo Show 5 ambient standby display.",
                required = mapOf(
                    "text" to Parameter(JsonType.STRING, "Note text to pin on screen, or empty string to clear."),
                ),
            ) { params -> invokeGuarded("display.card", params) },
            Command(
                name = "camera.snapshot",
                description = "Take one still photo with the device camera and send it " +
                    "as an image message to the currently selected Echo Muse chat. facing=front (default) " +
                    "faces the user; facing=back reads homework or a QR code held up to the device. Use only " +
                    "when the user asks to see through the device camera or agrees to a photo. One photo per call.",
                optional = mapOf(
                    "caption" to Parameter(JsonType.STRING, "Optional caption sent with the photo."),
                    "facing" to Parameter(JsonType.STRING, "\"front\" (default) or \"back\"."),
                ),
                timeoutMs = 60_000L,
            ) { params ->
                if (store?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                dispatchDeviceCommandSuspend("camera.snapshot", params, ownerKey) {
                    cameraSnapshot(session, ownerKey, params.optString("caption"), params.optString("facing"))
                }
            },
            Command(
                name = "display.dashboard",
                description = "Set the standby dashboard card: optional title and up to 6 lines " +
                    "(newline-separated) for today's schedule, homework and reminders. " +
                    "Empty title and lines clears it. Battery is shown by the device itself.",
                optional = mapOf(
                    "title" to Parameter(JsonType.STRING, "Dashboard heading, up to 40 characters."),
                    "lines" to Parameter(JsonType.STRING, "Up to 6 lines separated by newlines."),
                ),
            ) { params -> invokeGuarded("display.dashboard", params) },
            Command(
                name = "display.notice",
                description = "Show a prominent notice card on the standby screen until it expires. " +
                    "priority 0=low, 1=normal, 2=high. Reusing an id replaces that notice.",
                required = mapOf(
                    "title" to Parameter(JsonType.STRING, "Notice heading."),
                ),
                optional = mapOf(
                    "body" to Parameter(JsonType.STRING, "Notice detail text."),
                    "priority" to Parameter(JsonType.INTEGER, "0, 1 or 2. Default 1."),
                    "ttl_minutes" to Parameter(JsonType.INTEGER, "Minutes until it disappears. Default 60."),
                    "id" to Parameter(JsonType.STRING, "Optional stable id for replacing or clearing."),
                ),
            ) { params -> invokeGuarded("display.notice", params) },
            Command(
                name = "display.notice.clear",
                description = "Clear one standby notice by id, or all notices when id is omitted.",
                optional = mapOf(
                    "id" to Parameter(JsonType.STRING, "Notice id to clear."),
                ),
            ) { params -> invokeGuarded("display.notice.clear", params) },
            Command(
                name = "timer.set",
                description = "Set a countdown timer shown on the standby screen; it rings on the device. " +
                    "Give minutes and/or seconds.",
                optional = mapOf(
                    "minutes" to Parameter(JsonType.INTEGER, "Minutes from now."),
                    "seconds" to Parameter(JsonType.INTEGER, "Extra seconds from now."),
                    "label" to Parameter(JsonType.STRING, "What the timer is for."),
                    "id" to Parameter(JsonType.STRING, "Optional stable id for replacing or cancelling."),
                ),
            ) { params -> invokeGuarded("timer.set", params) },
            Command(
                name = "alarm.set",
                description = "Set an alarm for the next local HH:mm, shown on standby; it rings on the device.",
                required = mapOf(
                    "time" to Parameter(JsonType.STRING, "Local time as HH:mm (24-hour)."),
                ),
                optional = mapOf(
                    "label" to Parameter(JsonType.STRING, "What the alarm is for."),
                    "id" to Parameter(JsonType.STRING, "Optional stable id for replacing or cancelling."),
                ),
            ) { params -> invokeGuarded("alarm.set", params) },
            Command(
                name = "timer.list",
                description = "List timers and alarms with their remaining time.",
            ) { params -> invokeGuarded("timer.list", params) },
            Command(
                name = "timer.cancel",
                description = "Cancel a timer or alarm by id or label; omitted cancels all.",
                optional = mapOf(
                    "id" to Parameter(JsonType.STRING, "Timer id to cancel."),
                    "label" to Parameter(JsonType.STRING, "Timer label to cancel."),
                ),
            ) { params -> invokeGuarded("timer.cancel", params) },
            Command(
                name = "audio.set_volume",
                description = "Set media volume to the nearest supported step. Zero mutes playback.",
                required = percentParam,
            ) { params -> invokeGuarded("audio.set_volume", params) },
            Command(
                name = "display.set_brightness",
                description = "Set manual system brightness. Zero means minimum, not screen off. Night dim still overrides brightness outside calls.",
                required = percentParam,
            ) { params -> invokeGuarded("display.set_brightness", params) },
            Command(
                name = "qr.scan",
                description = "Read a QR code or barcode with the back camera and send the decoded text to the selected chat. Ask the user to hold the code up to the back camera first.",
                timeoutMs = 60_000L,
            ) { params ->
                if (store?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                dispatchDeviceCommandSuspend("qr.scan", params, ownerKey) {
                    qrScan(session, ownerKey)
                }
            },
            Command(
                name = "screen.capture",
                description = "Capture the device screen once and send it as an image to the selected chat. Android shows a consent dialog on the device first; after the user allows it the capture is sent automatically, so do not repeat the command.",
                timeoutMs = 60_000L,
            ) { params ->
                if (store?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                dispatchDeviceCommandSuspend("screen.capture", params, ownerKey) {
                    screenCaptureCommand(ownerKey)
                }
            },
            Command(
                name = "screen.frames",
                description = "Take a short burst of screen frames (count 1-8, default 5; interval_ms 500-5000, default 2000) and send them as one labelled contact-sheet image to the selected chat. Use it to see appearance and motion (images, layout, scrolling); ui.elements stays exact for text and tap coordinates. Android shows a consent dialog on the device first; after the user allows it the sheet is sent automatically, so do not repeat the command.",
                // Declare the param schema: the SDK only forwards
                // declared params (see CommandParams).
                optional = ScreenFrames.parameters.optional,
                timeoutMs = 120_000L,
            ) { params ->
                if (store?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                dispatchDeviceCommandSuspend("screen.frames", params, ownerKey) {
                    screenFramesCommand(params, ownerKey)
                }
            },
        ) + chatCommands(session, ownerKey) + MediaControls.descriptions.map { (name, description) ->
            // Declare the param schema: the SDK only forwards declared
            // params, so description-only registration delivered {}.
            val schema = MediaControls.parameters[name] ?: CommandParams()
            Command(
                name = name,
                description = description,
                required = schema.required,
                optional = schema.optional,
            ) { params -> invokeGuarded(name, params) }
        } + ExtraCommands.descriptions.map { (name, description) ->
            val schema = ExtraCommands.parameters[name] ?: CommandParams()
            Command(
                name = name,
                description = description,
                required = schema.required,
                optional = schema.optional,
            ) { params -> invokeGuarded(name, params) }
        } + AppControlCommands.descriptions.map { (name, description) ->
            val schema = AppControlCommands.parameters[name] ?: CommandParams()
            Command(
                name = name,
                description = description,
                required = schema.required,
                optional = schema.optional,
            ) { params -> invokeGuarded(name, params) }
        }
    }

    internal suspend fun dispatchDeviceCommand(name: String, params: JSONObject, ownerKey: String): JSONObject =
        dispatchDeviceCommandSuspend(name, params, ownerKey) {
            executeDeviceCommand(name, params, ownerKey)
        }

    internal suspend fun dispatchDeviceCommandSuspend(
        name: String,
        params: JSONObject,
        ownerKey: String,
        execute: suspend () -> JSONObject,
    ): JSONObject {
        if (commandPermissions.isPending(name, ownerKey, SystemClock.elapsedRealtime())) {
            throw CommandPermissions.pendingError()
        }
        return try {
            execute()
        } catch (e: CommandFailure) {
            if (e.code != CommandPermissions.REQUIRED) throw e
            val requested = withContext(Dispatchers.Main.immediate) {
                if (store?.matchesPairing(ownerKey) != true) {
                    CommandFailure("unpaired", "unpaired")
                } else {
                    commandPermissions.request(name, params, ownerKey, SystemClock.elapsedRealtime())
                }
            }
            throw requested
        }
    }

    private val cameraMutex = Mutex()

    /** Short retry when the camera is momentarily busy (watcher stopping). */
    private suspend fun lockCameraMutex(): Boolean {
        repeat(6) {
            if (cameraMutex.tryLock()) return true
            delay(300L)
        }
        return cameraMutex.tryLock()
    }

    /** One retry on camera_busy from the HAL (watcher release lag). */
    private suspend fun captureWithBusyRetry(
        ctx: Context,
        front: Boolean,
    ): CameraPhoto {
        return try {
            CameraSnapshotCapture(ctx).capture(front)
        } catch (e: CommandFailure) {
            if (e.code != "camera_busy") throw e
            delay(700L)
            CameraSnapshotCapture(ctx).capture(front)
        }
    }

    /** Retry entry point used after the user grants camera permission on the device. */
    internal suspend fun executeCameraSnapshotCommand(
        ownerKey: String,
        caption: String,
        facing: String = "front",
    ): JSONObject {
        val session = activeControlLink.get()
            ?.takeIf { it.ownerKey == ownerKey && it.session.isReadyAndOpen }
            ?.session
            ?: throw CommandFailure("disconnected", s(R.string.chat_error_disconnected, "Connect to Muse and try again."))
        return cameraSnapshot(session, ownerKey, caption, facing)
    }

    internal suspend fun cameraSnapshot(
        session: LinkSession,
        ownerKey: String,
        caption: String,
        facing: String = "front",
    ): JSONObject {
        val front = when (facing.trim().lowercase()) {
            "", "front" -> true
            "back" -> false
            else -> throw CommandFailure("invalid_params", "facing must be \"front\" or \"back\"")
        }
        val chats = chatsFor(ownerKey, session)
        val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
        if (!lockCameraMutex()) {
            throw CommandFailure("camera_busy", "A photo is already being taken")
        }
        try {
            faceWatcher?.stop()
            motionWatcher?.stop()
            setCameraStatus(s(R.string.camera_taking, "Taking a photo…"))
            val photo = captureWithBusyRetry(ctx, front)
            if (store?.matchesPairing(ownerKey) != true) {
                throw CommandFailure("unpaired", "unpaired")
            }
            setCameraStatus(s(R.string.camera_sending, "Sending the photo…"))
            val text = caption.trim().take(500).ifEmpty {
                s(R.string.camera_caption_default, "Photo taken with the Echo Muse camera.")
            }
            val receipt = try {
                session.sendImage(
                    imageBytes = photo.jpeg,
                    mimeType = "image/jpeg",
                    sessionId = chats.threadId,
                    message = text,
                    filename = "echo-muse-camera.jpg",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw CommandFailure("send_failed", "Could not send the photo: ${e.message}")
            }
            setCameraStatus(s(R.string.camera_sent, "Photo sent"), clearAfterMs = 2_500L)
            return JSONObject()
                .put("sent", true)
                .put("chat", chats.selected)
                .put("message_id", receipt.messageId)
                .put("width", photo.width)
                .put("height", photo.height)
                .put("bytes", photo.jpeg.size)
                .put("facing", photo.facing)
        } catch (e: Exception) {
            setCameraStatus("")
            throw e
        } finally {
            cameraMutex.unlock()
        }
    }


    /** Retry entry point used after the user grants camera permission. */
    internal suspend fun executeQrScanCommand(ownerKey: String): JSONObject {
        val session = activeControlLink.get()
            ?.takeIf { it.ownerKey == ownerKey && it.session.isReadyAndOpen }
            ?.session
            ?: throw CommandFailure("disconnected", s(R.string.chat_error_disconnected, "Connect to Muse and try again."))
        return qrScan(session, ownerKey)
    }

    /** QR/barcode scan with the back camera; result text goes to the chat. */
    internal suspend fun qrScan(session: LinkSession, ownerKey: String): JSONObject {
        val chats = chatsFor(ownerKey, session)
        val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
        if (!lockCameraMutex()) {
            throw CommandFailure("camera_busy", "The camera is already in use")
        }
        try {
            faceWatcher?.stop()
            motionWatcher?.stop()
            setCameraStatus(s(R.string.camera_taking, "Taking a photo…"))
            val photo = captureWithBusyRetry(ctx, front = false)
            val decoded = QrDecoder.decodeJpeg(photo.jpeg)
            setCameraStatus("", null)
            if (decoded == null) {
                return JSONObject()
                    .put("found", false)
                    .put("note", "No QR/barcode found. Hold it steady in front of the back camera and retry.")
            }
            if (store?.matchesPairing(ownerKey) != true) {
                throw CommandFailure("unpaired", "unpaired")
            }
            // Wi-Fi / otpauth / contact payloads carry secrets: mask them
            // everywhere and never persist them on a notice card.
            val sensitive = QrSensitivity.isSensitive(decoded)
            val shown = if (sensitive) QrSensitivity.masked(decoded) else decoded
            try {
                session.sendChat("QR/バーコードを読み取ったよ: $shown", sessionId = chats.threadId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            if (!sensitive) {
                showNoticeCard("qr-scan", "QRを読み取ったよ", decoded.take(120))
            }
            return JSONObject().put("found", true).put("text", shown)
                .put("sensitive_masked", sensitive)
        } catch (e: Exception) {
            setCameraStatus("")
            throw e
        } finally {
            cameraMutex.unlock()
        }
    }

    /** Screen capture after consent; sends one JPEG to the selected chat. */
    internal suspend fun captureScreenAndSend(): JSONObject {
        val owned = activeControlLink.get()
            ?.takeIf { it.session.isReadyAndOpen }
            ?: throw CommandFailure("disconnected", "Connect to Muse and try again.")
        val chats = chatsFor(owned.ownerKey, owned.session)
        val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
        EchoMuseService.promoteForMediaProjection()
        val jpeg = try {
            ScreenCapture.captureJpeg(ctx)
        } finally {
            EchoMuseService.demoteFromMediaProjection()
        }
        if (store?.matchesPairing(owned.ownerKey) != true) {
            throw CommandFailure("unpaired", "unpaired")
        }
        val receipt = try {
            owned.session.sendImage(
                imageBytes = jpeg,
                mimeType = "image/jpeg",
                sessionId = chats.threadId,
                message = "端末の画面キャプチャだよ。",
                filename = "echo-muse-screen.jpg",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw CommandFailure("send_failed", "Could not send the capture: ${e.message}")
        }
        showNoticeCard("screen-capture", "画面キャプチャ", "チャットへ送ったよ")
        return JSONObject()
            .put("sent", true)
            .put("chat", chats.selected)
            .put("message_id", receipt.messageId)
            .put("bytes", jpeg.size)
    }

    /**
     * Foreground package when the accessibility service is running, else
     * null. There is no other reliable way to know it without usage-stats
     * access, so the banking guard below only fires when this is known;
     * the consent dialog (and FLAG_SECURE black frames in banking apps)
     * still applies either way.
     */
    private fun foregroundPackage(): String? =
        GomaAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()

    private fun isBlockedForeground(): Boolean {
        val pkg = foregroundPackage().orEmpty()
        return pkg.isNotEmpty() && AppControlGuard.isBlockedPackage(pkg)
    }

    private fun throwIfBlockedForeground() {
        if (isBlockedForeground()) {
            throw CommandFailure(
                "blocked_app",
                "銀行・決済系アプリが前面にあるため画面を撮らないよ。",
            )
        }
    }

    /** Open the consent dialog; [pending] runs when the user allows it. */
    private fun requestScreenConsent(pending: PendingScreenRequest) {
        val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
        pendingScreenRequest.set(pending)
        val intent = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(ScreenCapture.EXTRA_REQUEST, true)
            .putExtra(ScreenCapture.EXTRA_NONCE, ScreenCapture.mintNonce())
        try {
            ctx.startActivity(intent)
        } catch (e: Exception) {
            pendingScreenRequest.set(PendingScreenRequest.Single)
            throw CommandFailure("failed", "could not open the consent dialog: ${e.message}")
        }
    }

    /** Command entry: asks for consent on the device when needed. */
    internal suspend fun screenCaptureCommand(ownerKey: String): JSONObject {
        if (ScreenCapture.hasConsent()) {
            return captureScreenAndSend()
        }
        requestScreenConsent(PendingScreenRequest.Single)
        return JSONObject()
            .put("consent_requested", true)
            .put(
                "note",
                "A consent dialog is shown on the device. After the user allows it, " +
                    "the capture is sent to the chat automatically; do not repeat the command.",
            )
    }

    /** Frames burst after consent; sends one contact sheet to the chat. */
    internal suspend fun captureFramesAndSend(request: ScreenFrames.Request): JSONObject {
        val owned = activeControlLink.get()
            ?.takeIf { it.session.isReadyAndOpen }
            ?: throw CommandFailure("disconnected", "Connect to Muse and try again.")
        val chats = chatsFor(owned.ownerKey, owned.session)
        val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
        throwIfBlockedForeground()
        showNoticeCard(
            "screen-frames",
            "画面コマ撮影中",
            "${request.count}枚を${request.intervalMs / 1000.0}秒おきに撮るよ",
        )
        setCameraStatus("● 画面コマ撮影中 (0/${request.count})")
        val result = try {
            EchoMuseService.promoteForMediaProjection()
            try {
                ScreenCapture.captureFramesSheet(
                    ctx,
                    request,
                    onProgress = { taken, total ->
                        setCameraStatus("● 画面コマ撮影中 ($taken/$total)")
                    },
                    shouldStop = { isBlockedForeground() },
                )
            } finally {
                EchoMuseService.demoteFromMediaProjection()
            }
        } catch (e: Exception) {
            setCameraStatus("")
            throw e
        }
        setCameraStatus("画面コマを送信中…")
        if (store?.matchesPairing(owned.ownerKey) != true) {
            setCameraStatus("")
            throw CommandFailure("unpaired", "unpaired")
        }
        val seconds = request.intervalMs / 1000.0
        val message = request.caption
            ?: "端末画面の連続コマ（${result.framesTaken}枚、${seconds}秒おき）だよ。"
        val receipt = try {
            owned.session.sendImage(
                imageBytes = result.jpeg,
                mimeType = "image/jpeg",
                sessionId = chats.threadId,
                message = message,
                filename = "echo-muse-screen-frames.jpg",
            )
        } catch (e: CancellationException) {
            setCameraStatus("")
            throw e
        } catch (e: Exception) {
            setCameraStatus("")
            throw CommandFailure("send_failed", "Could not send the frames: ${e.message}")
        }
        setCameraStatus("画面コマを送ったよ", clearAfterMs = 2_500L)
        showNoticeCard(
            "screen-frames",
            "画面コマ",
            if (result.partial) {
                "${result.framesTaken}/${result.requested}枚だけ撮れたので、その分をチャットへ送ったよ"
            } else {
                "チャットへ送ったよ"
            },
        )
        return JSONObject()
            .put("sent", true)
            .put("frames", result.framesTaken)
            .put("requested", result.requested)
            .put("interval_ms", request.intervalMs)
            .put("partial", result.partial)
            .put("stopped_for_blocked_app", result.stoppedForBlockedApp)
            .put("chat", chats.selected)
            .put("message_id", receipt.messageId)
            .put("bytes", result.jpeg.size)
    }

    /** Command entry: asks for consent on the device when needed. */
    internal suspend fun screenFramesCommand(
        params: JSONObject,
        ownerKey: String,
    ): JSONObject {
        val request = ScreenFrames.parse(params)
        // Refuse before bothering the user with a consent dialog when a
        // banking/payment app is known to be in front.
        throwIfBlockedForeground()
        if (ScreenCapture.hasConsent()) {
            return captureFramesAndSend(request)
        }
        requestScreenConsent(PendingScreenRequest.Frames(request))
        return JSONObject()
            .put("consent_requested", true)
            .put("count", request.count)
            .put("interval_ms", request.intervalMs)
            .put(
                "note",
                "A consent dialog is shown on the device. After the user allows it, " +
                    "the frames are taken and the contact sheet is sent to the chat " +
                    "automatically; do not repeat the command.",
            )
    }

    private fun setCameraStatus(text: String, clearAfterMs: Long? = null) {
        _state.update { it.copy(cameraStatusText = text) }
        if (clearAfterMs != null && text.isNotEmpty()) {
            scope.launch {
                delay(clearAfterMs)
                _state.update { if (it.cameraStatusText == text) it.copy(cameraStatusText = "") else it }
            }
        }
    }

    internal fun executeDeviceCommand(
        name: String,
        params: JSONObject,
        ownerKey: String? = null,
        onBeforeStateUpdateForTest: (() -> Unit)? = null,
    ): JSONObject {
        return when (name) {
            in AppControlCommands.descriptions -> {
                if (ownerKey == null || store?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
                AppControlCommands.execute(ctx, name, params)
            }
            in ExtraCommands.descriptions -> {
                val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
                ExtraCommands.execute(ctx, name, params, tts(ctx), activityResumed) {
                    showNoticeCard("find-device", "ここだよ、mk", "端末を探す音を鳴らしているよ", priority = 2)
                    pulseScreenWake()
                }
            }
            in MediaControls.descriptions -> {
                if (ownerKey == null || store?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
                if (!MediaControls.hasAccess(ctx)) throw CommandPermissions.missingAccess()
                MediaControls.execute(ctx, name)
            }
            "audio.set_volume", "display.set_brightness" -> {
                val value = (params.opt("percent") as? Number)?.toDouble()
                if (value == null || value !in 0.0..100.0 || value % 1.0 != 0.0) {
                    throw CommandFailure("invalid_params", "percent must be an integer from 0 to 100")
                }
                if (ownerKey == null || store?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
                val payload = JSONObject()
                if (name == "audio.set_volume") {
                    val audio = ctx.getSystemService(AudioManager::class.java)
                        ?: throw CommandFailure("unavailable", "audio unavailable")
                    if (audio.isVolumeFixed) throw CommandFailure("unsupported", "volume is fixed")
                    val stream = AudioManager.STREAM_MUSIC
                    val max = audio.getStreamMaxVolume(stream)
                    audio.setStreamVolume(stream, levelForPercent(value.toInt(), max), 0)
                    val actual = audio.getStreamVolume(stream)
                    if (actual == 0) closeSoundPlayer()
                    payload.put("percent", (actual * 100.0 / max).roundToInt())
                        .put("level", actual).put("max_level", max)
                } else {
                    if (!Settings.System.canWrite(ctx)) {
                        throw CommandPermissions.missingAccess()
                    }
                    val resolver = ctx.contentResolver
                    val level = levelForPercent(value.toInt(), 255).coerceAtLeast(1)
                    if (!Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, level) ||
                        !Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    ) throw CommandFailure("failed", "could not set manual brightness")
                    payload.put("percent", value.toInt()).put("level", level)
                        .put("night_dim_enabled", _state.value.nightDimEnabled)
                }
                payload
            }
            "echomuse.health" -> {
                val rt = Runtime.getRuntime()
                val s = _state.value
                JSONObject()
                    .put("sdk_version", BuildConfig.MUSE_GADGET_SDK_VERSION)
                    .put("uptime_seconds", SystemClock.elapsedRealtime() / 1000L)
                    .put("jvm_used_mb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
                    .put("wake_word_enabled", s.wakeWordEnabled)
                    .put("wake_listening_active", s.wakeListeningActive)
                    .put("hardware_mic_muted", s.hardwareMicMuted)
                    .put("battery_percent", s.batteryPercent)
                    .put("battery_charging", s.batteryCharging)
                    .put("face_reaction_enabled", s.faceReactionEnabled)
                    .put("camera_watching", s.cameraWatching)
                    .put("auto_brightness_enabled", s.autoBrightnessEnabled)
                    .put("ambient_lux", s.ambientLux.toDouble())
                    .put("timers", s.timers.size)
                    .put("active_notices", s.notices.size)
                    .put("foreground_service_running", EchoMuseService.isRunning)
                    .put("background_keep_awake_enabled", s.backgroundKeepAwakeEnabled)
                    .put("standby_wake_lock_held", standbyWakeLockHeld)
                    .put("battery_optimization_ignored", s.batteryOptimizationIgnored)
                    .put("notifications_enabled", s.notificationsEnabled)
                    .put("notif_whitelist", JSONArray(s.notifWhitelist.toList()))
                    .put("notif_card_enabled", s.notifCardEnabled)
                    .put("notif_forward_enabled", s.notifForwardEnabled)
                    .put("power_report_enabled", s.powerReportEnabled)
                    .put("sensor_reaction_enabled", s.sensorReactionEnabled)
                    .put("tts_readout_enabled", s.ttsReadoutEnabled)
                    .put("motion_watch_enabled", s.motionWatchEnabled)
                    .put("motion_watching", s.motionWatching)
                    .put("motion_sensitivity", s.motionSensitivity)
                    .put("ble_presence_enabled", s.blePresenceEnabled)
                    .put("ble_target", s.bleTarget)
                    .put("ble_present", s.blePresent)
                    .put("pressure_hpa", s.pressureHpa.toDouble())
                    .put("nfc_supported", s.nfcSupported)
                    .put("nfc_enabled", s.nfcEnabled)
                    .put("usb_host_supported", s.usbHostSupported)
                    .put("dnd_access_granted", s.dndAccessGranted)
                    .put("latest_notification", s.latestNotificationText)
                    .put(
                        "accessibility_enabled",
                        appContext?.let { GomaAccessibilityService.isEnabledInSettings(it) } ?: false,
                    )
                    .put("accessibility_blocked_apps", AppControlGuard.BLOCKED_DESCRIPTION)
                    .put(
                        "app_control_recent_log",
                        JSONArray(appContext?.let { AppControlLog.recent(it, 5) } ?: emptyList<JSONObject>()),
                    )
            }
            "display.card" -> {
                val st = store
                if (ownerKey != null && st != null && !st.matchesPairing(ownerKey)) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val text = sanitizeDisplayText(params.optString("text", "")).trim().take(200)
                onBeforeStateUpdateForTest?.invoke()
                var accepted = true
                _state.update { prev ->
                    val ownerValid = ownerKey == null ||
                        ((st == null || st.matchesPairing(ownerKey)) &&
                            (prev.pairedOwnerKey == ownerKey || (st == null && prev.pairedOwnerKey.isEmpty())))
                    if (!ownerValid) {
                        accepted = false
                        prev
                    } else {
                        prev.copy(pinnedNotice = text)
                    }
                }
                if (!accepted) {
                    throw CommandFailure("unpaired", "unpaired")
                } else {
                    JSONObject().put("pinned", text)
                }
            }
            "display.dashboard", "display.notice", "display.notice.clear",
            "timer.set", "alarm.set", "timer.list", "timer.cancel" -> {
                if (ownerKey != null && store != null && !store!!.matchesPairing(ownerKey)) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                executeStandbyFeatureCommand(name, params)
            }
            else -> throw CommandFailure("unsupported", "unknown command: $name")
        }
    }


    private fun executeStandbyFeatureCommand(name: String, params: JSONObject): JSONObject {
        val now = System.currentTimeMillis()
        fun timerJson(entry: TimerEntry): JSONObject = entry.toJson()
            .put("remaining_ms", entry.remainingMs(now))
            .put("remaining", TimerMath.formatRemaining(entry.remainingMs(now)))
        return when (name) {
            "display.dashboard" -> {
                val dashboard = DashboardState.sanitize(
                    sanitizeDisplayText(params.optString("title", "")),
                    sanitizeDisplayText(params.optString("lines", "")).split("\n"),
                )
                _state.update { it.copy(dashboard = dashboard) }
                persistFeatures()
                JSONObject()
                    .put("title", dashboard.title)
                    .put("lines", JSONArray(dashboard.lines))
                    .put("battery_percent", _state.value.batteryPercent)
                    .put("battery_charging", _state.value.batteryCharging)
            }
            "display.notice" -> {
                val title = sanitizeDisplayText(params.optString("title", "")).trim()
                if (title.isEmpty()) {
                    throw CommandFailure("invalid_params", "title is required")
                }
                val notice = NoticeState.sanitize(
                    id = params.optString("id", ""),
                    title = title,
                    body = sanitizeDisplayText(params.optString("body", "")),
                    priority = params.optInt("priority", NoticeState.PRIORITY_NORMAL),
                    ttlMinutes = params.optLong("ttl_minutes", NoticeState.DEFAULT_TTL_MINUTES),
                    nowMs = now,
                )
                val result = NoticeMath.upsertWithResult(_state.value.notices, notice, now)
                _state.update { it.copy(notices = result.notices) }
                persistFeatures()
                notice.toJson()
                    .put("active_notices", _state.value.notices.size)
                    .put("kept", result.kept)
                    .put("dropped_count", result.droppedCount)
                    .put(
                        "note",
                        if (result.kept) "" else
                            "Notice cap reached; this lower-priority notice was not kept",
                    )
            }
            "display.notice.clear" -> {
                val id = params.optString("id", "").trim()
                val before = _state.value.notices.size
                _state.update {
                    it.copy(notices = if (id.isEmpty()) emptyList() else it.notices.filter { n -> n.id != id })
                }
                persistFeatures()
                JSONObject()
                    .put("cleared", before - _state.value.notices.size)
                    .put("active_notices", _state.value.notices.size)
            }
            "timer.set" -> {
                val minutes = params.optLong("minutes", 0L)
                val seconds = params.optLong("seconds", 0L)
                val totalSeconds = TimerMath.totalTimerSeconds(minutes, seconds)
                    ?: throw CommandFailure("invalid_params", "give minutes and/or seconds between 1 second and 7 days")
                val entry = TimerEntry(
                    id = params.optString("id", "").trim().take(64).ifEmpty {
                        TimerMath.uniqueId(
                            "timer", now,
                            _state.value.timers.map { it.id }.toSet(),
                        )
                    },
                    label = sanitizeDisplayText(params.optString("label", "")).trim().take(60),
                    kind = TimerKind.TIMER,
                    triggerAtMs = now + totalSeconds * 1000L,
                )
                val result = TimerMath.upsertWithResult(_state.value.timers, entry)
                _state.update { it.copy(timers = result.timers) }
                persistFeatures()
                if (result.kept) {
                    appContext?.let { TimerAlarmScheduler.schedule(it, entry) }
                }
                timerJson(entry)
                    .put("kept", result.kept)
                    .put("dropped_count", result.droppedCount)
                    .put(
                        "note",
                        if (result.kept) "" else
                            "Timer cap reached; this timer was not kept",
                    )
            }
            "alarm.set" -> {
                val parsed = TimerMath.parseAlarmTime(params.optString("time", ""))
                    ?: throw CommandFailure("invalid_params", "time must be HH:mm (24-hour)")
                val entry = TimerEntry(
                    id = params.optString("id", "").trim().take(64).ifEmpty {
                        TimerMath.uniqueId(
                            "alarm", now,
                            _state.value.timers.map { it.id }.toSet(),
                        )
                    },
                    label = sanitizeDisplayText(params.optString("label", "")).trim().take(60),
                    kind = TimerKind.ALARM,
                    triggerAtMs = TimerMath.nextAlarmMs(
                        parsed.first,
                        parsed.second,
                        LocalDateTime.now(),
                        ZoneId.systemDefault(),
                    ),
                )
                val result = TimerMath.upsertWithResult(_state.value.timers, entry)
                _state.update { it.copy(timers = result.timers) }
                persistFeatures()
                if (result.kept) {
                    appContext?.let { TimerAlarmScheduler.schedule(it, entry) }
                }
                timerJson(entry)
                    .put("kept", result.kept)
                    .put("dropped_count", result.droppedCount)
                    .put(
                        "note",
                        if (result.kept) "" else
                            "Timer cap reached; this alarm was not kept",
                    )
            }
            "timer.list" -> JSONObject()
                .put("timers", JSONArray(_state.value.timers.map { timerJson(it) }))
                .put("now_ms", now)
            "timer.cancel" -> {
                val id = params.optString("id", "").trim()
                val label = params.optString("label", "").trim()
                val beforeTimers = _state.value.timers
                val before = beforeTimers.size
                _state.update {
                    it.copy(
                        timers = when {
                            id.isNotEmpty() -> it.timers.filter { t -> t.id != id }
                            label.isNotEmpty() -> it.timers.filter { t -> t.label != label }
                            else -> emptyList()
                        },
                    )
                }
                val remainingIds = _state.value.timers.map { it.id }.toSet()
                appContext?.let { ctx ->
                    beforeTimers.filter { it.id !in remainingIds }
                        .forEach { TimerAlarmScheduler.cancel(ctx, it.id) }
                }
                persistFeatures()
                JSONObject()
                    .put("cancelled", before - _state.value.timers.size)
                    .put("timers", JSONArray(_state.value.timers.map { timerJson(it) }))
            }
            else -> throw CommandFailure("unsupported", "unknown command: $name")
        }
    }

    private fun restartAudioLoop() {
        val prev = audioLoopJob
        audioLoopJob = null
        ensureAudioLoop(waitForPrevious = prev)
    }

    private fun ensureAudioLoop(waitForPrevious: Job? = null) {
        if (audioLoopJob?.isActive == true) return
        audioLoopJob = scope.launch {
            if (waitForPrevious != null) {
                try {
                    waitForPrevious.cancelAndJoin()
                } catch (_: Exception) {
                }
            }
            while (isActive) {
                if (!_state.value.hasMicPermission) {
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(2000L)
                    continue
                }
                var record: AudioRecord? = null
                var detector: WakeWordDetector? = null
                try {
                    val sensitivity = _state.value.wakeSensitivity
                    detector = WakeWordDetector(sensitivity)
                    record = AndroidMic24kCapture().openRecord()
                    record.startRecording()

                    val frameShorts = ShortArray(RealtimeVoiceCall.FRAME_SAMPLES)
                    var zeroFrames = 0
                    var consecutiveReadErrors = 0

                    while (isActive && _state.value.hasMicPermission) {
                        var readTotal = 0
                        var readErr = 0
                        while (readTotal < frameShorts.size && isActive) {
                            val n = record.read(frameShorts, readTotal, frameShorts.size - readTotal)
                            if (n < 0) {
                                readErr = n
                                break
                            }
                            if (n == 0) {
                                delay(10L)
                                break
                            }
                            readTotal += n
                        }
                        if (readErr < 0) {
                            consecutiveReadErrors += 1
                            if (consecutiveReadErrors >= 5 || readErr == AudioRecord.ERROR_DEAD_OBJECT) {
                                throw IllegalStateException("AudioRecord read failed ($readErr)")
                            }
                            delay(20L)
                            continue
                        }
                        consecutiveReadErrors = 0
                        if (readTotal <= 0) continue

                        val nowElapsed = SystemClock.elapsedRealtime()
                        if (AndroidMic24kCapture.isPureDigitalSilence(frameShorts, readTotal)) {
                            zeroFrames = (zeroFrames + 1).coerceAtMost(1000)
                        } else {
                            zeroFrames = 0
                        }
                        // The hardware privacy gate delivers pure-zero samples. 15 frames is 0.6 s.
                        val hwMuted = zeroFrames >= 15

                        val callActive = isCallActive
                        if (callActive) {
                            val pcmBytes = AndroidMic24kCapture.shortsToLittleEndianBytes(frameShorts, readTotal)
                            try {
                                preRollBuffer.pushFrame(pcmBytes, nowElapsed)
                            } catch (_: WakeWordBacklogException) {
                                hangupCall("input_overflow")
                                _state.update {
                                    it.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = s(R.string.error_input_overflow, "Recording buffer limit exceeded while waiting for call connection"),
                                    )
                                }
                                continue
                            }
                        }

                        if (detectorResetRequested.compareAndSet(true, false)) {
                            detector.reset()
                        }

                        val inCooldown = nowElapsed < _state.value.postHangupGuardUntilElapsedMs
                        val curState = _state.value
                        val shouldDetect = !callActive && closingCallJob?.isCompleted != false &&
                            wakePausedForEnd.get() == null &&
                            !inCooldown &&
                            curState.wakeWordEnabled &&
                            curState.suspendedVmId == null &&
                            curState.isPaired &&
                            curState.effectiveStage == ScreenStage.STANDBY &&
                            !hwMuted

                        var woke = false
                        if (shouldDetect) {
                            woke = detector.feed24k(frameShorts, readTotal)
                        }

                        val cur = _state.value
                        if (woke || cur.wakeListeningActive != shouldDetect || cur.hardwareMicMuted != hwMuted) {
                            val score = if (woke) detector.takePeakScore() else 0f
                            _state.update { s ->
                                s.copy(
                                    wakeListeningActive = shouldDetect,
                                    hardwareMicMuted = hwMuted,
                                    lastWakeScore = if (score > 0f) score else s.lastWakeScore,
                                )
                            }
                        }

                        if (woke && !isCallActive) {
                            detector.reset()
                            startVoiceCall(fromWakeWord = true)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Audio capture loop restarting after error: ${e.message}")
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(1500L)
                } finally {
                    try {
                        record?.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        record?.release()
                    } catch (_: Exception) {
                    }
                    try {
                        detector?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun isNetworkOnline(): Boolean {
        val ctx = appContext ?: return false
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

class EchoMuseService : Service() {
    override fun dump(fd: java.io.FileDescriptor, writer: java.io.PrintWriter, args: Array<out String>) {
        CallDiagnostics.snapshot().forEach { writer.println(it) }
    }

    companion object {
        const val CHANNEL_ID = "echomuse_resident"
        const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var instance: EchoMuseService? = null

        /**
         * Android 14+ requires the mediaProjection foreground-service type
         * to be active before a virtual display can be created.
         */
        fun promoteForMediaProjection() {
            val service = instance ?: return
            try {
                service.startForeground(
                    NOTIFICATION_ID,
                    service.buildNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } catch (e: Exception) {
                Log.w("EchoMuse", "mediaProjection promote failed: ${e.message}")
            }
        }

        /**
         * Drop the mediaProjection type again after a capture. Consent is
         * single-use on Android 14+, so keeping the type would make any
         * later startForeground() fail until the next consent.
         */
        fun demoteFromMediaProjection() {
            val service = instance ?: return
            try {
                service.startForeground(
                    NOTIFICATION_ID,
                    service.buildNotification(),
                    BackgroundMath.RESIDENT_FOREGROUND_SERVICE_TYPE,
                )
            } catch (e: Exception) {
                Log.w("EchoMuse", "mediaProjection demote failed: ${e.message}")
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, EchoMuseService::class.java)
            context.startForegroundService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var lastNotifiedStatus: BackgroundMath.ResidentStatus? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Explicit microphone type only: the two-argument overload would
        // claim every manifest type, including mediaProjection, which
        // Android 14 rejects before capture consent and crashes startup.
        // Even the microphone type can be refused (permission revoked,
        // background-start limits): never crash, post a resume notice
        // and stop cleanly so tapping it retries from the foreground.
        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                BackgroundMath.RESIDENT_FOREGROUND_SERVICE_TYPE,
            )
        } catch (e: Exception) {
            Log.w("EchoMuse", "startForeground refused: ${e.message}")
            isRunning = false
            if (instance === this) instance = null
            ServiceRestarter.postResumeNotification(this)
            stopSelf()
            return
        }
        isRunning = true
        instance = this
        EchoMuseRuntime.initialize(this)
        // Only clear the resume notice once initialization succeeded.
        ServiceRestarter.cancelResumeNotification(this)
        // Keep the resident notification text in sync with standby/call state.
        serviceScope.launch {
            EchoMuseRuntime.state.collect { st ->
                val status = BackgroundMath.residentStatus(
                    inCall = st.callPhase != CallPhase.IDLE,
                    wakeListeningActive = st.wakeListeningActive,
                )
                if (status != lastNotifiedStatus) {
                    lastNotifiedStatus = status
                    (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                        .notify(NOTIFICATION_ID, buildNotification(status))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            EchoMuseRuntime.initialize(this)
            EchoMuseRuntime.refreshPermissions()
        } catch (e: Exception) {
            Log.w("EchoMuse", "service start init failed", e)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        if (instance === this) instance = null
        serviceScope.cancel()
        EchoMuseRuntime.releaseStandbyWakeLockForDestroy()
        EchoMuseRuntime.closeSoundPlayer()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // stopWithTask=false keeps this service alive after a recents swipe
        // on stock Android; the alarm is a backup in case the process is
        // killed anyway. OEM force-kills can still cancel it.
        ServiceRestarter.scheduleRestart(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        createNotificationChannel()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, buildNotification())
        EchoMuseRuntime.onConfigurationChanged()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(
        status: BackgroundMath.ResidentStatus = BackgroundMath.residentStatus(
            inCall = EchoMuseRuntime.state.value.callPhase != CallPhase.IDLE,
            wakeListeningActive = EchoMuseRuntime.state.value.wakeListeningActive,
        ),
    ): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = when (status) {
            BackgroundMath.ResidentStatus.IN_CALL -> getString(R.string.notif_status_in_call)
            BackgroundMath.ResidentStatus.LISTENING -> getString(R.string.notif_status_listening)
            BackgroundMath.ResidentStatus.STANDBY -> getString(R.string.notif_status_standby)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }
}

class AdminCommandReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_SET_TOKEN = "jp.nuits.echomuse.ACTION_SET_TOKEN"
        const val ACTION_START_PAIRING = "jp.nuits.echomuse.ACTION_START_PAIRING"
        const val ACTION_STOP_PAIRING = "jp.nuits.echomuse.ACTION_STOP_PAIRING"
        const val ACTION_START_CALL = "jp.nuits.echomuse.ACTION_START_CALL"
        const val ACTION_HANGUP = "jp.nuits.echomuse.ACTION_HANGUP"
        const val ACTION_TOGGLE_WAKEWORD = "jp.nuits.echomuse.ACTION_TOGGLE_WAKEWORD"

        internal fun startCall(intent: Intent, start: (String?) -> Boolean): Boolean {
            if (!intent.hasExtra("thread_id")) return start(null)
            val threadId = intent.getStringExtra("thread_id")?.takeIf { it.isNotBlank() } ?: return false
            return start(threadId)
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        EchoMuseRuntime.initialize(context)
        when (act) {
            ACTION_SET_TOKEN -> {
                val tok = intent.getStringExtra("token") ?: ""
                val res = EchoMuseRuntime.setSdkToken(tok)
                resultCode = if (res.isSuccess) 0 else 1
                resultData = if (res.isSuccess) {
                    "OK: ${EchoMuseRuntime.state.value.sdkTokenFingerprint}"
                } else {
                    "ERROR: ${res.exceptionOrNull()?.message}"
                }
            }
            ACTION_START_PAIRING -> {
                EchoMuseRuntime.openSetupStep(2)
                EchoMuseRuntime.startBlePairing(force = intent.getBooleanExtra("force", false))
                val state = EchoMuseRuntime.state.value
                resultCode = if (state.pairingWindowOpen) 0 else 1
                resultData = if (state.pairingWindowOpen) "OK: BLE advertising as ${state.bleName}" else state.pairingStatusText
            }
            ACTION_STOP_PAIRING -> {
                EchoMuseRuntime.stopBlePairing()
                resultCode = 0
                resultData = "OK: stopped"
            }
            ACTION_START_CALL -> {
                val started = startCall(intent) { EchoMuseRuntime.startVoiceCall(threadId = it) }
                resultCode = if (started) 0 else 1
                resultData = if (started) "OK: starting call" else "ERROR: invalid thread_id or call unavailable"
            }
            ACTION_HANGUP -> {
                EchoMuseRuntime.hangupCall()
                resultCode = 0
                resultData = "OK: hangup"
            }
            ACTION_TOGGLE_WAKEWORD -> {
                val next = !EchoMuseRuntime.state.value.wakeWordEnabled
                EchoMuseRuntime.setWakeWordEnabled(next)
                resultCode = 0
                resultData = "OK: wakeWordEnabled=$next"
            }
            "jp.nuits.echomuse.ACTION_PREVIEW_UI" -> {
                val mode = intent.getStringExtra("mode") ?: "reset"
                EchoMuseRuntime.applyUiPreview(mode)
                resultCode = 0
                resultData = "OK: preview=$mode"
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Timers/alarms survive reboot/update via AlarmManager.
                TimerAlarmScheduler.rescheduleFromPrefs(context)
                // Android 12+ restricts background foreground-service starts
                // (microphone type from BOOT_COMPLETED is blocked on
                // Android 15). Try directly; if refused, a tap-to-resume
                // notification is posted instead of crashing.
                val started = ServiceRestarter.tryStartOrNotify(context, intent.action ?: "boot")
                if (started) {
                    // Dedicated-display behaviour on older Android; modern
                    // Android blocks background activity starts silently.
                    try {
                        context.startActivity(
                            Intent(context, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}
