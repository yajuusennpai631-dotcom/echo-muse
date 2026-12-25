package jp.nuits.echomuse.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import jp.nuits.muse.protocol.CommandFailure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * One-shot screen capture via MediaProjection (feature 10). Android always
 * shows a consent dialog first; the consent result is single-use on
 * Android 14+, so every capture may ask again. The frame is sent to the
 * selected chat and never stored.
 */
internal object ScreenCapture {
    const val EXTRA_REQUEST = "jp.nuits.echomuse.EXTRA_SCREEN_CAPTURE"
    const val EXTRA_SPEECH = "jp.nuits.echomuse.EXTRA_SPEECH_RECOGNIZE"
    const val EXTRA_NONCE = "jp.nuits.echomuse.EXTRA_INTERNAL_NONCE"

    /** Consent is only honoured for this long after the dialog. */
    const val CONSENT_TTL_MS = 60_000L
    const val MAX_JPEG_BYTES = 1_600_000
    const val MAX_LONG_EDGE = 1600

    @Volatile
    private var consentResultCode: Int = Activity.RESULT_CANCELED
    @Volatile
    private var consentData: Intent? = null
    @Volatile
    private var consentStoredAtMs: Long = 0L

    // One-time internal nonces: MainActivity is exported (launcher/home),
    // so its extras must not be triggerable by other apps. Only intents
    // carrying a nonce minted here, in-process, are honoured, once.
    private val pendingNonces = mutableSetOf<String>()
    private val nonceLock = Any()
    private val secureRandom = SecureRandom()

    fun mintNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        val nonce = bytes.joinToString("") { "%02x".format(it) }
        synchronized(nonceLock) {
            // Bound the set; stale nonces from abandoned requests age out.
            if (pendingNonces.size >= 8) pendingNonces.clear()
            pendingNonces += nonce
        }
        return nonce
    }

    /** True (once) when [nonce] was minted by [mintNonce] in this process. */
    fun consumeNonce(nonce: String?): Boolean {
        if (nonce.isNullOrEmpty()) return false
        return synchronized(nonceLock) { pendingNonces.remove(nonce) }
    }

    /** Set by the runtime: called after the user answers the consent dialog. */
    @Volatile
    var onConsentResult: ((Boolean) -> Unit)? = null

    fun hasConsent(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (consentData == null) return false
        if (nowMs - consentStoredAtMs > CONSENT_TTL_MS) {
            clearConsent()
            return false
        }
        return true
    }

    fun clearConsent() {
        consentData = null
        consentResultCode = Activity.RESULT_CANCELED
        consentStoredAtMs = 0L
    }

    fun storeConsent(resultCode: Int, data: Intent?) {
        consentResultCode = resultCode
        consentData = if (resultCode == Activity.RESULT_OK) data else null
        consentStoredAtMs = System.currentTimeMillis()
        onConsentResult?.invoke(resultCode == Activity.RESULT_OK && data != null)
    }

    fun consentIntent(context: Context): Intent {
        val manager = context.getSystemService(MediaProjectionManager::class.java)
            ?: throw CommandFailure("unavailable", "media projection unavailable")
        return manager.createScreenCaptureIntent()
    }

    private val captureMutex = Mutex()

    suspend fun captureJpeg(context: Context): ByteArray =
        // Serialize captures: two overlapping projections fight over the
        // single-use consent and the foreground-service type.
        captureMutex.withLock { captureJpegLocked(context) }

    private suspend fun captureJpegLocked(context: Context): ByteArray {
        if (!hasConsent()) {
            clearConsent()
            throw CommandFailure(
                "consent_required",
                "Screen capture needs the user's consent on the device first",
            )
        }
        val data = consentData
        // Consent tokens are single-use on newer Android; drop after use,
        // and also on every failure path below.
        clearConsent()
        if (data == null) {
            throw CommandFailure(
                "consent_required",
                "Screen capture needs the user's consent on the device first",
            )
        }
        val manager = context.getSystemService(MediaProjectionManager::class.java)
            ?: throw CommandFailure("unavailable", "media projection unavailable")
        val projection: MediaProjection = try {
            manager.getMediaProjection(consentResultCode, data)
        } catch (e: Exception) {
            throw CommandFailure("failed", "media projection refused: ${e.message}")
        } ?: throw CommandFailure("failed", "media projection refused")

        val windowManager = context.getSystemService(WindowManager::class.java)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val density = metrics.densityDpi

        val thread = HandlerThread("echomuse-screen-capture").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        var display: VirtualDisplay? = null
        try {
            // Never hang forever waiting for a frame: the caller holds the
            // mediaProjection foreground type until this returns.
            return withTimeoutOrNull(10_000L) {
                suspendCancellableCoroutine { continuation ->
                var delivered = false
                projection.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (!delivered && continuation.isActive) {
                            delivered = true
                            continuation.resumeWithException(
                                CommandFailure("failed", "screen capture stopped by the system")
                            )
                        }
                    }
                }, handler)
                reader.setOnImageAvailableListener({ r ->
                    if (delivered) return@setOnImageAvailableListener
                    val image = try {
                        r.acquireLatestImage()
                    } catch (_: Exception) {
                        null
                    } ?: return@setOnImageAvailableListener
                    delivered = true
                    try {
                        val plane = image.planes[0]
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPadding = rowStride - pixelStride * width
                        val bitmap = Bitmap.createBitmap(
                            width + rowPadding / pixelStride,
                            height,
                            Bitmap.Config.ARGB_8888,
                        )
                        bitmap.copyPixelsFromBuffer(plane.buffer)
                        val cropped = Bitmap.createBitmap(bitmap, 0, 0, width, height)
                        val jpeg = compressBounded(cropped)
                        bitmap.recycle()
                        cropped.recycle()
                        if (continuation.isActive) continuation.resume(jpeg)
                    } catch (e: Exception) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                CommandFailure("failed", "screen capture failed: ${e.message}")
                            )
                        }
                    } finally {
                        image.close()
                    }
                }, handler)
                display = try {
                    projection.createVirtualDisplay(
                        "echomuse-capture",
                        width,
                        height,
                        density,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        reader.surface,
                        null,
                        handler,
                    )
                } catch (e: Exception) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            CommandFailure(
                                "failed",
                                "virtual display refused (foreground service type?): ${e.message}",
                            )
                        )
                    }
                    null
                }
                }
            } ?: throw CommandFailure("failed", "screen capture timed out")
        } finally {
            try {
                display?.release()
            } catch (_: Exception) {
            }
            try {
                reader.close()
            } catch (_: Exception) {
            }
            try {
                projection.stop()
            } catch (_: Exception) {
            }
            thread.quitSafely()
        }
    }

    /**
     * Long-edge downscale plus stepped quality until the JPEG fits the
     * attachment budget; a full-resolution screen at quality 80 can be
     * several MB and get rejected downstream.
     */
    internal fun compressBounded(source: Bitmap): ByteArray {
        var maxEdge = MAX_LONG_EDGE
        while (true) {
            val longest = maxOf(source.width, source.height)
            val scaled = if (longest <= maxEdge) {
                source
            } else {
                val scale = maxEdge.toFloat() / longest
                Bitmap.createScaledBitmap(
                    source,
                    (source.width * scale).toInt().coerceAtLeast(1),
                    (source.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            }
            for (quality in intArrayOf(80, 68, 56, 44, 34)) {
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                val bytes = out.toByteArray()
                if (bytes.size <= MAX_JPEG_BYTES) {
                    if (scaled !== source) scaled.recycle()
                    return bytes
                }
            }
            if (scaled !== source) scaled.recycle()
            if (maxEdge <= 640) {
                val out = ByteArrayOutputStream()
                source.compress(Bitmap.CompressFormat.JPEG, 30, out)
                return out.toByteArray()
            }
            maxEdge = maxEdge * 3 / 4
        }
    }
}
