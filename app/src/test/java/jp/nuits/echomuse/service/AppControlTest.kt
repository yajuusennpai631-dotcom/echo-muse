package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppControlTest {

    @Test
    fun dangerousLabelsNeedConfirmation() {
        // Discord send button variants.
        assertTrue(AppControlGuard.isDangerousLabel("送信"))
        assertTrue(AppControlGuard.isDangerousLabel("Send message"))
        assertTrue(AppControlGuard.isDangerousLabel("メッセージを送信"))
        assertTrue(AppControlGuard.isDangerousLabel("購入する"))
        assertTrue(AppControlGuard.isDangerousLabel("Delete account"))
        assertTrue(AppControlGuard.isDangerousLabel("許可"))
        assertTrue(AppControlGuard.isDangerousLabel("Install"))
        assertTrue(AppControlGuard.isDangerousLabel("支払う"))
    }

    @Test
    fun ordinaryLabelsAreNotDangerous() {
        assertFalse(AppControlGuard.isDangerousLabel("general"))
        assertFalse(AppControlGuard.isDangerousLabel("雑談チャンネル"))
        assertFalse(AppControlGuard.isDangerousLabel("sender info"))
        assertFalse(AppControlGuard.isDangerousLabel("戻る"))
        assertFalse(AppControlGuard.isDangerousLabel(""))
        assertFalse(AppControlGuard.isDangerousLabel("設定"))
    }

    @Test
    fun bankingAndPaymentPackagesAreBlocked() {
        assertTrue(AppControlGuard.isBlockedPackage("jp.co.mufg.banking"))
        assertTrue(AppControlGuard.isBlockedPackage("jp.paypay.android.app"))
        assertTrue(AppControlGuard.isBlockedPackage("com.google.android.apps.walletnfcrel"))
        assertTrue(AppControlGuard.isBlockedPackage("jp.co.rakuten.bank"))
        assertFalse(AppControlGuard.isBlockedPackage("com.discord"))
        assertFalse(AppControlGuard.isBlockedPackage("jp.naver.line.android"))
        // Fail closed: unknown foreground package is refused.
        assertTrue(AppControlGuard.isBlockedPackage(null))
        assertTrue(AppControlGuard.isBlockedPackage(""))
    }

    private fun element(
        text: String = "",
        desc: String = "",
        clickable: Boolean = false,
        editable: Boolean = false,
        password: Boolean = false,
    ) = RawElement(
        text = text,
        description = desc,
        className = "android.widget.TextView",
        viewId = "com.discord:id/channel_name",
        clickable = clickable,
        editable = editable,
        scrollable = false,
        password = password,
        bounds = listOf(0, 0, 100, 50),
    )

    @Test
    fun passwordElementsAreMasked() {
        val (items, _) = ElementSummary.summarize(
            listOf(element(text = "hunter2secret", desc = "パスワード", editable = true, password = true)),
        )
        assertEquals(1, items.size)
        assertEquals(ElementSummary.MASK, items[0].getString("text"))
        assertEquals(ElementSummary.MASK, items[0].getString("desc"))
        assertTrue(items[0].getBoolean("password"))
        assertFalse(items[0].toString().contains("hunter2secret"))
    }

    @Test
    fun discordLikeElementsAreKept() {
        val (items, truncated) = ElementSummary.summarize(
            listOf(
                element(text = "general", clickable = true),
                element(desc = "メッセージを入力", editable = true),
                element(desc = "Send message", clickable = true),
                element(), // not interesting: dropped
            ),
        )
        assertEquals(3, items.size)
        assertFalse(truncated)
        assertEquals("general", items[0].getString("text"))
        assertTrue(items[1].getBoolean("editable"))
        assertEquals("Send message", items[2].getString("desc"))
        assertEquals("channel_name", items[0].getString("view_id"))
    }

    @Test
    fun summaryIsCapped() {
        val many = (1..200).map { element(text = "channel-$it", clickable = true) }
        val (items, truncated) = ElementSummary.summarize(many)
        assertTrue(items.size <= ElementSummary.MAX_ITEMS)
        assertTrue(truncated)

        val long = (1..200).map { element(text = "x".repeat(500), clickable = true) }
        val (items2, truncated2) = ElementSummary.summarize(long)
        assertTrue(truncated2)
        assertTrue(items2.all { it.getString("text").length <= ElementSummary.MAX_TEXT_CHARS })
    }
}
