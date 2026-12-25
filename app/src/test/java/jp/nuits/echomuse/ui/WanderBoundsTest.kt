package jp.nuits.echomuse.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class WanderBoundsTest {
    @Test
    fun targetsStayInsideStage() {
        val random = Random(42)
        repeat(2_000) {
            val (x, y) = WanderBounds.target(maxDx = 120f, minDy = -12f, maxDy = 160f, night = false, random = random)
            assertTrue(x in -120f..120f)
            assertTrue(y in -12f..160f)
        }
    }

    @Test
    fun nightTargetsStayCloserToCenter() {
        val random = Random(7)
        repeat(2_000) {
            val (x, y) = WanderBounds.target(maxDx = 120f, minDy = -12f, maxDy = 160f, night = true, random = random)
            assertTrue(x in -54f..54f)
            assertTrue(y in -12f..160f)
        }
    }

    @Test
    fun clampsHoldOnTinyScreens() {
        assertTrue(WanderBounds.clampX(500f, 0f) == 0f)
        assertTrue(WanderBounds.clampY(-500f, 0f, 0f) == 0f)
        val (x, y) = WanderBounds.target(maxDx = 0f, minDy = 0f, maxDy = 0f, night = false, random = Random(1))
        assertTrue(x == 0f && y == 0f)
    }

    @Test
    fun backgroundModeFallsBackToAuto() {
        assertTrue(BackgroundMode.fromName(null) == BackgroundMode.AUTO)
        assertTrue(BackgroundMode.fromName("bogus") == BackgroundMode.AUTO)
        assertTrue(BackgroundMode.fromName("ROOM") == BackgroundMode.ROOM)
    }
}
