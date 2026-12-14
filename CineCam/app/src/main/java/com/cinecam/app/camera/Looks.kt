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
 * Design goals (dedicated-camera style rendering rather than phone style):
 *  - no crushed blacks, no clipped-looking highlights: gentle toe and long highlight roll-off
 *  - moderate mid-tone contrast instead of aggressive local "HDR" contrast
 *  - colour left mostly alone (Natural) or a very subtle warm-highlight / cool-shadow split (Cinematic)
 */
enum class Look(val key: String, val label: String) {
    NATURAL("natural", "NATURAL"),
    CINEMATIC("cinematic", "CINEMATIC"),
    FLAT("flat", "FLAT");

    fun next(): Look = entries[(ordinal + 1) % entries.size]

    companion object {
        fun from(key: String?): Look = entries.firstOrNull { it.key == key } ?: CINEMATIC
    }
}

private class LookParams(
    val logEncoding: Boolean,
    val logStrength: Double,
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

    private fun params(look: Look) = when (look) {
        Look.NATURAL -> LookParams(
            logEncoding = false, logStrength = 0.0,
            contrast = 0.07, gamma = 1.0, lift = 0.004, white = 0.995,
            shadowTint = doubleArrayOf(0.0, 0.0, 0.0),
            highlightTint = doubleArrayOf(0.0, 0.0, 0.0),
        )
        Look.CINEMATIC -> LookParams(
            logEncoding = false, logStrength = 0.0,
            contrast = 0.16, gamma = 1.05, lift = 0.022, white = 0.975,
            shadowTint = doubleArrayOf(-0.010, 0.002, 0.014),     // faint cool / teal shadows
            highlightTint = doubleArrayOf(0.010, 0.003, -0.010),  // faint warm highlights
        )
        Look.FLAT -> LookParams(
            logEncoding = true, logStrength = 60.0,
            contrast = 0.0, gamma = 1.0, lift = 0.035, white = 0.94,
            shadowTint = doubleArrayOf(0.0, 0.0, 0.0),
            highlightTint = doubleArrayOf(0.0, 0.0, 0.0),
        )
    }

    private fun srgbEncode(l: Double): Double =
        if (l <= 0.0031308) 12.92 * l else 1.055 * l.pow(1.0 / 2.4) - 0.055

    /** Linear scene value (0..1) -> display value (0..1), before colour tint. */
    private fun shape(x: Double, p: LookParams): Double {
        val v = if (p.logEncoding) ln(1.0 + p.logStrength * x) / ln(1.0 + p.logStrength) else srgbEncode(x)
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
