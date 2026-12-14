package com.cinecam.app.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.media.ExifInterface
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class BokehStyle(val key: String, val label: String, val hint: String) {
    SMOOTH("smooth", "SMOOTH", "Soft, even background blur"),
    CREAMY("creamy", "CREAMY", "Lens-like blur with round highlight bokeh"),
    BUBBLE("bubble", "BUBBLE", "Soap-bubble bokeh with bright rims"),
    SPIN("spin", "SPIN", "Background swirls around the subject"),
    ZOOM("zoom", "ZOOM", "Background rushes toward the subject"),
    COLOR_POINT("colorpoint", "COLOR POINT", "Subject in colour, background black & white"),
    STUDIO("studio", "STUDIO", "Dark studio backdrop");

    companion object {
        fun from(key: String?): BokehStyle = entries.firstOrNull { it.key == key } ?: CREAMY
    }
}

class PortraitResult(val jpeg: ByteArray, val personFound: Boolean)

/**
 * Software portrait mode: finds the person with ML Kit's on-device selfie segmentation, renders a
 * background effect at a working resolution (masked so the subject never bleeds into the blur),
 * then composites the full-resolution sharp subject on top with a feathered edge.
 */
object PortraitProcessor {

    private const val MAX_EDGE = 4096   // full-res output cap (≈12.5MP)
    private const val WORK_EDGE = 1024  // background effects are rendered at this size, then upscaled

    fun process(jpeg: ByteArray, style: BokehStyle, strength: Float, quality: Int): PortraitResult {
        val src = decodeUpright(jpeg)
        val fw = src.width
        val fh = src.height
        val s = min(1f, WORK_EDGE.toFloat() / max(fw, fh))
        val w = max(8, (fw * s).roundToInt())
        val h = max(8, (fh * s).roundToInt())
        val small = Bitmap.createScaledBitmap(src, w, h, true)

        val mask = segment(small)
        if (mask.average() < 0.01) {
            src.recycle(); small.recycle()
            return PortraitResult(jpeg, false)
        }
        refineMask(mask, w, h)

        val out = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val fullRect = Rect(0, 0, fw, fh)
        val filter = Paint(Paint.FILTER_BITMAP_FLAG)
        val k = strength.coerceIn(0f, 1f)

        when (style) {
            BokehStyle.COLOR_POINT -> {
                val p = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1f - k) })
                }
                canvas.drawBitmap(src, 0f, 0f, p)
            }
            BokehStyle.STUDIO -> {
                val dim = 0.30f * (1f - k)
                val p = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(dim, dim, dim, 1f) })
                }
                canvas.drawColor(0xFF000000.toInt())
                canvas.drawBitmap(blurred(small, mask, w, h, BokehStyle.SMOOTH, 0.5f), null, fullRect, p)
                // soft backlight behind the subject
                val (cx, cy) = centroid(mask, w, h)
                val glow = Paint().apply {
                    shader = RadialGradient(cx / s, cy / s, max(fw, fh) * 0.55f,
                        0x33FFFFFF, 0x00000000, Shader.TileMode.CLAMP)
                }
                canvas.drawRect(fullRect, glow)
            }
            else -> canvas.drawBitmap(blurred(small, mask, w, h, style, k), null, fullRect, filter)
        }

        // Subject: full-res photo with the (upscaled, feathered) mask as its alpha.
        val alpha = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
        val row = alpha.rowBytes
        val buf = ByteBuffer.allocate(row * h)
        for (y in 0 until h) for (x in 0 until w) {
            buf.put(y * row + x, (mask[y * w + x] * 255f).roundToInt().coerceIn(0, 255).toByte())
        }
        alpha.copyPixelsFromBuffer(buf)
        src.setHasAlpha(true)
        Canvas(src).drawBitmap(alpha, null, fullRect,
            Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) })
        canvas.drawBitmap(src, 0f, 0f, null)

        val bos = ByteArrayOutputStream(jpeg.size)
        out.compress(Bitmap.CompressFormat.JPEG, quality, bos)
        src.recycle(); small.recycle(); alpha.recycle(); out.recycle()
        return PortraitResult(bos.toByteArray(), true)
    }

    // ------------------------------------------------------------------ decode / segmentation

    private fun decodeUpright(jpeg: ByteArray): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_EDGE) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample; inMutable = true; inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            ?: throw IllegalStateException("JPEG decode failed")
        val deg = when (runCatching {
            ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (deg != 0f) {
            val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
            if (r !== bmp) bmp.recycle()
            bmp = r
        }
        if (!bmp.isMutable || bmp.config != Bitmap.Config.ARGB_8888) {
            val c = bmp.copy(Bitmap.Config.ARGB_8888, true); bmp.recycle(); bmp = c
        }
        return bmp
    }

    /** Person confidence (0..1) for every pixel of [bmp]. */
    private fun segment(bmp: Bitmap): FloatArray {
        val w = bmp.width
        val h = bmp.height
        val segmenter = Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .enableRawSizeMask()
                .build()
        )
        try {
            val m = Tasks.await(segmenter.process(InputImage.fromBitmap(bmp, 0)), 20, TimeUnit.SECONDS)
            val mw = m.width
            val mh = m.height
            val mb = m.buffer.duplicate().order(ByteOrder.nativeOrder())
            mb.rewind()
            val raw = FloatArray(mw * mh) { mb.float }
            // bilinear resample to w x h
            val out = FloatArray(w * h)
            for (y in 0 until h) {
                val fy = ((y + 0.5f) * mh / h - 0.5f).coerceIn(0f, (mh - 1).toFloat())
                val y0 = fy.toInt(); val y1 = min(y0 + 1, mh - 1); val ty = fy - y0
                for (x in 0 until w) {
                    val fx = ((x + 0.5f) * mw / w - 0.5f).coerceIn(0f, (mw - 1).toFloat())
                    val x0 = fx.toInt(); val x1 = min(x0 + 1, mw - 1); val tx = fx - x0
                    val a = raw[y0 * mw + x0] + (raw[y0 * mw + x1] - raw[y0 * mw + x0]) * tx
                    val b = raw[y1 * mw + x0] + (raw[y1 * mw + x1] - raw[y1 * mw + x0]) * tx
                    out[y * w + x] = a + (b - a) * ty
                }
            }
            return out
        } finally {
            segmenter.close()
        }
    }

    /** Tightens the soft model output into a clean edge, then feathers it slightly. */
    private fun refineMask(m: FloatArray, w: Int, h: Int) {
        for (i in m.indices) {
            val t = ((m[i] - 0.35f) / 0.4f).coerceIn(0f, 1f)
            m[i] = t * t * (3 - 2 * t)
        }
        val r = max(1, max(w, h) / 340)
        boxBlur(m, w, h, r)
        boxBlur(m, w, h, r)
    }

    private fun centroid(m: FloatArray, w: Int, h: Int): Pair<Float, Float> {
        var sx = 0.0; var sy = 0.0; var sw = 0.0
        for (y in 0 until h) for (x in 0 until w) {
            val v = m[y * w + x].toDouble(); sx += x * v; sy += y * v; sw += v
        }
        return if (sw < 1e-3) (w / 2f) to (h / 2f) else (sx / sw).toFloat() to (sy / sw).toFloat()
    }

    // ------------------------------------------------------------------ background blur

    /**
     * Background-only blur: every channel is premultiplied by background weight (1 - mask), so the
     * subject's colours never smear into the bokeh around it.
     */
    private fun blurred(small: Bitmap, mask: FloatArray, w: Int, h: Int, style: BokehStyle, strength: Float): Bitmap {
        val n = w * h
        val px = IntArray(n)
        small.getPixels(px, 0, w, 0, 0, w, h)
        val bloom = style == BokehStyle.CREAMY || style == BokehStyle.BUBBLE
        val gamma = if (bloom) 2.2f else 1f

        val r = FloatArray(n); val g = FloatArray(n); val b = FloatArray(n); val wt = FloatArray(n)
        for (i in 0 until n) {
            val c = px[i]
            var rr = ((c shr 16) and 255) / 255f
            var gg = ((c shr 8) and 255) / 255f
            var bb = (c and 255) / 255f
            if (bloom) {
                rr = rr.pow(gamma); gg = gg.pow(gamma); bb = bb.pow(gamma)
                // make specular highlights bloom into bright bokeh balls, like a real fast lens
                val lum = 0.2126f * rr + 0.7152f * gg + 0.0722f * bb
                val boost = 1f + 3f * ((lum - 0.55f) / 0.45f).coerceIn(0f, 1f).pow(2)
                rr *= boost; gg *= boost; bb *= boost
            }
            val bw = 1f - mask[i] * 0.98f
            r[i] = rr * bw; g[i] = gg * bw; b[i] = bb * bw; wt[i] = bw
        }

        val edge = max(w, h).toFloat()
        val radius = edge * (0.006f + 0.034f * strength)

        // Light pre-blur fills the gaps between the sparse kernel taps.
        val taps = 72
        val pre = max(1, (radius * sqrt(PI.toFloat() / taps) * 0.5f).roundToInt())
        for (a in arrayOf(r, g, b, wt)) boxBlur(a, w, h, pre)

        val outR = FloatArray(n); val outG = FloatArray(n); val outB = FloatArray(n)
        when (style) {
            BokehStyle.SPIN, BokehStyle.ZOOM -> {
                val (cx, cy) = centroid(mask, w, h)
                val steps = 28
                for (y in 0 until h) for (x in 0 until w) {
                    val dx = x - cx; val dy = y - cy
                    val d = sqrt(dx * dx + dy * dy)
                    var sr = 0f; var sg = 0f; var sb = 0f; var sw = 0f
                    if (style == BokehStyle.SPIN) {
                        val span = min(0.7f, radius * 2.2f / max(d, 1f))
                        val phi = atan2(dy, dx)
                        for (k in 0 until steps) {
                            val a = phi + (k / (steps - 1f) - 0.5f) * span
                            val sx = (cx + d * cos(a)).roundToInt().coerceIn(0, w - 1)
                            val sy = (cy + d * sin(a)).roundToInt().coerceIn(0, h - 1)
                            val j = sy * w + sx
                            sr += r[j]; sg += g[j]; sb += b[j]; sw += wt[j]
                        }
                    } else {
                        val amount = 0.04f + 0.22f * strength
                        for (k in 0 until steps) {
                            val t = 1f - amount * k / (steps - 1f)
                            val sx = (cx + dx * t).roundToInt().coerceIn(0, w - 1)
                            val sy = (cy + dy * t).roundToInt().coerceIn(0, h - 1)
                            val j = sy * w + sx
                            sr += r[j]; sg += g[j]; sb += b[j]; sw += wt[j]
                        }
                    }
                    resolve(x + y * w, sr, sg, sb, sw, r, g, b, wt, outR, outG, outB)
                }
            }
            else -> {
                // Vogel spiral covers a disc evenly with few taps.
                val ox = IntArray(taps); val oy = IntArray(taps); val ow = FloatArray(taps)
                for (k in 0 until taps) {
                    val rr = sqrt((k + 0.5f) / taps)
                    val a = k * 2.3999632f
                    ox[k] = (rr * radius * cos(a)).roundToInt()
                    oy[k] = (rr * radius * sin(a)).roundToInt()
                    ow[k] = when (style) {
                        BokehStyle.SMOOTH -> exp(-2.2f * rr * rr)
                        BokehStyle.BUBBLE -> 0.3f + 1.7f * rr * rr * rr
                        else -> 1f
                    }
                }
                for (y in 0 until h) for (x in 0 until w) {
                    var sr = 0f; var sg = 0f; var sb = 0f; var sw = 0f
                    for (k in 0 until taps) {
                        val sx = (x + ox[k]).coerceIn(0, w - 1)
                        val sy = (y + oy[k]).coerceIn(0, h - 1)
                        val j = sy * w + sx
                        val q = ow[k]
                        sr += r[j] * q; sg += g[j] * q; sb += b[j] * q; sw += wt[j] * q
                    }
                    resolve(x + y * w, sr, sg, sb, sw, r, g, b, wt, outR, outG, outB)
                }
            }
        }

        val inv = 1f / gamma
        val res = IntArray(n)
        for (i in 0 until n) {
            var rr = outR[i]; var gg = outG[i]; var bb = outB[i]
            if (bloom) {
                rr = rr.coerceAtLeast(0f).pow(inv); gg = gg.coerceAtLeast(0f).pow(inv); bb = bb.coerceAtLeast(0f).pow(inv)
            }
            res[i] = (0xFF shl 24) or
                ((rr * 255f).roundToInt().coerceIn(0, 255) shl 16) or
                ((gg * 255f).roundToInt().coerceIn(0, 255) shl 8) or
                (bb * 255f).roundToInt().coerceIn(0, 255)
        }
        return Bitmap.createBitmap(res, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Normalises a weighted sum; where only subject pixels were sampled, falls back to the local value. */
    private fun resolve(
        i: Int, sr: Float, sg: Float, sb: Float, sw: Float,
        r: FloatArray, g: FloatArray, b: FloatArray, wt: FloatArray,
        outR: FloatArray, outG: FloatArray, outB: FloatArray,
    ) {
        if (sw > 1e-4f) {
            outR[i] = sr / sw; outG[i] = sg / sw; outB[i] = sb / sw
        } else {
            val ww = max(wt[i], 1e-4f)
            outR[i] = r[i] / ww; outG[i] = g[i] / ww; outB[i] = b[i] / ww
        }
    }

    /** In-place separable box blur with edge clamping. */
    private fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int) {
        if (r < 1) return
        val tmp = FloatArray(max(w, h))
        val norm = 1f / (2 * r + 1)
        for (y in 0 until h) {
            val o = y * w
            var acc = 0f
            for (k in -r..r) acc += a[o + k.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[x] = acc * norm
                acc += a[o + min(x + r + 1, w - 1)] - a[o + max(x - r, 0)]
            }
            System.arraycopy(tmp, 0, a, o, w)
        }
        for (x in 0 until w) {
            var acc = 0f
            for (k in -r..r) acc += a[k.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                tmp[y] = acc * norm
                acc += a[min(y + r + 1, h - 1) * w + x] - a[max(y - r, 0) * w + x]
            }
            for (y in 0 until h) a[y * w + x] = tmp[y]
        }
    }
}
