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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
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

    @Volatile
    private var consentResultCode: Int = Activity.RESULT_CANCELED
    @Volatile
    private var consentData: Intent? = null

    /** Set by the runtime: called after the user answers the consent dialog. */
    @Volatile
    var onConsentResult: ((Boolean) -> Unit)? = null

    fun hasConsent(): Boolean = consentData != null

    fun storeConsent(resultCode: Int, data: Intent?) {
        consentResultCode = resultCode
        consentData = data
        onConsentResult?.invoke(resultCode == Activity.RESULT_OK && data != null)
    }

    fun consentIntent(context: Context): Intent {
        val manager = context.getSystemService(MediaProjectionManager::class.java)
            ?: throw CommandFailure("unavailable", "media projection unavailable")
        return manager.createScreenCaptureIntent()
    }

    suspend fun captureJpeg(context: Context): ByteArray {
        val data = consentData
            ?: throw CommandFailure(
                "consent_required",
                "Screen capture needs the user's consent on the device first",
            )
        // Consent tokens are single-use on newer Android; drop after use.
        consentData = null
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
                        val out = ByteArrayOutputStream()
                        cropped.compress(Bitmap.CompressFormat.JPEG, 80, out)
                        bitmap.recycle()
                        cropped.recycle()
                        if (continuation.isActive) continuation.resume(out.toByteArray())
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
}
