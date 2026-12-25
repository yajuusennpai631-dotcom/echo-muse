package jp.nuits.echomuse.service

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.graphics.ImageFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import kotlin.math.sqrt

/**
 * On-device watchers: motion detection (feature 9), proximity/acceleration/
 * pressure sensors (feature 6) and BLE presence (feature 12). Frames and
 * sensor data are processed locally and never stored.
 */

internal class MotionWatcher(
    private val context: Context,
    private val sensitivity: () -> Int,
    private val onMotion: () -> Unit,
    private val onWatchingChanged: (Boolean) -> Unit,
) {
    private var thread: HandlerThread? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var prevFrame: IntArray? = null
    private var lastCheckMs = 0L

    @Volatile
    var watching: Boolean = false
        private set

    private val lock = Any()
    private val generation = GenerationGuard()
    @Volatile private var failureCooldownUntilMs = 0L

    fun start() {
        synchronized(lock) { startLocked() }
    }

    private fun startLocked() {
        if (watching) return
        if (System.currentTimeMillis() < failureCooldownUntilMs) return
        if (context.checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = context.getSystemService(CameraManager::class.java) ?: return
        val cameraId = try {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
            } ?: manager.cameraIdList.firstOrNull()
        } catch (_: Exception) {
            null
        } ?: return

        val gen = generation.next()
        val handlerThread = HandlerThread("echomuse-motion-watch").apply { start() }
        thread = handlerThread
        val handler = Handler(handlerThread.looper)
        val imageReader = try {
            ImageReader.newInstance(WIDTH, HEIGHT, ImageFormat.YUV_420_888, 2)
        } catch (e: Exception) {
            Log.w(TAG, "motion watch reader failed", e)
            thread = null
            handlerThread.quitSafely()
            failureCooldownUntilMs = System.currentTimeMillis() + FAILURE_COOLDOWN_MS
            return
        }
        reader = imageReader
        imageReader.setOnImageAvailableListener({ r ->
            try {
                val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    if (now - lastCheckMs >= CHECK_INTERVAL_MS) {
                        lastCheckMs = now
                        val frame = downsampleLuma(image)
                        val prev = prevFrame
                        prevFrame = frame
                        if (prev != null && generation.isCurrent(gen) &&
                            MotionMath.changedFraction(prev, frame) >=
                            MotionMath.thresholdFor(sensitivity())
                        ) {
                            onMotion()
                        }
                    }
                } finally {
                    image.close()
                }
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
                                val request = camera
                                    .createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                                    .apply { addTarget(imageReader.surface) }
                                try {
                                    s.setRepeatingRequest(request.build(), null, handler)
                                } catch (e: Exception) {
                                    Log.w(TAG, "motion watch preview failed", e)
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
        } catch (e: Exception) {
            Log.w(TAG, "motion watch camera unavailable", e)
            failAndStop()
        }
    }

    private fun failAndStop() {
        failureCooldownUntilMs = System.currentTimeMillis() + FAILURE_COOLDOWN_MS
        stop()
    }

    /** Y plane sampled to a 32x24 grid of luma values. */
    private fun downsampleLuma(image: android.media.Image): IntArray {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val out = IntArray(GRID_W * GRID_H)
        for (gy in 0 until GRID_H) {
            val y = gy * image.height / GRID_H
            for (gx in 0 until GRID_W) {
                val x = gx * image.width / GRID_W
                val index = y * rowStride + x * pixelStride
                out[gy * GRID_W + gx] =
                    if (index in 0 until buffer.capacity()) buffer.get(index).toInt() and 0xFF else 0
            }
        }
        return out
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
        prevFrame = null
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

    private companion object {
        const val TAG = "EchoMuse"
        const val WIDTH = 320
        const val HEIGHT = 240
        const val GRID_W = 32
        const val GRID_H = 24
        const val FAILURE_COOLDOWN_MS = 30_000L
        const val CHECK_INTERVAL_MS = 700L
    }
}

/**
 * Proximity hand-wave, shake/pickup reaction and barometric pressure.
 * Listeners run at low rates; the runtime only registers them while the
 * feature is enabled.
 */
internal class SensorReactions(
    private val context: Context,
    private val onHandWave: () -> Unit,
    private val onShake: () -> Unit,
    private val onPressure: (Float) -> Unit,
) : SensorEventListener {
    private var manager: SensorManager? = null
    private var registered = false
    private var nextRegisterRetryMs = 0L
    private var proximityNearSinceMs = 0L
    private var lastGestureMs = 0L
    private var lastShakeMs = 0L
    private var lastPressureMs = 0L

    val hasProximity: Boolean
        get() = sensorManager()?.getDefaultSensor(Sensor.TYPE_PROXIMITY) != null
    val hasPressure: Boolean
        get() = sensorManager()?.getDefaultSensor(Sensor.TYPE_PRESSURE) != null

    private fun sensorManager(): SensorManager? =
        manager ?: context.getSystemService(SensorManager::class.java).also { manager = it }

    fun start() {
        if (registered) return
        if (System.currentTimeMillis() < nextRegisterRetryMs) return
        val sm = sensorManager() ?: return
        var anyRegistered = false
        try {
            listOf(
                Sensor.TYPE_PROXIMITY to SensorManager.SENSOR_DELAY_NORMAL,
                Sensor.TYPE_ACCELEROMETER to SensorManager.SENSOR_DELAY_UI,
                Sensor.TYPE_PRESSURE to SensorManager.SENSOR_DELAY_NORMAL,
            ).forEach { (type, delay) ->
                sm.getDefaultSensor(type)?.let { sensor ->
                    if (sm.registerListener(this, sensor, delay)) anyRegistered = true
                }
            }
            registered = anyRegistered
            if (!anyRegistered) {
                nextRegisterRetryMs = System.currentTimeMillis() + REGISTER_RETRY_MS
            }
        } catch (e: Exception) {
            Log.w("EchoMuse", "sensor register failed", e)
            // Roll back partial registrations so listeners never leak
            // half-registered after a mid-loop failure.
            try {
                sm.unregisterListener(this)
            } catch (_: Exception) {
            }
            registered = false
            nextRegisterRetryMs = System.currentTimeMillis() + REGISTER_RETRY_MS
        }
    }

    fun stop() {
        // Unregister unconditionally: a partial registration must not
        // survive just because the flag was never set.
        try {
            manager?.unregisterListener(this)
        } catch (_: Exception) {
        }
        registered = false
        proximityNearSinceMs = 0L
    }

    private companion object {
        const val REGISTER_RETRY_MS = 30_000L
    }

    override fun onSensorChanged(event: SensorEvent) {
        try {
            onSensorChangedGuarded(event)
        } catch (_: Exception) {
        }
    }

    private fun onSensorChangedGuarded(event: SensorEvent) {
        val now = System.currentTimeMillis()
        when (event.sensor.type) {
            Sensor.TYPE_PROXIMITY -> {
                val max = event.sensor.maximumRange
                val near = event.values.firstOrNull()?.let { it < max } ?: return
                if (near) {
                    if (proximityNearSinceMs == 0L) proximityNearSinceMs = now
                } else {
                    val heldMs = if (proximityNearSinceMs > 0) now - proximityNearSinceMs else 0
                    proximityNearSinceMs = 0L
                    // Hand passes over the sensor: near briefly, then away.
                    if (heldMs in 80..2_000 && now - lastGestureMs > 5_000) {
                        lastGestureMs = now
                        onHandWave()
                    }
                }
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val x = event.values.getOrElse(0) { 0f }
                val y = event.values.getOrElse(1) { 0f }
                val z = event.values.getOrElse(2) { 0f }
                val magnitude = sqrt(x * x + y * y + z * z)
                // Gravity is ~9.8; a shake or pickup pushes well past it.
                if (magnitude > 17f && now - lastShakeMs > 5_000) {
                    lastShakeMs = now
                    onShake()
                }
            }
            Sensor.TYPE_PRESSURE -> {
                if (now - lastPressureMs > 30_000) {
                    lastPressureMs = now
                    event.values.firstOrNull()?.let(onPressure)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

/**
 * BLE presence: short low-power scans looking for a registered device name
 * or address. Presence flips only after a full scan window, to avoid
 * flapping on weak signals.
 */
internal class BlePresence(
    private val context: Context,
    private val target: () -> String,
    private val onPresenceChanged: (Boolean) -> Unit,
) {
    @Volatile
    var present: Boolean = false
        private set

    /** True when the last scan failed (vs. completed with nobody seen). */
    @Volatile
    var lastScanFailed: Boolean = false
        private set
    private var scanning = false
    private var scanGeneration = 0
    private var seenInWindow = false
    private var lastScanStartMs = 0L
    private val handler = Handler(android.os.Looper.getMainLooper())

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val wanted = target().trim().lowercase()
            if (wanted.isEmpty()) return
            val name = try {
                result.device.name?.lowercase().orEmpty()
            } catch (_: SecurityException) {
                ""
            }
            val address = result.device.address?.lowercase().orEmpty()
            if ((name.isNotEmpty() && wanted in name) || wanted == address) {
                seenInWindow = true
                if (!present) {
                    present = true
                    try {
                        onPresenceChanged(true)
                    } catch (_: Exception) {
                    }
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            // A failed scan says nothing about presence; it must not be
            // treated as "nobody there" at the end of the window.
            lastScanFailed = true
            Log.w(TAG, "BLE scan failed: $errorCode")
        }
    }

    /** Called once a second by the runtime; scans 10s every minute. */
    fun tick() {
        val now = System.currentTimeMillis()
        if (!scanning && now - lastScanStartMs >= SCAN_PERIOD_MS) {
            startScan(now)
        }
    }

    /** Permission needed to scan on this API level, or null pre-31. */
    fun requiredPermission(): String? =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            Manifest.permission.BLUETOOTH_SCAN
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }

    fun hasScanPermission(): Boolean =
        requiredPermission()?.let {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        } ?: true

    fun isBluetoothEnabled(): Boolean = try {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
    } catch (_: Exception) {
        false
    }

    @android.annotation.SuppressLint("MissingPermission") // checked in hasScanPermission()
    private fun startScan(now: Long) {
        if (!hasScanPermission()) {
            lastScanFailed = true
            return
        }
        val adapter = try {
            context.getSystemService(BluetoothManager::class.java)?.adapter
        } catch (_: Exception) {
            null
        } ?: return
        val enabled = try {
            adapter.isEnabled
        } catch (_: Exception) {
            false
        }
        if (!enabled) return
        val scanner = adapter.bluetoothLeScanner ?: return
        lastScanStartMs = now
        seenInWindow = false
        lastScanFailed = false
        scanning = true
        val gen = ++scanGeneration
        try {
            scanner.startScan(
                null,
                ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                    .build(),
                callback,
            )
        } catch (e: Exception) {
            scanning = false
            Log.w(TAG, "BLE scan start failed", e)
            return
        }
        handler.postDelayed({
            if (gen != scanGeneration) return@postDelayed
            try {
                scanner.stopScan(callback)
            } catch (_: Exception) {
            }
            scanning = false
            if (!lastScanFailed && !seenInWindow && present) {
                present = false
                try {
                    onPresenceChanged(false)
                } catch (_: Exception) {
                }
            }
        }, SCAN_WINDOW_MS)
    }

    @android.annotation.SuppressLint("MissingPermission") // stopScan only; guarded by try/catch
    fun stop() {
        scanGeneration++
        handler.removeCallbacksAndMessages(null)
        if (scanning) {
            try {
                context.getSystemService(BluetoothManager::class.java)?.adapter
                    ?.bluetoothLeScanner?.stopScan(callback)
            } catch (_: Exception) {
            }
            scanning = false
        }
        // Reset presence so a stale "present" cannot linger after the
        // feature is switched off. No callback: absence handling dims
        // the screen, which is the opposite of a reset; the runtime
        // clears its own dim/presence state when disabling.
        present = false
        seenInWindow = false
    }

    private companion object {
        const val TAG = "EchoMuse"
        const val SCAN_PERIOD_MS = 60_000L
        const val SCAN_WINDOW_MS = 10_000L
    }
}
