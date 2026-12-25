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

/**
 * Generation counter for async camera open/session callbacks. Every
 * start/stop bumps the generation; a callback from an older generation
 * must close whatever it was handed instead of adopting it, so a
 * stop-then-restart can never leave the camera owned by a dead watcher.
 */
internal class GenerationGuard {
    private var generation = 0L

    @Synchronized
    fun next(): Long = ++generation

    @Synchronized
    fun current(): Long = generation

    @Synchronized
    fun isCurrent(candidate: Long): Boolean = candidate == generation
}

/**
 * Per-feature failure backoff: each extra-feature tick section backs off
 * independently (doubling, capped) instead of one failing feature
 * disabling or starving the rest every second.
 */
internal class FeatureBackoff(
    private val baseMs: Long = 5_000L,
    private val maxMs: Long = 5 * 60_000L,
) {
    private data class Entry(var failures: Int = 0, var nextRetryMs: Long = 0L)

    private val entries = mutableMapOf<String, Entry>()

    @Synchronized
    fun shouldRun(name: String, nowMs: Long): Boolean =
        nowMs >= (entries[name]?.nextRetryMs ?: 0L)

    @Synchronized
    fun onSuccess(name: String) {
        entries.remove(name)
    }

    /** Records a failure; returns the delay before the next attempt. */
    @Synchronized
    fun onFailure(name: String, nowMs: Long): Long {
        val entry = entries.getOrPut(name) { Entry() }
        entry.failures++
        val shift = (entry.failures - 1).coerceAtMost(10)
        val delay = (baseMs shl shift).coerceAtMost(maxMs)
        entry.nextRetryMs = nowMs + delay
        return delay
    }
}

/**
 * Wi-Fi lost/back debounce: a transition is only reported after the new
 * state is seen [requiredSamples] ticks in a row, so a one-tick blip
 * (roaming, capability refresh) is not announced as a disconnect.
 */
internal class WifiDebounce(private val requiredSamples: Int = 3) {
    private var stable: Boolean? = null
    private var candidate: Boolean? = null
    private var candidateCount = 0

    /** Returns the new stable state when it changes, else null. */
    fun sample(wifi: Boolean): Boolean? {
        val current = stable
        if (current == null) {
            stable = wifi
            return null
        }
        if (wifi == current) {
            candidate = null
            candidateCount = 0
            return null
        }
        if (candidate == wifi) {
            candidateCount++
        } else {
            candidate = wifi
            candidateCount = 1
        }
        if (candidateCount >= requiredSamples) {
            stable = wifi
            candidate = null
            candidateCount = 0
            return wifi
        }
        return null
    }

    fun stableState(): Boolean? = stable
}

/** Exponential backoff delay for background loops, capped. */
internal object LoopBackoff {
    fun nextDelayMs(currentMs: Long, baseMs: Long = 2_000L, maxMs: Long = 60_000L): Long =
        if (currentMs < baseMs) baseMs else (currentMs * 2).coerceAtMost(maxMs)
}
