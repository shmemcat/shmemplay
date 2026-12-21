package io.github.shmemcat.shmemplay.ui

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.os.Build
import android.util.LruCache
import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight, dependency-free artwork accent extractor for subtle Now Playing surface tinting.
 * Samples a small grid on the already-downsampled artwork bitmap and caches the result per album/track.
 */
internal object ArtworkTintExtractor {
    private val cache = LruCache<String, Int>(64)

    fun extractTintColor(cacheKey: String, bitmap: Bitmap): Color? {
        cache.get(cacheKey)?.let { cached ->
            return if (cached == NO_COLOR) null else Color(cached)
        }
        val argb = computeAccentArgb(bitmap)
        cache.put(cacheKey, argb ?: NO_COLOR)
        return argb?.let { Color(it) }
    }

    internal fun computeAccentArgb(bitmap: Bitmap): Int? {
        if (bitmap.isRecycled) return null
        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE
        val readable = if (isHardware) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        } else {
            bitmap
        }
        try {
            return sampleAccentArgb(readable)
        } finally {
            if (isHardware) readable.recycle()
        }
    }

    private fun sampleAccentArgb(bitmap: Bitmap): Int? {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null
        val stepX = max(1, w / 20)
        val stepY = max(1, h / 20)

        var weightedR = 0.0
        var weightedG = 0.0
        var weightedB = 0.0
        var totalWeight = 0.0

        var fallbackR = 0.0
        var fallbackG = 0.0
        var fallbackB = 0.0
        var fallbackCount = 0

        val hsv = FloatArray(3)
        var y = stepY / 2
        while (y < h) {
            var x = stepX / 2
            while (x < w) {
                val pixel = bitmap.getPixel(x, y)
                val alpha = AndroidColor.alpha(pixel)
                if (alpha >= 200) {
                    val r = AndroidColor.red(pixel)
                    val g = AndroidColor.green(pixel)
                    val b = AndroidColor.blue(pixel)
                    fallbackR += r
                    fallbackG += g
                    fallbackB += b
                    fallbackCount++

                    AndroidColor.RGBToHSV(r, g, b, hsv)
                    val sat = hsv[1]
                    val value = hsv[2]
                    // Prefer moderately vibrant, non-extreme colors for a pleasant surface wash
                    if (sat >= 0.18f && value in 0.14f..0.92f) {
                        val valueWeight = 1.0 - kotlin.math.abs(value - 0.55) * 1.1
                        val weight = (sat.toDouble() * sat.toDouble()) * valueWeight.coerceAtLeast(0.15)
                        weightedR += r * weight
                        weightedG += g * weight
                        weightedB += b * weight
                        totalWeight += weight
                    }
                }
                x += stepX
            }
            y += stepY
        }

        val finalR: Int
        val finalG: Int
        val finalB: Int
        if (totalWeight > 0.05) {
            finalR = (weightedR / totalWeight).toInt().coerceIn(0, 255)
            finalG = (weightedG / totalWeight).toInt().coerceIn(0, 255)
            finalB = (weightedB / totalWeight).toInt().coerceIn(0, 255)
        } else if (fallbackCount > 0) {
            finalR = (fallbackR / fallbackCount).toInt().coerceIn(0, 255)
            finalG = (fallbackG / fallbackCount).toInt().coerceIn(0, 255)
            finalB = (fallbackB / fallbackCount).toInt().coerceIn(0, 255)
        } else {
            return null
        }

        // Clamp saturation slightly so neon covers remain refined and subtle
        val outHsv = FloatArray(3)
        AndroidColor.RGBToHSV(finalR, finalG, finalB, outHsv)
        outHsv[1] = min(outHsv[1], 0.65f)
        outHsv[2] = outHsv[2].coerceIn(0.28f, 0.78f)
        return AndroidColor.HSVToColor(255, outHsv)
    }

    private const val NO_COLOR = 0
}
