package jp.nuits.echomuse.service

/**
 * Same-phone pairing guidance.
 *
 * Investigation (SDK v0.2.0, core AAR): BLE provisioning is the only path that
 * delivers the device credential pair. `provision_v2` must carry
 * `access_token` / `refresh_token` with `token_type: "device"`, minted by the
 * server for the signed-in Muse app; the SDK token (`mgst_...`) is only sent
 * inside the encrypted `pairing_confirmed` status so the server can bind it to
 * the device, and is never a Bearer credential. `LinkSession` needs a VM
 * target from `fetch_vms`, which requires that device access token. There is
 * no local or SDK-token-only way to mint the pair, so pairing cannot complete
 * inside this app alone.
 *
 * What can be done on the same phone is to shorten the attempt: open the
 * 10-minute BLE pairing window (it keeps running in the resident service
 * while this activity is in the background) and jump straight into the Muse
 * app's Add Device flow. Note that a phone normally cannot receive its own
 * BLE advertisements, so the Muse app on the same phone usually will not see
 * this device; another phone/tablet running the Muse app is the reliable
 * path. The UI text says so instead of promising self-pairing.
 */
internal object SelfPairGuide {
    /** Muse app ("Muse from Meta") package candidates, in preference order. */
    val MUSE_APP_PACKAGES: List<String> = listOf("com.facebook.aura")

    /** First candidate that is installed, or null when none is. */
    fun pickMuseAppPackage(installed: Set<String>): String? =
        MUSE_APP_PACKAGES.firstOrNull { it in installed }

    /** Start the pairing window only when it is not already open. */
    fun shouldStartPairingWindow(pairingWindowOpen: Boolean): Boolean = !pairingWindowOpen
}
