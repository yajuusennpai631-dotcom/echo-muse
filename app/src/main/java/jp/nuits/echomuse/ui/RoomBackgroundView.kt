package jp.nuits.echomuse.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.TypedValue
import android.view.View
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/** Selectable standby / call backgrounds. AUTO follows the time of day. */
enum class BackgroundMode {
    AUTO, ROOM, NIGHT, SAKURA, LAKE;

    companion object {
        fun fromName(name: String?): BackgroundMode =
            entries.firstOrNull { it.name == name } ?: AUTO
    }
}

/**
 * A small hand-drawn room (and two outdoor scenes) rendered with plain
 * Canvas calls, so the portrait phone build needs no extra assets.
 * The palette follows the clock: dawn, day, sunset and night tints,
 * with the window sky, sun/moon and string lights changing along.
 */
class RoomBackgroundView(context: Context) : View(context) {
    private var mode: BackgroundMode = BackgroundMode.AUTO
    private var hour: Int = 12
    private var dimmed: Boolean = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val stars: List<Triple<Float, Float, Float>> = run {
        val random = Random(20261225)
        List(90) { Triple(random.nextFloat(), random.nextFloat(), 0.6f + random.nextFloat() * 1.6f) }
    }
    private val petals: List<Triple<Float, Float, Float>> = run {
        val random = Random(1225)
        List(46) { Triple(random.nextFloat(), random.nextFloat(), random.nextFloat()) }
    }

    fun setScene(newMode: BackgroundMode, newHour: Int, newDimmed: Boolean = false) {
        if (mode == newMode && hour == newHour && dimmed == newDimmed) return
        mode = newMode
        hour = newHour
        dimmed = newDimmed
        invalidate()
    }

    private enum class Daypart { DAWN, DAY, SUNSET, NIGHT }

    private val daypart: Daypart
        get() = when (hour) {
            in 5..8 -> Daypart.DAWN
            in 9..15 -> Daypart.DAY
            in 16..18 -> Daypart.SUNSET
            else -> Daypart.NIGHT
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        when (mode) {
            BackgroundMode.LAKE -> return // the photo ImageView underneath shows through
            BackgroundMode.NIGHT -> drawNightSky(canvas)
            BackgroundMode.SAKURA -> drawSakura(canvas)
            BackgroundMode.AUTO, BackgroundMode.ROOM -> drawRoom(canvas)
        }
        if (dimmed) {
            paint.shader = null
            paint.color = 0x8C0A1024.toInt()
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }
    }

    private fun gradient(top: Int, bottom: Int) {
        paint.shader = LinearGradient(
            0f, 0f, 0f, height.toFloat(), top, bottom, Shader.TileMode.CLAMP,
        )
        paint.color = Color.WHITE
    }

    private fun fill(color: Int) {
        paint.shader = null
        paint.color = color
    }

    private fun drawRoom(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val part = daypart
        val (wallTop, wallBottom, floor) = when (part) {
            Daypart.DAWN -> Triple(0xFF3A3560.toInt(), 0xFF6B5570.toInt(), 0xFF4A3548.toInt())
            Daypart.DAY -> Triple(0xFF2E4A6B.toInt(), 0xFF4A6B8A.toInt(), 0xFF3D3A52.toInt())
            Daypart.SUNSET -> Triple(0xFF46305E.toInt(), 0xFF8A5560.toInt(), 0xFF4A3049.toInt())
            Daypart.NIGHT -> Triple(0xFF141B38.toInt(), 0xFF232B4D.toInt(), 0xFF1C1E33.toInt())
        }
        gradient(wallTop, wallBottom)
        canvas.drawRect(0f, 0f, w, h, paint)

        val floorTop = h * 0.74f
        fill(floor)
        canvas.drawRect(0f, floorTop, w, h, paint)
        // Floor boards converging slightly, kept subtle.
        paint.color = 0x22000000
        paint.strokeWidth = dp(2f)
        paint.style = Paint.Style.STROKE
        for (i in 0..6) {
            val y = floorTop + (h - floorTop) * i / 6f
            canvas.drawLine(0f, y, w, y, paint)
        }
        paint.style = Paint.Style.FILL

        drawWindow(canvas, part)
        drawShelf(canvas, part)
        drawPlant(canvas)
        drawStringLights(canvas, part)

        // Rug the avatar mostly wanders over.
        fill(when (part) {
            Daypart.NIGHT -> 0xFF2E3560.toInt()
            else -> 0xFF5A4A72.toInt()
        })
        rect.set(w * 0.10f, h * 0.80f, w * 0.90f, h * 0.97f)
        canvas.drawOval(rect, paint)
        fill(0x33FFFFFF)
        rect.inset(dp(14f), dp(8f))
        canvas.drawOval(rect, paint)
    }

    private fun drawWindow(canvas: Canvas, part: Daypart) {
        val w = width.toFloat()
        val h = height.toFloat()
        val left = w * 0.56f
        val top = h * 0.07f
        val right = w * 0.93f
        val bottom = h * 0.34f
        val (skyTop, skyBottom) = when (part) {
            Daypart.DAWN -> 0xFF7A6AA8.toInt() to 0xFFF2B8A0.toInt()
            Daypart.DAY -> 0xFF7FC4E8.toInt() to 0xFFD8F0FA.toInt()
            Daypart.SUNSET -> 0xFF5A4A8A.toInt() to 0xFFF29A6B.toInt()
            Daypart.NIGHT -> 0xFF0D1430.toInt() to 0xFF27356B.toInt()
        }
        paint.shader = LinearGradient(0f, top, 0f, bottom, skyTop, skyBottom, Shader.TileMode.CLAMP)
        paint.color = Color.WHITE
        rect.set(left, top, right, bottom)
        canvas.drawRoundRect(rect, dp(18f), dp(18f), paint)
        paint.shader = null

        canvas.save()
        val clip = Path().apply { addRoundRect(rect, dp(18f), dp(18f), Path.Direction.CW) }
        canvas.clipPath(clip)
        if (part == Daypart.NIGHT || part == Daypart.DAWN) {
            fill(0xCCFFFFFF.toInt())
            for ((sx, sy, r) in stars.take(40)) {
                canvas.drawCircle(left + sx * (right - left), top + sy * (bottom - top) * 0.8f, dp(r), paint)
            }
        }
        when (part) {
            Daypart.NIGHT -> {
                fill(0xFFF6EBC8.toInt())
                canvas.drawCircle(right - dp(42f), top + dp(44f), dp(20f), paint)
                fill(skyTop)
                canvas.drawCircle(right - dp(54f), top + dp(36f), dp(17f), paint)
            }
            Daypart.DAY -> {
                fill(0xFFFFE9A8.toInt())
                canvas.drawCircle(left + dp(46f), top + dp(46f), dp(22f), paint)
                fill(0xE6FFFFFF.toInt())
                canvas.drawOval(left + dp(70f), top + dp(52f), left + dp(150f), top + dp(82f), paint)
                canvas.drawOval(left + dp(96f), top + dp(38f), left + dp(164f), top + dp(72f), paint)
            }
            Daypart.DAWN, Daypart.SUNSET -> {
                fill(0xFFFFC98A.toInt())
                canvas.drawCircle((left + right) / 2f, bottom - dp(26f), dp(26f), paint)
            }
        }
        // Distant hills along the window bottom.
        fill(0x550E2A3A)
        val hills = Path().apply {
            moveTo(left, bottom)
            quadTo(left + (right - left) * 0.3f, bottom - dp(44f), left + (right - left) * 0.55f, bottom - dp(18f))
            quadTo(left + (right - left) * 0.8f, bottom - dp(40f), right, bottom - dp(14f))
            lineTo(right, bottom)
            close()
        }
        canvas.drawPath(hills, paint)
        canvas.restore()

        // Frame and cross bars.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(7f)
        paint.color = 0xFF2A2438.toInt()
        rect.set(left, top, right, bottom)
        canvas.drawRoundRect(rect, dp(18f), dp(18f), paint)
        canvas.drawLine((left + right) / 2f, top, (left + right) / 2f, bottom, paint)
        canvas.drawLine(left, (top + bottom) / 2f, right, (top + bottom) / 2f, paint)
        paint.style = Paint.Style.FILL
    }

    private fun drawShelf(canvas: Canvas, part: Daypart) {
        val w = width.toFloat()
        val h = height.toFloat()
        val left = w * 0.05f
        val top = h * 0.10f
        val shelfW = w * 0.30f
        val rowH = h * 0.085f
        val frame = if (part == Daypart.NIGHT) 0xFF232038.toInt() else 0xFF3A3350.toInt()
        val bookColors = intArrayOf(
            0xFFF46058.toInt(), 0xFF9AF4E3.toInt(), 0xFFA78BFA.toInt(),
            0xFFFFD38A.toInt(), 0xFF7FC4E8.toInt(), 0xFFFFABAF.toInt(),
        )
        for (row in 0..2) {
            val y = top + row * rowH
            var x = left + dp(6f)
            var i = row * 3
            while (x < left + shelfW - dp(16f)) {
                val bookW = dp(11f + (i % 3) * 4f)
                val bookH = rowH * (0.62f + (i % 4) * 0.07f)
                fill(bookColors[i % bookColors.size])
                rect.set(x, y + rowH - bookH - dp(6f), x + bookW, y + rowH - dp(6f))
                canvas.drawRoundRect(rect, dp(3f), dp(3f), paint)
                x += bookW + dp(4f)
                i++
            }
            fill(frame)
            rect.set(left, y + rowH - dp(6f), left + shelfW, y + rowH)
            canvas.drawRoundRect(rect, dp(3f), dp(3f), paint)
        }
    }

    private fun drawPlant(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w * 0.88f
        val base = h * 0.74f
        fill(0xFF8A5A4A.toInt())
        val pot = Path().apply {
            moveTo(cx - dp(26f), base - dp(44f))
            lineTo(cx + dp(26f), base - dp(44f))
            lineTo(cx + dp(18f), base)
            lineTo(cx - dp(18f), base)
            close()
        }
        canvas.drawPath(pot, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(5f)
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = 0xFF4E9A6B.toInt()
        for (angle in -2..2) {
            val sway = sin(angle * 0.9) * dp(30f)
            canvas.drawLine(cx, base - dp(44f), cx + sway.toFloat(), base - dp(44f) - dp(52f) + kotlin.math.abs(angle) * dp(8f), paint)
        }
        paint.style = Paint.Style.FILL
    }

    private fun drawStringLights(canvas: Canvas, part: Daypart) {
        if (part == Daypart.DAY) return
        val w = width.toFloat()
        val h = height.toFloat()
        val colors = intArrayOf(0xFFFFD38A.toInt(), 0xFF9AF4E3.toInt(), 0xFFFFABAF.toInt(), 0xFFA78BFA.toInt())
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(2f)
        paint.color = 0x66000000
        val wire = Path().apply {
            moveTo(0f, h * 0.045f)
            quadTo(w * 0.5f, h * 0.105f, w, h * 0.045f)
        }
        canvas.drawPath(wire, paint)
        paint.style = Paint.Style.FILL
        val steps = 11
        for (i in 0..steps) {
            val t = i / steps.toFloat()
            // Point on the quadratic wire above.
            val x = (1 - t) * (1 - t) * 0f + 2 * (1 - t) * t * (w * 0.5f) + t * t * w
            val y = (1 - t) * (1 - t) * (h * 0.045f) + 2 * (1 - t) * t * (h * 0.105f) + t * t * (h * 0.045f)
            fill(colors[i % colors.size])
            canvas.drawCircle(x, y + dp(9f), dp(5f), paint)
            paint.color = (colors[i % colors.size] and 0x00FFFFFF) or 0x33000000
            canvas.drawCircle(x, y + dp(9f), dp(13f), paint)
        }
    }

    private fun drawNightSky(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        gradient(0xFF0A1030.toInt(), 0xFF2A3568.toInt())
        canvas.drawRect(0f, 0f, w, h, paint)
        fill(0xE6FFFFFF.toInt())
        for ((sx, sy, r) in stars) {
            canvas.drawCircle(sx * w, sy * h * 0.72f, dp(r), paint)
        }
        fill(0xFFF6EBC8.toInt())
        canvas.drawCircle(w * 0.78f, h * 0.16f, dp(34f), paint)
        fill(0xFF141C42.toInt())
        canvas.drawCircle(w * 0.78f - dp(18f), h * 0.16f - dp(12f), dp(29f), paint)
        fill(0xFF161E42.toInt())
        val hills = Path().apply {
            moveTo(0f, h)
            lineTo(0f, h * 0.80f)
            quadTo(w * 0.30f, h * 0.70f, w * 0.55f, h * 0.80f)
            quadTo(w * 0.80f, h * 0.88f, w, h * 0.78f)
            lineTo(w, h)
            close()
        }
        canvas.drawPath(hills, paint)
    }

    private fun drawSakura(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        gradient(0xFF8FB8E8.toInt(), 0xFFF6D8E4.toInt())
        canvas.drawRect(0f, 0f, w, h, paint)
        fill(0xFFFFF2C8.toInt())
        canvas.drawCircle(w * 0.80f, h * 0.14f, dp(30f), paint)
        fill(0xFF7FA86B.toInt())
        val ground = Path().apply {
            moveTo(0f, h)
            lineTo(0f, h * 0.84f)
            quadTo(w * 0.5f, h * 0.76f, w, h * 0.84f)
            lineTo(w, h)
            close()
        }
        canvas.drawPath(ground, paint)
        // A cherry tree on the left.
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = 0xFF5A4038.toInt()
        paint.strokeWidth = dp(16f)
        canvas.drawLine(w * 0.14f, h * 0.86f, w * 0.18f, h * 0.42f, paint)
        paint.strokeWidth = dp(9f)
        canvas.drawLine(w * 0.18f, h * 0.50f, w * 0.34f, h * 0.34f, paint)
        canvas.drawLine(w * 0.18f, h * 0.56f, w * 0.04f, h * 0.40f, paint)
        paint.style = Paint.Style.FILL
        val blossom = intArrayOf(0xFFF8C8DC.toInt(), 0xFFF2A8C4.toInt(), 0xFFFBE3EE.toInt())
        val random = Random(47)
        for (i in 0 until 42) {
            val cx = w * (0.02f + random.nextFloat() * 0.42f)
            val cy = h * (0.16f + random.nextFloat() * 0.30f)
            fill(blossom[i % blossom.size])
            canvas.drawCircle(cx, cy, dp(16f + random.nextFloat() * 22f), paint)
        }
        // Falling petals, fixed positions so the scene stays calm.
        fill(0xE6F8C8DC.toInt())
        for ((px, py, pr) in petals) {
            canvas.save()
            canvas.translate(px * w, py * h)
            canvas.rotate(pr * 360f)
            rect.set(-dp(6f), -dp(3.5f), dp(6f), dp(3.5f))
            canvas.drawOval(rect, paint)
            canvas.restore()
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}
