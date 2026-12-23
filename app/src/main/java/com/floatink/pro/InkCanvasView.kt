package com.floatink.pro

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class InkCanvasView(context: Context) : View(context) {

    enum class Tool { PEN, ERASER_STROKE, ERASER_AREA, PAN_ZOOM, CROP }
    private enum class GestureMode { NONE, DRAW, PAN, PINCH, WAIT_UP }
    private enum class CropDragMode {
        NONE, MOVE, NEW_BOX,
        CORNER_TL, CORNER_TR, CORNER_BL, CORNER_BR,
        EDGE_L, EDGE_R, EDGE_T, EDGE_B
    }

    private data class InkSample(
        val x: Float,
        val y: Float,
        val r: Float // world radius (varies with speed like a real PDF/fountain pen!)
    )

    private data class Stroke(
        val id: Long,
        val isEraser: Boolean,
        val color: Int,
        val baseWidthWorld: Float,
        val wetness: Float,
        val samples: MutableList<InkSample> = mutableListOf(),
        val path: Path = Path(),
        var straightened: Boolean = false
    )

    companion object {
        const val DEFAULT_PAGES = 1
        const val MIN_ZOOM = 0.25f
        const val MAX_ZOOM = 8.0f
    }

    private val strokes = mutableListOf<Stroke>()
    private val undoStack = mutableListOf<List<Stroke>>()
    private var activeStroke: Stroke? = null
    private var activeStrokeStartMs = 0L
    private var activeStrokeMovedPx = 0f
    private var lastSmoothX = 0f
    private var lastSmoothY = 0f
    private var lastSmoothR = 0f
    private var lastSampleTimeMs = 0L
    private var nextId = 1L

    private val uiHandler = Handler(Looper.getMainLooper())
    private val straightenRunnable = Runnable {
        val s = activeStroke ?: return@Runnable
        if (!s.isEraser && !s.straightened && s.samples.size >= 4 && activeStrokeMovedPx > dpF(18f)) {
            val first = s.samples.first()
            var last = s.samples.last()
            val dx = last.x - first.x
            val dy = last.y - first.y
            if (abs(dy) < abs(dx) * 0.14f) {
                last = InkSample(last.x, first.y, last.r)
            } else if (abs(dx) < abs(dy) * 0.14f) {
                last = InkSample(first.x, last.y, last.r)
            }
            s.samples.clear()
            s.samples.add(first)
            s.samples.add(last)
            s.straightened = true
            try { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) } catch (_: Throwable) {}
            invalidate()
        }
    }

    // Smooth variable-width paints
    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        isDither = true
    }
    private val inkDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isDither = true
    }
    private val wetGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        isDither = true
    }
    private val erasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.WHITE
    }
    private val sheetFillPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private var viewScale = 1f
    private var viewOffsetX = 0f
    private var viewOffsetY = 0f

    var activeTool: Tool = Tool.PEN
        set(value) {
            field = value
            if (value == Tool.CROP) ensureCropRectValid()
            invalidate()
        }

    var penColor: Int = Color.parseColor("#0F172A")
    var penWidthWorld: Float = 7.0f
    var wetness: Float = 0.70f
    var eraserWidthWorld: Float = 36.0f

    var sheetOpacity: Float = 1.0f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }

    var hideAnnotations: Boolean = false
        set(value) { field = value; invalidate() }

    var hideVisualGuides: Boolean = false
        set(value) { field = value; invalidate() }

    var hideCropChrome: Boolean = false
        set(value) { field = value; invalidate() }

    var topViewportInsetPx: Float = 0f
    var onZoomChanged: ((Float) -> Unit)? = null
    var onPageChanged: ((Int, Int) -> Unit)? = null
    var onUndoStateChanged: ((Boolean) -> Unit)? = null
    var onFeedback: ((String) -> Unit)? = null

    private var gestureMode = GestureMode.NONE
    private var lastPanX = 0f
    private var lastPanY = 0f
    private var lastPinchSpan = 1f
    private var lastPinchMidX = 0f
    private var lastPinchMidY = 0f

    // Crop overlay
    private val cropRect = RectF()
    private var cropInitialized = false
    private var cropDragMode = CropDragMode.NONE
    private var cropAnchorX = 0f
    private var cropAnchorY = 0f
    private var cropStartRect = RectF()
    private val dimPaint = Paint().apply { color = Color.argb(120, 15, 23, 42); style = Paint.Style.FILL }
    private val cropBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#38BDF8"); style = Paint.Style.STROKE; strokeWidth = dpF(2f) }
    private val cropOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dpF(1f) }
    private val cropHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
    private val cropHandleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0B4FD6"); style = Paint.Style.STROKE; strokeWidth = dpF(2f) }
    private val cropLabelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 15, 23, 42); style = Paint.Style.FILL }
    private val cropLabelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics); textAlign = Paint.Align.CENTER }
    private val sizeLabelRect = RectF()

    init {
        setWillNotDraw(false)
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true
    }

    private fun dpF(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun saveUndoSnapshot() {
        if (undoStack.size >= 40) undoStack.removeAt(0)
        undoStack.add(strokes.toList())
        onUndoStateChanged?.invoke(undoStack.isNotEmpty())
    }

    private fun screenToWorldX(sx: Float): Float = (sx - viewOffsetX) / max(0.05f, viewScale)
    private fun screenToWorldY(sy: Float): Float = (sy - viewOffsetY) / max(0.05f, viewScale)

    private fun cancelActiveStrokeIfAccidentalDot() {
        uiHandler.removeCallbacks(straightenRunnable)
        val s = activeStroke ?: return
        activeStroke = null
        val elapsed = System.currentTimeMillis() - activeStrokeStartMs
        if (s.samples.size <= 4 || activeStrokeMovedPx < dpF(14f) || elapsed < 160L) {
            if (strokes.isNotEmpty() && strokes.last().id == s.id) {
                strokes.removeAt(strokes.lastIndex)
                if (undoStack.isNotEmpty()) undoStack.removeAt(undoStack.lastIndex)
                onUndoStateChanged?.invoke(undoStack.isNotEmpty())
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val alpha = (sheetOpacity * 255f).roundToInt().coerceIn(0, 255)
        if (alpha > 0) {
            sheetFillPaint.alpha = alpha
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), sheetFillPaint)
        }

        if (!hideAnnotations) {
            canvas.save()
            canvas.translate(viewOffsetX, viewOffsetY)
            canvas.scale(viewScale, viewScale)

            for (s in strokes) {
                val pts = s.samples
                if (pts.isEmpty()) continue

                if (s.isEraser) {
                    if (alpha > 0) {
                        erasePaint.strokeWidth = s.baseWidthWorld
                        erasePaint.alpha = alpha
                        for (i in 1 until pts.size) {
                            canvas.drawLine(pts[i - 1].x, pts[i - 1].y, pts[i].x, pts[i].y, erasePaint)
                        }
                    }
                    continue
                }

                // Soft wet-ink glow pass for authentic fountain/PDF feel
                val drawGlow = s.wetness > 0.08f
                if (drawGlow) {
                    val glowAlpha = (s.wetness * 48f).roundToInt().coerceIn(6, 56)
                    wetGlowPaint.color = Color.argb(glowAlpha, Color.red(s.color), Color.green(s.color), Color.blue(s.color))
                }
                inkPaint.color = s.color
                inkDotPaint.color = s.color

                if (pts.size == 1) {
                    val p = pts[0]
                    canvas.drawCircle(p.x, p.y, max(0.8f, p.r), inkDotPaint)
                } else {
                    for (i in 1 until pts.size) {
                        val a = pts[i - 1]
                        val b = pts[i]
                        val segW = max(1.2f, (a.r + b.r)) // variable diameter from velocity!
                        if (drawGlow) {
                            wetGlowPaint.strokeWidth = segW * (1.0f + s.wetness * 0.35f)
                            canvas.drawLine(a.x, a.y, b.x, b.y, wetGlowPaint)
                        }
                        inkPaint.strokeWidth = segW
                        canvas.drawLine(a.x, a.y, b.x, b.y, inkPaint)
                    }
                }
            }
            canvas.restore()
        }

        if (activeTool == Tool.CROP && !hideCropChrome) {
            drawCropOverlay(canvas)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (activeTool == Tool.CROP) return handleCropTouch(event)
        val x = event.x; val y = event.y
        if (!x.isFinite() || !y.isFinite()) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                uiHandler.removeCallbacks(straightenRunnable)
                if (activeTool == Tool.PAN_ZOOM) {
                    gestureMode = GestureMode.PAN
                    lastPanX = x; lastPanY = y
                } else if (activeTool == Tool.ERASER_STROKE) {
                    gestureMode = GestureMode.DRAW
                    eraseStrokeAt(x, y)
                } else {
                    if (hideAnnotations) hideAnnotations = false
                    gestureMode = GestureMode.DRAW
                    saveUndoSnapshot()
                    val isArea = activeTool == Tool.ERASER_AREA
                    val baseW = if (isArea) max(12f, eraserWidthWorld) else max(2.2f, penWidthWorld)
                    val wx = screenToWorldX(x); val wy = screenToWorldY(y)
                    val startR = baseW * 0.52f
                    val stroke = Stroke(
                        id = nextId++,
                        isEraser = isArea,
                        color = penColor,
                        baseWidthWorld = baseW,
                        wetness = wetness
                    )
                    stroke.samples.add(InkSample(wx, wy, startR))
                    strokes.add(stroke)
                    activeStroke = stroke
                    activeStrokeStartMs = System.currentTimeMillis()
                    lastSampleTimeMs = event.eventTime
                    activeStrokeMovedPx = 0f
                    lastSmoothX = wx; lastSmoothY = wy; lastSmoothR = startR
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    cancelActiveStrokeIfAccidentalDot()
                    gestureMode = GestureMode.PINCH
                    val x0 = event.getX(0); val y0 = event.getY(0)
                    val x1 = event.getX(1); val y1 = event.getY(1)
                    lastPinchSpan = max(1f, hypot(x1 - x0, y1 - y0))
                    lastPinchMidX = (x0 + x1) * 0.5f
                    lastPinchMidY = (y0 + y1) * 0.5f
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (gestureMode) {
                    GestureMode.PINCH -> {
                        if (event.pointerCount >= 2) {
                            val x0 = event.getX(0); val y0 = event.getY(0)
                            val x1 = event.getX(1); val y1 = event.getY(1)
                            val span = max(1f, hypot(x1 - x0, y1 - y0))
                            val midX = (x0 + x1) * 0.5f; val midY = (y0 + y1) * 0.5f

                            val rawRatio = (span / max(1f, lastPinchSpan)).coerceIn(0.88f, 1.14f)
                            val smoothRatio = 1f + (rawRatio - 1f) * 0.72f
                            val newScale = (viewScale * smoothRatio).coerceIn(MIN_ZOOM, MAX_ZOOM)
                            val actualRatio = newScale / max(0.05f, viewScale)

                            val dx = (midX - lastPinchMidX) * 0.80f
                            val dy = (midY - lastPinchMidY) * 0.80f
                            viewOffsetX = (midX - (midX - viewOffsetX) * actualRatio) + dx
                            viewOffsetY = (midY - (midY - viewOffsetY) * actualRatio) + dy
                            viewScale = newScale

                            lastPinchSpan = span; lastPinchMidX = midX; lastPinchMidY = midY
                            onZoomChanged?.invoke(viewScale)
                            invalidate()
                        }
                    }

                    GestureMode.PAN -> {
                        viewOffsetX += (x - lastPanX) * 0.82f
                        viewOffsetY += (y - lastPanY) * 0.82f
                        lastPanX = x; lastPanY = y
                        invalidate()
                    }

                    GestureMode.DRAW -> {
                        if (activeTool == Tool.ERASER_STROKE) {
                            eraseStrokeAt(x, y)
                        } else {
                            val s = activeStroke ?: return true
                            if (!s.straightened) {
                                addSmoothSample(s, x, y, event.eventTime)
                                uiHandler.removeCallbacks(straightenRunnable)
                                if (!s.isEraser && activeStrokeMovedPx > dpF(18f)) {
                                    uiHandler.postDelayed(straightenRunnable, 420L)
                                }
                            } else {
                                val first = s.samples.first()
                                var nx = screenToWorldX(x); var ny = screenToWorldY(y)
                                val dx = nx - first.x; val dy = ny - first.y
                                if (abs(dy) < abs(dx) * 0.14f) ny = first.y
                                else if (abs(dx) < abs(dy) * 0.14f) nx = first.x
                                s.samples[s.samples.lastIndex] = InkSample(nx, ny, lastSmoothR)
                            }
                            invalidate()
                        }
                    }
                    else -> Unit
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (gestureMode == GestureMode.PINCH) gestureMode = GestureMode.WAIT_UP
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                uiHandler.removeCallbacks(straightenRunnable)
                activeStroke = null
                gestureMode = GestureMode.NONE
                invalidate()
                return true
            }
        }
        return true
    }

    private fun addSmoothSample(s: Stroke, sx: Float, sy: Float, eventTimeMs: Long) {
        val wx = screenToWorldX(sx)
        val wy = screenToWorldY(sy)
        val distW = hypot(wx - lastSmoothX, wy - lastSmoothY)
        val distPx = distW * viewScale
        if (distPx < 1.8f) return // drop micro-jitter tremor!

        activeStrokeMovedPx += distPx
        val dt = max(1L, eventTimeMs - lastSampleTimeMs).toFloat()
        val velocity = distPx / dt // px per ms

        // Exponential smoothing removes hand shakiness for buttery PDF-like curves
        val smoothFactor = 0.42f
        val nx = lastSmoothX + (wx - lastSmoothX) * smoothFactor
        val ny = lastSmoothY + (wy - lastSmoothY) * smoothFactor

        // Variable pen thickness: slow = thick, fast = thin (real ink/fountain pen dynamics)
        val baseR = s.baseWidthWorld * 0.5f
        val targetR = if (s.isEraser) {
            baseR
        } else {
            val vNorm = (velocity / 1.8f).coerceIn(0f, 1f)
            baseR * (1.28f - vNorm * 0.62f)
        }
        val nr = lastSmoothR * 0.65f + targetR * 0.35f

        s.samples.add(InkSample(nx, ny, nr))
        lastSmoothX = nx
        lastSmoothY = ny
        lastSmoothR = nr
        lastSampleTimeMs = eventTimeMs
    }

    private fun eraseStrokeAt(sx: Float, sy: Float) {
        val wx = screenToWorldX(sx); val wy = screenToWorldY(sy)
        val hitR = max(eraserWidthWorld * 0.6f, 14f / max(0.2f, viewScale))
        val hitRSq = hitR * hitR
        val idx = strokes.indexOfLast { s ->
            !s.isEraser && s.samples.any { p ->
                val dx = p.x - wx; val dy = p.y - wy
                dx * dx + dy * dy <= hitRSq
            }
        }
        if (idx >= 0) {
            saveUndoSnapshot()
            strokes.removeAt(idx)
            invalidate()
        }
    }

    private fun drawCropOverlay(canvas: Canvas) {
        ensureCropRectValid()
        val w = width.toFloat(); val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, cropRect.top, dimPaint)
        canvas.drawRect(0f, cropRect.bottom, w, h, dimPaint)
        canvas.drawRect(0f, cropRect.top, cropRect.left, cropRect.bottom, dimPaint)
        canvas.drawRect(cropRect.right, cropRect.top, w, cropRect.bottom, dimPaint)
        canvas.drawRect(cropRect, cropBorderPaint)
        canvas.drawRect(cropRect, cropOuterPaint)
        val r = dpF(7f)
        for ((cx, cy) in arrayOf(
            cropRect.left to cropRect.top, cropRect.right to cropRect.top,
            cropRect.left to cropRect.bottom, cropRect.right to cropRect.bottom
        )) {
            canvas.drawCircle(cx, cy, r, cropHandlePaint)
            canvas.drawCircle(cx, cy, r, cropHandleRingPaint)
        }
        val label = "${cropRect.width().toInt()} × ${cropRect.height().toInt()} px"
        val tw = cropLabelTextPaint.measureText(label)
        val pillW = tw + dpF(16f); val pillH = dpF(22f)
        val cx = cropRect.centerX().coerceIn(pillW * 0.5f + dpF(6f), max(pillW * 0.5f + dpF(6f), w - pillW * 0.5f - dpF(6f)))
        val topY = if (cropRect.bottom + pillH + dpF(8f) <= h) cropRect.bottom + dpF(6f) else max(dpF(6f), cropRect.top - pillH - dpF(6f))
        sizeLabelRect.set(cx - pillW * 0.5f, topY, cx + pillW * 0.5f, topY + pillH)
        canvas.drawRoundRect(sizeLabelRect, dpF(11f), dpF(11f), cropLabelBgPaint)
        val fm = cropLabelTextPaint.fontMetrics
        canvas.drawText(label, cx, sizeLabelRect.centerY() - (fm.ascent + fm.descent) * 0.5f, cropLabelTextPaint)
    }

    private fun ensureCropRectValid() {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 40f || h <= 40f) return
        if (!cropInitialized) { cropRect.set(w * 0.1f, h * 0.18f, w * 0.9f, h * 0.8f); cropInitialized = true }
        clampCropRect()
    }

    private fun clampCropRect() {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 10f || h <= 10f) return
        val minSize = min(dpF(36f), min(w, h) * 0.5f)
        cropRect.left = cropRect.left.coerceIn(0f, w - minSize)
        cropRect.top = cropRect.top.coerceIn(0f, h - minSize)
        cropRect.right = cropRect.right.coerceIn(cropRect.left + minSize, w)
        cropRect.bottom = cropRect.bottom.coerceIn(cropRect.top + minSize, h)
    }

    fun getCropRectOnScreen(): Rect {
        ensureCropRectValid()
        val loc = IntArray(2); getLocationOnScreen(loc)
        val l = (loc[0] + cropRect.left).roundToInt(); val t = (loc[1] + cropRect.top).roundToInt()
        val r = (loc[0] + cropRect.right).roundToInt(); val b = (loc[1] + cropRect.bottom).roundToInt()
        return Rect(l, t, max(l + 4, r), max(t + 4, b))
    }

    private fun handleCropTouch(event: MotionEvent): Boolean {
        val x = event.x; val y = event.y
        val w = width.toFloat(); val h = height.toFloat()
        val minSize = min(dpF(36f), min(w, h) * 0.5f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                ensureCropRectValid()
                val hit = dpF(26f)
                val nL = abs(x - cropRect.left) <= hit; val nR = abs(x - cropRect.right) <= hit
                val nT = abs(y - cropRect.top) <= hit; val nB = abs(y - cropRect.bottom) <= hit
                cropDragMode = when {
                    nL && nT -> CropDragMode.CORNER_TL; nR && nT -> CropDragMode.CORNER_TR
                    nL && nB -> CropDragMode.CORNER_BL; nR && nB -> CropDragMode.CORNER_BR
                    nL -> CropDragMode.EDGE_L; nR -> CropDragMode.EDGE_R
                    nT -> CropDragMode.EDGE_T; nB -> CropDragMode.EDGE_B
                    cropRect.contains(x, y) -> CropDragMode.MOVE
                    else -> CropDragMode.NEW_BOX
                }
                cropAnchorX = x; cropAnchorY = y; cropStartRect.set(cropRect)
                if (cropDragMode == CropDragMode.NEW_BOX) cropRect.set(x, y, x + 2f, y + 2f)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = x - cropAnchorX; val dy = y - cropAnchorY
                when (cropDragMode) {
                    CropDragMode.MOVE -> {
                        val bw = cropStartRect.width(); val bh = cropStartRect.height()
                        cropRect.set((cropStartRect.left + dx).coerceIn(0f, w - bw), (cropStartRect.top + dy).coerceIn(0f, h - bh), (cropStartRect.left + dx).coerceIn(0f, w - bw) + bw, (cropStartRect.top + dy).coerceIn(0f, h - bh) + bh)
                    }
                    CropDragMode.NEW_BOX -> cropRect.set(min(cropAnchorX, x).coerceIn(0f, w), min(cropAnchorY, y).coerceIn(0f, h), max(cropAnchorX, x).coerceIn(0f, w), max(cropAnchorY, y).coerceIn(0f, h))
                    CropDragMode.CORNER_TL -> { cropRect.left = (cropStartRect.left + dx).coerceIn(0f, cropRect.right - minSize); cropRect.top = (cropStartRect.top + dy).coerceIn(0f, cropRect.bottom - minSize) }
                    CropDragMode.CORNER_TR -> { cropRect.right = (cropStartRect.right + dx).coerceIn(cropRect.left + minSize, w); cropRect.top = (cropStartRect.top + dy).coerceIn(0f, cropRect.bottom - minSize) }
                    CropDragMode.CORNER_BL -> { cropRect.left = (cropStartRect.left + dx).coerceIn(0f, cropRect.right - minSize); cropRect.bottom = (cropStartRect.bottom + dy).coerceIn(cropRect.top + minSize, h) }
                    CropDragMode.CORNER_BR -> { cropRect.right = (cropStartRect.right + dx).coerceIn(cropRect.left + minSize, w); cropRect.bottom = (cropStartRect.bottom + dy).coerceIn(cropRect.top + minSize, h) }
                    CropDragMode.EDGE_L -> cropRect.left = (cropStartRect.left + dx).coerceIn(0f, cropRect.right - minSize)
                    CropDragMode.EDGE_R -> cropRect.right = (cropStartRect.right + dx).coerceIn(cropRect.left + minSize, w)
                    CropDragMode.EDGE_T -> cropRect.top = (cropStartRect.top + dy).coerceIn(0f, cropRect.bottom - minSize)
                    CropDragMode.EDGE_B -> cropRect.bottom = (cropStartRect.bottom + dy).coerceIn(cropRect.top + minSize, h)
                    CropDragMode.NONE -> Unit
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { clampCropRect(); cropDragMode = CropDragMode.NONE; invalidate() }
        }
        return true
    }

    fun configureInitialPages(count: Int) { onPageChanged?.invoke(1, 1) }
    fun getPageCount(): Int = 1
    fun getCurrentPageIndex(): Int = 0
    fun addPageAfterCurrent(): Boolean = false
    fun deleteCurrentPage(): Boolean = false
    fun clearCurrentPage(): Boolean { clearAll(); return true }
    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun undo(): Boolean {
        if (undoStack.isEmpty()) return false
        val prev = undoStack.removeAt(undoStack.lastIndex)
        strokes.clear(); strokes.addAll(prev)
        onUndoStateChanged?.invoke(undoStack.isNotEmpty())
        invalidate(); return true
    }
    fun clearAll() {
        if (strokes.isEmpty()) return
        saveUndoSnapshot(); strokes.clear(); invalidate()
    }
    fun fitToContent() = resetView()
    fun resetView() { viewScale = 1f; viewOffsetX = 0f; viewOffsetY = 0f; onZoomChanged?.invoke(1f); invalidate() }
    fun syncRenderAll() = invalidate()
    fun release() { uiHandler.removeCallbacksAndMessages(null); strokes.clear(); undoStack.clear() }
}
