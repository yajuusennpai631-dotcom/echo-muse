package jp.nuits.echomuse.service

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.Parameter
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * `screen.frames`: a short burst of screen frames composed on-device into
 * one contact-sheet image.
 *
 * Division of labour with app control: `ui.elements` is exact for text and
 * tap coordinates; `screen.capture` / `screen.frames` show what the screen
 * actually looks like (images, layout, motion over a few seconds). Frames
 * are never stored or sent individually; only the composed sheet leaves
 * the device, through the same sendImage path as screen.capture.
 */
internal object ScreenFrames {
    const val DEFAULT_COUNT = 5
    const val MIN_COUNT = 1
    const val MAX_COUNT = 8
    const val DEFAULT_INTERVAL_MS = 2_000
    const val MIN_INTERVAL_MS = 500
    const val MAX_INTERVAL_MS = 5_000

    /** Sheet budget: comfortably under the 2 MiB attachment limit. */
    const val MAX_SHEET_BYTES = 1_600_000
    const val TARGET_SHEET_WIDTH = 1440
    const val MAX_SHEET_HEIGHT = 2800
    const val MAX_FRAME_WIDTH = 720
    const val PADDING = 12
    const val LABEL_HEIGHT = 44

    data class Request(val count: Int, val intervalMs: Int, val caption: String?)

    /**
     * Declared schema for the Command registration. The SDK only forwards
     * declared params (see CommandParams), so this must list every key
     * [parse] reads.
     */
    val parameters = CommandParams(
        optional = mapOf(
            "count" to Parameter(
                JsonType.INTEGER,
                "Frames to take, 1-8. Default $DEFAULT_COUNT.",
            ),
            "interval_ms" to Parameter(
                JsonType.INTEGER,
                "Milliseconds between frames, 500-5000. Default $DEFAULT_INTERVAL_MS.",
            ),
            "caption" to Parameter(
                JsonType.STRING,
                "Optional caption sent with the contact sheet.",
            ),
        ),
    )

    fun clampCount(raw: Int): Int = raw.coerceIn(MIN_COUNT, MAX_COUNT)

    fun clampIntervalMs(raw: Int): Int = raw.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)

    fun parse(params: JSONObject): Request = Request(
        count = clampCount(
            if (params.has("count")) params.optInt("count", DEFAULT_COUNT) else DEFAULT_COUNT
        ),
        intervalMs = clampIntervalMs(
            if (params.has("interval_ms")) {
                params.optInt("interval_ms", DEFAULT_INTERVAL_MS)
            } else {
                DEFAULT_INTERVAL_MS
            }
        ),
        caption = params.optString("caption").trim().ifEmpty { null }?.take(200),
    )

    /** Grid geometry for [count] frames of [frameWidth]x[frameHeight] source pixels. */
    data class Layout(
        val columns: Int,
        val rows: Int,
        val frameWidth: Int,
        val frameHeight: Int,
        val sheetWidth: Int,
        val sheetHeight: Int,
    )

    /**
     * Frames are shrunk to fit a ~[TARGET_SHEET_WIDTH]px-wide sheet (and a
     * height cap), never enlarged past [MAX_FRAME_WIDTH] or the source size.
     */
    fun layout(count: Int, sourceWidth: Int, sourceHeight: Int): Layout {
        val n = clampCount(count)
        val srcW = sourceWidth.coerceAtLeast(1)
        val srcH = sourceHeight.coerceAtLeast(1)
        val columns = ceil(sqrt(n.toDouble())).toInt().coerceIn(1, n)
        val rows = ceil(n.toDouble() / columns).toInt()
        val widthBySheet = (TARGET_SHEET_WIDTH - PADDING * (columns + 1)) / columns
        var frameWidth = minOf(widthBySheet, MAX_FRAME_WIDTH, srcW).coerceAtLeast(1)
        var frameHeight = (frameWidth.toLong() * srcH / srcW).toInt().coerceAtLeast(1)
        val sheetHeight = { h: Int -> PADDING + rows * (h + LABEL_HEIGHT + PADDING) }
        if (sheetHeight(frameHeight) > MAX_SHEET_HEIGHT) {
            val maxFrameHeight = (MAX_SHEET_HEIGHT - PADDING) / rows - LABEL_HEIGHT - PADDING
            frameHeight = maxFrameHeight.coerceAtLeast(1)
            frameWidth = (frameHeight.toLong() * srcW / srcH).toInt()
                .coerceIn(1, frameWidth)
        }
        return Layout(
            columns = columns,
            rows = rows,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            sheetWidth = PADDING + columns * (frameWidth + PADDING),
            sheetHeight = sheetHeight(frameHeight),
        )
    }

    /** Elapsed-time label drawn on each frame, e.g. "+4.0s". */
    fun label(elapsedMs: Long): String {
        val tenths = (elapsedMs.coerceAtLeast(0L) + 50L) / 100L
        return "+${tenths / 10}.${tenths % 10}s"
    }

    /**
     * Compose [frames] (already downscaled to the layout frame size, with
     * their elapsed times) into one sheet bitmap. Caller recycles the
     * result and the input frames.
     */
    fun composeSheet(frames: List<Pair<Bitmap, Long>>, layout: Layout): Bitmap {
        val sheet = Bitmap.createBitmap(
            layout.sheetWidth,
            layout.sheetHeight,
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.rgb(24, 26, 32))
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 30f
        }
        val barPaint = Paint().apply { color = Color.argb(190, 0, 0, 0) }
        frames.forEachIndexed { index, (frame, elapsedMs) ->
            val col = index % layout.columns
            val row = index / layout.columns
            val x = PADDING + col * (layout.frameWidth + PADDING)
            val y = PADDING + row * (layout.frameHeight + LABEL_HEIGHT + PADDING)
            canvas.drawBitmap(frame, x.toFloat(), y.toFloat(), null)
            // Label bar across the top of the frame.
            canvas.drawRect(
                x.toFloat(),
                y.toFloat(),
                (x + layout.frameWidth).toFloat(),
                (y + LABEL_HEIGHT).toFloat(),
                barPaint,
            )
            canvas.drawText(
                "#${index + 1} ${label(elapsedMs)}",
                x + 14f,
                y + LABEL_HEIGHT - 13f,
                labelPaint,
            )
        }
        return sheet
    }

    /**
     * JPEG-encode the sheet within [MAX_SHEET_BYTES]: step quality down
     * first (keeping frame resolution readable), then shrink the sheet.
     * Recycles [sheet] and any intermediate bitmaps.
     */
    fun compressSheet(sheet: Bitmap): ByteArray {
        var current = sheet
        try {
            while (true) {
                for (quality in intArrayOf(82, 72, 62, 52, 42, 34)) {
                    val out = ByteArrayOutputStream()
                    current.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    val bytes = out.toByteArray()
                    if (bytes.size <= MAX_SHEET_BYTES) return bytes
                }
                if (current.width <= 720) {
                    val out = ByteArrayOutputStream()
                    current.compress(Bitmap.CompressFormat.JPEG, 30, out)
                    return out.toByteArray()
                }
                val scaled = Bitmap.createScaledBitmap(
                    current,
                    (current.width * 0.85f).toInt().coerceAtLeast(1),
                    (current.height * 0.85f).toInt().coerceAtLeast(1),
                    true,
                )
                if (current !== sheet) current.recycle()
                current = scaled
            }
        } finally {
            current.recycle()
            if (current !== sheet) sheet.recycle()
        }
    }
}
