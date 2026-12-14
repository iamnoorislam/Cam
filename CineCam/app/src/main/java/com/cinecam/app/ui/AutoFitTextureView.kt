package com.cinecam.app.ui

import android.content.Context
import android.util.AttributeSet
import android.view.TextureView

/** TextureView that keeps a fixed aspect ratio and fits inside the space it is given. */
class AutoFitTextureView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0,
) : TextureView(context, attrs, defStyle) {

    private var ratioW = 0
    private var ratioH = 0

    fun setAspectRatio(w: Int, h: Int) {
        if (w == ratioW && h == ratioH) return
        ratioW = w; ratioH = h
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        if (ratioW == 0 || ratioH == 0) {
            setMeasuredDimension(w, h)
        } else if (w.toLong() * ratioH <= h.toLong() * ratioW) {
            setMeasuredDimension(w, (w.toLong() * ratioH / ratioW).toInt())
        } else {
            setMeasuredDimension((h.toLong() * ratioW / ratioH).toInt(), h)
        }
    }
}
