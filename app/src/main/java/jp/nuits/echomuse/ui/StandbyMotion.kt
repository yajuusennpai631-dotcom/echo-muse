package jp.nuits.echomuse.ui

import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/** Pure wander-target math, kept separate so unit tests can pin the bounds. */
internal object WanderBounds {
    /**
     * Picks a target translation inside the rectangle
     * x in [-maxDx, maxDx], y in [minDy, maxDy]. Night walks stay closer
     * to the middle so the avatar settles down instead of roaming wide.
     */
    fun target(maxDx: Float, minDy: Float, maxDy: Float, night: Boolean, random: Random): Pair<Float, Float> {
        val xRange = if (night) maxDx * 0.45f else maxDx
        val x = (random.nextFloat() * 2f - 1f) * xRange
        val ySpan = (maxDy - minDy).coerceAtLeast(0f)
        val y = if (night) {
            minDy + ySpan * (0.35f + random.nextFloat() * 0.4f)
        } else {
            minDy + random.nextFloat() * ySpan
        }
        return x to y
    }

    fun clampX(x: Float, maxDx: Float): Float = x.coerceIn(-maxDx, maxDx)
    fun clampY(y: Float, minDy: Float, maxDy: Float): Float = y.coerceIn(minDy, maxDy)
}

/**
 * The standby avatar wanders around its stage area: it picks a spot,
 * hops over with a little tilt toward the direction of travel, pauses,
 * and occasionally just bobs in place. The stage bounds are computed by
 * the activity so the portrait never covers the header, clock or the
 * talk button, and never leaves the screen.
 */
internal class StandbyMotion(
    private val panel: View,
    private val background: View,
    private val shade: View,
    private val portrait: View,
    private val clock: View,
    private val talk: View,
    private val icons: List<View>,
    private val maxDx: Float,
    private val minDy: Float,
    private val maxDy: Float,
) {
    private var held = false
    private var nextMove = 0L
    private var nextShift = 0L
    private var drift = 0
    private val shifts = listOf(3f to -2f, -2f to 3f, 2f to 2f, -3f to -3f)
    private val animator = ValueAnimator.ofFloat(0f, 1f)
    private val random = Random(SystemClock.uptimeMillis())

    fun touch(down: Boolean) {
        held = down
        if (down) animator.pause() else animator.resume()
    }

    fun stop() {
        panel.animate().cancel()
        if (animator.isStarted) animator.cancel()
        held = false
        nextMove = 0L
        reset()
    }

    private fun reset() {
        panel.translationX = 0f
        panel.translationY = 0f
        background.translationX = 0f
        shade.alpha = 0f
        portrait.move(0f, 0f, 1f, 0f)
        clock.move(0f, 0f, 1f, 0f)
        talk.move(0f, 0f, 1f, 0f)
        icons.forEach { it.move(0f, 0f, 1f, 0f) }
    }

    fun tick(active: Boolean, night: Boolean) {
        if (!active) {
            stop()
            return
        }
        if (held || animator.isStarted) return
        val now = SystemClock.uptimeMillis()
        if (nextMove == 0L) {
            // First wander comes quickly so the room feels alive right away.
            nextMove = now + 2_500L
            nextShift = now + 30_000L
        }
        if (now >= nextMove) {
            nextMove = now + if (night) random.nextLong(9_000L, 16_001L) else random.nextLong(4_500L, 9_001L)
            if (random.nextFloat() < 0.22f) bob(night) else wander(night)
        } else if (now >= nextShift) {
            // Burn-in guard: nudge the whole panel a few pixels now and then.
            val (x, y) = shifts[drift]
            drift = (drift + 1) % shifts.size
            panel.animate().translationX(x).translationY(y).setDuration(2000).start()
            nextShift = now + 30_000L
        }
    }

    private fun wander(night: Boolean) {
        val startX = portrait.translationX
        val startY = portrait.translationY
        val (targetX, targetY) = WanderBounds.target(maxDx, minDy, maxDy, night, random)
        val distance = abs(targetX - startX) + abs(targetY - startY)
        val duration = (900L + distance * 6f).toLong().coerceIn(1_100L, if (night) 3_400L else 2_600L)
        val tilt = ((targetX - startX) / maxDx.coerceAtLeast(1f) * 5f).coerceIn(-6f, 6f)
        animator.duration = duration
        animator.interpolator = DecelerateInterpolator()
        animator.removeAllUpdateListeners()
        animator.addUpdateListener {
            val t = it.animatedFraction
            val lift = sin(t * PI).toFloat()
            val hop = if (night) 0f else abs(sin(t * PI * 3)).toFloat() * lift
            val x = WanderBounds.clampX(startX + (targetX - startX) * t, maxDx)
            val y = WanderBounds.clampY(startY + (targetY - startY) * t - 16f * hop, minDy - 18f, maxDy)
            portrait.move(x, y, 1f + 0.015f * lift, tilt * lift)
            background.translationX = -x * 0.06f
            shade.alpha = 0.18f * lift
        }
        animator.start()
    }

    private fun bob(night: Boolean) {
        val baseX = portrait.translationX
        val baseY = portrait.translationY
        animator.duration = if (night) 3_600L else 2_400L
        animator.interpolator = DecelerateInterpolator()
        animator.removeAllUpdateListeners()
        animator.addUpdateListener {
            val t = it.animatedFraction
            val lift = sin(t * PI).toFloat()
            val hop = if (night) 0f else abs(sin(t * PI * 4)).toFloat() * lift
            portrait.move(baseX, baseY - 12f * hop, 1f + 0.02f * lift, 2.5f * sin(t * PI * 2).toFloat() * lift)
            shade.alpha = 0.15f * lift
        }
        animator.start()
    }

    private fun View.move(x: Float, y: Float, scale: Float, angle: Float) {
        translationX = x
        translationY = y
        scaleX = scale
        scaleY = scale
        rotation = angle
    }
}
