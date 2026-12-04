package io.github.soclear.oneuix.util

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import androidx.annotation.DrawableRes
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import io.github.soclear.oneuix.R

fun PackageManager.loadOneUiIcon(applicationInfo: ApplicationInfo): Drawable {
    val trayIcon = runCatching {
        javaClass.getMethod(
            "semGetApplicationIconForIconTray",
            ApplicationInfo::class.java,
            Int::class.javaPrimitiveType
        ).invoke(this, applicationInfo, 1) as? Drawable
    }.getOrNull()
    return trayIcon ?: applicationInfo.loadIcon(this)
}

fun Context.createPlaceholderCategoryIcon(
    @DrawableRes iconRes: Int = R.drawable.apps,
    sizePx: Int = 144,
): ImageBitmap {
    val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES
    val bgColor = if (isNight) 0xFF2D3138.toInt() else 0xFFE3E7EE.toInt()
    val fgColor = if (isNight) 0xFFB8C0CC.toInt() else 0xFF525A66.toInt()

    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
    val radius = sizePx * 0.28f
    canvas.drawRoundRect(RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), radius, radius, bgPaint)

    ContextCompat.getDrawable(this, iconRes)?.mutate()?.let { drawable ->
        drawable.setTint(fgColor)
        val inset = (sizePx * 0.25f).toInt()
        drawable.setBounds(inset, inset, sizePx - inset, sizePx - inset)
        drawable.draw(canvas)
    }
    return bitmap.asImageBitmap()
}
