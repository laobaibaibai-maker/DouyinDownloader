package com.laobai.douyindl.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View

/**
 * 头像背后的柔光。同心径向渐变的中心亮、外圈透明，
 * 用来把纯色圆形图标从卡片背景里「托」起来，不加阴影也不会显平。
 */
class AvatarGlowView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var accentColor: Int = 0xFFFE2C55.toInt()

    fun setAccentColor(color: Int) {
        accentColor = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = minOf(width, height) * 0.5f
        if (radius <= 0f) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        paint.shader = RadialGradient(
            cx,
            cy,
            radius,
            intArrayOf(
                withAlpha(accentColor, 96),
                withAlpha(accentColor, 34),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, paint)
        paint.shader = null
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
}
