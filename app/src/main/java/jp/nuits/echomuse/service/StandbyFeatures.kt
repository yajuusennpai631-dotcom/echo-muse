package jp.nuits.echomuse.service

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Pure models and math for the standby-screen features (dashboard, notices,
 * timers/alarms, ambient-light dimming, face-presence reaction). Kept free of
 * Android types so unit tests can pin the behavior without a device.
 *
 * Design notes carried over from mk's collected skills, translated to native:
 * - ui_motion / gsap_motion: short ease-out entrances, transform/alpha only,
 *   and a reduced-motion switch that removes decorative movement.
 * - dynamic gradient backgrounds: calm time-of-day gradient palettes for the
 *   dashboard and notice cards instead of flat fills.
 * - media_card_render: cards read heading first, then one number or short
 *   lines, on an 8dp spacing grid (design-learning preferences).
 */

data class DashboardState(
    val title: String = "",
    val lines: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = title.isEmpty() && lines.isEmpty()

    fun toJson(): JSONObject = JSONObject()
        .put("title", title)
        .put("lines", JSONArray(lines))

    companion object {
        const val MAX_LINES = 6
        const val MAX_LINE_CHARS = 80
        const val MAX_TITLE_CHARS = 40

        fun sanitize(title: String, rawLines: List<String>): DashboardState = DashboardState(
            title = title.trim().take(MAX_TITLE_CHARS),
            lines = rawLines.map { it.trim().take(MAX_LINE_CHARS) }
                .filter { it.isNotEmpty() }
                .take(MAX_LINES),
        )

        fun fromJson(json: JSONObject?): DashboardState {
            if (json == null) return DashboardState()
            val arr = json.optJSONArray("lines")
            val lines = if (arr == null) emptyList() else List(arr.length()) { arr.optString(it) }
            return sanitize(json.optString("title"), lines)
        }
    }
}

data class NoticeState(
    val id: String,
    val title: String,
    val body: String,
    val priority: Int,
    val expiresAtMs: Long,
) {
    fun isActive(nowMs: Long): Boolean = expiresAtMs > nowMs

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("body", body)
        .put("priority", priority)
        .put("expires_at_ms", expiresAtMs)

    companion object {
        const val PRIORITY_LOW = 0
        const val PRIORITY_NORMAL = 1
        const val PRIORITY_HIGH = 2
        const val MAX_NOTICES = 8
        const val DEFAULT_TTL_MINUTES = 60L
        const val MAX_TTL_MINUTES = 7L * 24 * 60

        fun sanitize(
            id: String,
            title: String,
            body: String,
            priority: Int,
            ttlMinutes: Long,
            nowMs: Long,
        ): NoticeState = NoticeState(
            id = id.trim().take(64).ifEmpty { "notice-$nowMs" },
            title = title.trim().take(60),
            body = body.trim().take(240),
            priority = priority.coerceIn(PRIORITY_LOW, PRIORITY_HIGH),
            expiresAtMs = nowMs + ttlMinutes.coerceIn(1L, MAX_TTL_MINUTES) * 60_000L,
        )

        fun fromJson(json: JSONObject): NoticeState? {
            val expires = json.optLong("expires_at_ms", 0L)
            if (expires <= 0L) return null
            return NoticeState(
                id = json.optString("id").ifEmpty { "notice-$expires" },
                title = json.optString("title").take(60),
                body = json.optString("body").take(240),
                priority = json.optInt("priority", PRIORITY_NORMAL)
                    .coerceIn(PRIORITY_LOW, PRIORITY_HIGH),
                expiresAtMs = expires,
            )
        }
    }
}

internal object NoticeMath {
    data class UpsertResult(
        val notices: List<NoticeState>,
        /** True when [next] was kept; false when the cap dropped it. */
        val kept: Boolean,
        val droppedCount: Int,
    )

    /**
     * Drops expired notices, replaces same-id ones, and when over the cap
     * drops lowest-priority (then soonest-expiring) notices first — a new
     * high-priority notice is never silently discarded for old low ones,
     * and the caller learns when its notice did not fit.
     */
    fun upsertWithResult(
        current: List<NoticeState>,
        next: NoticeState,
        nowMs: Long,
    ): UpsertResult {
        val merged = current.filter { it.isActive(nowMs) && it.id != next.id } + next
        if (merged.size <= NoticeState.MAX_NOTICES) {
            return UpsertResult(merged, kept = true, droppedCount = 0)
        }
        val ranked = merged.sortedWith(
            compareByDescending<NoticeState> { it.priority }
                .thenByDescending { it.expiresAtMs },
        )
        val keptList = ranked.take(NoticeState.MAX_NOTICES)
        return UpsertResult(
            notices = keptList.sortedBy { it.expiresAtMs },
            kept = keptList.any { it.id == next.id },
            droppedCount = merged.size - keptList.size,
        )
    }

    fun upsert(current: List<NoticeState>, next: NoticeState, nowMs: Long): List<NoticeState> =
        upsertWithResult(current, next, nowMs).notices

    fun prune(current: List<NoticeState>, nowMs: Long): List<NoticeState> =
        current.filter { it.isActive(nowMs) }

    /** Highest priority first; within a priority, the soonest to expire. */
    fun top(current: List<NoticeState>, nowMs: Long): NoticeState? =
        prune(current, nowMs).sortedWith(
            compareByDescending<NoticeState> { it.priority }.thenBy { it.expiresAtMs },
        ).firstOrNull()
}

enum class TimerKind { TIMER, ALARM }

data class TimerEntry(
    val id: String,
    val label: String,
    val kind: TimerKind,
    val triggerAtMs: Long,
) {
    fun remainingMs(nowMs: Long): Long = max(0L, triggerAtMs - nowMs)
    fun isDue(nowMs: Long): Boolean = triggerAtMs <= nowMs

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("label", label)
        .put("kind", kind.name.lowercase())
        .put("trigger_at_ms", triggerAtMs)

    companion object {
        const val MAX_TIMERS = 12

        fun fromJson(json: JSONObject): TimerEntry? {
            val trigger = json.optLong("trigger_at_ms", 0L)
            if (trigger <= 0L) return null
            return TimerEntry(
                id = json.optString("id").ifEmpty { "timer-$trigger" },
                label = json.optString("label").take(60),
                kind = if (json.optString("kind") == "alarm") TimerKind.ALARM else TimerKind.TIMER,
                triggerAtMs = trigger,
            )
        }
    }
}

internal object TimerMath {
    /** Next epoch millis for a local HH:mm alarm; tomorrow if already past. */
    fun nextAlarmMs(hour: Int, minute: Int, now: LocalDateTime, zone: ZoneId): Long {
        require(hour in 0..23 && minute in 0..59) { "invalid alarm time" }
        var candidate = now.toLocalDate().atTime(hour, minute)
        if (!candidate.isAfter(now)) candidate = candidate.plusDays(1)
        return candidate.atZone(zone).toInstant().toEpochMilli()
    }

    fun parseAlarmTime(raw: String): Pair<Int, Int>? {
        val parts = raw.trim().split(":")
        if (parts.size != 2) return null
        val hour = parts[0].toIntOrNull() ?: return null
        val minute = parts[1].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour to minute
    }

    /** "12:34" under an hour, "1:02:03" above it. Tabular-friendly digits. */
    fun formatRemaining(remainingMs: Long): String {
        val totalSec = (max(0L, remainingMs) + 999L) / 1000L
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) {
            "%d:%02d:%02d".format(h, m, s)
        } else {
            "%d:%02d".format(m, s)
        }
    }

    data class UpsertResult(
        val timers: List<TimerEntry>,
        val kept: Boolean,
        val droppedCount: Int,
    )

    /**
     * Keeps the soonest [TimerEntry.MAX_TIMERS]; the caller is told when
     * the new entry did not fit instead of it vanishing silently.
     */
    fun upsertWithResult(current: List<TimerEntry>, next: TimerEntry): UpsertResult {
        val merged = (current.filter { it.id != next.id } + next)
            .sortedBy { it.triggerAtMs }
        val keptList = merged.take(TimerEntry.MAX_TIMERS)
        return UpsertResult(
            timers = keptList,
            kept = keptList.any { it.id == next.id },
            droppedCount = merged.size - keptList.size,
        )
    }

    fun upsert(current: List<TimerEntry>, next: TimerEntry): List<TimerEntry> =
        upsertWithResult(current, next).timers

    const val MAX_TIMER_SECONDS = 7L * 24 * 3600

    /**
     * Overflow-safe total seconds for timer.set; null when out of range.
     * Huge minute values must not wrap around into a valid small timer.
     */
    fun totalTimerSeconds(minutes: Long, seconds: Long): Long? {
        if (minutes < 0L || seconds < 0L) return null
        if (minutes > MAX_TIMER_SECONDS / 60L) return null
        val total = minutes * 60L + seconds
        if (total <= 0L || total > MAX_TIMER_SECONDS) return null
        return total
    }

    /** Unique id even for several timers created in the same millisecond. */
    fun uniqueId(prefix: String, nowMs: Long, existingIds: Set<String>): String {
        var candidate = "$prefix-$nowMs"
        var suffix = 1
        while (candidate in existingIds) {
            suffix++
            candidate = "$prefix-$nowMs-$suffix"
        }
        return candidate
    }

    enum class RestoreAction { RING, NOTIFY_ONLY, KEEP }

    /** How long after the trigger a restored timer may still ring. */
    const val RESTORE_RING_GRACE_MS = 10 * 60_000L

    /**
     * Restored (boot/update/process restart) timers: future ones keep
     * waiting, recently-due ones ring, and long-overdue ones only post a
     * notice instead of ringing out of nowhere hours later.
     */
    fun restoreAction(entry: TimerEntry, nowMs: Long): RestoreAction = when {
        entry.triggerAtMs > nowMs -> RestoreAction.KEEP
        nowMs - entry.triggerAtMs <= RESTORE_RING_GRACE_MS -> RestoreAction.RING
        else -> RestoreAction.NOTIFY_ONLY
    }
}

internal object AmbientLightMath {
    /**
     * Maps room illuminance to a window-brightness fraction. Log scale, so a
     * dark room (a few lux) lands near the floor and a bright room (hundreds
     * of lux) near full. The floor keeps the clock readable at night.
     */
    fun brightnessFraction(lux: Float): Float {
        if (lux.isNaN() || lux <= 0f) return MIN_FRACTION
        val t = (ln(lux.toDouble() + 1.0) / ln(MAX_LUX + 1.0)).coerceIn(0.0, 1.0)
        return (MIN_FRACTION + (1.0 - MIN_FRACTION) * t).toFloat()
    }

    /** Exponential smoothing so passing shadows do not make the screen pump. */
    fun smooth(previous: Float?, next: Float, alpha: Float = 0.25f): Float =
        if (previous == null) next else previous + (next - previous) * alpha.coerceIn(0f, 1f)

    const val MIN_FRACTION = 0.04f
    private const val MAX_LUX = 600.0
}

/**
 * Edge detector for the face-presence reaction. A wave is due when a face
 * appears after being absent for a while, or moves a lot, with a cooldown so
 * the avatar does not wave continuously at someone sitting in front of it.
 * Only presence/position metadata is used; no image is kept or sent.
 */
internal class FacePresenceTracker(
    private val absentResetMs: Long = 20_000L,
    private val cooldownMs: Long = 45_000L,
    private val moveThreshold: Float = 0.35f,
) {
    private var lastSeenMs: Long = Long.MIN_VALUE / 2
    private var lastWaveMs: Long = Long.MIN_VALUE / 2
    private var lastCenterX: Float = -1f
    private var lastCenterY: Float = -1f
    var present: Boolean = false
        private set

    /**
     * Feeds one detection sample. [centerX]/[centerY] are normalized 0..1
     * face centers, or -1 when no face is visible. Returns true when the
     * avatar should wave now.
     */
    fun onSample(nowMs: Long, centerX: Float, centerY: Float): Boolean {
        if (centerX < 0f || centerY < 0f) {
            if (nowMs - lastSeenMs >= absentResetMs) {
                present = false
                lastCenterX = -1f
                lastCenterY = -1f
            }
            return false
        }
        val wasAbsent = !present || nowMs - lastSeenMs >= absentResetMs
        val moved = lastCenterX >= 0f &&
            (kotlin.math.abs(centerX - lastCenterX) + kotlin.math.abs(centerY - lastCenterY)) >= moveThreshold
        present = true
        lastSeenMs = nowMs
        lastCenterX = centerX
        lastCenterY = centerY
        if ((wasAbsent || moved) && nowMs - lastWaveMs >= cooldownMs) {
            lastWaveMs = nowMs
            return true
        }
        return false
    }
}

/** Calm time-of-day gradient palettes for standby cards (ARGB pairs). */
internal object CardGradient {
    fun colorsForHour(hour: Int, highPriority: Boolean = false): IntArray {
        if (highPriority) return intArrayOf(0xE63A1F2E.toInt(), 0xE65C2438.toInt())
        return when (hour) {
            in 5..9 -> intArrayOf(0xD91B2A4A.toInt(), 0xD92E4A5E.toInt())   // dawn
            in 10..16 -> intArrayOf(0xD9162B3D.toInt(), 0xD91F4250.toInt()) // day
            in 17..19 -> intArrayOf(0xD92B2440.toInt(), 0xD94A2E4E.toInt()) // dusk
            else -> intArrayOf(0xD9101830.toInt(), 0xD91B2A44.toInt())      // night
        }
    }
}

/**
 * Standby layout budget on an 8dp grid. The dashboard/notice/timer cards sit
 * between the clock block and the talk button; this math decides how many
 * dashboard lines fit on a given screen height so cards never overlap the
 * talk button on short phones. Used by the UI and pinned by tests
 * (web_ui_verification: layout calculation stands in when no screenshot of
 * the real device is available).
 */
internal object StandbyLayoutMath {
    const val GRID_DP = 8
    const val CARD_PADDING_DP = 16
    const val CARD_TITLE_DP = 32
    const val CARD_LINE_DP = 24
    const val CARD_GAP_DP = 8

    fun dashboardCardHeightDp(lineCount: Int, hasTitle: Boolean): Int {
        if (lineCount <= 0 && !hasTitle) return 0
        return CARD_PADDING_DP * 2 +
            (if (hasTitle) CARD_TITLE_DP else 0) +
            lineCount.coerceAtLeast(0) * CARD_LINE_DP
    }

    /** Lines that fit in [availableDp] after title and padding. */
    fun maxDashboardLines(availableDp: Int, hasTitle: Boolean): Int {
        val inner = availableDp - CARD_PADDING_DP * 2 - if (hasTitle) CARD_TITLE_DP else 0
        if (inner < CARD_LINE_DP) return 0
        return min(DashboardState.MAX_LINES, inner / CARD_LINE_DP)
    }

    const val NOTICE_TITLE_DP = 32
    const val NOTICE_BODY_LINE_DP = 24
    const val NOTICE_BODY_MAX_LINES = 2
    const val TIMER_CARD_DP = 56

    /**
     * Real notice-card height: padding + title + up to two body lines.
     * The old fixed 72dp under-counted two-line bodies and let the
     * dashboard card slide under the apps/talk buttons.
     */
    fun noticeCardHeightDp(hasBody: Boolean): Int =
        CARD_PADDING_DP * 2 + NOTICE_TITLE_DP +
            if (hasBody) NOTICE_BODY_LINE_DP * NOTICE_BODY_MAX_LINES else 0

    /**
     * Dashboard lines to show within [maxLines], with an ellipsis line
     * when content was cut so the user can tell lines are hidden.
     */
    fun dashboardDisplayLines(lines: List<String>, maxLines: Int): List<String> {
        if (maxLines <= 0) return emptyList()
        if (lines.size <= maxLines) return lines
        if (maxLines == 1) return listOf("…")
        return lines.take(maxLines - 1) + "…"
    }
}

internal fun JSONArray.toNoticeList(): List<NoticeState> =
    List(length()) { optJSONObject(it)?.let(NoticeState::fromJson) }.filterNotNull()

internal fun JSONArray.toTimerList(): List<TimerEntry> =
    List(length()) { optJSONObject(it)?.let(TimerEntry::fromJson) }.filterNotNull()
