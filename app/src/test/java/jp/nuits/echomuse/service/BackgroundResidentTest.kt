package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundResidentTest {

    @Test
    fun wakeLockHeldOnlyForPairedStandbyListening() {
        assertTrue(
            BackgroundMath.shouldHoldWakeLock(
                keepAwakeEnabled = true,
                isPaired = true,
                wakeWordEnabled = true,
                inCall = false,
            )
        )
        // Setting off releases it.
        assertFalse(
            BackgroundMath.shouldHoldWakeLock(
                keepAwakeEnabled = false,
                isPaired = true,
                wakeWordEnabled = true,
                inCall = false,
            )
        )
        // Unpaired or wake word off: nothing to listen for.
        assertFalse(
            BackgroundMath.shouldHoldWakeLock(
                keepAwakeEnabled = true,
                isPaired = false,
                wakeWordEnabled = true,
                inCall = false,
            )
        )
        assertFalse(
            BackgroundMath.shouldHoldWakeLock(
                keepAwakeEnabled = true,
                isPaired = true,
                wakeWordEnabled = false,
                inCall = false,
            )
        )
        // A call holds its own wake lock; the standby one must not stack.
        assertFalse(
            BackgroundMath.shouldHoldWakeLock(
                keepAwakeEnabled = true,
                isPaired = true,
                wakeWordEnabled = true,
                inCall = true,
            )
        )
    }

    @Test
    fun residentStatusPrefersCallThenListening() {
        assertEquals(
            BackgroundMath.ResidentStatus.IN_CALL,
            BackgroundMath.residentStatus(inCall = true, wakeListeningActive = true),
        )
        assertEquals(
            BackgroundMath.ResidentStatus.LISTENING,
            BackgroundMath.residentStatus(inCall = false, wakeListeningActive = true),
        )
        assertEquals(
            BackgroundMath.ResidentStatus.STANDBY,
            BackgroundMath.residentStatus(inCall = false, wakeListeningActive = false),
        )
    }

    @Test
    fun taskRemovedRestartIsPromptButNotImmediate() {
        assertTrue(BackgroundMath.TASK_REMOVED_RESTART_DELAY_MS in 1_000L..30_000L)
    }
}
