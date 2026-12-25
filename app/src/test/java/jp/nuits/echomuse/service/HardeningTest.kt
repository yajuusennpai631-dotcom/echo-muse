package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HardeningTest {

    @Test
    fun faceAndMotionNeverShareTheCamera() {
        // Regression: both watchers opening the front camera made the
        // second fail and the per-second tick retry forever.
        assertEquals(
            CameraWatchOwner.MOTION,
            CameraWatchArbiter.resolve(faceEnabled = true, motionEnabled = true, CameraWatchOwner.MOTION),
        )
        assertEquals(
            CameraWatchOwner.FACE,
            CameraWatchArbiter.resolve(faceEnabled = true, motionEnabled = true, CameraWatchOwner.FACE),
        )
        // Legacy prefs with both on and no recorded order: motion wins.
        assertEquals(
            CameraWatchOwner.MOTION,
            CameraWatchArbiter.resolve(faceEnabled = true, motionEnabled = true, CameraWatchOwner.NONE),
        )
        assertEquals(
            CameraWatchOwner.FACE,
            CameraWatchArbiter.resolve(faceEnabled = true, motionEnabled = false, CameraWatchOwner.MOTION),
        )
        assertEquals(
            CameraWatchOwner.NONE,
            CameraWatchArbiter.resolve(faceEnabled = false, motionEnabled = false, CameraWatchOwner.FACE),
        )
    }

    @Test
    fun crashLogFormatCarriesThreadAndCause() {
        val text = CrashLog.format(0L, "main", IllegalStateException("boom"))
        assertTrue(text.contains("thread=main"))
        assertTrue(text.contains("IllegalStateException"))
        assertTrue(text.contains("boom"))
    }
}
