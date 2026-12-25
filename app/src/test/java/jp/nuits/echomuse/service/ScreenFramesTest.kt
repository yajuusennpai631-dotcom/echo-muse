package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.JsonType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `screen.frames` pure logic: param clamping, contact-sheet grid sizing
 * and elapsed labels. Bitmap composition itself needs a device.
 */
class ScreenFramesTest {

    @Test
    fun defaultsWhenParamsMissing() {
        val request = ScreenFrames.parse(JSONObject())
        assertEquals(ScreenFrames.DEFAULT_COUNT, request.count)
        assertEquals(ScreenFrames.DEFAULT_INTERVAL_MS, request.intervalMs)
        assertNull(request.caption)
    }

    @Test
    fun countAndIntervalAreClamped() {
        assertEquals(1, ScreenFrames.parse(JSONObject().put("count", 0)).count)
        assertEquals(1, ScreenFrames.parse(JSONObject().put("count", -3)).count)
        assertEquals(8, ScreenFrames.parse(JSONObject().put("count", 99)).count)
        assertEquals(3, ScreenFrames.parse(JSONObject().put("count", 3)).count)
        assertEquals(
            500,
            ScreenFrames.parse(JSONObject().put("interval_ms", 100)).intervalMs,
        )
        assertEquals(
            5000,
            ScreenFrames.parse(JSONObject().put("interval_ms", 60_000)).intervalMs,
        )
        assertEquals(
            1500,
            ScreenFrames.parse(JSONObject().put("interval_ms", 1500)).intervalMs,
        )
    }

    @Test
    fun captionIsTrimmedAndBounded() {
        assertEquals(
            "hello",
            ScreenFrames.parse(JSONObject().put("caption", "  hello  ")).caption,
        )
        assertNull(ScreenFrames.parse(JSONObject().put("caption", "   ")).caption)
        val long = ScreenFrames.parse(
            JSONObject().put("caption", "x".repeat(500)),
        ).caption
        assertEquals(200, long?.length)
    }

    @Test
    fun schemaDeclaresEveryParamParseReads() {
        // Regression guard for the undeclared-params bug: the SDK only
        // forwards declared params, so count/interval_ms/caption must
        // all be in the schema with the right types.
        assertTrue(ScreenFrames.parameters.required.isEmpty())
        assertEquals(
            mapOf(
                "count" to JsonType.INTEGER,
                "interval_ms" to JsonType.INTEGER,
                "caption" to JsonType.STRING,
            ),
            ScreenFrames.parameters.optional.mapValues { it.value.type },
        )
    }

    @Test
    fun gridForPortraitScreen() {
        // Typical phone: 1080x2400.
        val five = ScreenFrames.layout(5, 1080, 2400)
        assertEquals(3, five.columns)
        assertEquals(2, five.rows)
        assertTrue(five.sheetWidth <= ScreenFrames.TARGET_SHEET_WIDTH)
        assertTrue(five.sheetHeight <= ScreenFrames.MAX_SHEET_HEIGHT)
        // Frames keep the source aspect ratio (within rounding).
        assertTrue(
            kotlin.math.abs(
                five.frameHeight.toDouble() / five.frameWidth - 2400.0 / 1080.0
            ) < 0.02
        )

        val eight = ScreenFrames.layout(8, 1080, 2400)
        assertEquals(3, eight.columns)
        assertEquals(3, eight.rows)
        assertTrue(eight.sheetHeight <= ScreenFrames.MAX_SHEET_HEIGHT)
        assertTrue(eight.frameWidth >= 300)

        val four = ScreenFrames.layout(4, 1080, 2400)
        assertEquals(2, four.columns)
        assertEquals(2, four.rows)

        val one = ScreenFrames.layout(1, 1080, 2400)
        assertEquals(1, one.columns)
        assertEquals(1, one.rows)
        assertTrue(one.frameWidth <= ScreenFrames.MAX_FRAME_WIDTH)
    }

    @Test
    fun gridForLandscapeScreen() {
        val layout = ScreenFrames.layout(6, 2400, 1080)
        assertEquals(3, layout.columns)
        assertEquals(2, layout.rows)
        assertTrue(layout.sheetWidth <= ScreenFrames.TARGET_SHEET_WIDTH)
        assertTrue(layout.frameWidth > layout.frameHeight)
    }

    @Test
    fun framesAreNeverEnlargedPastSource() {
        val layout = ScreenFrames.layout(2, 320, 240)
        assertTrue(layout.frameWidth <= 320)
        assertTrue(layout.frameHeight <= 240)
    }

    @Test
    fun layoutCountIsClamped() {
        assertEquals(
            ScreenFrames.layout(8, 1080, 2400).columns,
            ScreenFrames.layout(99, 1080, 2400).columns,
        )
        assertEquals(1, ScreenFrames.layout(0, 1080, 2400).columns)
    }

    @Test
    fun elapsedLabels() {
        assertEquals("+0.0s", ScreenFrames.label(0))
        assertEquals("+2.0s", ScreenFrames.label(2_000))
        assertEquals("+4.0s", ScreenFrames.label(3_960))
        assertEquals("+14.0s", ScreenFrames.label(14_000))
        assertEquals("+0.0s", ScreenFrames.label(-500))
    }

    @Test
    fun sheetBudgetStaysUnderAttachmentLimit() {
        assertTrue(ScreenFrames.MAX_SHEET_BYTES < 2 * 1024 * 1024)
    }
}
