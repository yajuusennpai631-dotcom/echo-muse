package jp.nuits.echomuse.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CallAudioTest {
    @Test fun prefersNative48kTrack() {
        assertEquals(48_000, CallAudio.deviceRateForNative(48_000))
        assertEquals(24_000, CallAudio.deviceRateForNative(44_100))
        assertEquals(24_000, CallAudio.deviceRateForNative(null))
    }

    @Test fun attenuatesPcm16Samples() {
        fun pcm(vararg samples: Int): ByteArray {
            val bb = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEach { bb.putShort(it.toShort()) }
            return bb.array()
        }
        // 32767 * 0.85 = 27852 (rounded); -32768 * 0.85 = -27853 (rounded).
        assertArrayEquals(
            pcm(27852, -27853, 0, 850),
            CallAudio.attenuatePcm16(pcm(32767, -32768, 0, 1000)),
        )
        assertArrayEquals(pcm(1000), CallAudio.attenuatePcm16(pcm(1000), gain = 1.0))
    }
}
