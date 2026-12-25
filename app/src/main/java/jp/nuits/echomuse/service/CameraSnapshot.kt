package jp.nuits.echomuse.service

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import jp.nuits.muse.protocol.CommandFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class IntSize(val width: Int, val height: Int) {
    val area: Long get() = width.toLong() * height.toLong()
}

internal data class CameraChoice(val id: String, val facing: Int?)

/** Pure selection helpers, kept separate so they can be unit tested without a device. */
internal object CameraSnapshotMath {
    /** Front camera first (the user faces the display), then back, then anything else. */
    fun chooseCamera(cameras: List<CameraChoice>): CameraChoice? =
        chooseCamera(cameras, front = true)

    /**
     * Picks the requested facing first. The back camera is for holding
     * homework or a QR code up to read, so it falls back to front only when
     * the device has no back camera (and vice versa).
     */
    fun chooseCamera(cameras: List<CameraChoice>, front: Boolean): CameraChoice? {
        val wanted = if (front) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val other = if (front) {
            CameraCharacteristics.LENS_FACING_BACK
        } else {
            CameraCharacteristics.LENS_FACING_FRONT
        }
        return cameras.firstOrNull { it.facing == wanted }
            ?: cameras.firstOrNull { it.facing == other }
            ?: cameras.firstOrNull()
    }

    /** Capture/output caps per facing; back stays readable but under 2 MiB. */
    fun captureCap(front: Boolean): Int = if (front) 1600 else 2560
    fun outputMaxDimension(front: Boolean): Int = if (front) 1280 else 1920
    fun outputTargetBytes(front: Boolean): Int = if (front) 950_000 else 1_600_000

    /** Largest JPEG size within the cap, or the smallest available if all exceed it. */
    fun chooseJpegSize(sizes: List<IntSize>, maxWidth: Int = 1600, maxHeight: Int = 1600): IntSize? {
        if (sizes.isEmpty()) return null
        val within = sizes.filter { it.width <= maxWidth && it.height <= maxHeight }
        return if (within.isNotEmpty()) within.maxByOrNull { it.area } else sizes.minByOrNull { it.area }
    }

    fun fitWithin(width: Int, height: Int, maxDimension: Int): IntSize {
        val longest = maxOf(width, height)
        if (longest <= maxDimension) return IntSize(width, height)
        val scale = maxDimension.toDouble() / longest
        return IntSize(
            (width * scale).toInt().coerceAtLeast(1),
            (height * scale).toInt().coerceAtLeast(1),
        )
    }

    /**
     * Clockwise rotation to apply to the raw sensor pixels so the photo is
     * upright for the current display rotation. The raw JPEG is not rotated
     * by the HAL and its EXIF orientation tag proved unreliable on device
     * (the first real photo came back sideways, 1280x960), so the pixels are
     * rotated here instead of trusting JPEG_ORIENTATION/EXIF. Front-camera
     * pixels are not mirrored, matching a normal still capture.
     */
    fun uprightRotationDegrees(sensorOrientation: Int, deviceRotationDegrees: Int, front: Boolean): Int =
        if (front) {
            (sensorOrientation + deviceRotationDegrees) % 360
        } else {
            (sensorOrientation - deviceRotationDegrees + 360) % 360
        }

    /** Center half of the active array, used as the AE/AF metering region. */
    fun centerMeteringRect(activeWidth: Int, activeHeight: Int): IntRect {
        val left = activeWidth / 4
        val top = activeHeight / 4
        return IntRect(left, top, activeWidth - left, activeHeight - top)
    }

    /** Mild positive exposure compensation in device steps, clamped to range. */
    fun exposureCompensationSteps(
        targetEv: Double,
        stepEv: Double,
        minSteps: Int,
        maxSteps: Int,
    ): Int {
        if (stepEv <= 0.0) return 0
        return Math.round(targetEv / stepEv).toInt().coerceIn(minSteps, maxSteps)
    }
}

internal data class IntRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal data class CameraPhoto(
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val facing: String,
)

/**
 * Takes a single still photo with Camera2. Only runs when the camera.snapshot
 * command is invoked; nothing is captured or sent in the background.
 */
internal class CameraSnapshotCapture(private val context: Context) {

    suspend fun capture(front: Boolean = true): CameraPhoto {
        if (context.checkSelfPermission(android.Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw CommandPermissions.missingAccess()
        }
        val manager = context.getSystemService(CameraManager::class.java)
            ?: throw CommandFailure("camera_unavailable", "Camera service is unavailable on this device")
        val choices = try {
            manager.cameraIdList.map { id ->
                CameraChoice(
                    id,
                    manager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING),
                )
            }
        } catch (e: CameraAccessException) {
            throw CommandFailure("camera_unavailable", "Could not list cameras: ${e.message}")
        }
        val choice = CameraSnapshotMath.chooseCamera(choices, front)
            ?: throw CommandFailure("camera_unavailable", "This device has no camera")
        val characteristics = try {
            manager.getCameraCharacteristics(choice.id)
        } catch (e: CameraAccessException) {
            throw CommandFailure("camera_unavailable", "Could not read camera: ${e.message}")
        }
        val sizes = characteristics
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
            ?.map { IntSize(it.width, it.height) }
            .orEmpty()
        val cap = CameraSnapshotMath.captureCap(front)
        val size = CameraSnapshotMath.chooseJpegSize(sizes, cap, cap)
            ?: throw CommandFailure("camera_unavailable", "Camera does not support JPEG capture")
        val isFront = choice.facing == CameraCharacteristics.LENS_FACING_FRONT
        val sensorOrientation =
            characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val displayRotation = try {
            context.display?.rotation
        } catch (_: Exception) {
            null
        }
        val deviceRotation = when (displayRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val rotationDegrees =
            CameraSnapshotMath.uprightRotationDegrees(sensorOrientation, deviceRotation, isFront)

        // Meter on the center of the frame (where the user's face usually is)
        // so a bright background does not leave the face too dark, and add a
        // mild exposure compensation on top.
        val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val maxAeRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        val maxAfRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val meteringRect = if (activeArray != null && (maxAeRegions > 0 || maxAfRegions > 0)) {
            val r = CameraSnapshotMath.centerMeteringRect(activeArray.width(), activeArray.height())
            MeteringRectangle(
                Rect(
                    activeArray.left + r.left,
                    activeArray.top + r.top,
                    activeArray.left + r.right,
                    activeArray.top + r.bottom,
                ),
                MeteringRectangle.METERING_WEIGHT_MAX,
            )
        } else {
            null
        }
        val compensationRange =
            characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val compensationStep =
            characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        val exposureCompensation = if (compensationRange != null && compensationStep != null) {
            CameraSnapshotMath.exposureCompensationSteps(
                targetEv = EXPOSURE_COMPENSATION_EV,
                stepEv = compensationStep.toDouble(),
                minSteps = compensationRange.lower,
                maxSteps = compensationRange.upper,
            )
        } else {
            0
        }

        val rawJpeg = captureJpeg(
            manager,
            choice.id,
            size,
            meteringRect = meteringRect,
            useAeRegion = maxAeRegions > 0,
            useAfRegion = maxAfRegions > 0,
            exposureCompensation = exposureCompensation,
        )
        val processed = processJpeg(rawJpeg, rotationDegrees, isFront)
        return CameraPhoto(
            jpeg = processed.first,
            width = processed.second.width,
            height = processed.second.height,
            facing = if (isFront) "front" else "back",
        )
    }

    private suspend fun captureJpeg(
        manager: CameraManager,
        cameraId: String,
        size: IntSize,
        meteringRect: MeteringRectangle?,
        useAeRegion: Boolean,
        useAfRegion: Boolean,
        exposureCompensation: Int,
    ): ByteArray {
        val thread = HandlerThread("echomuse-camera").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 3)
        val capturing = AtomicBoolean(false)
        val photo = CompletableDeferred<ByteArray>()
        reader.setOnImageAvailableListener({ r ->
            val image = try {
                r.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                if (capturing.get() && !photo.isCompleted) {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    photo.complete(bytes)
                }
            } catch (e: Exception) {
                if (!photo.isCompleted) photo.completeExceptionally(e)
            } finally {
                image.close()
            }
        }, handler)

        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        try {
            device = openCamera(manager, cameraId, handler)
            session = createSession(device, reader, handler)

            fun CaptureRequest.Builder.applyMetering() {
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (meteringRect != null && useAeRegion) {
                    set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
                }
                if (meteringRect != null && useAfRegion) {
                    set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
                }
                if (exposureCompensation != 0) {
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposureCompensation)
                }
            }

            // Run preview on the reader surface and wait for AE to converge
            // (a fixed short delay left faces dark against bright backgrounds),
            // then run the AE/AF precapture sequence before the still.
            val aeState = java.util.concurrent.atomic.AtomicInteger(-1)
            val previewCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult,
                ) {
                    result.get(CaptureResult.CONTROL_AE_STATE)?.let { aeState.set(it) }
                }
            }
            val preview = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
                applyMetering()
            }
            session.setRepeatingRequest(preview.build(), previewCallback, handler)
            delay(AE_SETTLE_MS)
            waitForAe(aeState, AE_CONVERGE_TIMEOUT_MS) { state ->
                state == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    state == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                    state == CaptureResult.CONTROL_AE_STATE_INACTIVE
            }
            val precapture = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
                applyMetering()
                set(
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START,
                )
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            }
            session.capture(precapture.build(), previewCallback, handler)
            waitForAe(aeState, AE_PRECAPTURE_TIMEOUT_MS) { state ->
                state == CaptureResult.CONTROL_AE_STATE_PRECAPTURE ||
                    state == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    state == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
            }
            // Give the precapture metering a moment to take effect.
            delay(AE_PRECAPTURE_SETTLE_MS)
            session.stopRepeating()

            capturing.set(true)
            val still = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                applyMetering()
                // Pixels are rotated in processJpeg; do not tag EXIF orientation,
                // which would risk a second rotation downstream.
                set(CaptureRequest.JPEG_ORIENTATION, 0)
                set(CaptureRequest.JPEG_QUALITY, 90.toByte())
            }
            session.capture(still.build(), null, handler)
            return withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { photo.await() }
                ?: throw CommandFailure("camera_timeout", "Camera did not return a photo in time")
        } catch (e: CommandFailure) {
            throw e
        } catch (e: SecurityException) {
            throw CommandPermissions.missingAccess()
        } catch (e: CameraAccessException) {
            throw CommandFailure("camera_unavailable", "Camera error: ${e.message}")
        } finally {
            try {
                session?.close()
            } catch (_: Exception) {
            }
            try {
                device?.close()
            } catch (_: Exception) {
            }
            reader.close()
            thread.quitSafely()
        }
    }

    private suspend fun waitForAe(
        aeState: java.util.concurrent.atomic.AtomicInteger,
        timeoutMs: Long,
        done: (Int) -> Boolean,
    ) {
        var waited = 0L
        while (!done(aeState.get()) && waited < timeoutMs) {
            delay(AE_POLL_MS)
            waited += AE_POLL_MS
        }
    }

    private suspend fun openCamera(
        manager: CameraManager,
        cameraId: String,
        handler: Handler,
    ): CameraDevice = withTimeoutOrNull(OPEN_TIMEOUT_MS) {
        openCameraUnbounded(manager, cameraId, handler)
    } ?: throw CommandFailure("camera_busy", "Camera did not open in time")

    private suspend fun openCameraUnbounded(
        manager: CameraManager,
        cameraId: String,
        handler: Handler,
    ): CameraDevice = suspendCancellableCoroutine { cont ->
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (cont.isActive) cont.resume(camera) else camera.close()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cont.isActive) {
                        cont.resumeWithException(
                            CommandFailure("camera_unavailable", "Camera disconnected"),
                        )
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cont.isActive) {
                        val code = if (error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE) {
                            "camera_busy"
                        } else {
                            "camera_unavailable"
                        }
                        cont.resumeWithException(
                            CommandFailure(code, "Camera could not be opened (error $error)"),
                        )
                    }
                }
            }, handler)
        } catch (e: SecurityException) {
            if (cont.isActive) cont.resumeWithException(CommandPermissions.missingAccess())
        } catch (e: CameraAccessException) {
            if (cont.isActive) {
                cont.resumeWithException(
                    CommandFailure("camera_unavailable", "Camera error: ${e.message}"),
                )
            }
        }
    }

    private suspend fun createSession(
        device: CameraDevice,
        reader: ImageReader,
        handler: Handler,
    ): CameraCaptureSession = withTimeoutOrNull(OPEN_TIMEOUT_MS) {
        createSessionUnbounded(device, reader, handler)
    } ?: throw CommandFailure("camera_busy", "Camera session did not start in time")

    private suspend fun createSessionUnbounded(
        device: CameraDevice,
        reader: ImageReader,
        handler: Handler,
    ): CameraCaptureSession = suspendCancellableCoroutine { cont ->
        @Suppress("DEPRECATION")
        device.createCaptureSession(
            listOf(reader.surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cont.isActive) cont.resume(session) else session.close()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    session.close()
                    if (cont.isActive) {
                        cont.resumeWithException(
                            CommandFailure("camera_unavailable", "Camera session could not be configured"),
                        )
                    }
                }
            },
            handler,
        )
    }

    /**
     * Rotates the raw sensor pixels upright, scales down, and recompresses so
     * the image stays well under the SDK attachment limit (2 MiB). EXIF is
     * deliberately ignored: the HAL did not tag orientation reliably, and the
     * recompressed output carries no EXIF, so the pixels must be upright.
     */
    private fun processJpeg(raw: ByteArray, rotationDegrees: Int, front: Boolean): Pair<ByteArray, IntSize> {
        val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size)
            ?: throw CommandFailure("camera_failed", "Could not decode the captured photo")
        val oriented = rotateBitmap(decoded, rotationDegrees)
        var maxDimension = CameraSnapshotMath.outputMaxDimension(front)
        val targetBytes = CameraSnapshotMath.outputTargetBytes(front)
        while (true) {
            val target = CameraSnapshotMath.fitWithin(oriented.width, oriented.height, maxDimension)
            val scaled = if (target.width == oriented.width && target.height == oriented.height) {
                oriented
            } else {
                Bitmap.createScaledBitmap(oriented, target.width, target.height, true)
            }
            for (quality in intArrayOf(82, 70, 58, 46)) {
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                val bytes = out.toByteArray()
                if (bytes.size <= targetBytes) return bytes to target
            }
            if (maxDimension <= 480) {
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 40, out)
                return out.toByteArray() to target
            }
            maxDimension = (maxDimension * 3) / 4
        }
    }

    private fun rotateBitmap(bitmap: Bitmap, rotationDegrees: Int): Bitmap {
        val rotation = ((rotationDegrees % 360) + 360) % 360
        if (rotation == 0) return bitmap
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: Exception) {
            bitmap
        }
    }

    private companion object {
        const val AE_SETTLE_MS = 700L
        const val AE_CONVERGE_TIMEOUT_MS = 2_500L
        const val AE_PRECAPTURE_TIMEOUT_MS = 1_500L
        const val AE_PRECAPTURE_SETTLE_MS = 300L
        const val AE_POLL_MS = 50L
        const val EXPOSURE_COMPENSATION_EV = 0.7
        const val CAPTURE_TIMEOUT_MS = 10_000L
        const val OPEN_TIMEOUT_MS = 8_000L
    }
}
