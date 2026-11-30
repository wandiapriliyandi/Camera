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

    // Mask makers: WHITE = the preset/adjustment applies, BLACK = original
    // stays, grey = partial. Feathered gradients, Lightroom-style.
    fun linearMask(w: Int, h: Int, fromTop: Boolean): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val g = if (fromTop) LinearGradient(0f, 0f, 0f, h.toFloat(), Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP)
            else LinearGradient(0f, 0f, 0f, h.toFloat(), Color.TRANSPARENT, Color.WHITE, Shader.TileMode.CLAMP)
        Canvas(bmp).drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { shader = g })
        return bmp
    }

    fun radialMask(w: Int, h: Int, edges: Boolean): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val r = maxOf(w, h) * 0.72f
        val g = if (!edges) RadialGradient(w / 2f, h / 2f, r, Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP)
            else RadialGradient(w / 2f, h / 2f, r, Color.TRANSPARENT, Color.WHITE, Shader.TileMode.CLAMP)
        Canvas(bmp).drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { shader = g })
        return bmp
    }

    fun render(src: Bitmap, a: Adjust, watermark: String?, mask: Bitmap? = null): Bitmap {
        val filtered = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(buildMatrix(a)) }
        Canvas(filtered).drawBitmap(src, 0f, 0f, paint)
        var out = filtered
        if (mask != null) {
            val m = if (mask.width == src.width && mask.height == src.height) mask
                else Bitmap.createScaledBitmap(mask, src.width, src.height, true)
            val layer = filtered
            Canvas(layer).drawBitmap(m, 0f, 0f, Paint().apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            })
            val base = src.copy(Bitmap.Config.ARGB_8888, true)
            Canvas(base).drawBitmap(layer, 0f, 0f, null)
            out = base
        }
        val out2 = try { enhanceDetail(out) } catch (e: OutOfMemoryError) { out }
        if (out2 !== out) return finishRender(out2, watermark)
        if (watermark != null) {
            val tp = Paint().apply {
                color = Color.WHITE; textSize = src.width / 22f; isAntiAlias = true
                setShadowLayer(6f, 2f, 2f, Color.BLACK); typeface = Typeface.DEFAULT_BOLD
            }
            val tw = tp.measureText(watermark)
            Canvas(out).drawText(watermark, src.width - tw - src.width * 0.03f, src.height - src.height * 0.03f, tp)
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

    // Zoom-safe output (Wandi's definition of "detail"): NO sharpening and
    // NO contrast tricks - the photo stays natural. The saved picture is
    // upscaled SMOOTHLY in two steps to 8000 px on the long side, so when
    // the viewer zooms in, the image does not break into blocks.
    fun enhanceDetail(srcBmp: Bitmap): Bitmap {
        // Wandi's core rule: the photo must stay SMOOTH (halus) when it is
        // zoomed digitally up to 8x - never blocky. So the saved photo is
        // upscaled 3x per side (2448x3264 -> 7344x9792 on his phone): at 8x
        // zoom the viewed piece is still ~900x1200 px, about screen size.
        // Safety caps stay: long side max 12000 px, total max ~80 MP
        // (bigger bitmaps crash the phone's memory).
        // A light smoothing blend at the end removes block edges - smooth,
        // not sharp: upscaling cannot invent real detail.
        val longSide = maxOf(srcBmp.width, srcBmp.height)
        var target = minOf(3.0 * longSide, 12000.0)
        val pxAtTarget = (srcBmp.width * (target / longSide)) * (srcBmp.height * (target / longSide))
        if (pxAtTarget > 80000000.0) target *= kotlin.math.sqrt(80000000.0 / pxAtTarget)
        if (target <= longSide * 1.03) return srcBmp
        val f = target / longSide
        val tw = (srcBmp.width * f).toInt(); val th = (srcBmp.height * f).toInt()
        // One-step scaling for big outputs keeps peak memory lower.
        val scaled = if (tw.toLong() * th > 40000000L) {
            Bitmap.createScaledBitmap(srcBmp, tw, th, true)
        } else {
            val sf = kotlin.math.sqrt(f)
            val mid = Bitmap.createScaledBitmap(srcBmp, (srcBmp.width * sf).toInt(), (srcBmp.height * sf).toInt(), true)
            Bitmap.createScaledBitmap(mid, tw, th, true)
        }
        if (f >= 1.4) {
            try {
                val half = Bitmap.createScaledBitmap(scaled, maxOf(1, tw / 2), maxOf(1, th / 2), true)
                val paint = Paint().apply { alpha = 70; isFilterBitmap = true }
                Canvas(scaled).drawBitmap(half, null, Rect(0, 0, tw, th), paint)
                half.recycle()
            } catch (e: Exception) { }
        }
        return scaled
    }
}
