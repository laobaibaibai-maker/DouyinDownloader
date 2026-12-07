package com.laobai.douyindl.ui

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.laobai.douyindl.BuildConfig
import com.laobai.douyindl.R
import kotlin.math.roundToInt

private const val REPO_URL = "https://github.com/laobaibaibai-maker/DouyinDownloader"
private const val RELEASE_URL = "$REPO_URL/releases/latest"
private const val COOLAPK_URL = "https://www.coolapk.com/u/7437070"
private const val GITHUB_URL = "https://github.com/laobaibaibai-maker"

/**
 * 关于弹窗。结构与 Galaxy Font 的关于页保持一致：
 * 柔光头像 → 名称 → 版本胶囊 → 作者 → 说明框 → 关注作者 → 功能按钮。
 *
 * 自绘而不用 MaterialAlertDialog：默认对话框的标题/内容边距会把这种
 * 「卡片 + 胶囊 + 双列按钮」的排版压扁，改成自定义 View 才能精确控制间距。
 */
fun AppCompatActivity.showAboutDialog() {
    val card = ContextCompat.getColor(this, R.color.card)
    val stroke = themeColor(com.google.android.material.R.attr.colorOutlineVariant, 0x22000000)
    val accent = themeColor(com.google.android.material.R.attr.colorPrimary, 0xFFFE2C55.toInt())
    val primaryText = themeColor(com.google.android.material.R.attr.colorOnSurface, 0xFF1B1B1F.toInt())
    val secondaryText = themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF6B6B72.toInt())
    val input = blend(withAlpha(accent, 0x0F), card)

    val dialog = Dialog(this)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(20), dp(22), dp(18))
        background = rounded(card, 28f, stroke)
    }

    // ---- 头像：柔光 + 图标 ----
    root.addView(FrameLayout(this).apply {
        clipChildren = false
        clipToPadding = false
        addView(AvatarGlowView(context).apply { setAccentColor(accent) },
            FrameLayout.LayoutParams(dp(108), dp(108), Gravity.CENTER))
        addView(ImageView(context).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.CENTER_CROP
            // 圆形遮罩：自适应图标本身是圆角方形，直接贴进去在卡片上会显得硬
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(card)
            }
            clipToOutline = true
        }, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
    }, LinearLayout.LayoutParams(dp(116), dp(112)).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        bottomMargin = dp(10)
    })

    root.addView(TextView(this).apply {
        text = getString(R.string.app_name)
        textSize = 20f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(primaryText)
    }, LinearLayout.LayoutParams(-1, -2))

    // ---- 版本胶囊 ----
    root.addView(TextView(this).apply {
        text = "版本 ${BuildConfig.VERSION_NAME}"
        textSize = 12.5f
        gravity = Gravity.CENTER
        setTextColor(secondaryText)
        background = rounded(input, 999f, stroke)
        setPadding(dp(13), dp(5), dp(13), dp(5))
    }, LinearLayout.LayoutParams(-2, -2).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        topMargin = dp(8)
    })

    root.addView(TextView(this).apply {
        text = "by laobai · 独立开发"
        textSize = 13.5f
        gravity = Gravity.CENTER
        setTextColor(secondaryText)
        setPadding(0, dp(8), 0, 0)
    }, LinearLayout.LayoutParams(-1, -2))

    // ---- 说明框 ----
    root.addView(TextView(this).apply {
        text = "把分享文案解析成无水印直链，由前台服务原样写入你选择的文件夹——" +
                "不转码、不加水印。\n" +
                "支持暂停 / 继续与 Range 断点续传，关屏、切后台、进程被杀后都能接着下。\n" +
                "无广告、无埋点、不收集任何数据，代码全部开源。"
        textSize = 12.8f
        gravity = Gravity.CENTER
        setTextColor(secondaryText)
        setLineSpacing(dp(3).toFloat(), 1f)
        background = rounded(input, 18f, stroke)
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })

    // ---- 关注作者 ----
    root.addView(TextView(this).apply {
        text = "关注作者"
        textSize = 13.5f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(primaryText)
    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })

    root.addView(LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(linkButton("酷安", accent, input, stroke) { openUrl(COOLAPK_URL) },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(6) })
        addView(linkButton("GitHub", accent, input, stroke) { openUrl(GITHUB_URL) },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(6) })
    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

    // ---- 使用说明 / 检查更新 ----
    root.addView(LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(actionButton("使用说明", false, accent, input, stroke) { openUrl("$REPO_URL#readme") },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(5) })
        addView(actionButton("检查更新", true, accent, input, stroke) { openUrl(RELEASE_URL) },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(5) })
    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

    dialog.setContentView(root)
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setDimAmount(0.32f)
    }
    dialog.show()
    dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(), -2)
}

// ---------------------------------------------------------------- 组件

private fun AppCompatActivity.linkButton(
    label: String,
    accent: Int,
    input: Int,
    stroke: Int,
    onClick: () -> Unit
): View = TextView(this).apply {
    text = label
    gravity = Gravity.CENTER
    textSize = 14.5f
    typeface = Typeface.DEFAULT_BOLD
    setTextColor(accent)
    background = rounded(input, 999f, stroke)
    isClickable = true
    isFocusable = true
    setOnClickListener { onClick() }
}

private fun AppCompatActivity.actionButton(
    label: String,
    filled: Boolean,
    accent: Int,
    input: Int,
    stroke: Int,
    onClick: () -> Unit
): View = TextView(this).apply {
    text = label
    gravity = Gravity.CENTER
    textSize = 14.5f
    typeface = Typeface.DEFAULT_BOLD
    setTextColor(if (filled) Color.WHITE else accent)
    background = rounded(if (filled) accent else input, 22f, if (filled) accent else stroke)
    isClickable = true
    isFocusable = true
    setOnClickListener { onClick() }
}

// ---------------------------------------------------------------- 工具

private fun AppCompatActivity.openUrl(url: String) {
    runCatching {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }.onFailure {
        Toast.makeText(this, "没有可用的浏览器", Toast.LENGTH_SHORT).show()
    }
}

private fun AppCompatActivity.dp(value: Int): Int =
    (value * resources.displayMetrics.density).roundToInt()

private fun AppCompatActivity.themeColor(attr: Int, fallback: Int): Int {
    val typed = android.util.TypedValue()
    return if (theme.resolveAttribute(attr, typed, true)) typed.data else fallback
}

private fun AppCompatActivity.rounded(fill: Int, radiusDp: Float, stroke: Int?): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fill)
        cornerRadius = dp(radiusDp.roundToInt()).toFloat()
        if (stroke != null) setStroke(1, stroke)
    }

private fun withAlpha(color: Int, alpha: Int): Int =
    Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

/** 半透明色叠到不透明底色上，结果仍是纯色（用于淡色填充） */
private fun blend(fg: Int, bg: Int): Int {
    val a = Color.alpha(fg) / 255f
    return Color.argb(
        255,
        (Color.red(fg) * a + Color.red(bg) * (1 - a)).roundToInt(),
        (Color.green(fg) * a + Color.green(bg) * (1 - a)).roundToInt(),
        (Color.blue(fg) * a + Color.blue(bg) * (1 - a)).roundToInt()
    )
}
