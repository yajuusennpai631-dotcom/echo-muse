package jp.nuits.echomuse.service

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class StandbyFeaturesTest {

    @Test fun dashboardSanitizesAndCapsLines() {
        val dashboard = DashboardState.sanitize(
            "  今日の予定  ",
            listOf(" 宿題 ", "", "鉄分サプリ", "a", "b", "c", "d", "e", "f"),
        )
        assertEquals("今日の予定", dashboard.title)
        assertEquals(6, dashboard.lines.size)
        assertEquals("宿題", dashboard.lines[0])
        assertTrue(DashboardState.sanitize("", listOf("", " ")).isEmpty)
        val roundTrip = DashboardState.fromJson(dashboard.toJson())
        assertEquals(dashboard, roundTrip)
    }

    @Test fun noticeExpiryPriorityAndReplace() {
        val now = 1_000_000L
        val low = NoticeState.sanitize("a", "low", "", 0, 60, now)
        val high = NoticeState.sanitize("b", "high", "body", 99, 30, now)
        assertEquals(2, high.priority)
        var notices = NoticeMath.upsert(emptyList(), low, now)
        notices = NoticeMath.upsert(notices, high, now)
        assertEquals("b", NoticeMath.top(notices, now)?.id)
        // Reusing an id replaces instead of duplicating.
        val replaced = NoticeState.sanitize("b", "high2", "", 2, 30, now)
        notices = NoticeMath.upsert(notices, replaced, now)
        assertEquals(2, notices.size)
        assertEquals("high2", NoticeMath.top(notices, now)?.title)
        // After the high notice expires, the low one is on top.
        assertEquals("a", NoticeMath.top(notices, now + 31 * 60_000L)?.id)
        assertNull(NoticeMath.top(notices, now + 61 * 60_000L))
    }

    @Test fun alarmRollsToTomorrowWhenPast() {
        val zone = ZoneId.of("Asia/Tokyo")
        val now = LocalDateTime.of(2026, 12, 25, 22, 0)
        val later = TimerMath.nextAlarmMs(22, 30, now, zone)
        val tomorrow = TimerMath.nextAlarmMs(7, 0, now, zone)
        assertEquals(30 * 60_000L, later - now.atZone(zone).toInstant().toEpochMilli())
        assertEquals(9 * 3600_000L, tomorrow - now.atZone(zone).toInstant().toEpochMilli())
        assertEquals(7 to 5, TimerMath.parseAlarmTime("7:05"))
        assertNull(TimerMath.parseAlarmTime("25:00"))
        assertNull(TimerMath.parseAlarmTime("soon"))
    }

    @Test fun remainingFormat() {
        assertEquals("0:05", TimerMath.formatRemaining(4_500L))
        assertEquals("12:34", TimerMath.formatRemaining(754_000L))
        assertEquals("1:02:03", TimerMath.formatRemaining(3_723_000L))
        assertEquals("0:00", TimerMath.formatRemaining(-5L))
    }

    @Test fun ambientLightBrightnessIsLogScaledAndFloored() {
        assertEquals(AmbientLightMath.MIN_FRACTION, AmbientLightMath.brightnessFraction(0f), 0.001f)
        val dark = AmbientLightMath.brightnessFraction(5f)
        val room = AmbientLightMath.brightnessFraction(100f)
        val bright = AmbientLightMath.brightnessFraction(600f)
        assertTrue(dark < room && room < bright)
        assertTrue(dark < 0.45f)
        assertEquals(1f, bright, 0.01f)
        assertEquals(0.5f, AmbientLightMath.smooth(null, 0.5f), 0.001f)
        assertTrue(AmbientLightMath.smooth(0.2f, 0.8f) < 0.8f)
    }

    @Test fun faceTrackerWavesOnAppearWithCooldown() {
        val tracker = FacePresenceTracker(absentResetMs = 20_000L, cooldownMs = 45_000L)
        assertFalse(tracker.onSample(0L, -1f, -1f))
        assertTrue(tracker.onSample(1_000L, 0.5f, 0.5f)) // appears: wave
        assertFalse(tracker.onSample(2_000L, 0.5f, 0.5f)) // stays: no wave
        assertFalse(tracker.onSample(3_000L, 0.9f, 0.5f)) // moves, but cooldown
        assertFalse(tracker.onSample(30_000L, -1f, -1f)) // gone briefly
        assertFalse(tracker.onSample(40_000L, 0.5f, 0.5f)) // back, still cooldown
        assertFalse(tracker.onSample(50_000L, -1f, -1f))
        assertTrue(tracker.onSample(90_000L, 0.5f, 0.5f)) // back after absence+cooldown
    }

    @Test fun cardGradientChangesWithHourAndPriority() {
        val day = CardGradient.colorsForHour(12)
        val night = CardGradient.colorsForHour(23)
        val alert = CardGradient.colorsForHour(12, highPriority = true)
        assertFalse(day.contentEquals(night))
        assertFalse(day.contentEquals(alert))
        assertEquals(2, day.size)
    }

    @Test fun standbyLayoutMathFitsShortPhones() {
        // 8dp grid: padding and line heights are multiples of the grid.
        assertEquals(0, StandbyLayoutMath.CARD_PADDING_DP % StandbyLayoutMath.GRID_DP)
        assertEquals(0, StandbyLayoutMath.CARD_LINE_DP % StandbyLayoutMath.GRID_DP)
        assertEquals(0, StandbyLayoutMath.dashboardCardHeightDp(0, hasTitle = false))
        assertEquals(32 + 32 + 3 * 24, StandbyLayoutMath.dashboardCardHeightDp(3, hasTitle = true))
        // 176dp of card space with a title fits 4 lines; tiny space fits none.
        assertEquals(4, StandbyLayoutMath.maxDashboardLines(176, hasTitle = true))
        assertEquals(0, StandbyLayoutMath.maxDashboardLines(40, hasTitle = true))
        assertEquals(
            DashboardState.MAX_LINES,
            StandbyLayoutMath.maxDashboardLines(1000, hasTitle = false),
        )
    }

    @Test fun featureCommandsRoundTripThroughRuntime() {
        val dashboard = EchoMuseRuntime.executeDeviceCommand(
            "display.dashboard",
            JSONObject().put("title", "今日").put("lines", "宿題\n鉄分サプリ"),
        )
        assertEquals("今日", dashboard.getString("title"))
        assertEquals(2, dashboard.getJSONArray("lines").length())

        val notice = EchoMuseRuntime.executeDeviceCommand(
            "display.notice",
            JSONObject().put("id", "test-notice").put("title", "通報").put("priority", 2)
                .put("ttl_minutes", 30),
        )
        assertEquals("test-notice", notice.getString("id"))
        val cleared = EchoMuseRuntime.executeDeviceCommand(
            "display.notice.clear",
            JSONObject().put("id", "test-notice"),
        )
        assertEquals(1, cleared.getInt("cleared"))

        val timer = EchoMuseRuntime.executeDeviceCommand(
            "timer.set",
            JSONObject().put("id", "test-timer").put("minutes", 5).put("label", "休憩"),
        )
        assertEquals("5:00", timer.getString("remaining"))
        val list = EchoMuseRuntime.executeDeviceCommand("timer.list", JSONObject())
        assertTrue(list.getJSONArray("timers").length() >= 1)
        val cancelled = EchoMuseRuntime.executeDeviceCommand(
            "timer.cancel",
            JSONObject().put("id", "test-timer"),
        )
        assertEquals(1, cancelled.getInt("cancelled"))

        // Clean up so other tests see an empty dashboard.
        EchoMuseRuntime.executeDeviceCommand("display.dashboard", JSONObject())
    }
}
