package io.github.techsubodh.storage.saf

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Composites an MT Manager-style folder icon with the matching app's launcher
 * icon overlaid as a crisp rounded-square badge in the bottom-right corner.
 *
 * Intended to be called strictly on background threads; callers cache the
 * returned [Drawable] in their LRU cache.
 */
object PackageFolderIconCompositor {

    private const val BADGE_SIZE_RATIO = 0.47f
    private const val BADGE_CORNER_RATIO = 0.24f

    /**
     * Loads the installed application icon for [packageName] without throwing.
     * Returns `null` when the package is not installed or its icon cannot be loaded.
     */
    @JvmStatic
    fun loadAppIcon(context: Context?, packageName: String?): Drawable? {
        if (context == null || packageName.isNullOrBlank()) return null
        return try {
            val pm: PackageManager = context.packageManager
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            pm.getApplicationIcon(appInfo)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Renders [baseFolder] at [targetPx] with [appIcon] neatly badged in the
     * bottom-right corner (~47% of folder size) with clean padding and border.
     *
     * Never recycles caller-owned bitmaps or mutates shared constant states.
     */
    @JvmStatic
    @JvmOverloads
    fun compose(
        resources: Resources?,
        baseFolder: Drawable?,
        appIcon: Drawable?,
        targetPx: Int,
        isDarkTheme: Boolean = true,
    ): Drawable? {
        if (resources == null || baseFolder == null || appIcon == null) return null
        val density = max(1f, resources.displayMetrics.density)
        val canvasSize = min(192, max(72, targetPx))

        var out: Bitmap? = null
        var badgeBmp: Bitmap? = null
        return try {
            out = Bitmap.createBitmap(canvasSize, canvasSize, Bitmap.Config.ARGB_8888)
            out.density = resources.displayMetrics.densityDpi
            val canvas = Canvas(out)

            // 1. Standard folder icon occupying full canvas so row alignment matches normal folders.
            val folderCopy = cloneDrawable(resources, baseFolder)
            folderCopy.setBounds(0, 0, canvasSize, canvasSize)
            folderCopy.draw(canvas)

            // 2. Crisp rounded-square app icon badge (~47%) anchored at bottom-right corner.
            val badgeSize = max(24, (canvasSize * BADGE_SIZE_RATIO).roundToInt())
            val badgeMargin = max(0, (density * 0.5f).roundToInt())
            val badgeRight = canvasSize - badgeMargin
            val badgeBottom = canvasSize - badgeMargin
            val badgeLeft = max(0, badgeRight - badgeSize)
            val badgeTop = max(0, badgeBottom - badgeSize)
            val actualBadgeW = badgeRight - badgeLeft
            val actualBadgeH = badgeBottom - badgeTop
            val badgeRadius = min(actualBadgeW, actualBadgeH) * BADGE_CORNER_RATIO

            // Soft backing frame separates the badge cleanly from dark and light folder icons.
            val borderPad = max(1f, density * 0.9f)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (isDarkTheme) 0xFF23262C.toInt() else Color.WHITE
            }
            val bgRect = RectF(
                max(0f, badgeLeft - borderPad),
                max(0f, badgeTop - borderPad),
                min(canvasSize.toFloat(), badgeRight + borderPad * 0.4f),
                min(canvasSize.toFloat(), badgeBottom + borderPad * 0.4f),
            )
            canvas.drawRoundRect(bgRect, badgeRadius + borderPad, badgeRadius + borderPad, bgPaint)

            // Render badge clipped cleanly to a rounded square.
            badgeBmp = Bitmap.createBitmap(actualBadgeW, actualBadgeH, Bitmap.Config.ARGB_8888)
            val badgeCanvas = Canvas(badgeBmp)
            val clipPath = Path().apply {
                addRoundRect(
                    RectF(0f, 0f, actualBadgeW.toFloat(), actualBadgeH.toFloat()),
                    badgeRadius,
                    badgeRadius,
                    Path.Direction.CW,
                )
            }
            badgeCanvas.clipPath(clipPath)
            val iconCopy = cloneDrawable(resources, appIcon)
            iconCopy.setBounds(0, 0, actualBadgeW, actualBadgeH)
            iconCopy.draw(badgeCanvas)

            val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(badgeBmp, badgeLeft.toFloat(), badgeTop.toFloat(), bmpPaint)
            badgeBmp.recycle()
            badgeBmp = null

            // Subtle crisp hairline border keeps edge sharp on similar-colored icons.
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = max(0.8f, density * 0.7f)
                color = if (isDarkTheme) 0x38FFFFFF else 0x26000000
            }
            val badgeRect = RectF(
                badgeLeft.toFloat(),
                badgeTop.toFloat(),
                badgeRight.toFloat(),
                badgeBottom.toFloat(),
            )
            canvas.drawRoundRect(badgeRect, badgeRadius, badgeRadius, strokePaint)

            BitmapDrawable(resources, out)
        } catch (_: Throwable) {
            if (badgeBmp != null && !badgeBmp.isRecycled) badgeBmp.recycle()
            if (out != null && !out.isRecycled) out.recycle()
            null
        }
    }

    private fun cloneDrawable(resources: Resources, drawable: Drawable): Drawable {
        return drawable.constantState?.newDrawable(resources)?.mutate() ?: drawable.mutate()
    }
}
