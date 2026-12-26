package io.github.techsubodh.splash

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import androidx.core.graphics.ColorUtils
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Hardware-accelerated Canvas + Path launch animation overlay driven live by
 * [RemoteLaunchConfig]. Renders the exact SB Manager vector layers:
 * - Optional cyan iris flood background transition
 * - Outer orbital accent ring sweep & fade
 * - Squircle icon backing with soft elevation shadow
 * - Isolated clipped `coralCard` (fan-out + rotation), `grayCard` (spring rise),
 *   and `bug` (peek bounce + eye blink)
 * - Unclipped `folder` (squash-and-stretch spring landing) + `S` & `B` stroke draw
 * - Diagonal glass sheen sweep clipped to the squircle
 * - Optional `appTitle` & `subtitle` wordmark reveal
 * - Smooth 300ms exit zoom + fade out and self-removal from parent
 */
@SuppressLint("ViewConstructor")
class SbLaunchOverlayView @JvmOverloads constructor(
    context: Context,
    private val config: RemoteLaunchConfig,
    private val onFinished: (() -> Unit)? = null,
) : View(context) {

    private val startBgColor = parseColorSafe(config.splashStartBg, 0xFF121820.toInt())
    private val floodBgColor = parseColorSafe(config.splashFloodBg, 0xFF01E0EE.toInt())
    private val textPrimaryColor = parseColorSafe(config.textPrimary, 0xFFF8FAFC.toInt())
    private val textMutedColor = parseColorSafe(config.textMuted, 0xFF7DD3FC.toInt())
    private val accentRingColor = parseColorSafe(config.accentRing, 0xFF01E0EE.toInt())

    private val iconBgColor = parseColorSafe(config.colors.background, 0xFF01E0EE.toInt())
    private val folderColor = parseColorSafe(config.colors.folder, 0xFF474747.toInt())
    private val grayCardColor = parseColorSafe(config.colors.grayCard, 0xFFD4D4D4.toInt())
    private val coralCardColor = parseColorSafe(config.colors.coralCard, 0xFFFF8A65.toInt())
    private val bugColor = parseColorSafe(config.colors.bug, 0xFF5B85FA.toInt())
    private val inkColor = parseColorSafe(config.colors.ink, Color.WHITE)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textPrimaryColor
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textMutedColor
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    // Pre-built vector geometry in 108x108 viewport coordinates (zero allocation in onDraw).
    private val squirclePath = buildSquirclePath()
    private val cardsClipRect = RectF(10f, 0f, 98f, 55f)
    private val coralPath = buildCoralCardPath()
    private val grayPath = buildGrayCardPath()
    private val folderPath = buildFolderPath()
    private val bugBodyOval = RectF(37.8f, 26.0f, 53.0f, 42.4f)
    private val orbitOval = RectF(18f, 18f, 90f, 90f)
    private val antennaPath = Path().apply {
        moveTo(42.2f, 27.0f)
        lineTo(39.2f, 22.8f)
        moveTo(48.6f, 27.0f)
        lineTo(51.6f, 22.8f)
    }
    private val legsPath = Path().apply {
        moveTo(38.6f, 30.6f); lineTo(34.8f, 29.0f)
        moveTo(38.0f, 34.0f); lineTo(33.8f, 34.0f)
        moveTo(38.6f, 37.4f); lineTo(34.8f, 39.0f)
        moveTo(52.2f, 30.6f); lineTo(56.0f, 29.0f)
        moveTo(52.8f, 34.0f); lineTo(57.0f, 34.0f)
        moveTo(52.2f, 37.4f); lineTo(56.0f, 39.0f)
    }
    private val letterSFull = buildLetterSPath()
    private val letterBStem = buildLetterBStemPath()
    private val letterBBar = buildLetterBBarPath()
    private val measureS = PathMeasure(letterSFull, false)
    private val measureBStem = PathMeasure(letterBStem, false)
    private val measureBBar = PathMeasure(letterBBar, false)
    private val partialS = Path()
    private val partialBStem = Path()
    private val partialBBar = Path()
    private val sheenMatrix = Matrix()
    private val sheenShader = LinearGradient(
        -28f, -10f, 28f, 10f,
        intArrayOf(
            Color.TRANSPARENT,
            ColorUtils.setAlphaComponent(Color.WHITE, 115),
            Color.TRANSPARENT,
        ),
        floatArrayOf(0f, 0.5f, 1f),
        Shader.TileMode.CLAMP,
    )

    private var progress = 0f
    private var exitProgress = 0f
    private var mainAnimator: ValueAnimator? = null
    private var exitAnimator: ValueAnimator? = null
    private var finished = false

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        isClickable = true
        isFocusable = true
        sheenPaint.shader = sheenShader
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    /** Starts the launch animation sequence once. */
    fun start() {
        if (mainAnimator != null || finished) return
        val effectiveDuration = (config.durationMs / config.speed.coerceAtLeast(0.5f))
            .toLong()
            .coerceIn(500L, 3500L)
        mainAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = effectiveDuration
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                progress = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (config.exitEnabled) {
                        startExit()
                    } else {
                        finishAndRemove()
                    }
                }
            })
            start()
        }
    }

    private fun startExit() {
        if (finished || exitAnimator != null) return
        exitAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                exitProgress = anim.animatedValue as Float
                alpha = 1f - exitProgress
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    finishAndRemove()
                }
            })
            start()
        }
    }

    private fun finishAndRemove() {
        if (finished) return
        finished = true
        cancelAnimators()
        (parent as? ViewGroup)?.removeView(this)
        onFinished?.invoke()
    }

    private fun cancelAnimators() {
        mainAnimator?.cancel()
        mainAnimator = null
        exitAnimator?.cancel()
        exitAnimator = null
    }

    override fun onDetachedFromWindow() {
        cancelAnimators()
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent?): Boolean = true

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w * 0.5f
        val cy = h * (if (config.wordmarkEnabled) 0.45f else 0.5f)
        val t = progress
        val overshoot = config.overshoot

        // 1. Base background & optional cyan iris flood reveal.
        canvas.drawColor(startBgColor)
        if (config.irisEnabled) {
            val irisT = segment(t, 0.04f, 0.72f)
            val irisEased = easeInOutCubic(irisT)
            val maxR = hypot(max(cx, w - cx), max(cy, h - cy))
            val radius = maxR * irisEased
            if (radius > 1f) {
                fillPaint.color = ColorUtils.setAlphaComponent(
                    floodBgColor,
                    (230f * (1f - 0.85f * irisEased)).toInt().coerceIn(0, 255),
                )
                canvas.drawCircle(cx, cy, radius, fillPaint)
            }
        }

        // Compute icon box size cleanly for phones & tablets.
        val iconDp = min(w, h) * 0.34f
        val exitZoom = if (config.exitEnabled) 1f + 0.14f * exitProgress else 1f
        val unitScale = (iconDp / 108f) * exitZoom

        // 2. Outer orbital cyan arc sweep & fade (independent of squircle scale).
        if (config.orbitArcEnabled) {
            val arcDraw = easeInOutCubic(segment(t, 0.0f, 0.60f))
            val arcFade = 1f - easeOutCubic(segment(t, 0.60f, 0.80f))
            if (arcDraw > 0f && arcFade > 0.01f) {
                canvas.save()
                canvas.translate(cx, cy)
                val ringScale = unitScale * (0.96f + 0.22f * arcDraw)
                canvas.scale(ringScale, ringScale)
                canvas.translate(-54f, -54f)
                strokePaint.color = accentRingColor
                strokePaint.alpha = (230f * arcFade).toInt().coerceIn(0, 255)
                strokePaint.strokeWidth = 2.1f
                canvas.drawArc(orbitOval, -90f, 360f * arcDraw, false, strokePaint)
                canvas.restore()
            }
        }

        // 3. Soft radial drop shadow beneath icon squircle.
        val popT = segment(t, 0.0f, 0.48f)
        val rootScale = 0.24f + 0.76f * easeOutBack(popT, overshoot)

        canvas.save()
        canvas.translate(cx, cy)
        val totalScale = unitScale * rootScale
        canvas.scale(totalScale, totalScale)
        canvas.translate(-54f, -54f)

        if (config.shadowEnabled) {
            canvas.save()
            canvas.translate(0f, 5.5f)
            canvas.scale(0.96f, 0.96f, 54f, 54f)
            fillPaint.color = ColorUtils.setAlphaComponent(Color.BLACK, (78f * popT).toInt().coerceIn(0, 90))
            canvas.drawPath(squirclePath, fillPaint)
            canvas.restore()
        }

        // 4. Squircle background + optional diagonal sheen clip.
        if (config.showBackground) {
            fillPaint.color = iconBgColor
            fillPaint.alpha = 255
            canvas.drawPath(squirclePath, fillPaint)
        }

        canvas.save()
        if (config.mask.equals("circle", ignoreCase = true)) {
            val circleClip = Path().apply { addCircle(54f, 54f, 54f, Path.Direction.CW) }
            canvas.clipPath(circleClip)
        } else {
            canvas.clipPath(squirclePath)
        }

        // 5. Isolated clip group ONLY for cards and bug (folder & SB remain 100% unclipped!).
        canvas.save()
        canvas.clipRect(cardsClipRect)

        // Coral card fan-out + rotation.
        val coralT = segment(t, 0.36f, 0.78f)
        val coralEase = easeOutBack(coralT, overshoot)
        if (coralT > 0f) {
            canvas.save()
            canvas.translate(0f, 20f * (1f - coralEase))
            canvas.rotate(1f + 24f * coralEase, 60f, 44f)
            fillPaint.color = coralCardColor
            fillPaint.alpha = 255
            canvas.drawPath(coralPath, fillPaint)
            canvas.restore()
        }

        // Gray card spring rise.
        val grayT = segment(t, 0.28f, 0.70f)
        val grayEase = easeOutBack(grayT, overshoot)
        if (grayT > 0f) {
            canvas.save()
            canvas.translate(0f, 26f * (1f - grayEase))
            fillPaint.color = grayCardColor
            fillPaint.alpha = 255
            canvas.drawPath(grayPath, fillPaint)
            canvas.restore()
        }

        // Bug peek bounce + cute blink.
        val bugT = segment(t, 0.44f, 0.80f)
        val bugEase = easeOutBack(bugT, overshoot)
        if (bugT > 0f) {
            val bugScale = 0.7f + 0.3f * bugEase
            canvas.save()
            canvas.translate(0f, 24f * (1f - bugEase))
            canvas.scale(bugScale, bugScale, 45.4f, 38f)

            strokePaint.color = bugColor
            strokePaint.alpha = 255
            strokePaint.strokeWidth = 1.4f
            canvas.drawPath(antennaPath, strokePaint)

            strokePaint.strokeWidth = 1.95f
            canvas.drawPath(legsPath, strokePaint)

            fillPaint.color = bugColor
            fillPaint.alpha = 255
            canvas.drawOval(bugBodyOval, fillPaint)

            // Subtle double-phase blink near the end of the reveal.
            val blinkScaleY = if (config.blinkEnabled) {
                val b = segment(t, 0.80f, 0.92f)
                if (b in 0.01f..0.99f) 1f - 0.88f * sin(b * Math.PI).toFloat() else 1f
            } else {
                1f
            }
            fillPaint.color = inkColor
            canvas.save()
            canvas.scale(1f, blinkScaleY, 45.4f, 31.3f)
            canvas.drawCircle(42.6f, 31.3f, 1.38f, fillPaint)
            canvas.drawCircle(48.2f, 31.3f, 1.38f, fillPaint)
            canvas.restore()

            canvas.restore()
        }
        canvas.restore() // end cardsClipRect

        // 6. Folder spring rise (OUTSIDE cardsClipRect — 100% unclipped!).
        val folderT = segment(t, 0.14f, 0.62f)
        val folderEase = easeOutBack(folderT, overshoot)
        val folderScaleX = 0.78f + 0.22f * folderEase
        val folderScaleY = 0.86f + 0.14f * folderEase
        canvas.save()
        canvas.translate(0f, 22f * (1f - folderEase))
        canvas.scale(folderScaleX, folderScaleY, 54f, 66f)
        fillPaint.color = folderColor
        fillPaint.alpha = 255
        canvas.drawPath(folderPath, fillPaint)

        // 7. Crisp 'S' & 'B' stroke draw.
        val sT = easeInOutCubic(segment(t, 0.48f, 0.84f))
        val bT = easeInOutCubic(segment(t, 0.54f, 0.90f))
        strokePaint.color = inkColor
        strokePaint.alpha = 255
        strokePaint.strokeWidth = 3.45f
        if (sT > 0f) {
            partialS.reset()
            measureS.getSegment(0f, measureS.length * sT, partialS, true)
            canvas.drawPath(partialS, strokePaint)
        }
        if (bT > 0f) {
            val stemFrac = (bT * 1.15f).coerceIn(0f, 1f)
            partialBStem.reset()
            measureBStem.getSegment(0f, measureBStem.length * stemFrac, partialBStem, true)
            canvas.drawPath(partialBStem, strokePaint)
            val barFrac = segment(bT, 0.45f, 1f)
            if (barFrac > 0f) {
                partialBBar.reset()
                measureBBar.getSegment(0f, measureBBar.length * barFrac, partialBBar, true)
                canvas.drawPath(partialBBar, strokePaint)
            }
        }
        canvas.restore() // end folder_group

        // 8. Diagonal glass sheen sweep across the squircle.
        if (config.sheenEnabled) {
            val sheenT = segment(t, 0.62f, 0.96f)
            if (sheenT in 0.001f..0.999f) {
                val tx = -52f + 160f * sheenT
                sheenMatrix.reset()
                sheenMatrix.setRotate(-22f)
                sheenMatrix.postTranslate(tx, 54f)
                sheenShader.setLocalMatrix(sheenMatrix)
                canvas.drawRect(0f, 0f, 108f, 108f, sheenPaint)
            }
        }

        canvas.restore() // end squircle clip
        canvas.restore() // end icon transform

        // 9. Optional wordmark & subtitle reveal beneath icon.
        if (config.wordmarkEnabled && config.appTitle.isNotEmpty()) {
            val wordT = easeOutCubic(segment(t, 0.42f, 0.80f))
            if (wordT > 0f) {
                val density = resources.displayMetrics.density
                val baseTitleY = cy + iconDp * 0.5f + 34f * density + 12f * density * (1f - wordT)
                titlePaint.textSize = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP,
                    22f,
                    resources.displayMetrics,
                )
                titlePaint.alpha = (255f * wordT).toInt().coerceIn(0, 255)
                canvas.drawText(config.appTitle, cx, baseTitleY, titlePaint)

                if (config.subtitle.isNotEmpty()) {
                    val subT = easeOutCubic(segment(t, 0.52f, 0.88f))
                    subtitlePaint.textSize = TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_SP,
                        13f,
                        resources.displayMetrics,
                    )
                    subtitlePaint.alpha = (210f * subT).toInt().coerceIn(0, 255)
                    canvas.drawText(config.subtitle, cx, baseTitleY + 21f * density, subtitlePaint)
                }
            }
        }
    }

    private fun segment(t: Float, start: Float, end: Float): Float {
        if (end <= start) return if (t >= end) 1f else 0f
        return ((t - start) / (end - start)).coerceIn(0f, 1f)
    }

    private fun easeOutCubic(x: Float): Float = 1f - (1f - x).pow(3)

    private fun easeInOutCubic(x: Float): Float =
        if (x < 0.5f) 4f * x * x * x else 1f - (-2f * x + 2f).pow(3) / 2f

    private fun easeOutBack(x: Float, overshoot: Float): Float {
        val c1 = 1.70158f * (overshoot / 1.45f)
        val c3 = c1 + 1f
        return 1f + c3 * (x - 1f).pow(3) + c1 * (x - 1f).pow(2)
    }

    private fun parseColorSafe(hex: String, fallback: Int): Int = try {
        Color.parseColor(hex)
    } catch (_: Exception) {
        fallback
    }

    private fun buildSquirclePath(): Path = Path().apply {
        moveTo(54f, 0f)
        cubicTo(89f, 0f, 108f, 19f, 108f, 54f)
        cubicTo(108f, 89f, 89f, 108f, 54f, 108f)
        cubicTo(19f, 108f, 0f, 89f, 0f, 54f)
        cubicTo(0f, 19f, 19f, 0f, 54f, 0f)
        close()
    }

    private fun buildCoralCardPath(): Path = Path().apply {
        addRoundRect(
            RectF(56.5f, 26.8f, 88.0f, 62.8f),
            floatArrayOf(3.6f, 3.6f, 3.6f, 3.6f, 0f, 0f, 0f, 0f),
            Path.Direction.CW,
        )
    }

    private fun buildGrayCardPath(): Path = Path().apply {
        addRoundRect(
            RectF(27.4f, 19.4f, 63.3f, 63.4f),
            floatArrayOf(3.8f, 3.8f, 3.8f, 3.8f, 0f, 0f, 0f, 0f),
            Path.Direction.CW,
        )
    }

    private fun buildFolderPath(): Path = Path().apply {
        moveTo(25.6f, 35.0f)
        lineTo(45.2f, 35.0f)
        cubicTo(47.4f, 35.0f, 49.0f, 36.2f, 50.8f, 38.2f)
        cubicTo(52.3f, 39.9f, 53.6f, 41.3f, 56.0f, 41.3f)
        lineTo(82.3f, 41.3f)
        arcTo(RectF(77.8f, 41.3f, 86.8f, 50.3f), -90f, 90f, false)
        lineTo(86.8f, 81.0f)
        arcTo(RectF(77.8f, 76.5f, 86.8f, 85.5f), 0f, 90f, false)
        lineTo(25.6f, 85.5f)
        arcTo(RectF(21.1f, 76.5f, 30.1f, 85.5f), 90f, 90f, false)
        lineTo(21.1f, 39.5f)
        arcTo(RectF(21.1f, 35.0f, 30.1f, 44.0f), 180f, 90f, false)
        close()
    }

    private fun buildLetterSPath(): Path = Path().apply {
        moveTo(48.6f, 56.3f)
        cubicTo(47.7f, 54.5f, 45.7f, 53.9f, 43.0f, 53.9f)
        cubicTo(39.1f, 53.9f, 36.8f, 55.7f, 36.8f, 58.2f)
        cubicTo(36.8f, 60.7f, 38.8f, 61.8f, 43.0f, 62.4f)
        cubicTo(47.2f, 63.0f, 49.2f, 64.2f, 49.2f, 66.9f)
        cubicTo(49.2f, 69.5f, 46.7f, 71.0f, 42.8f, 71.0f)
        cubicTo(39.6f, 71.0f, 37.5f, 70.0f, 36.6f, 68.1f)
    }

    private fun buildLetterBStemPath(): Path = Path().apply {
        moveTo(57.8f, 70.9f)
        lineTo(57.8f, 53.9f)
        lineTo(65.4f, 53.9f)
        cubicTo(68.7f, 53.9f, 70.8f, 55.5f, 70.8f, 58.0f)
        cubicTo(70.8f, 60.2f, 69.2f, 61.7f, 66.5f, 62.0f)
        cubicTo(69.6f, 62.3f, 71.3f, 63.9f, 71.3f, 66.5f)
        cubicTo(71.3f, 69.2f, 69.1f, 70.9f, 65.6f, 70.9f)
        close()
    }

    private fun buildLetterBBarPath(): Path = Path().apply {
        moveTo(57.8f, 62.0f)
        lineTo(65.5f, 62.0f)
    }
}
