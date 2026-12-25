package io.github.techsubodh.storage.saf

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import com.honey.product.R
import io.github.techsubodh.ui.common.theme.ThemeRegistry
import io.github.techsubodh.ui.common.util.AppFont

/**
 * Clean, theme-aware custom Material dialog shown when Android system
 * restrictions block reading or modifying a specific `Android/data/<pkg>` or
 * `Android/obb/<pkg>` folder.
 *
 * Replaces the legacy package-picker popup completely (no EditText, no app list).
 */
object AndroidDataSafDialog {

    /**
     * Java-friendly callback for launching a SAF `ACTION_OPEN_DOCUMENT_TREE` intent
     * along with the exact document ID requested (for validation on return).
     */
    fun interface SafRequestCallback {
        fun onLaunch(intent: Intent, requestedDocId: String)
    }

    /**
     * Shows the polished custom "Access Restricted" dialog matching SB Manager's
     * active dark or light theme.
     *
     * @param activity host activity
     * @param folderPath tapped package folder path (used when optional `TRY SAF` is clicked)
     * @param onShizuku invoked when the user taps `SHIZUKU`
     * @param onTrySaf optional callback to launch `ACTION_OPEN_DOCUMENT_TREE` directly for [folderPath];
     *                 shown only when non-null and DocumentsUI is not marked permanently blocked
     * @param onClose optional callback invoked when the dialog is closed
     */
    @JvmStatic
    @JvmOverloads
    fun showAccessRestrictedDialog(
        activity: AppCompatActivity?,
        folderPath: String?,
        onShizuku: Runnable?,
        onTrySaf: SafRequestCallback? = null,
        onClose: Runnable? = null,
    ): AlertDialog? {
        if (activity == null || activity.isFinishing || activity.isDestroyed) return null

        val isDark = ThemeRegistry.isDarkTheme(activity)
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()
        fun dpf(v: Float): Float = v * density

        val surfaceColor = resolveDialogSurfaceColor(activity, isDark)
        val titleColor = MaterialColors.getColor(
            activity,
            com.google.android.material.R.attr.colorOnSurface,
            if (isDark) 0xFFEAECEF.toInt() else 0xFF1A1C1E.toInt(),
        )
        val mutedColor = MaterialColors.getColor(
            activity,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            if (isDark) 0xFFAAB2BC.toInt() else 0xFF5A616A.toInt(),
        )
        val accentColor = MaterialColors.getColor(
            activity,
            com.google.android.material.R.attr.colorPrimary,
            if (isDark) 0xFF8AB4F8.toInt() else 0xFF1A73E8.toInt(),
        )
        val badgeBgColor = if (isDark) {
            ColorUtils.blendARGB(surfaceColor, Color.WHITE, 0.08f)
        } else {
            ColorUtils.blendARGB(surfaceColor, Color.BLACK, 0.06f)
        }
        val strokeColor = if (isDark) 0x1AFFFFFF else 0x14000000

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(24f)
                setColor(surfaceColor)
                setStroke(maxOf(1, dp(1)), strokeColor)
            }
        }

        // Title
        val titleView = TextView(activity).apply {
            text = activity.getString(R.string.saf_access_restricted_title)
            setTextColor(titleColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        }
        AppFont.applyTo(titleView)
        card.addView(
            titleView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Subtle muted version badge
        val releaseLabel = AndroidDataSafManager.formatAndroidVersionLabel(Build.VERSION.RELEASE)
        val badgeView = TextView(activity).apply {
            text = activity.getString(R.string.saf_access_restricted_badge, releaseLabel)
            setTextColor(mutedColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(999f)
                setColor(badgeBgColor)
            }
        }
        AppFont.applyTo(badgeView)
        card.addView(
            badgeView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(16)
            },
        )

        // Scrollable message body so compact screens never clip text or buttons.
        val bodyText = buildStyledBody(activity)
        val bodyView = TextView(activity).apply {
            text = bodyText
            setTextColor(ColorUtils.setAlphaComponent(titleColor, if (isDark) 220 else 230))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dpf(3f), 1.08f)
        }
        AppFont.applyTo(bodyView)
        val scrollView = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(
                bodyView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        card.addView(
            scrollView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply {
                bottomMargin = dp(20)
            },
        )

        // Action row: optional subtle TRY SAF on the left, CLOSE + SHIZUKU on the right.
        val canOfferSaf = onTrySaf != null &&
            !AndroidDataSafManager.isSafBlockedByOs(activity) &&
            AndroidDataSafManager.isDocumentsPickerAvailable(activity) &&
            !folderPath.isNullOrBlank()

        val buttonRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dialogHolder = arrayOfNulls<AlertDialog>(1)

        if (canOfferSaf) {
            val trySafBtn = createActionTextView(
                activity = activity,
                label = activity.getString(R.string.saf_access_restricted_try_saf),
                textColor = mutedColor,
                bold = false,
                dp = ::dp,
                dpf = ::dpf,
            )
            trySafBtn.setOnClickListener {
                dialogHolder[0]?.dismiss()
                val docId = AndroidDataSafManager.targetPackageDocumentId(folderPath)
                onTrySaf.onLaunch(AndroidDataSafManager.createOpenDocumentTreeIntent(docId), docId)
            }
            buttonRow.addView(
                trySafBtn,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        buttonRow.addView(
            View(activity),
            LinearLayout.LayoutParams(0, 0, 1f),
        )

        val closeBtn = createActionTextView(
            activity = activity,
            label = activity.getString(R.string.saf_access_restricted_close),
            textColor = mutedColor,
            bold = true,
            dp = ::dp,
            dpf = ::dpf,
        )
        closeBtn.setOnClickListener {
            dialogHolder[0]?.dismiss()
            onClose?.run()
        }
        buttonRow.addView(
            closeBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(8)
            },
        )

        val shizukuBtn = createActionTextView(
            activity = activity,
            label = activity.getString(R.string.saf_access_restricted_shizuku),
            textColor = accentColor,
            bold = true,
            dp = ::dp,
            dpf = ::dpf,
        )
        shizukuBtn.setOnClickListener {
            dialogHolder[0]?.dismiss()
            onShizuku?.run()
        }
        buttonRow.addView(
            shizukuBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        card.addView(
            buttonRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val dialog = AlertDialog.Builder(activity)
            .setView(card)
            .setCancelable(true)
            .create()
        dialogHolder[0] = dialog
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()
        return dialog
    }

    private fun resolveDialogSurfaceColor(activity: AppCompatActivity, isDark: Boolean): Int {
        val fallback = if (isDark) 0xFF1F2329.toInt() else 0xFFF7F9FC.toInt()
        val resolved = MaterialColors.getColor(
            activity,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
            fallback,
        )
        return if (isDark) {
            // Keep dark surfaces soft and low-glare rather than pure black.
            if (ColorUtils.calculateLuminance(resolved) < 0.005) 0xFF1E2228.toInt() else resolved
        } else {
            resolved
        }
    }

    private fun buildStyledBody(activity: AppCompatActivity): CharSequence {
        val intro = activity.getString(R.string.saf_access_restricted_intro)
        val unlockHeader = activity.getString(R.string.saf_access_restricted_unlock_header)
        val shizukuTitle = activity.getString(R.string.saf_access_restricted_shizuku_title)
        val shizukuDesc = activity.getString(R.string.saf_access_restricted_shizuku_desc)
        val rootTitle = activity.getString(R.string.saf_access_restricted_root_title)
        val rootDesc = activity.getString(R.string.saf_access_restricted_root_desc)

        return SpannableStringBuilder().apply {
            append(intro)
            append("\n\n")
            append(unlockHeader)
            append("\n\n")
            val sStart = length
            append(shizukuTitle)
            setSpan(StyleSpan(Typeface.BOLD), sStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append("\n")
            append(shizukuDesc)
            append("\n\n")
            val rStart = length
            append(rootTitle)
            setSpan(StyleSpan(Typeface.BOLD), rStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append("\n")
            append(rootDesc)
        }
    }

    private fun createActionTextView(
        activity: AppCompatActivity,
        label: String,
        textColor: Int,
        bold: Boolean,
        dp: (Int) -> Int,
        dpf: (Float) -> Float,
    ): TextView {
        val outValue = TypedValue()
        activity.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)
        return TextView(activity).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            isAllCaps = true
            letterSpacing = 0.04f
            if (bold) {
                typeface = Typeface.create(typeface, Typeface.BOLD)
            }
            gravity = Gravity.CENTER
            minHeight = dp(40)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            isClickable = true
            isFocusable = true
            if (outValue.resourceId != 0) {
                setBackgroundResource(outValue.resourceId)
            } else {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpf(12f)
                    setColor(Color.TRANSPARENT)
                }
            }
            AppFont.applyTo(this)
        }
    }
}
