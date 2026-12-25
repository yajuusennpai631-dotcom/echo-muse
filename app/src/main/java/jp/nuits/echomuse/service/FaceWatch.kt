package jp.nuits.echomuse.service

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range

/**
 * On-device face-presence watch for the standby screen.
 *
 * Uses Camera2 face-detect metadata only (STATISTICS_FACES): preview frames
 * go to a small throwaway ImageReader and are discarded unread, nothing is
 * saved or sent anywhere. Runs only while enabled in settings and the
 * standby screen is showing, at the lowest preview frame rate the camera
 * offers, to keep battery use small. Hand-wave detection is not available in
 * the standard API, so the reaction triggers on a face appearing or moving.
 */
internal class FacePresenceWatcher(
    private val context: Context,
    private val onWave: () -> Unit,
    private val onWatchingChanged: (Boolean) -> Unit,
) {
    private val tracker = FacePresenceTracker()
    private var thread: HandlerThread? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    @Volatile
    var watching: Boolean = false
        private set

    private val lock = Any()
    private val generation = GenerationGuard()
    @Volatile private var failureCooldownUntilMs = 0L

    /** True when the front camera reports a usable face-detect mode. */
    fun isSupported(): Boolean {
        val manager = context.getSystemService(CameraManager::class.java) ?: return false
        return try {
            frontCamera(manager)?.let { (_, characteristics) ->
                faceDetectMode(characteristics) != null
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    fun start() {
        synchronized(lock) { startLocked() }
    }

    private fun startLocked() {
        if (watching) return
        // After a camera error, back off instead of retrying every tick and
        // fighting whoever else holds the camera.
        if (System.currentTimeMillis() < failureCooldownUntilMs) return
        if (context.checkSelfPermission(android.Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = context.getSystemService(CameraManager::class.java) ?: return
        val (cameraId, characteristics) = try {
            frontCamera(manager)
        } catch (_: Exception) {
            null
        } ?: return
        val faceMode = faceDetectMode(characteristics) ?: return
        val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val fpsRange = lowestFpsRange(characteristics)

        val gen = generation.next()
        val handlerThread = HandlerThread("echomuse-face-watch").apply { start() }
        thread = handlerThread
        val handler = Handler(handlerThread.looper)
        val imageReader = try {
            ImageReader.newInstance(PREVIEW_WIDTH, PREVIEW_HEIGHT, ImageFormat.YUV_420_888, 2)
        } catch (e: Exception) {
            // Reader creation can fail when the camera HAL is wedged; clean
            // up the thread and cool down instead of leaking both.
            Log.w(TAG, "face watch reader failed", e)
            thread = null
            handlerThread.quitSafely()
            failureCooldownUntilMs = System.currentTimeMillis() + FAILURE_COOLDOWN_MS
            return
        }
        reader = imageReader
        // Frames are never read; acquire and close so the pipeline keeps flowing.
        imageReader.setOnImageAvailableListener({ r ->
            try {
                r.acquireLatestImage()?.close()
            } catch (_: Exception) {
            }
        }, handler)

        watching = true
        onWatchingChanged(true)
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    synchronized(lock) {
                        if (!watching || !generation.isCurrent(gen)) {
                            camera.close()
                            return
                        }
                        device = camera
                    }
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(
                        listOf(imageReader.surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                synchronized(lock) {
                                    if (!watching || !generation.isCurrent(gen)) {
                                        s.close()
                                        return
                                    }
                                    session = s
                                }
                                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(imageReader.surface)
                                    set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, faceMode)
                                    if (fpsRange != null) {
                                        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                                    }
                                }
                                try {
                                    s.setRepeatingRequest(request.build(), captureCallback(activeArray, gen), handler)
                                } catch (e: Exception) {
                                    Log.w(TAG, "face watch preview failed", e)
                                    stop()
                                }
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                s.close()
                                if (generation.isCurrent(gen)) failAndStop()
                            }
                        },
                        handler,
                    )
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (generation.isCurrent(gen)) failAndStop()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (generation.isCurrent(gen)) failAndStop()
                }
            }, handler)
        } catch (e: SecurityException) {
            failAndStop()
        } catch (e: CameraAccessException) {
            Log.w(TAG, "face watch camera unavailable", e)
            failAndStop()
        } catch (e: Exception) {
            Log.w(TAG, "face watch start failed", e)
            failAndStop()
        }
    }

    private fun failAndStop() {
        failureCooldownUntilMs = System.currentTimeMillis() + FAILURE_COOLDOWN_MS
        stop()
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        // Invalidate every in-flight open/session callback first: a late
        // onOpened from this generation must close its camera instead of
        // adopting it after a restart.
        generation.next()
        val wasWatching = watching
        watching = false
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        try {
            device?.close()
        } catch (_: Exception) {
        }
        device = null
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        reader = null
        thread?.quitSafely()
        thread = null
        if (wasWatching) onWatchingChanged(false)
    }

    private fun captureCallback(activeArray: android.graphics.Rect?, gen: Long) =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                if (!watching || !generation.isCurrent(gen)) return
                val faces = result.get(CaptureResult.STATISTICS_FACES)
                val now = System.currentTimeMillis()
                val face = faces?.firstOrNull { it.bounds.width() > 0 && it.bounds.height() > 0 }
                if (face == null || activeArray == null || activeArray.width() <= 0) {
                    tracker.onSample(now, -1f, -1f)
                    return
                }
                val cx = (face.bounds.centerX() - activeArray.left).toFloat() / activeArray.width()
                val cy = (face.bounds.centerY() - activeArray.top).toFloat() / activeArray.height()
                if (tracker.onSample(now, cx.coerceIn(0f, 1f), cy.coerceIn(0f, 1f))) {
                    try {
                        onWave()
                    } catch (_: Exception) {
                    }
                }
            }
        }

    private fun frontCamera(manager: CameraManager): Pair<String, CameraCharacteristics>? {
        var fallback: Pair<String, CameraCharacteristics>? = null
        for (id in manager.cameraIdList) {
            val characteristics = manager.getCameraCharacteristics(id)
            val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_FRONT) return id to characteristics
            if (fallback == null) fallback = id to characteristics
        }
        return fallback
    }

    private fun faceDetectMode(characteristics: CameraCharacteristics): Int? {
        val modes = characteristics
            .get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
            ?: return null
        return when {
            modes.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE) ->
                CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
            modes.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL) ->
                CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
            else -> null
        }
    }

    private fun lowestFpsRange(characteristics: CameraCharacteristics): Range<Int>? {
        val ranges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        return ranges.filter { it.upper <= 15 }.minByOrNull { it.upper }
            ?: ranges.minByOrNull { it.upper }
    }

    private companion object {
        const val TAG = "EchoMuse"
        const val FAILURE_COOLDOWN_MS = 30_000L
        const val PREVIEW_WIDTH = 320
        const val PREVIEW_HEIGHT = 240
    }
}
