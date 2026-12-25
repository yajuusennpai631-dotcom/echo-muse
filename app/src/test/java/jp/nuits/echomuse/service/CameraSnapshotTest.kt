package jp.nuits.echomuse.service

import android.hardware.camera2.CameraCharacteristics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraSnapshotTest {
    @Test fun prefersFrontCameraThenBack() {
        val back = CameraChoice("0", CameraCharacteristics.LENS_FACING_BACK)
        val front = CameraChoice("1", CameraCharacteristics.LENS_FACING_FRONT)
        val external = CameraChoice("2", CameraCharacteristics.LENS_FACING_EXTERNAL)
        assertEquals(front, CameraSnapshotMath.chooseCamera(listOf(back, external, front)))
        assertEquals(back, CameraSnapshotMath.chooseCamera(listOf(external, back)))
        assertEquals(external, CameraSnapshotMath.chooseCamera(listOf(external)))
        assertNull(CameraSnapshotMath.chooseCamera(emptyList()))
    }

    @Test fun choosesRequestedFacing() {
        val back = CameraChoice("0", CameraCharacteristics.LENS_FACING_BACK)
        val front = CameraChoice("1", CameraCharacteristics.LENS_FACING_FRONT)
        assertEquals(back, CameraSnapshotMath.chooseCamera(listOf(front, back), front = false))
        assertEquals(front, CameraSnapshotMath.chooseCamera(listOf(back, front), front = true))
        // Missing facing falls back to the other camera.
        assertEquals(front, CameraSnapshotMath.chooseCamera(listOf(front), front = false))
        // Back capture is higher resolution but still under the 2 MiB limit.
        assertTrue(CameraSnapshotMath.captureCap(front = false) > CameraSnapshotMath.captureCap(front = true))
        assertTrue(CameraSnapshotMath.outputTargetBytes(front = false) < 2 * 1024 * 1024)
    }

    @Test fun choosesLargestJpegSizeWithinCap() {
        val sizes = listOf(
            IntSize(4032, 3024),
            IntSize(1920, 1080),
            IntSize(1600, 1200),
            IntSize(1280, 720),
            IntSize(640, 480),
        )
        assertEquals(IntSize(1600, 1200), CameraSnapshotMath.chooseJpegSize(sizes))
        // All sizes exceed the cap: fall back to the smallest.
        assertEquals(
            IntSize(1920, 1080),
            CameraSnapshotMath.chooseJpegSize(listOf(IntSize(4032, 3024), IntSize(1920, 1080))),
        )
        assertNull(CameraSnapshotMath.chooseJpegSize(emptyList()))
    }

    @Test fun fitWithinScalesLongestSide() {
        assertEquals(IntSize(1280, 960), CameraSnapshotMath.fitWithin(1600, 1200, 1280))
        assertEquals(IntSize(720, 1280), CameraSnapshotMath.fitWithin(1080, 1920, 1280))
        assertEquals(IntSize(800, 600), CameraSnapshotMath.fitWithin(800, 600, 1280))
    }

    @Test fun uprightRotationFollowsFacing() {
        // Typical front sensor (270) in portrait: raw landscape pixels need a
        // 270-degree clockwise rotation. The first real photo was sideways
        // with the head at the right edge, which this rotation fixes.
        assertEquals(270, CameraSnapshotMath.uprightRotationDegrees(270, 0, front = true))
        assertEquals(0, CameraSnapshotMath.uprightRotationDegrees(270, 90, front = true))
        assertEquals(90, CameraSnapshotMath.uprightRotationDegrees(90, 0, front = false))
        assertEquals(0, CameraSnapshotMath.uprightRotationDegrees(90, 90, front = false))
        assertEquals(180, CameraSnapshotMath.uprightRotationDegrees(90, 270, front = false))
    }

    @Test fun centerMeteringRectIsCenterHalf() {
        assertEquals(IntRect(1000, 750, 3000, 2250), CameraSnapshotMath.centerMeteringRect(4000, 3000))
    }

    @Test fun exposureCompensationStepsClampToRange() {
        // 0.7 EV at 1/6 EV steps rounds to 4 steps.
        assertEquals(4, CameraSnapshotMath.exposureCompensationSteps(0.7, 1.0 / 6, -12, 12))
        assertEquals(2, CameraSnapshotMath.exposureCompensationSteps(0.7, 1.0 / 6, -2, 2))
        assertEquals(0, CameraSnapshotMath.exposureCompensationSteps(0.7, 0.0, -12, 12))
    }
}
