package com.music.bitchord.island

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin

/**
 * Compact 5-bar audio waveform tinted with a single song-dedicated accent color.
 * Animates gently while playing and settles flat when paused.
 */
internal class WaveformView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFB923C.toInt()
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val phases = floatArrayOf(0.0f, 1.3f, 2.5f, 3.8f, 5.1f)
    private val speeds = floatArrayOf(1.1f, 1.45f, 0.95f, 1.3f, 1.05f)
    private var t = 0f
    private var isPlaying = false
    private var energy = 0f

    private val animator = ValueAnimator.ofFloat(0f, (Math.PI * 20).toFloat()).apply {
        duration = 12_000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            t = it.animatedValue as Float
            val target = if (isPlaying) 1f else 0f
            energy += (target - energy) * 0.14f
            invalidate()
            if (!isPlaying && energy < 0.02f) {
                energy = 0f
                cancel()
                invalidate()
            }
        }
    }

    fun setAccentColor(color: Int) {
        paint.color = color
        invalidate()
    }

    fun setPlaying(playing: Boolean) {
        if (isPlaying == playing) return
        isPlaying = playing
        if (playing && !animator.isRunning) {
            animator.start()
        } else if (!playing && !animator.isRunning) {
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val count = phases.size
        val barW = (w / (count * 1.85f)).coerceAtLeast(2f)
        val gap = (w - barW * count) / (count - 1).coerceAtLeast(1)
        val minH = (h * 0.22f).coerceAtLeast(3f)
        val maxH = h * 0.92f
        val cy = h / 2f

        for (i in 0 until count) {
            val wave = ((sin((t * speeds[i] + phases[i]).toDouble()) + 1.0) * 0.5).toFloat()
            val barH = minH + (maxH - minH) * wave * energy
            val left = i * (barW + gap)
            rect.set(left, cy - barH / 2f, left + barW, cy + barH / 2f)
            canvas.drawRoundRect(rect, barW / 2f, barW / 2f, paint)
        }
    }
}
