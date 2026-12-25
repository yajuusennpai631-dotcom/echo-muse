package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtraFeaturesTest {

    @Test
    fun authCodeNotificationsAreDropped() {
        assertTrue(NotificationFilter.looksLikeAuthCode("認証コード", "あなたの認証コードは 123456 です"))
        assertTrue(NotificationFilter.looksLikeAuthCode("Security", "Your verification code is 987654"))
        assertTrue(NotificationFilter.looksLikeAuthCode("", "123456"))
        assertFalse(NotificationFilter.looksLikeAuthCode("LINE", "明日10時に集合だよ"))
        assertFalse(NotificationFilter.looksLikeAuthCode("Gmail", "会議の資料を送りました"))
    }

    @Test
    fun longDigitRunsAreMasked() {
        val (title, text) = NotificationFilter.sanitize("電話", "09012345678 から着信")
        assertEquals("電話", title)
        assertFalse(text.contains("09012345678"))
        assertTrue(text.contains("•••"))
    }

    @Test
    fun powerAndWifiEvents() {
        assertEquals(
            listOf(PowerWifiMath.Event.CHARGE_COMPLETE),
            PowerWifiMath.detect(99, 100, true, true, true, true),
        )
        assertEquals(
            listOf(PowerWifiMath.Event.BATTERY_LOW),
            PowerWifiMath.detect(21, 20, false, false, true, true),
        )
        // Already low: no repeat event.
        assertTrue(PowerWifiMath.detect(20, 19, false, false, true, true).isEmpty())
        assertEquals(
            listOf(PowerWifiMath.Event.WIFI_LOST),
            PowerWifiMath.detect(50, 50, false, false, true, false),
        )
        assertEquals(
            listOf(PowerWifiMath.Event.WIFI_BACK),
            PowerWifiMath.detect(50, 50, false, false, false, true),
        )
        // First sample never reports Wi-Fi.
        assertTrue(PowerWifiMath.detect(50, 50, false, false, null, false).isEmpty())
    }

    @Test
    fun motionIgnoresGlobalLightChange() {
        val prev = IntArray(100) { 100 }
        val brighter = IntArray(100) { 160 }
        assertEquals(0f, MotionMath.changedFraction(prev, brighter), 0.001f)
        val moved = IntArray(100) { if (it < 30) 200 else 100 }
        assertTrue(MotionMath.changedFraction(prev, moved) > 0.2f)
        assertTrue(MotionMath.thresholdFor(1) > MotionMath.thresholdFor(3))
    }

    @Test
    fun extraCommandsRegistered() {
        assertTrue("torch.set" in ExtraCommands.descriptions)
        assertTrue("notifications.list" in ExtraCommands.descriptions)
        assertTrue("usb.list" in ExtraCommands.descriptions)
        assertEquals(6, NotificationFilter.WHITELIST_APPS.size)
    }
}
