package com.contextlens.translator.service

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min

/**
 * Editorial / Indie-stationery floating orb ("Warm Paper & Sumi Ink" + Leica optical craft).
 *
 * - 48dp touch target containing a delicate 42dp matte ceramic disc with concentric hairline rim.
 * - Zero emoji or Unicode characters standing in for icons: every state is rendered with bespoke
 *   1.6dp-stroke geometric vector paths on Canvas.
 * - Order-independent Recording indicator: a breathing Vermilion Seal tally light + fine rim ring
 *   that renders identically across Idle, Paused, Reply, and Burst Capture combinations.
 */
internal class EditorialLensOrbView(context: Context) : View(context) {

    enum class Mode { IDLE, SCANNING, PAUSED, REPLY, BURST, BURST_SYNCED }

    private var mode: Mode = Mode.IDLE
    private var burstCount: Int = 0
    private var isRecording: Boolean = false
    private var scanAngleDeg: Float = 0f
    private var recPulseAlpha: Float = 1f

    private var scanAnimator: ValueAnimator? = null
    private var recAnimator: ValueAnimator? = null

    private val density = resources.displayMetrics.density
    private fun dpF(v: Float): Float = v * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arcRect = RectF()
    private val iconPath = Path()

    init {
        // Software layer only if shadow needed? Hardware elevation on View outline handles soft shadow cleanly.
        isClickable = true
        isFocusable = false
    }

    fun updateState(
        mode: Mode,
        burstCount: Int,
        isRecording: Boolean,
    ) {
        val changed = this.mode != mode || this.burstCount != burstCount || this.isRecording != isRecording
        this.mode = mode
        this.burstCount = burstCount
        this.isRecording = isRecording

        if (mode == Mode.SCANNING) startScanAnim() else stopScanAnim()
        if (isRecording) startRecAnim() else stopRecAnim()

        if (changed) invalidate()
    }

    private fun startScanAnim() {
        if (scanAnimator?.isRunning == true) return
        scanAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 1150L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                scanAngleDeg = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopScanAnim() {
        scanAnimator?.cancel()
        scanAnimator = null
    }

    private fun startRecAnim() {
        if (recAnimator?.isRunning == true) return
        recAnimator = ValueAnimator.ofFloat(1f, 0.35f, 1f).apply {
            duration = 1500L
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                recPulseAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopRecAnim() {
        recAnimator?.cancel()
        recAnimator = null
        recPulseAlpha = 1f
    }

    override fun onDetachedFromWindow() {
        stopScanAnim()
        stopRecAnim()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val discR = min(width, height) * 0.5f - dpF(3.5f)
        if (discR <= 4f) return

        // Palette: Warm Washi Paper + Sumi Ink + Botanical Sage + Aizome Indigo + Vermilion Seal
        val surfaceColor: Int
        val rimColor: Int
        val innerRingColor: Int
        val inkColor: Int

        when (mode) {
            Mode.IDLE, Mode.SCANNING -> {
                surfaceColor = Color.argb(242, 246, 241, 231) // #F6F1E7 warm washi ivory
                rimColor = Color.argb(220, 212, 202, 186)     // #D4CABA hairline paper edge
                innerRingColor = Color.argb(120, 178, 166, 148)
                inkColor = Color.rgb(35, 32, 28)              // #23201C sumi charcoal
            }
            Mode.PAUSED -> {
                surfaceColor = Color.argb(214, 232, 226, 214) // #E8E2D6 muted warm stone
                rimColor = Color.argb(180, 198, 190, 176)
                innerRingColor = Color.argb(85, 140, 132, 120)
                inkColor = Color.rgb(112, 105, 95)            // #70695F calm stone ink
            }
            Mode.REPLY -> {
                surfaceColor = Color.argb(244, 56, 74, 105)   // #384A69 aizome indigo
                rimColor = Color.argb(175, 164, 182, 212)
                innerRingColor = Color.argb(95, 235, 240, 248)
                inkColor = Color.rgb(248, 245, 239)           // warm ivory ink
            }
            Mode.BURST -> {
                surfaceColor = Color.argb(244, 58, 99, 81)    // #3A6351 botanical sage moss
                rimColor = Color.argb(175, 168, 200, 185)
                innerRingColor = Color.argb(95, 238, 245, 240)
                inkColor = Color.rgb(248, 245, 239)
            }
            Mode.BURST_SYNCED -> {
                surfaceColor = Color.argb(246, 46, 94, 92)    // #2E5E5C deep celadon teal
                rimColor = Color.argb(185, 160, 205, 202)
                innerRingColor = Color.argb(105, 235, 248, 246)
                inkColor = Color.rgb(248, 245, 239)
            }
        }

        // 1. Grounded soft directional drop shadow (no neon glow)
        fillPaint.color = Color.argb(40, 24, 20, 16)
        canvas.drawCircle(cx, cy + dpF(2.2f), discR + dpF(0.6f), fillPaint)

        // 2. Matte ceramic disc
        fillPaint.color = surfaceColor
        canvas.drawCircle(cx, cy, discR, fillPaint)

        // 3. Outer hairline rim (Vermilion Seal ring when recording, warm hairline otherwise)
        if (isRecording) {
            rimPaint.strokeWidth = dpF(1.6f)
            rimPaint.color = Color.rgb(200, 75, 49) // #C84B31 Vermilion Seal
            canvas.drawCircle(cx, cy, discR - dpF(0.4f), rimPaint)
        } else {
            rimPaint.strokeWidth = dpF(0.85f)
            rimPaint.color = rimColor
            canvas.drawCircle(cx, cy, discR - dpF(0.4f), rimPaint)
        }

        // 4. Concentric engraved optical inner ring
        val innerR = discR - dpF(3.6f)
        innerRingPaint.strokeWidth = dpF(0.65f)
        innerRingPaint.color = innerRingColor
        canvas.drawCircle(cx, cy, innerR, innerRingPaint)

        // 5. Center bespoke vector glyph / count
        iconPaint.color = inkColor
        iconPaint.strokeWidth = dpF(1.65f)
        iconFillPaint.color = inkColor

        when (mode) {
            Mode.IDLE -> drawLensApertureMark(canvas, cx, cy, discR * 0.42f)
            Mode.SCANNING -> {
                drawLensApertureMark(canvas, cx, cy, discR * 0.40f)
                // Smooth rotating ink sweep on the inner optical ring
                arcRect.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR)
                iconPaint.strokeWidth = dpF(1.6f)
                canvas.drawArc(arcRect, scanAngleDeg, 105f, false, iconPaint)
            }
            Mode.PAUSED -> {
                val h = discR * 0.36f
                val gap = dpF(3.2f)
                iconPaint.strokeWidth = dpF(2.0f)
                canvas.drawLine(cx - gap, cy - h, cx - gap, cy + h, iconPaint)
                canvas.drawLine(cx + gap, cy - h, cx + gap, cy + h, iconPaint)
            }
            Mode.REPLY -> drawQuillNib(canvas, cx, cy, discR * 0.44f)
            Mode.BURST -> drawBolt(canvas, cx, cy, discR * 0.44f)
            Mode.BURST_SYNCED -> {
                val r = discR * 0.36f
                iconPath.reset()
                iconPath.moveTo(cx - r * 0.9f, cy + r * 0.05f)
                iconPath.lineTo(cx - r * 0.2f, cy + r * 0.72f)
                iconPath.lineTo(cx + r * 0.95f, cy - r * 0.62f)
                iconPaint.strokeWidth = dpF(2.0f)
                canvas.drawPath(iconPath, iconPaint)
            }
        }

        // 6. Leica-style breathing Vermilion tally light on top-right rim when recording
        if (isRecording) {
            val dotX = cx + discR * 0.68f
            val dotY = cy - discR * 0.68f
            fillPaint.color = Color.rgb(246, 241, 231) // crisp paper halo
            canvas.drawCircle(dotX, dotY, dpF(5.0f), fillPaint)
            fillPaint.color = Color.argb((255 * recPulseAlpha).toInt().coerceIn(80, 255), 200, 75, 49)
            canvas.drawCircle(dotX, dotY, dpF(3.4f), fillPaint)
        }
    }

    /** Minimal optical lens + twin dialogue focal mark (ContextLens emblem). */
    private fun drawLensApertureMark(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        arcRect.set(cx - r, cy - r, cx + r, cy + r)
        // Two opposing precision optical arcs + subtle center focal dot
        canvas.drawArc(arcRect, -52f, 128f, false, iconPaint)
        canvas.drawArc(arcRect, 128f, 128f, false, iconPaint)
        canvas.drawCircle(cx, cy, dpF(2.1f), iconFillPaint)
    }

    /** Minimal geometric lightning bolt for Burst Capture. */
    private fun drawBolt(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        iconPath.reset()
        iconPath.moveTo(cx + r * 0.14f, cy - r * 0.95f)
        iconPath.lineTo(cx - r * 0.52f, cy + r * 0.08f)
        iconPath.lineTo(cx + r * 0.05f, cy + r * 0.08f)
        iconPath.lineTo(cx - r * 0.14f, cy + r * 0.95f)
        iconPath.lineTo(cx + r * 0.52f, cy - r * 0.08f)
        iconPath.lineTo(cx - r * 0.05f, cy - r * 0.08f)
        iconPath.close()
        canvas.drawPath(iconPath, iconPaint)
    }

    /** Minimal editorial fountain-pen / quill nib for Korean Reply Helper. */
    private fun drawQuillNib(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        iconPath.reset()
        iconPath.moveTo(cx + r * 0.72f, cy - r * 0.72f)
        iconPath.lineTo(cx - r * 0.25f, cy + r * 0.25f)
        iconPath.lineTo(cx - r * 0.72f, cy + r * 0.72f)
        iconPath.lineTo(cx - r * 0.15f, cy + r * 0.60f)
        iconPath.lineTo(cx + r * 0.72f, cy - r * 0.27f)
        canvas.drawPath(iconPath, iconPaint)
        canvas.drawLine(cx - r * 0.65f, cy + r * 0.85f, cx + r * 0.65f, cy + r * 0.85f, iconPaint)
    }
}

/**
 * Crisp 1.55dp geometric vector icon seated in a soft warm-paper squircle for the Editorial Quick Menu.
 */
internal class EditorialMenuIconView(context: Context) : View(context) {

    enum class Glyph { PAUSE, PLAY, BURST, AUTO_SCROLL, CALIBRATE, RECORD, STOP_RECORD, REPLY, POWER }

    private var glyph: Glyph = Glyph.PAUSE
    private var inkColor: Int = Color.rgb(35, 32, 28)
    private var bgColor: Int = Color.rgb(239, 233, 221)

    private val density = resources.displayMetrics.density
    private fun dpF(v: Float): Float = v * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val boxRect = RectF()
    private val path = Path()

    fun configure(glyph: Glyph, inkColor: Int, bgColor: Int) {
        this.glyph = glyph
        this.inkColor = inkColor
        this.bgColor = bgColor
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w * 0.5f
        val cy = h * 0.5f

        // Soft editorial squircle container
        boxRect.set(0f, 0f, w, h)
        bgPaint.color = bgColor
        canvas.drawRoundRect(boxRect, dpF(10f), dpF(10f), bgPaint)

        strokePaint.color = inkColor
        strokePaint.strokeWidth = dpF(1.55f)
        fillPaint.color = inkColor
        val r = min(w, h) * 0.24f

        when (glyph) {
            Glyph.PAUSE -> {
                val gap = dpF(2.7f)
                canvas.drawLine(cx - gap, cy - r, cx - gap, cy + r, strokePaint)
                canvas.drawLine(cx + gap, cy - r, cx + gap, cy + r, strokePaint)
            }
            Glyph.PLAY -> {
                path.reset()
                path.moveTo(cx - r * 0.55f, cy - r * 0.85f)
                path.lineTo(cx + r * 0.90f, cy)
                path.lineTo(cx - r * 0.55f, cy + r * 0.85f)
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            Glyph.BURST -> {
                path.reset()
                path.moveTo(cx + r * 0.15f, cy - r * 1.05f)
                path.lineTo(cx - r * 0.62f, cy + r * 0.08f)
                path.lineTo(cx + r * 0.04f, cy + r * 0.08f)
                path.lineTo(cx - r * 0.15f, cy + r * 1.05f)
                path.lineTo(cx + r * 0.62f, cy - r * 0.08f)
                path.lineTo(cx - r * 0.04f, cy - r * 0.08f)
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            Glyph.AUTO_SCROLL -> {
                // Twin upward chevrons denoting automated upward history scroll
                path.reset()
                path.moveTo(cx - r * 0.72f, cy + r * 0.05f)
                path.lineTo(cx, cy - r * 0.68f)
                path.lineTo(cx + r * 0.72f, cy + r * 0.05f)
                path.moveTo(cx - r * 0.72f, cy + r * 0.72f)
                path.lineTo(cx, cy - r * 0.01f)
                path.lineTo(cx + r * 0.72f, cy + r * 0.72f)
                canvas.drawPath(path, strokePaint)
            }
            Glyph.CALIBRATE -> {
                // Precision optical crosshair / calibration target for auto-finding pending messages
                canvas.drawCircle(cx, cy, r * 0.72f, strokePaint)
                canvas.drawCircle(cx, cy, r * 0.22f, fillPaint)
                canvas.drawLine(cx, cy - r * 1.08f, cx, cy - r * 0.68f, strokePaint)
                canvas.drawLine(cx, cy + r * 0.68f, cx, cy + r * 1.08f, strokePaint)
                canvas.drawLine(cx - r * 1.08f, cy, cx - r * 0.68f, cy, strokePaint)
                canvas.drawLine(cx + r * 0.68f, cy, cx + r * 1.08f, cy, strokePaint)
            }
            Glyph.RECORD -> {
                canvas.drawCircle(cx, cy, r * 0.95f, strokePaint)
                canvas.drawCircle(cx, cy, r * 0.42f, fillPaint)
            }
            Glyph.STOP_RECORD -> {
                val s = r * 0.72f
                boxRect.set(cx - s, cy - s, cx + s, cy + s)
                canvas.drawRoundRect(boxRect, dpF(2.5f), dpF(2.5f), fillPaint)
            }
            Glyph.REPLY -> {
                path.reset()
                path.moveTo(cx + r * 0.78f, cy - r * 0.78f)
                path.lineTo(cx - r * 0.30f, cy + r * 0.30f)
                path.lineTo(cx - r * 0.78f, cy + r * 0.78f)
                path.lineTo(cx - r * 0.18f, cy + r * 0.62f)
                path.lineTo(cx + r * 0.78f, cy - r * 0.34f)
                canvas.drawPath(path, strokePaint)
            }
            Glyph.POWER -> {
                boxRect.set(cx - r * 0.85f, cy - r * 0.85f, cx + r * 0.85f, cy + r * 0.85f)
                canvas.drawArc(boxRect, -55f, 290f, false, strokePaint)
                canvas.drawLine(cx, cy - r * 1.05f, cx, cy - r * 0.15f, strokePaint)
            }
        }
    }
}
