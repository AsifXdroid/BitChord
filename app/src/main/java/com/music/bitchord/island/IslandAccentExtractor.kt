package com.music.bitchord.island

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Extracts a single vibrant, legible accent color from album artwork for the
 * Dynamic Island waveform and progress indicator, keeping high contrast on pure black.
 */
internal object IslandAccentExtractor {
    private const val DEFAULT_ACCENT = 0xFFFA2D48.toInt()

    fun extract(bitmap: Bitmap?): Int {
        if (bitmap == null || bitmap.isRecycled) return DEFAULT_ACCENT
        return runCatching {
            val scaled = Bitmap.createScaledBitmap(bitmap, 24, 24, true)
            val pixels = IntArray(24 * 24)
            scaled.getPixels(pixels, 0, 24, 0, 0, 24, 24)
            if (scaled != bitmap) scaled.recycle()

            val hsv = FloatArray(3)
            val buckets = FloatArray(36)
            val satSum = FloatArray(36)
            val valSum = FloatArray(36)
            val weightSum = FloatArray(36)

            for (px in pixels) {
                if (Color.alpha(px) < 128) continue
                Color.colorToHSV(px, hsv)
                val sat = hsv[1]
                val v = hsv[2]
                // Skip near-grayscale or near-black pixels.
                if (sat < 0.22f || v < 0.22f) continue
                val bucket = ((hsv[0] / 10f).toInt()).coerceIn(0, 35)
                val w = sat * sat * (0.4f + v)
                buckets[bucket] += w
                satSum[bucket] += sat * w
                valSum[bucket] += v * w
                weightSum[bucket] += w
            }

            var best = -1
            var bestScore = 0f
            for (i in 0 until 36) {
                if (buckets[i] > bestScore) {
                    bestScore = buckets[i]
                    best = i
                }
            }
            if (best < 0 || weightSum[best] <= 0f) return DEFAULT_ACCENT

            val hue = best * 10f + 5f
            val sat = (satSum[best] / weightSum[best]).coerceIn(0.45f, 0.88f)
            val v = (valSum[best] / weightSum[best]).coerceIn(0.75f, 0.98f)
            Color.HSVToColor(floatArrayOf(hue, sat, v))
        }.getOrDefault(DEFAULT_ACCENT)
    }
}
