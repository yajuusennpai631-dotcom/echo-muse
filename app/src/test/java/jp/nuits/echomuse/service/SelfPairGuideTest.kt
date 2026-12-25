package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Same-phone pairing shortcut logic: which Muse app package to open and
 * whether the BLE pairing window needs starting. Credential minting itself
 * is server-side for the signed-in Muse app and cannot be tested here.
 */
class SelfPairGuideTest {

    @Test
    fun picksInstalledMuseAppPackage() {
        assertEquals(
            "com.facebook.aura",
            SelfPairGuide.pickMuseAppPackage(setOf("com.facebook.aura", "com.discord")),
        )
    }

    @Test
    fun returnsNullWhenMuseAppMissing() {
        assertNull(SelfPairGuide.pickMuseAppPackage(emptySet()))
        assertNull(SelfPairGuide.pickMuseAppPackage(setOf("com.discord")))
    }

    @Test
    fun candidatesAreUniqueAndNonBlank() {
        assertTrue(SelfPairGuide.MUSE_APP_PACKAGES.isNotEmpty())
        assertEquals(
            SelfPairGuide.MUSE_APP_PACKAGES.size,
            SelfPairGuide.MUSE_APP_PACKAGES.toSet().size,
        )
        assertTrue(SelfPairGuide.MUSE_APP_PACKAGES.all { it.isNotBlank() })
    }

    @Test
    fun startsWindowOnlyWhenClosed() {
        assertTrue(SelfPairGuide.shouldStartPairingWindow(pairingWindowOpen = false))
        assertFalse(SelfPairGuide.shouldStartPairingWindow(pairingWindowOpen = true))
    }
}
