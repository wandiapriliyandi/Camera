package com.wandi.camera

import android.graphics.*

object FilterEngine {
    val presets: List<Pair<String, Adjust>> = listOf(
        "Normal" to Adjust(),
        "Vivid" to Adjust(5, 25, 45, 0, 0, 0),
        "Warm" to Adjust(5, 5, 10, 55, 0, 0),
        "Cool" to Adjust(0, 5, 5, -55, 0, 0),
        "B&W" to Adjust(0, 15, -100, 0, 0, 0),
        "Vintage" to Adjust(5, -10, -25, 35, 0, 35),
        "Fade" to Adjust(10, -25, -15, 0, 0, 55),
        "Drama" to Adjust(-5, 45, -10, 0, 0, 0),
        "Soft" to Adjust(15, -15, 5, 10, 0, 20),
        "Sunset" to Adjust(5, 10, 25, 70, 10, 0),
        "Forest" to Adjust(0, 10, 20, -15, 25, 0),
        "Food" to Adjust(10, 15, 35, 25, 0, 0),
        "Portrait" to Adjust(10, 0, -5, 15, 5, 10),
        "Night" to Adjust(25, 10, 10, -20, 0, 0),
        "Mono Fade" to Adjust(10, 0, -100, 0, 0, 40),
        "Golden" to Adjust(10, 5, 15, 85, 0, 5)
    )

    fun buildMatrix(a: Adjust): ColorMatrix {
        val m = ColorMatrix()
        m.setSaturation(1f + a.saturation / 100f)
        val c = 1f + a.contrast / 100f
        val off = (-0.5f * c + 0.5f) * 255f + a.brightness * 2.55f + a.fade * 0.55f
        val fadeScale = 1f - a.fade / 100f * 0.25f
        m.postConcat(ColorMatrix(floatArrayOf(
            c * fadeScale, 0f, 0f, 0f, off,
            0f, c * fadeScale, 0f, 0f, off,
            0f, 0f, c * fadeScale, 0f, off,
            0f, 0f, 0f, 1f, 0f)))
        val w = a.warmth / 200f
        val t = a.tint / 200f
        m.postConcat(ColorMatrix(floatArrayOf(
            1f + w - t / 2, 0f, 0f, 0f, 0f,
            0f, 1f + t, 0f, 0f, 0f,
            0f, 0f, 1f - w - t / 2, 0f, 0f,
            0f, 0f, 0f, 1f, 0f)))
        return m
    }

    fun render(src: Bitmap, a: Adjust, watermark: String?): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(buildMatrix(a)) }
        canvas.drawBitmap(src, 0f, 0f, paint)
        val out2 = try { enhanceDetail(out) } catch (e: OutOfMemoryError) { out }
        if (out2 !== out) return finishRender(out2, watermark)
        if (watermark != null) {
            val tp = Paint().apply {
                color = Color.WHITE; textSize = src.width / 22f; isAntiAlias = true
                setShadowLayer(6f, 2f, 2f, Color.BLACK); typeface = Typeface.DEFAULT_BOLD
            }
            val tw = tp.measureText(watermark)
            canvas.drawText(watermark, src.width - tw - src.width * 0.03f, src.height - src.height * 0.03f, tp)
        }
        return out
    }

    private fun finishRender(bmp: Bitmap, watermark: String?): Bitmap {
        if (watermark == null) return bmp
        val canvas = Canvas(bmp)
        val tp = Paint().apply {
            color = Color.WHITE; textSize = bmp.width / 22f; isAntiAlias = true
            setShadowLayer(6f, 2f, 2f, Color.BLACK); typeface = Typeface.DEFAULT_BOLD
        }
        val tw = tp.measureText(watermark)
        canvas.drawText(watermark, bmp.width - tw - bmp.width * 0.03f, bmp.height - bmp.height * 0.03f, tp)
        return bmp
    }

    // Detail trick for phone cameras ("Detail 4x"): two unsharp-mask passes
    // (fine edges + local contrast) so the photo stays clear when zoomed,
    // Output size is normalised to 4K class (4000 px long side).
    private fun unsharp(srcBmp: Bitmap, divisor: Int, amount: Float): Bitmap {
        val w = srcBmp.width; val h = srcBmp.height
        val small = Bitmap.createScaledBitmap(srcBmp, maxOf(1, w / divisor), maxOf(1, h / divisor), true)
        val blur = Bitmap.createScaledBitmap(small, w, h, true)
        val sp = IntArray(w * h); val bp = IntArray(w * h)
        srcBmp.getPixels(sp, 0, w, 0, 0, w, h)
        blur.getPixels(bp, 0, w, 0, 0, w, h)
        for (i in sp.indices) {
            val sv = sp[i]; val bv = bp[i]
            val sr = (sv shr 16) and 0xFF; val sg = (sv shr 8) and 0xFF; val sb = sv and 0xFF
            val br = (bv shr 16) and 0xFF; val bg = (bv shr 8) and 0xFF; val bb = bv and 0xFF
            val r = (sr + amount * (sr - br)).toInt().coerceIn(0, 255)
            val g = (sg + amount * (sg - bg)).toInt().coerceIn(0, 255)
            val bl = (sb + amount * (sb - bb)).toInt().coerceIn(0, 255)
            sp[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(sp, 0, w, 0, 0, w, h)
        return out
    }

    // Gentle denoise: blend the photo with a soft-blurred copy to calm the
    // sensor grain BEFORE sharpening (strong sharpening alone amplified the
    // indoor noise and made v1.1.6 photos look worse - Wandi's test).
    private fun denoise(srcBmp: Bitmap): Bitmap {
        val w = srcBmp.width; val h = srcBmp.height
        val small = Bitmap.createScaledBitmap(srcBmp, maxOf(1, w / 10), maxOf(1, h / 10), true)
        val blur = Bitmap.createScaledBitmap(small, w, h, true)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawBitmap(srcBmp, 0f, 0f, null)
        val paint = Paint().apply { alpha = 90 }
        canvas.drawBitmap(blur, 0f, 0f, paint)
        return out
    }

    fun enhanceDetail(srcBmp: Bitmap): Bitmap {
        var bmp = denoise(srcBmp)
        bmp = unsharp(bmp, 8, 0.55f)
        // Output size stays 4K class: long side normalised to 4000 px
        // (up if the sensor photo is smaller, down if it is bigger).
        val longSide = maxOf(bmp.width, bmp.height)
        val f = 4000.0 / longSide
        if (f < 0.97 || f > 1.03) {
            val fc = minOf(4.0, f)
            bmp = Bitmap.createScaledBitmap(bmp, (bmp.width * fc).toInt(), (bmp.height * fc).toInt(), true)
        }
        return bmp
    }
}
