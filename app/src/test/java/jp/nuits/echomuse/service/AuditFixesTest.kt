package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditFixesTest {

    // 3: dangerous-label normalization and vocabulary
    @Test fun dangerousLabelsSurviveEvasion() {
        assertTrue(AppControlGuard.isDangerousLabel("送 信"))
        assertTrue(AppControlGuard.isDangerousLabel("ＳＥＮＤ"))
        assertTrue(AppControlGuard.isDangerousLabel("sen\u200Bd"))
        assertTrue(AppControlGuard.isDangerousLabel("投稿する"))
        assertTrue(AppControlGuard.isDangerousLabel("承認"))
        assertTrue(AppControlGuard.isDangerousLabel("決定"))
        assertTrue(AppControlGuard.isDangerousLabel("登録する"))
        assertTrue(AppControlGuard.isDangerousLabel("課金"))
        assertTrue(AppControlGuard.isDangerousLabel("申し込む"))
        assertTrue(AppControlGuard.isDangerousLabel("Post"))
        assertTrue(AppControlGuard.isDangerousLabel("Submitting…"))
        assertTrue(AppControlGuard.isDangerousLabel("Approved"))
        assertTrue(AppControlGuard.isDangerousLabel("btn_submit"))
        assertTrue(AppControlGuard.isDangerousLabel("send_message"))
        assertTrue(AppControlGuard.isDangerousLabel("Unsubscribe"))
        assertTrue(AppControlGuard.isDangerousLabel("Reauthorize"))
        assertTrue(AppControlGuard.isDangerousLabel("Cancel subscription"))
        assertTrue(AppControlGuard.isDangerousLabel("Agree and continue"))
        assertFalse(AppControlGuard.isDangerousLabel("sender info"))
        assertFalse(AppControlGuard.isDangerousLabel("general"))
        assertFalse(AppControlGuard.isDangerousLabel("設定"))
    }

    @Test fun sensitiveFieldsDetected() {
        assertTrue(AppControlGuard.isSensitiveField("com.app:id/otp_code", ""))
        assertTrue(AppControlGuard.isSensitiveField("com.app:id/card_number", ""))
        assertTrue(AppControlGuard.isSensitiveField("com.app:id/et_cvv", ""))
        assertTrue(AppControlGuard.isSensitiveField("com.app:id/password_field", ""))
        assertTrue(AppControlGuard.isSensitiveField("", "認証コードを入力"))
        assertFalse(AppControlGuard.isSensitiveField("com.app:id/message_input", "メッセージ"))
        assertFalse(AppControlGuard.isSensitiveField("com.app:id/cardinal_direction", ""))
    }

    @Test fun elementSummaryMasksCodesAndSensitive() {
        val (items, _) = ElementSummary.summarize(
            listOf(
                RawElement(
                    text = "コードは123456です", description = "", className = "TextView",
                    viewId = "id/label", clickable = false, editable = false,
                    scrollable = false, password = false, bounds = listOf(0, 0, 10, 10),
                ),
                RawElement(
                    text = "4111111111111111", description = "カード番号", className = "EditText",
                    viewId = "id/card_number", clickable = true, editable = true,
                    scrollable = false, password = false, bounds = listOf(0, 0, 10, 10),
                    sensitive = true,
                ),
            ),
        )
        assertFalse(items[0].getString("text").contains("123456"))
        assertEquals(ElementSummary.MASK, items[1].getString("text"))
        assertTrue(items[1].getBoolean("password"))
    }

    // 7: auth-code exclusion evasions
    @Test fun authCodeEvasionsAreDropped() {
        assertTrue(NotificationFilter.looksLikeAuthCode("認証", "コードは１２３４５６です"))
        assertTrue(NotificationFilter.looksLikeAuthCode("確認番号", "123 456"))
        assertTrue(NotificationFilter.looksLikeAuthCode("PIN", "12-34-56"))
        assertTrue(NotificationFilter.looksLikeAuthCode("login code", "9876"))
        assertTrue(NotificationFilter.looksLikeAuthCode("one-time password", "445566"))
        assertTrue(NotificationFilter.looksLikeAuthCode("", "123 456"))
        assertTrue(NotificationFilter.looksLikeAuthCode("パスコード", "１２３４"))
        assertFalse(NotificationFilter.looksLikeAuthCode("LINE", "明日10時に集合だよ"))
        assertFalse(NotificationFilter.looksLikeAuthCode("Calendar", "2026-12-25 の予定"))
    }

    @Test fun maskingCoversSeparatedAndKeywordNear() {
        assertFalse(NotificationFilter.maskDigits("番号 123 456 です").contains("123"))
        assertFalse(NotificationFilter.maskDigits("確認コード 1234").contains("1234"))
        assertFalse(NotificationFilter.maskDigits("電話 090-1234-5678").contains("090"))
        assertEquals("2026-12-25", NotificationFilter.maskDigits("2026-12-25"))
        // Masking happens before truncation in sanitize.
        val (_, text) = NotificationFilter.sanitize("", "x".repeat(230) + " 123456")
        assertFalse(text.contains("123456"))
    }

    // 8: notification dedupe + rate limit + TTS gate
    @Test fun inboxDedupeSuppressesListener() {
        NotificationInbox.clear()
        var calls = 0
        NotificationInbox.listener = { calls++ }
        val entry = InboxNotification("com.discord", "Discord", "hi", "hello", 1L)
        assertTrue(NotificationInbox.add(entry))
        assertFalse(NotificationInbox.add(entry.copy(postedAtMs = 2L)))
        assertEquals(1, calls)
        NotificationInbox.removePackage("com.discord")
        assertTrue(NotificationInbox.list().isEmpty())
        NotificationInbox.listener = null
        NotificationInbox.clear()
    }

    @Test fun forwardRateLimiterCaps() {
        val limiter = ForwardRateLimiter(maxPerWindow = 3, windowMs = 60_000L)
        assertTrue(limiter.tryAcquire(0L))
        assertTrue(limiter.tryAcquire(1_000L))
        assertTrue(limiter.tryAcquire(2_000L))
        assertFalse(limiter.tryAcquire(3_000L))
        assertTrue(limiter.tryAcquire(61_000L))
    }

    @Test fun ttsGateCooldownDuplicateQueue() {
        val gate = TtsGate(cooldownMs = 4_000L, maxQueue = 2)
        assertTrue(gate.tryAccept("a", 0L, engineBusy = false))
        assertFalse(gate.tryAccept("b", 1_000L, engineBusy = false)) // cooldown
        assertFalse(gate.tryAccept("a", 10_000L, engineBusy = false)) // duplicate
        assertTrue(gate.tryAccept("b", 10_000L, engineBusy = true))
        assertTrue(gate.tryAccept("c", 10_000L, engineBusy = true))
        assertFalse(gate.tryAccept("d", 10_000L, engineBusy = true)) // queue full
    }

    // 9/17: generation + backoff + wifi debounce
    @Test fun generationGuardInvalidatesOld() {
        val guard = GenerationGuard()
        val first = guard.next()
        assertTrue(guard.isCurrent(first))
        guard.next()
        assertFalse(guard.isCurrent(first))
    }

    @Test fun featureBackoffDoublesAndResets() {
        val backoff = FeatureBackoff(baseMs = 1_000L, maxMs = 10_000L)
        assertTrue(backoff.shouldRun("a", 0L))
        assertEquals(1_000L, backoff.onFailure("a", 0L))
        assertFalse(backoff.shouldRun("a", 500L))
        assertTrue(backoff.shouldRun("b", 500L)) // independent
        assertEquals(2_000L, backoff.onFailure("a", 1_000L))
        backoff.onSuccess("a")
        assertTrue(backoff.shouldRun("a", 1_500L))
    }

    @Test fun wifiDebounceNeedsStableSamples() {
        val debounce = WifiDebounce(requiredSamples = 3)
        assertNull(debounce.sample(true))
        assertNull(debounce.sample(false))
        assertNull(debounce.sample(true)) // blip absorbed
        assertNull(debounce.sample(false))
        assertNull(debounce.sample(false))
        assertEquals(false, debounce.sample(false))
        assertNull(debounce.sample(true))
        assertNull(debounce.sample(true))
        assertEquals(true, debounce.sample(true))
    }

    // 13: timer math
    @Test fun timerOverflowAndUniqueIds() {
        assertNull(TimerMath.totalTimerSeconds(Long.MAX_VALUE / 2, 0L))
        assertNull(TimerMath.totalTimerSeconds(-1L, 30L))
        assertNull(TimerMath.totalTimerSeconds(0L, 0L))
        assertEquals(90L, TimerMath.totalTimerSeconds(1L, 30L))
        val id = TimerMath.uniqueId("timer", 100L, setOf("timer-100", "timer-100-2"))
        assertEquals("timer-100-3", id)
    }

    @Test fun timerRestoreClassification() {
        val now = 1_000_000_000L
        fun entry(at: Long) = TimerEntry("t$at", "", TimerKind.TIMER, at)
        assertEquals(
            TimerMath.RestoreAction.KEEP,
            TimerMath.restoreAction(entry(now + 60_000L), now),
        )
        assertEquals(
            TimerMath.RestoreAction.RING,
            TimerMath.restoreAction(entry(now - 60_000L), now),
        )
        assertEquals(
            TimerMath.RestoreAction.NOTIFY_ONLY,
            TimerMath.restoreAction(entry(now - 3_600_000L), now),
        )
    }

    @Test fun timerAndNoticeCapsReportDrops() {
        val now = 1_000L
        var timers = emptyList<TimerEntry>()
        repeat(TimerEntry.MAX_TIMERS) { i ->
            timers = TimerMath.upsertWithResult(
                timers, TimerEntry("t$i", "", TimerKind.TIMER, now + i * 1000L),
            ).timers
        }
        val late = TimerMath.upsertWithResult(
            timers, TimerEntry("late", "", TimerKind.TIMER, now + 999_000L),
        )
        assertFalse(late.kept)
        assertEquals(1, late.droppedCount)

        var notices = emptyList<NoticeState>()
        repeat(NoticeState.MAX_NOTICES) { i ->
            notices = NoticeMath.upsertWithResult(
                notices,
                NoticeState.sanitize("n$i", "low$i", "", 0, 60, now),
                now,
            ).notices
        }
        val high = NoticeMath.upsertWithResult(
            notices,
            NoticeState.sanitize("urgent", "urgent", "", 2, 60, now),
            now,
        )
        assertTrue(high.kept)
        assertTrue(high.notices.any { it.id == "urgent" })
        val lowDropped = NoticeMath.upsertWithResult(
            high.notices,
            NoticeState.sanitize("another-low", "low", "", 0, 60, now),
            now,
        )
        assertFalse(lowDropped.kept)
    }

    // 4: nonce single use
    @Test fun internalNonceIsSingleUse() {
        val nonce = ScreenCapture.mintNonce()
        assertTrue(ScreenCapture.consumeNonce(nonce))
        assertFalse(ScreenCapture.consumeNonce(nonce))
        assertFalse(ScreenCapture.consumeNonce("deadbeef"))
        assertFalse(ScreenCapture.consumeNonce(null))
        assertFalse(ScreenCapture.hasConsent())
    }

    // 19: QR sensitivity
    @Test fun qrSensitivePayloadsMasked() {
        assertTrue(QrSensitivity.isSensitive("WIFI:T:WPA;S:home;P:secret;;"))
        assertTrue(QrSensitivity.isSensitive("otpauth://totp/x?secret=ABC"))
        assertFalse(QrSensitivity.isSensitive("https://example.com"))
        assertFalse(QrSensitivity.masked("WIFI:T:WPA;S:home;P:secret;;").contains("secret"))
    }

    // 16: wake lock conditions
    @Test fun wakeLockNeedsMicAndListening() {
        assertFalse(
            BackgroundMath.shouldHoldWakeLock(
                keepAwakeEnabled = true, isPaired = true, wakeWordEnabled = true,
                inCall = false, hasMicPermission = false, wakeListeningActive = true,
            ),
        )
        assertFalse(
            BackgroundMath.shouldHoldWakeLock(
                keepAwakeEnabled = true, isPaired = true, wakeWordEnabled = true,
                inCall = false, hasMicPermission = true, wakeListeningActive = false,
            ),
        )
        assertTrue(
            BackgroundMath.shouldHoldWakeLock(
                keepAwakeEnabled = true, isPaired = true, wakeWordEnabled = true,
                inCall = false, hasMicPermission = true, wakeListeningActive = true,
            ),
        )
    }

    // 20: standby layout
    @Test fun standbyLayoutHeightsAndEllipsis() {
        assertTrue(
            StandbyLayoutMath.noticeCardHeightDp(hasBody = true) >
                StandbyLayoutMath.noticeCardHeightDp(hasBody = false),
        )
        assertEquals(
            listOf("a", "…"),
            StandbyLayoutMath.dashboardDisplayLines(listOf("a", "b", "c"), 2),
        )
        assertEquals(
            listOf("a", "b"),
            StandbyLayoutMath.dashboardDisplayLines(listOf("a", "b"), 6),
        )
        assertTrue(StandbyLayoutMath.dashboardDisplayLines(listOf("a"), 0).isEmpty())
    }
}
