package jp.nuits.echomuse.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.Parameter
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * App control through an AccessibilityService, strictly on request.
 *
 * Guardrails (mk's rules):
 * - Nothing happens without an explicit device command. The service itself
 *   never watches or collects screen content; element lists are built only
 *   when `ui.elements` is called.
 * - While a command runs, an on-screen "ごまが操作中" overlay is shown.
 * - Password fields are masked in element lists and refused for input.
 * - Buttons whose label looks irreversible (send / buy / delete / pay /
 *   allow / install ...) need confirm=true in the command, otherwise the
 *   tap is refused. The caller is expected to confirm the exact text with
 *   mk before retrying with confirm=true.
 * - Banking / payment apps are blocklisted and refused entirely.
 * - Every action is logged on-device (time, command, target app, short
 *   label; never full screen text or typed content).
 */

// ---------------------------------------------------------------------------
// Pure guardrail logic (unit-tested)
// ---------------------------------------------------------------------------

internal object AppControlGuard {
    /** Labels that must not be tapped without confirm=true. */
    private val dangerousWords = listOf(
        // Japanese
        "送信", "送る", "購入", "買う", "注文", "決済", "支払", "削除", "消去",
        "許可", "インストール", "アンインストール", "退会", "解約", "振込",
        "送金", "出金", "入金", "確定", "申し込", "申込", "契約", "同意",
        "全て削除", "すべて削除", "アカウントを削除",
        "投稿", "承認", "決定", "登録", "課金", "承諾", "キャンセルする",
        "予約する", "入会", "開始する", "実行する", "適用する", "保存して送信",
        // English (base forms; inflections are generated below)
        "send", "buy", "purchase", "order", "checkout", "pay", "delete",
        "remove", "allow", "install", "uninstall", "transfer", "withdraw",
        "confirm payment", "place order", "subscribe", "sign up and pay",
        "post", "submit", "approve", "accept", "agree", "authorize",
        "authorise", "cancel", "confirm", "register", "apply", "book",
        "charge", "enroll", "activate", "grant", "permit", "consent",
        "sign up", "check out", "pay now", "buy now",
    )

    /**
     * NFKC-normalize (full-width -> half-width, compatibility forms), drop
     * zero-width / format characters and all whitespace, and lowercase.
     * "送 信", "ＳＥＮＤ" and "sen\u200Bd" must not slip past the guard.
     */
    fun normalizeLabel(label: String): String =
        Normalizer.normalize(label, Normalizer.Form.NFKC)
            .filterNot { ch ->
                ch.isWhitespace() || ch == '\u200B' || ch == '\u200C' ||
                    ch == '\u200D' || ch == '\uFEFF' || ch == '\u00AD' ||
                    ch.category == CharCategory.FORMAT
            }
            .lowercase()

    /** English inflections of a base word: -s/-es/-ed/-d/-ing, un-/re-. */
    private fun englishForms(word: String): List<String> {
        if (word.contains(' ') || word.contains('-')) return listOf(word.replace(" ", ""))
        val forms = mutableSetOf(word)
        forms += word + "s"
        forms += word + "es"
        forms += word + "d"
        forms += word + "ed"
        forms += word + "ing"
        if (word.endsWith("e")) {
            forms += word.dropLast(1) + "ing"
            forms += word.dropLast(1) + "ed"
        }
        if (word.endsWith("y")) {
            forms += word.dropLast(1) + "ies"
            forms += word.dropLast(1) + "ied"
        }
        // Doubled final consonant: submit -> submitting/submitted.
        if (word.length >= 3 && word.last() !in "aeiouwxy" &&
            word[word.length - 2] in "aeiou" && word[word.length - 3] !in "aeiou"
        ) {
            forms += word + word.last() + "ing"
            forms += word + word.last() + "ed"
        }
        val prefixed = forms.flatMap { listOf("un$it", "re$it") }
        return (forms + prefixed).toList()
    }

    private val normalizedDangerous: List<String> by lazy {
        dangerousWords.flatMap { word ->
            if (word.all { it.code < 128 }) englishForms(word)
            else listOf(normalizeLabel(word))
        }.distinct()
    }

    fun isDangerousLabel(label: String): Boolean {
        val normalized = normalizeLabel(label)
        if (normalized.isEmpty()) return false
        return normalizedDangerous.any { word ->
            if (word.all { it.code < 128 }) {
                // Whole-word-ish match for ASCII so "sender" is not "send",
                // but "sendmessage" / "send_message" / "btn_send" still hit:
                // a boundary is a non-letter or the edge of the string, and
                // known suffix glue (message/now/button/btn) also counts.
                Regex(
                    "(^|[^a-z]|please)" + Regex.escape(word) +
                        "([^a-z]|$|message|now|button|btn|all|account|payment|order" +
                        "|subscription|membership|plan|this|please|here|today|and|to|continue)",
                ).containsMatchIn(normalized)
            } else {
                word in normalized
            }
        }
    }

    /** True for any of [labels] (element + ancestors + subtree + view ids). */
    fun anyDangerous(labels: Iterable<String>): Boolean =
        labels.any { isDangerousLabel(it) }

    private val sensitiveFieldHints = listOf(
        "otp", "one_time", "onetime", "passcode", "password", "passwd",
        "card", "card_number", "cardnumber", "credit_card", "creditcard",
        "cvv", "cvc", "pin_code", "pincode", "security_code", "otp_code",
        "認証コード", "確認コード", "確認番号", "パスコード", "パスワード",
        "カード番号", "暗証番号",
    )

    /**
     * Input fields whose id/hint/label suggest a secret (otp/card/cvv/
     * password...) are treated like password fields: masked in element
     * lists and refused for ui.input, even when isPassword is false.
     */
    fun isSensitiveField(viewId: String, hintOrLabel: String): Boolean {
        val haystack = normalizeLabel(viewId + " " + hintOrLabel)
        if (haystack.isEmpty()) return false
        return sensitiveFieldHints.any { hint ->
            val normalizedHint = normalizeLabel(hint)
            if (normalizedHint.all { it.code < 128 }) {
                // Token-ish match so "cardinal" is not "card".
                Regex("(^|[^a-z])" + Regex.escape(normalizedHint) + "([^a-z]|$)")
                    .containsMatchIn(haystack) ||
                    (normalizedHint.length <= 4 &&
                        (haystack.startsWith(normalizedHint) || haystack.endsWith(normalizedHint))) ||
                    normalizedHint in haystack.replace("_", "").replace("-", "")
                        .takeIf { normalizedHint.length >= 6 }.orEmpty()
            } else {
                normalizedHint in haystack
            }
        }
    }

    /** Package fragments for banking / payment / wallet apps. */
    private val blockedFragments = listOf(
        "bank", "paypay", "rakutenpay", "linepay", "aupay", "merpay",
        "dpayment", "wallet", "mufg", "smbc", "mizuho", "japanpost",
        "yucho", "saison", "orico", "jcb", "visa", "mastercard",
        "amex", "paypal", "coincheck", "bitflyer", "binance",
    )

    fun isBlockedPackage(packageName: String?): Boolean {
        val pkg = packageName?.lowercase().orEmpty()
        // Fail closed: an unknown foreground package is never operated on.
        if (pkg.isEmpty()) return true
        return blockedFragments.any { it in pkg }
    }

    const val BLOCKED_DESCRIPTION =
        "銀行・決済・ウォレット系アプリ（パッケージ名に bank / paypay / wallet 等を含むもの）"
}

internal data class RawElement(
    val text: String,
    val description: String,
    val className: String,
    val viewId: String,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val password: Boolean,
    val bounds: List<Int>,
    /** otp/card/cvv/password-like id or hint, even if not a password field. */
    val sensitive: Boolean = false,
)

internal object ElementSummary {
    const val MAX_ITEMS = 80
    const val MAX_TEXT_CHARS = 80
    const val MAX_TOTAL_CHARS = 6000
    const val MASK = "•••"

    fun isInteresting(e: RawElement): Boolean =
        e.text.isNotBlank() || e.description.isNotBlank() ||
            e.clickable || e.editable || e.scrollable

    /**
     * Cap the element list for the command result. Password elements never
     * carry their text or description. Returns (items, truncated).
     */
    fun summarize(
        elements: List<RawElement>,
        maxItems: Int = MAX_ITEMS,
        maxTotalChars: Int = MAX_TOTAL_CHARS,
    ): Pair<List<JSONObject>, Boolean> {
        val out = mutableListOf<JSONObject>()
        var chars = 0
        var truncated = false
        for (e in elements) {
            if (!isInteresting(e)) continue
            if (out.size >= maxItems) {
                truncated = true
                break
            }
            // Mask before truncating so a code split by the cut cannot leak,
            // and apply the same auth-code / long-digit masking as
            // notifications to every element label.
            val masked = e.password || e.sensitive
            val text = if (masked) MASK else NotificationFilter.maskDigits(e.text.trim()).take(MAX_TEXT_CHARS)
            val desc = if (masked) MASK else NotificationFilter.maskDigits(e.description.trim()).take(MAX_TEXT_CHARS)
            val cost = text.length + desc.length + e.className.length + e.viewId.length + 40
            if (chars + cost > maxTotalChars && out.isNotEmpty()) {
                truncated = true
                break
            }
            chars += cost
            val b = e.bounds
            out += JSONObject()
                .put("i", out.size)
                .put("text", text)
                .put("desc", desc)
                .put("class", e.className.substringAfterLast('.'))
                .put("view_id", e.viewId.substringAfterLast('/'))
                .put("clickable", e.clickable)
                .put("editable", e.editable)
                .put("scrollable", e.scrollable)
                .put("password", e.password || e.sensitive)
                .put("bounds", JSONArray(b))
                .put(
                    "center",
                    JSONArray(
                        listOf(
                            if (b.size == 4) (b[0] + b[2]) / 2 else 0,
                            if (b.size == 4) (b[1] + b[3]) / 2 else 0,
                        ),
                    ),
                )
        }
        return out to truncated
    }
}

// ---------------------------------------------------------------------------
// Operation log (on-device only)
// ---------------------------------------------------------------------------

internal object AppControlLog {
    private const val PREFS = "app_control_log"
    private const val KEY = "entries"
    const val MAX_ENTRIES = 50

    fun append(context: Context, command: String, packageName: String, detail: String) {
        try {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val array = JSONArray(prefs.getString(KEY, "[]") ?: "[]")
            val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.JAPAN).format(Date())
            array.put(
                JSONObject()
                    .put("at", stamp)
                    .put("command", command)
                    .put("package", packageName)
                    .put("detail", detail.take(60)),
            )
            while (array.length() > MAX_ENTRIES) array.remove(0)
            prefs.edit().putString(KEY, array.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun recent(context: Context, limit: Int = 5): List<JSONObject> = try {
        val array = JSONArray(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY, "[]") ?: "[]",
        )
        val out = mutableListOf<JSONObject>()
        for (i in maxOf(0, array.length() - limit) until array.length()) {
            out += array.getJSONObject(i)
        }
        out
    } catch (_: Exception) {
        emptyList()
    }
}

// ---------------------------------------------------------------------------
// The accessibility service itself: passive until a command arrives
// ---------------------------------------------------------------------------

internal class GomaAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Deliberately passive: no watching, no collecting screen content.
        // Actions happen only when a ui.* device command arrives.
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: GomaAccessibilityService? = null
            private set

        fun isEnabledInSettings(context: Context): Boolean {
            if (instance != null) return true
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ).orEmpty()
                val component = ComponentName(context, GomaAccessibilityService::class.java)
                enabled.split(':').any {
                    ComponentName.unflattenFromString(it) == component
                }
            } catch (_: Exception) {
                false
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Commands
// ---------------------------------------------------------------------------

internal object AppControlCommands {
    val descriptions: Map<String, String> = linkedMapOf(
        "ui.elements" to "List visible UI elements of the foreground app (text, description, class, view_id, clickable/editable/scrollable, bounds, center). Password fields are masked. Only when the user asks you to operate an app; requires the accessibility service enabled on the device. Banking/payment apps are refused.",
        "ui.tap" to "Tap an element by text/description match (text param) or by coordinates (x, y). Buttons that look irreversible (send/buy/delete/pay/allow/install) are refused unless confirm=true; confirm the exact action and text with the user before using confirm=true.",
        "ui.swipe" to "Swipe on screen: direction up/down/left/right. Optional distance percent 10-90 (default 50).",
        "ui.scroll" to "Scroll the foreground app: direction forward (default) or backward.",
        "ui.input" to "Type text into the focused editable field, or the field matching target text. Password fields are refused. Does not press send; sending needs ui.tap with confirm=true after user confirmation.",
        "ui.global" to "Global action: back, home, recents, notifications, quick_settings, lock.",
        "ui.log" to "Recent on-device app-control log entries (time, command, target app).",
    )

    /**
     * Param schema per command. The SDK only forwards declared params, so
     * every key the implementation reads must appear here
     * (CommandSchemaTest checks). Action-selecting params are required:
     * a missing action/direction must error, never fall back to a default
     * gesture such as "back" or swipe up.
     */
    val parameters: Map<String, CommandParams> = linkedMapOf(
        "ui.elements" to CommandParams(),
        "ui.tap" to CommandParams(
            optional = mapOf(
                "text" to Parameter(
                    JsonType.STRING,
                    "Tap the element whose text/description contains this. Give text, or x and y.",
                ),
                "x" to Parameter(JsonType.NUMBER, "Tap x coordinate in pixels. Needs y too."),
                "y" to Parameter(JsonType.NUMBER, "Tap y coordinate in pixels. Needs x too."),
                "confirm" to Parameter(
                    JsonType.BOOLEAN,
                    "True only after the user confirmed an irreversible-looking tap (send/buy/delete/...).",
                ),
            ),
        ),
        "ui.swipe" to CommandParams(
            required = mapOf(
                "direction" to Parameter(JsonType.STRING, "\"up\", \"down\", \"left\" or \"right\"."),
            ),
            optional = mapOf(
                "distance" to Parameter(
                    JsonType.INTEGER,
                    "Swipe distance as percent of screen, 10-90. Default 50.",
                ),
            ),
        ),
        "ui.scroll" to CommandParams(
            required = mapOf(
                "direction" to Parameter(JsonType.STRING, "\"forward\" or \"backward\"."),
            ),
        ),
        "ui.input" to CommandParams(
            required = mapOf(
                "text" to Parameter(JsonType.STRING, "Text to type into the field. Never sends."),
            ),
            optional = mapOf(
                "target" to Parameter(
                    JsonType.STRING,
                    "Label/hint of the editable field to type into. Omit for the focused field.",
                ),
                "confirm" to Parameter(
                    JsonType.BOOLEAN,
                    "True only after user confirmation if focusing the field needs a risky click.",
                ),
            ),
        ),
        "ui.global" to CommandParams(
            required = mapOf(
                "action" to Parameter(
                    JsonType.STRING,
                    "\"back\", \"home\", \"recents\", \"notifications\", \"quick_settings\" or \"lock\".",
                ),
            ),
        ),
        "ui.log" to CommandParams(),
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    /** ui.* commands run one at a time; overlapping taps cannot race guards. */
    private val executeLock = ReentrantLock()
    @Volatile
    private var overlayView: TextView? = null

    fun execute(context: Context, name: String, params: JSONObject): JSONObject =
        executeLock.withLock {
            try {
                executeGuarded(context, name, params)
            } catch (e: CommandFailure) {
                throw e
            } catch (e: Exception) {
                // Never let a malformed node tree / dead window crash the
                // command channel; report a plain failure instead.
                throw CommandFailure("failed", "画面操作に失敗したよ: ${e.javaClass.simpleName}")
            }
        }

    private fun executeGuarded(context: Context, name: String, params: JSONObject): JSONObject {
        if (name == "ui.log") {
            return JSONObject()
                .put("entries", JSONArray(AppControlLog.recent(context, 20)))
                .put("accessibility_enabled", GomaAccessibilityService.isEnabledInSettings(context))
        }
        val service = GomaAccessibilityService.instance
            ?: throw CommandFailure(
                "accessibility_disabled",
                "ユーザー補助サービスが有効じゃないよ。端末の設定 > ユーザー補助 > Echo Muse をONにしてもらってね。",
            )
        val root = service.rootInActiveWindow
            ?: throw CommandFailure("unavailable", "画面の要素を取得できなかったよ")
        val pkg = root.packageName?.toString().orEmpty()
        if (AppControlGuard.isBlockedPackage(pkg)) {
            AppControlLog.append(context, name, pkg, "blocked")
            throw CommandFailure(
                "blocked_app",
                "このアプリ（$pkg）は銀行・決済系としてブロック対象だから操作しないよ。",
            )
        }
        showOverlay(context)
        try {
            val result = when (name) {
                "ui.elements" -> elements(root, pkg)
                "ui.tap" -> tap(context, service, root, pkg, params)
                "ui.swipe" -> swipe(context, service, pkg, params)
                "ui.scroll" -> scroll(context, service, root, pkg, params)
                "ui.input" -> input(context, root, pkg, params)
                "ui.global" -> global(context, service, pkg, params)
                else -> throw CommandFailure("unsupported", "unknown command: $name")
            }
            return result
        } finally {
            hideOverlayLater(context)
        }
    }

    // -- element listing ----------------------------------------------------

    private data class Collected(val nodes: List<AccessibilityNodeInfo>, val truncated: Boolean)

    /**
     * Breadth-first walk of *visible* nodes only. Invisible nodes
     * (isVisibleToUser=false) and nodes with degenerate bounds are neither
     * listed nor tappable, so a hidden "send" cannot be hit by text match
     * and a visible one cannot hide behind an invisible twin.
     */
    private fun collect(root: AccessibilityNodeInfo, cap: Int = 500): Collected {
        val out = mutableListOf<AccessibilityNodeInfo>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var truncated = false
        while (stack.isNotEmpty()) {
            if (out.size >= cap) {
                truncated = true
                break
            }
            val node = stack.removeFirst()
            if (isUsableNode(node)) out += node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }
        return Collected(out, truncated)
    }

    private fun boundsOf(node: AccessibilityNodeInfo): Rect {
        val rect = Rect()
        try {
            node.getBoundsInScreen(rect)
        } catch (_: Exception) {
        }
        return rect
    }

    private fun isUsableNode(node: AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser) return false
        val rect = boundsOf(node)
        return rect.width() > 0 && rect.height() > 0 &&
            rect.right > 0 && rect.bottom > 0
    }

    private fun rawOf(node: AccessibilityNodeInfo): RawElement {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return RawElement(
            text = node.text?.toString().orEmpty(),
            description = node.contentDescription?.toString().orEmpty(),
            className = node.className?.toString().orEmpty(),
            viewId = node.viewIdResourceName.orEmpty(),
            clickable = node.isClickable,
            editable = node.isEditable,
            scrollable = node.isScrollable,
            password = node.isPassword,
            bounds = listOf(rect.left, rect.top, rect.right, rect.bottom),
            sensitive = AppControlGuard.isSensitiveField(
                node.viewIdResourceName.orEmpty(),
                listOf(
                    node.hintText?.toString().orEmpty(),
                    node.contentDescription?.toString().orEmpty(),
                ).joinToString(" "),
            ),
        )
    }

    private fun elements(root: AccessibilityNodeInfo, pkg: String): JSONObject {
        val collected = collect(root)
        val (items, summaryTruncated) =
            ElementSummary.summarize(collected.nodes.map { rawOf(it) })
        val truncated = summaryTruncated || collected.truncated
        return JSONObject()
            .put("package", pkg)
            .put("elements", JSONArray(items))
            .put("count", items.size)
            .put("truncated", truncated)
            .put(
                "note",
                "Password fields are masked. Tap by text/desc or center coordinates. " +
                    "Send/buy/delete-style buttons need confirm=true after user confirmation.",
            )
    }

    // -- tap ----------------------------------------------------------------

    private fun labelOf(node: AccessibilityNodeInfo): String =
        listOf(node.text?.toString().orEmpty(), node.contentDescription?.toString().orEmpty())
            .filter { it.isNotBlank() }
            .joinToString(" ")

    /** Text + description + view id of one node (view ids like btn_send count). */
    private fun guardLabelsOf(node: AccessibilityNodeInfo): List<String> = listOf(
        node.text?.toString().orEmpty(),
        node.contentDescription?.toString().orEmpty(),
        node.viewIdResourceName.orEmpty().substringAfterLast('/'),
    ).filter { it.isNotBlank() }

    /** Labels of [node] and every ancestor up to the root. */
    private fun ancestorLabels(node: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 12) {
            out += guardLabelsOf(current)
            current = current.parent
            depth++
        }
        return out
    }

    /** Labels of [node]'s whole subtree (bounded), for container buttons. */
    private fun subtreeLabels(node: AccessibilityNodeInfo, cap: Int = 60): List<String> {
        val out = mutableListOf<String>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(node)
        var seen = 0
        while (stack.isNotEmpty() && seen < cap) {
            val current = stack.removeFirst()
            seen++
            if (current.isVisibleToUser) out += guardLabelsOf(current)
            for (i in 0 until current.childCount) {
                current.getChild(i)?.let { stack.add(it) }
            }
        }
        return out
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isClickable) return current
            current = current.parent
            depth++
        }
        return node
    }

    private fun tap(
        context: Context,
        service: GomaAccessibilityService,
        root: AccessibilityNodeInfo,
        pkg: String,
        params: JSONObject,
    ): JSONObject {
        val confirm = params.optBoolean("confirm", false)
        val query = params.optString("text").trim()
        if (query.isNotEmpty()) {
            val nodes = collect(root).nodes
            val match = nodes.firstOrNull { node ->
                val label = labelOf(node)
                label.isNotBlank() && !node.isPassword &&
                    label.contains(query, ignoreCase = true)
            } ?: throw CommandFailure("not_found", "「$query」に合う要素が見つからなかったよ")
            val target = clickableAncestor(match)
            // Judge what will actually be activated: the clickable
            // ancestor's whole subtree plus the ancestor chain, so a
            // harmless-looking child inside a "send" container (or a
            // container whose own label is dangerous) still needs confirm.
            val labels = subtreeLabels(target) + ancestorLabels(match)
            if (AppControlGuard.anyDangerous(labels) && !confirm) {
                AppControlLog.append(context, "ui.tap", pkg, "refused dangerous")
                throw CommandFailure(
                    "confirmation_required",
                    "その要素は取り返しのつかない操作の可能性があるから、" +
                        "mkに文面と操作を確認してから confirm=true で頼んでね。",
                )
            }
            val rect = boundsOf(target)
            val clicked = target.isClickable &&
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val ok = clicked || gestureTap(service, rect.centerX().toFloat(), rect.centerY().toFloat())
            // The log keeps command + package only, never the tapped label.
            AppControlLog.append(context, "ui.tap", pkg, "tapped by text")
            return JSONObject()
                .put("tapped", ok)
                .put("label", NotificationFilter.maskDigits(labelOf(match)).take(80))
                .put("center", JSONArray(listOf(rect.centerX(), rect.centerY())))
        }
        // Coordinate tap: validate type and range before anything else.
        val xValue = params.opt("x") as? Number
            ?: throw CommandFailure("invalid_params", "give text, or numeric x and y")
        val yValue = params.opt("y") as? Number
            ?: throw CommandFailure("invalid_params", "give text, or numeric x and y")
        val metrics = context.resources.displayMetrics
        val x = xValue.toDouble()
        val y = yValue.toDouble()
        if (x.isNaN() || y.isNaN() || x < 0 || y < 0 ||
            x >= metrics.widthPixels || y >= metrics.heightPixels
        ) {
            throw CommandFailure("invalid_params", "x/y out of screen range")
        }
        val xi = x.toInt()
        val yi = y.toInt()
        // Fail closed: inspect *every* visible element containing the point
        // (ancestors included, since collect walks the whole tree) — labels
        // and view ids. A dangerous one anywhere in the stack needs
        // confirm, and a clickable element with no label at all also needs
        // confirm because we cannot tell what it does.
        val containing = collect(root).nodes.filter { node ->
            boundsOf(node).contains(xi, yi)
        }
        val allLabels = containing.flatMap { guardLabelsOf(it) }
        val unlabeledClickable = containing.any { node ->
            node.isClickable && guardLabelsOf(node).isEmpty() &&
                subtreeLabels(node).isEmpty()
        }
        if ((AppControlGuard.anyDangerous(allLabels) || unlabeledClickable) && !confirm) {
            AppControlLog.append(context, "ui.tap", pkg, "refused dangerous at $xi,$yi")
            throw CommandFailure(
                "confirmation_required",
                "その座標の要素は取り返しのつかない操作の可能性があるから、" +
                    "mkに確認してから confirm=true で頼んでね。",
            )
        }
        val ok = gestureTap(service, xi.toFloat(), yi.toFloat())
        AppControlLog.append(context, "ui.tap", pkg, "tapped at $xi,$yi")
        return JSONObject().put("tapped", ok).put("x", xi).put("y", yi)
    }

    // -- swipe / scroll -----------------------------------------------------

    private fun swipe(
        context: Context,
        service: GomaAccessibilityService,
        pkg: String,
        params: JSONObject,
    ): JSONObject {
        val direction = parseSwipeDirection(params)
        val distance = params.optInt("distance", 50).coerceIn(10, 90) / 100f
        val metrics = context.resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val (x1, y1, x2, y2) = when (direction) {
            "up" -> listOf(w / 2, h * (0.5f + distance / 2), w / 2, h * (0.5f - distance / 2))
            "down" -> listOf(w / 2, h * (0.5f - distance / 2), w / 2, h * (0.5f + distance / 2))
            "left" -> listOf(w * (0.5f + distance / 2), h / 2, w * (0.5f - distance / 2), h / 2)
            "right" -> listOf(w * (0.5f - distance / 2), h / 2, w * (0.5f + distance / 2), h / 2)
            else -> throw CommandFailure("invalid_params", "direction must be up/down/left/right")
        }
        val ok = gestureSwipe(service, x1, y1, x2, y2)
        AppControlLog.append(context, "ui.swipe", pkg, direction)
        return JSONObject().put("swiped", ok).put("direction", direction)
    }

    private fun scroll(
        context: Context,
        service: GomaAccessibilityService,
        root: AccessibilityNodeInfo,
        pkg: String,
        params: JSONObject,
    ): JSONObject {
        val forward = parseScrollForward(params)
        val scrollable = collect(root).nodes.firstOrNull { it.isScrollable }
        val ok = if (scrollable != null) {
            scrollable.performAction(
                if (forward) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                },
            )
        } else {
            false
        }
        val result = if (ok) {
            true
        } else {
            // Fall back to a swipe (forward = content moves up).
            val metrics = context.resources.displayMetrics
            val w = metrics.widthPixels.toFloat()
            val h = metrics.heightPixels.toFloat()
            if (forward) {
                gestureSwipe(service, w / 2, h * 0.7f, w / 2, h * 0.3f)
            } else {
                gestureSwipe(service, w / 2, h * 0.3f, w / 2, h * 0.7f)
            }
        }
        AppControlLog.append(context, "ui.scroll", pkg, if (forward) "forward" else "backward")
        return JSONObject().put("scrolled", result)
            .put("direction", if (forward) "forward" else "backward")
    }

    // -- text input ---------------------------------------------------------

    private fun input(
        context: Context,
        root: AccessibilityNodeInfo,
        pkg: String,
        params: JSONObject,
    ): JSONObject {
        val text = params.optString("text")
        if (text.isEmpty()) throw CommandFailure("invalid_params", "text is required")
        val confirm = params.optBoolean("confirm", false)
        val targetQuery = params.optString("target").trim()
        val nodes = collect(root).nodes
        // Only editable fields are ever chosen. The old fallback clicked a
        // non-editable match (which could be a send/submit button) before
        // typing; a non-editable match is now simply not_found.
        val field: AccessibilityNodeInfo = if (targetQuery.isNotEmpty()) {
            nodes.firstOrNull { node ->
                node.isEditable && (
                    labelOf(node).contains(targetQuery, ignoreCase = true) ||
                        node.hintText?.toString()?.contains(targetQuery, ignoreCase = true) == true
                    )
            } ?: throw CommandFailure("not_found", "「$targetQuery」に合う入力欄が見つからなかったよ")
        } else {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                ?: nodes.firstOrNull { it.isEditable && it.isFocused }
                ?: nodes.firstOrNull { it.isEditable }
                ?: throw CommandFailure("not_found", "入力欄が見つからなかったよ。先に入力欄をタップしてね")
        }
        if (!field.isEditable) {
            throw CommandFailure("not_found", "入力欄が見つからなかったよ")
        }
        val sensitive = field.isPassword || AppControlGuard.isSensitiveField(
            field.viewIdResourceName.orEmpty(),
            listOf(
                field.hintText?.toString().orEmpty(),
                field.contentDescription?.toString().orEmpty(),
                labelOf(field),
            ).joinToString(" "),
        )
        if (sensitive) {
            AppControlLog.append(context, "ui.input", pkg, "refused sensitive field")
            throw CommandFailure("password_field", "パスワードや認証コード等の欄には入力しないよ。mk自身で入れてね。")
        }
        if (!field.isFocused) {
            // Focus only; never ACTION_CLICK a field we are about to type
            // into (a click could submit). If focus fails and the field's
            // own labels look dangerous, require confirm before clicking.
            val focused = field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (!focused) {
                val labels = subtreeLabels(field) + ancestorLabels(field)
                if (AppControlGuard.anyDangerous(labels) && !confirm) {
                    AppControlLog.append(context, "ui.input", pkg, "refused dangerous focus click")
                    throw CommandFailure(
                        "confirmation_required",
                        "入力欄を押す操作が取り返しのつかない操作の可能性があるから、" +
                            "mkに確認してから confirm=true で頼んでね。",
                    )
                }
                field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        }
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text.take(2000),
            )
        }
        val ok = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        // Log only the length, never the typed content or field label.
        AppControlLog.append(context, "ui.input", pkg, "typed ${text.length} chars")
        return JSONObject()
            .put("typed", ok)
            .put("chars", text.length)
            .put("note", "Not sent yet. Confirm the text with the user, then ui.tap the send button with confirm=true.")
    }

    // -- global actions -----------------------------------------------------

    private fun global(
        context: Context,
        service: GomaAccessibilityService,
        pkg: String,
        params: JSONObject,
    ): JSONObject {
        val action = parseGlobalAction(params)
        val code = when (action) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "lock" -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                    throw CommandFailure("unsupported", "lock needs Android 9+")
                }
                AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            }
            else -> throw CommandFailure(
                "invalid_params",
                "action must be back/home/recents/notifications/quick_settings/lock",
            )
        }
        val ok = service.performGlobalAction(code)
        AppControlLog.append(context, "ui.global", pkg, action)
        return JSONObject().put("done", ok).put("action", action)
    }

    // -- param parsing (fail closed: no default gesture when the caller
    //    forgot the action/direction; that once turned ui.global home
    //    into an unintended "back")

    internal fun parseGlobalAction(params: JSONObject): String {
        val action = params.optString("action").trim().lowercase()
        if (action !in setOf("back", "home", "recents", "notifications", "quick_settings", "lock")) {
            throw CommandFailure(
                "invalid_params",
                "action is required: back/home/recents/notifications/quick_settings/lock",
            )
        }
        return action
    }

    internal fun parseSwipeDirection(params: JSONObject): String {
        val direction = params.optString("direction").trim().lowercase()
        if (direction !in setOf("up", "down", "left", "right")) {
            throw CommandFailure("invalid_params", "direction is required: up/down/left/right")
        }
        return direction
    }

    internal fun parseScrollForward(params: JSONObject): Boolean =
        when (params.optString("direction").trim().lowercase()) {
            "forward" -> true
            "backward" -> false
            else -> throw CommandFailure(
                "invalid_params",
                "direction is required: forward/backward",
            )
        }

    // -- gestures -----------------------------------------------------------

    private fun dispatchAndWait(
        service: GomaAccessibilityService,
        gesture: GestureDescription,
    ): Boolean {
        val latch = CountDownLatch(1)
        var completed = false
        val accepted = service.dispatchGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    completed = true
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    latch.countDown()
                }
            },
            null,
        )
        if (!accepted) return false
        latch.await(2, TimeUnit.SECONDS)
        return completed
    }

    private fun gestureTap(service: GomaAccessibilityService, x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        return dispatchAndWait(service, gesture)
    }

    private fun gestureSwipe(
        service: GomaAccessibilityService,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
    ): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        return dispatchAndWait(service, gesture)
    }

    // -- "operating" overlay ------------------------------------------------

    private fun showOverlay(context: Context) {
        if (!Settings.canDrawOverlays(context)) return
        mainHandler.post {
            try {
                if (overlayView != null) return@post
                val view = TextView(context).apply {
                    text = "● ごまが操作中"
                    textSize = 15f
                    setTextColor(0xFFFFFFFF.toInt())
                    setBackgroundColor(0xCCF46058.toInt())
                    setPadding(36, 14, 36, 14)
                }
                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = 48
                }
                context.getSystemService(WindowManager::class.java)?.addView(view, params)
                overlayView = view
            } catch (_: Exception) {
            }
        }
    }

    private fun hideOverlayLater(context: Context) {
        mainHandler.postDelayed({
            try {
                overlayView?.let {
                    context.getSystemService(WindowManager::class.java)?.removeView(it)
                }
            } catch (_: Exception) {
            }
            overlayView = null
        }, 900)
    }
}
