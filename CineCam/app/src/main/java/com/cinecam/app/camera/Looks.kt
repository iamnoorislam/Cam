package com.cinecam.app.camera

import android.hardware.camera2.params.TonemapCurve
import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * The "look" is our own tone + colour curve, handed to the camera's ISP through the standard
 * Camera2 TONEMAP_MODE_CONTRAST_CURVE control. It replaces the manufacturer's default tone curve
 * for the preview, the JPEG and the video, so what you see is what you record.
 *
 * Brightness with highlight control: the camera is told to expose about 1/3 stop darker
 * ([evBiasStops]), which keeps more highlight detail on the sensor. The curve then lifts shadows and
 * mid-tones with an exposure gain and compresses the top end with a filmic shoulder, so the picture
 * ends up brighter overall while skies and lamps roll off smoothly instead of clipping.
 */
enum class Look(val key: String, val label: String) {
    VIVID("vivid", "VIVID"),
    NATURAL("natural", "NATURAL"),
    CINEMATIC("cinematic", "CINEMATIC"),
    FLAT("flat", "FLAT");

    fun next(): Look = entries[(ordinal + 1) % entries.size]

    companion object {
        fun from(key: String?): Look = entries.firstOrNull { it.key == key } ?: VIVID
    }
}

private class LookParams(
    val logEncoding: Boolean,
    val logStrength: Double,
    /** Linear exposure gain applied before the shoulder. 1 = none. */
    val gain: Double,
    /** S-curve amount: 0 = none. End slopes become (1 - contrast), mid slope (1 + contrast). */
    val contrast: Double,
    /** >1 darkens mid-tones slightly, <1 brightens. */
    val gamma: Double,
    /** Output black level (lifted blacks = softer, filmic shadows). */
    val lift: Double,
    /** Output white level (<1 = highlights never hit pure digital white). */
    val white: Double,
    /** RGB offsets weighted toward shadows / highlights. */
    val shadowTint: DoubleArray,
    val highlightTint: DoubleArray,
)

object LookCurves {

    /** Exposure compensation (in stops) the camera should apply under this look for highlight headroom. */
    fun evBiasStops(look: Look): Double = if (look == Look.FLAT) 0.0 else -1.0 / 3.0

    private fun params(look: Look) = when (look) {
        Look.VIVID -> LookParams(
            logEncoding = false, logStrength = 0.0,
            gain = 1.75, contrast = 0.22, gamma = 0.97, lift = 0.0, white = 1.0,
            shadowTint = doubleArrayOf(0.0, 0.0, 0.0),
            highlightTint = doubleArrayOf(0.004, 0.002, -0.004),   // a hint of warmth in the highlights
        )
        Look.NATURAL -> LookParams(
            logEncoding = false, logStrength = 0.0,
            gain = 1.6, contrast = 0.10, gamma = 1.0, lift = 0.003, white = 0.995,
            shadowTint = doubleArrayOf(0.0, 0.0, 0.0),
            highlightTint = doubleArrayOf(0.0, 0.0, 0.0),
        )
        Look.CINEMATIC -> LookParams(
            logEncoding = false, logStrength = 0.0,
            gain = 1.5, contrast = 0.17, gamma = 1.0, lift = 0.014, white = 0.98,
            shadowTint = doubleArrayOf(-0.010, 0.002, 0.014),     // faint cool / teal shadows
            highlightTint = doubleArrayOf(0.010, 0.003, -0.010),  // faint warm highlights
        )
        Look.FLAT -> LookParams(
            logEncoding = true, logStrength = 60.0,
            gain = 1.0, contrast = 0.0, gamma = 1.0, lift = 0.035, white = 0.94,
            shadowTint = doubleArrayOf(0.0, 0.0, 0.0),
            highlightTint = doubleArrayOf(0.0, 0.0, 0.0),
        )
    }

    private fun srgbEncode(l: Double): Double =
        if (l <= 0.0031308) 12.92 * l else 1.055 * l.pow(1.0 / 2.4) - 0.055

    /**
     * Exposure gain k with a filmic (extended Reinhard) shoulder whose white point is chosen so that
     * scene white still maps to exactly 1.0: f(x) = a(1 + a/k²)/(1 + a), a = kx. Shadows are lifted by
     * k, highlights are squeezed smoothly instead of clipping.
     */
    private fun shoulder(x: Double, k: Double): Double {
        if (k <= 1.0001) return x
        val a = k * x
        return a * (1 + a / (k * k)) / (1 + a)
    }

    /** Linear scene value (0..1) -> display value (0..1), before colour tint. */
    private fun shape(x: Double, p: LookParams): Double {
        val lin = shoulder(x, p.gain)
        val v = if (p.logEncoding) ln(1.0 + p.logStrength * lin) / ln(1.0 + p.logStrength) else srgbEncode(lin)
        val s = v - p.contrast / (2 * PI) * sin(2 * PI * v)
        val g = s.coerceIn(0.0, 1.0).pow(p.gamma)
        return p.lift + (p.white - p.lift) * g
    }

    /** Builds a per-channel curve with up to 64 control points (fewer if the ISP supports fewer). */
    fun build(look: Look, maxPoints: Int): TonemapCurve? {
        if (maxPoints < 2) return null
        val n = min(maxPoints, 64)
        val p = params(look)
        val curves = Array(3) { FloatArray(n * 2) }
        val prev = DoubleArray(3)
        for (i in 0 until n) {
            val t = i.toDouble() / (n - 1)
            val x = t * t // more control points in the shadows, where the encoding curve is steepest
            val base = shape(x, p)
            val wShadow = (1 - base).pow(3)
            val wHigh = base.pow(3)
            for (c in 0..2) {
                var out = (base + p.shadowTint[c] * wShadow + p.highlightTint[c] * wHigh).coerceIn(0.0, 1.0)
                if (i > 0) out = max(out, prev[c]) // keep strictly monotonic
                prev[c] = out
                curves[c][2 * i] = x.toFloat()
                curves[c][2 * i + 1] = out.toFloat()
            }
        }
        return TonemapCurve(curves[0], curves[1], curves[2])
    }
}
