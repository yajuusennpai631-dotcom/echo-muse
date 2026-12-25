package jp.nuits.echomuse.service

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Crash persistence: an uncaught exception is written to filesDir before the
 * process dies, so the next launch can show what happened in settings
 * instead of the failure being invisible. The previous handler still runs,
 * so system crash behaviour is unchanged.
 */
internal object CrashLog {
    private const val FILE_NAME = "last-crash.log"
    private const val MAX_CHARS = 8_000
    @Volatile private var installed = false

    fun format(nowMs: Long, threadName: String, throwable: Throwable): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(nowMs))
        return ("$stamp thread=$threadName\n" + sw.toString()).take(MAX_CHARS)
    }

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                File(appContext.filesDir, FILE_NAME)
                    .writeText(format(System.currentTimeMillis(), thread.name, throwable))
            } catch (_: Exception) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                Log.e("EchoMuse", "uncaught exception", throwable)
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    /** One-line summary for the settings screen, or empty when no crash. */
    fun summary(context: Context): String = try {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.isFile) {
            ""
        } else {
            val lines = file.readText().lines()
            val head = lines.firstOrNull().orEmpty()
            val cause = lines.firstOrNull { it.isNotBlank() && !it.startsWith("\t") && it != head }
                .orEmpty()
            (head + " " + cause).trim().take(220)
        }
    } catch (_: Exception) {
        ""
    }
}

enum class CameraWatchOwner { NONE, FACE, MOTION }

/**
 * Face reaction and motion watch both open the same front camera. Running
 * them together makes the second openCamera fail, and the per-second tick
 * then retries forever, fighting over the camera until the HAL or the
 * process gives up. Exactly one may own the camera; the most recently
 * enabled feature wins.
 */
internal object CameraWatchArbiter {
    fun resolve(
        faceEnabled: Boolean,
        motionEnabled: Boolean,
        lastEnabled: CameraWatchOwner,
    ): CameraWatchOwner = when {
        faceEnabled && motionEnabled ->
            if (lastEnabled == CameraWatchOwner.FACE) CameraWatchOwner.FACE
            else CameraWatchOwner.MOTION
        faceEnabled -> CameraWatchOwner.FACE
        motionEnabled -> CameraWatchOwner.MOTION
        else -> CameraWatchOwner.NONE
    }
}
