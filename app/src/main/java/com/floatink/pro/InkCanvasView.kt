package com.floatink.pro

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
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

    companion object {
        const val PAGE_W = 1000f
        const val PAGE_H = 1414.21356f
        const val PAGE_GAP = 0f
        const val DEFAULT_PAGES = 6
        const val MIN_ZOOM = 0.15f
        const val MAX_ZOOM = 10.0f
    }

    @Volatile
    private var nativePtr: Long = if (InkNative.isLoaded) InkNative.nativeCreate() else 0L
    private var inkBitmap: Bitmap? = null
    private var initialPageCount = DEFAULT_PAGES
    private var pageCount = DEFAULT_PAGES
    private var currentPageIndex = 0
    private var initialViewportApplied = false

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val sheetFillPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val sheetBorderPaint = Paint().apply {
        color = Color.argb(115, 100, 116, 139)
        style = Paint.Style.STROKE
        strokeWidth = dpF(1.2f)
    }
    private val sheetGhostBorderPaint = Paint().apply {
        color = Color.argb(85, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = dpF(1.1f)
        pathEffect = DashPathEffect(floatArrayOf(dpF(6f), dpF(5f)), 0f)
    }
    private val sheetShadowPaint = Paint().apply {
        color = Color.argb(38, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val pageNumBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(145, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val pageNumTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9.5f, resources.displayMetrics)
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private val drawMatrix = Matrix()
    private val pageScreenRect = RectF()
    private val tmpRectF = RectF()
    private val inkBoundsScratch = FloatArray(4)

    private var viewScale = 1f
    private var viewOffsetX = 0f
    private var viewOffsetY = 0f
    private var renderScale = 1f
    private var renderOffsetX = 0f
    private var renderOffsetY = 0f

    var activeTool: Tool = Tool.PEN
        set(value) {
            if (field == Tool.ERASER_STROKE && value != Tool.ERASER_STROKE) {
                endEraseGestureSafe()
            }
            field = value
            if (value == Tool.CROP) {
                syncRenderAll()
                ensureCropRectValid()
            }
            invalidate()
        }

    var penColor: Int = Color.parseColor("#0F172A")
    // True A4 world thickness — zoom in/out preserves exact line ratio!
    var penWidthWorld: Float = 5.0f
    var wetness: Float = 0.70f
    var eraserWidthWorld: Float = 40.0f

    var sheetOpacity: Float = 1.0f
        set(value) {
            field = safeClamp(value, 0f, 1f)
            invalidate()
        }

    var hideVisualGuides: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var hideCropChrome: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var topViewportInsetPx: Float = dpF(68f)

    var onZoomChanged: ((Float) -> Unit)? = null
    var onPageChanged: ((Int, Int) -> Unit)? = null
    var onUndoStateChanged: ((Boolean) -> Unit)? = null
    var onFeedback: ((String) -> Unit)? = null

    private var drawingActive = false
    private var strokeStartTimeMs = 0L
    private var eraseGestureOpen = false
    private var gestureMode = GestureMode.NONE
    private var lastPanX = 0f
    private var lastPanY = 0f
    private var lastPinchSpan = 1f
    private var lastPinchMidX = 0f
    private var lastPinchMidY = 0f
    private var didTransform = false

    // Crop overlay state (NO auto-crop)
    private val cropRect = RectF()
    private var cropInitialized = false
    private var cropDragMode = CropDragMode.NONE
    private var cropAnchorX = 0f
    private var cropAnchorY = 0f
    private var cropStartRect = RectF()

    private val dimPaint = Paint().apply {
        color = Color.argb(120, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val cropBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = dpF(2f)
    }
    private val cropOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dpF(1f)
    }
    private val cropGridPaint = Paint().apply {
        color = Color.argb(95, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = dpF(0.8f)
    }
    private val cropHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val cropHandleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B4FD6")
        style = Paint.Style.STROKE
        strokeWidth = dpF(2f)
    }
    private val cropLabelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val cropLabelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
    }
    private val sizeLabelRect = RectF()

    init {
        configureInitialPages(DEFAULT_PAGES)
    }

    private fun dpF(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun safeClamp(v: Float, lo: Float, hi: Float): Float {
        if (!v.isFinite()) return lo
        return if (lo >= hi) lo else v.coerceIn(lo, hi)
    }

    private fun activeBitmap(): Bitmap? {
        val b = inkBitmap ?: return null
        return if (b.isRecycled) null else b
    }

    fun configureInitialPages(count: Int) {
        initialPageCount = count.coerceIn(1, 20)
        val ptr = nativePtr
        if (ptr != 0L && InkNative.isLoaded) {
            try {
                InkNative.nativeConfigureLayout(ptr, PAGE_W, PAGE_H, PAGE_GAP, initialPageCount)
                pageCount = InkNative.nativeGetPageCount(ptr).coerceAtLeast(1)
            } catch (_: Throwable) {
                pageCount = initialPageCount
            }
        } else {
            pageCount = initialPageCount
        }
        currentPageIndex = currentPageIndex.coerceIn(0, max(0, pageCount - 1))
        onPageChanged?.invoke(currentPageIndex + 1, pageCount)
        if (initialViewportApplied) {
            clampOffsets()
            syncRenderAll()
        }
    }

    fun getPageCount(): Int = pageCount

    fun getCurrentPageIndex(): Int = currentPageIndex

    private fun pageTopWorld(index: Int): Float = index * (PAGE_H + PAGE_GAP)

    private fun totalStripHeightWorld(): Float {
        return pageCount * PAGE_H + max(0, pageCount - 1) * PAGE_GAP
    }

    private fun clampOffsets() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 16f || h <= 16f) return

        val s = safeClamp(viewScale, MIN_ZOOM, MAX_ZOOM)
        viewScale = s

        val scaledPageW = PAGE_W * s
        val hMargin = dpF(16f)
        if (scaledPageW <= w - hMargin * 2f) {
            viewOffsetX = (w - scaledPageW) * 0.5f
        } else {
            val minX = w - scaledPageW - hMargin
            val maxX = hMargin
            viewOffsetX = safeClamp(viewOffsetX, minX, maxX)
        }

        val totalH = totalStripHeightWorld() * s
        val topPad = max(dpF(24f), topViewportInsetPx)
        val botPad = dpF(36f)
        if (totalH <= h - topPad - botPad) {
            viewOffsetY = topPad
        } else {
            val minY = h - totalH - botPad
            val maxY = topPad
            viewOffsetY = safeClamp(viewOffsetY, minY, maxY)
        }

        updateCurrentPageIndex()
    }

    private fun updateCurrentPageIndex() {
        val h = height.toFloat()
        if (h <= 0f || pageCount <= 0) return
        val s = safeClamp(viewScale, MIN_ZOOM, MAX_ZOOM)
        val centerWorldY = ((h * 0.5f) - viewOffsetY) / s
        val stride = PAGE_H + PAGE_GAP
        val idx = (centerWorldY / stride).toInt().coerceIn(0, max(0, pageCount - 1))
        if (idx != currentPageIndex) {
            currentPageIndex = idx
            onPageChanged?.invoke(currentPageIndex + 1, pageCount)
        }
    }

    fun canUndo(): Boolean {
        val ptr = nativePtr
        if (ptr == 0L || !InkNative.isLoaded) return false
        return try {
            InkNative.nativeCanUndo(ptr)
        } catch (_: Throwable) {
            false
        }
    }

    private fun notifyUndoChanged() {
        onUndoStateChanged?.invoke(canUndo())
    }

    private fun endEraseGestureSafe() {
        if (!eraseGestureOpen) return
        eraseGestureOpen = false
        val ptr = nativePtr
        if (ptr != 0L && InkNative.isLoaded) {
            try {
                InkNative.nativeEndEraseGesture(ptr)
            } catch (_: Throwable) {}
        }
        notifyUndoChanged()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w < 8 || h < 8) return

        val cur = activeBitmap()
        if (cur == null || cur.width != w || cur.height != h) {
            val newBmp = try {
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            } catch (_: Throwable) {
                onFeedback?.invoke("Memory low — window chhoti karein")
                null
            }
            if (newBmp != null) {
                inkBitmap = newBmp
                try { cur?.recycle() } catch (_: Throwable) {}
            }
        }

        if (!initialViewportApplied) {
            initialViewportApplied = true
            val hMargin = dpF(8f)
            val availW = max(120f, w.toFloat() - hMargin * 2f)
            viewScale = safeClamp(availW / PAGE_W, MIN_ZOOM, MAX_ZOOM)
            viewOffsetX = (w.toFloat() - PAGE_W * viewScale) * 0.5f
            viewOffsetY = topViewportInsetPx
            clampOffsets()
            onZoomChanged?.invoke(viewScale)
            onPageChanged?.invoke(currentPageIndex + 1, pageCount)
        } else {
            clampOffsets()
        }

        if (cropInitialized) clampCropRect()
        syncRenderAll()
    }

    override fun onDraw(canvas: Canvas) {
        try {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val s = safeClamp(viewScale, MIN_ZOOM, MAX_ZOOM)
            val fillAlpha = (sheetOpacity * 255f).roundToInt().coerceIn(0, 255)
            val sh = dpF(3f)

            for (i in 0 until pageCount) {
                val pTop = pageTopWorld(i)
                val sx0 = viewOffsetX
                val sx1 = PAGE_W * s + viewOffsetX
                val sy0 = pTop * s + viewOffsetY
                val sy1 = (pTop + PAGE_H) * s + viewOffsetY
                if (sy1 < -sh || sy0 > h + sh || sx1 < -sh || sx0 > w + sh) continue

                pageScreenRect.set(sx0, sy0, sx1, sy1)

                if (fillAlpha > 0) {
                    if (!hideVisualGuides) {
                        tmpRectF.set(sx0 + sh, sy0 + sh, sx1 + sh, sy1 + sh)
                        sheetShadowPaint.alpha = (fillAlpha * 38) / 255
                        canvas.drawRect(tmpRectF, sheetShadowPaint)
                    }
                    sheetFillPaint.alpha = fillAlpha
                    canvas.drawRect(pageScreenRect, sheetFillPaint)
                    if (!hideVisualGuides) {
                        sheetBorderPaint.alpha = (fillAlpha * 115) / 255
                        canvas.drawLine(sx0, sy1, sx1, sy1, sheetBorderPaint)
                    }
                } else if (!hideVisualGuides) {
                    // Subtle dashed edge guide when sheet is 0% transparent so A4 boundaries stay visible
                    canvas.drawRect(pageScreenRect, sheetGhostBorderPaint)
                }

                // Small page number tag inside top-right corner when zoomed enough & guides visible
                if (!hideVisualGuides && pageScreenRect.width() > dpF(110f)) {
                    val label = "${i + 1}/$pageCount"
                    val tw = pageNumTextPaint.measureText(label)
                    val pw = tw + dpF(10f)
                    val ph = dpF(15f)
                    val pr = sx1 - dpF(6f)
                    val pt = sy0 + dpF(6f)
                    tmpRectF.set(pr - pw, pt, pr, pt + ph)
                    canvas.drawRoundRect(tmpRectF, dpF(7.5f), dpF(7.5f), pageNumBgPaint)
                    val fm = pageNumTextPaint.fontMetrics
                    val ty = tmpRectF.centerY() - (fm.ascent + fm.descent) * 0.5f
                    canvas.drawText(label, tmpRectF.centerX(), ty, pageNumTextPaint)
                }
            }

            val bmp = activeBitmap()
            if (bmp != null) {
                if (renderScale == viewScale && renderOffsetX == viewOffsetX && renderOffsetY == viewOffsetY) {
                    canvas.drawBitmap(bmp, 0f, 0f, null)
                } else {
                    val safeRender = if (renderScale > 0.01f && renderScale.isFinite()) renderScale else 1f
                    val ratio = viewScale / safeRender
                    drawMatrix.reset()
                    drawMatrix.postTranslate(-renderOffsetX, -renderOffsetY)
                    drawMatrix.postScale(ratio, ratio)
                    drawMatrix.postTranslate(viewOffsetX, viewOffsetY)
                    canvas.drawBitmap(bmp, drawMatrix, bmpPaint)
                }
            }

            if (activeTool == Tool.CROP && !hideCropChrome) {
                drawCropOverlay(canvas)
            }
        } catch (_: Throwable) {
            // Safe frame recovery
        }
    }

    private fun drawCropOverlay(canvas: Canvas) {
        ensureCropRectValid()
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, cropRect.top, dimPaint)
        canvas.drawRect(0f, cropRect.bottom, w, h, dimPaint)
        canvas.drawRect(0f, cropRect.top, cropRect.left, cropRect.bottom, dimPaint)
        canvas.drawRect(cropRect.right, cropRect.top, w, cropRect.bottom, dimPaint)

        val thirdW = cropRect.width() / 3f
        val thirdH = cropRect.height() / 3f
        canvas.drawLine(cropRect.left + thirdW, cropRect.top, cropRect.left + thirdW, cropRect.bottom, cropGridPaint)
        canvas.drawLine(cropRect.left + 2f * thirdW, cropRect.top, cropRect.left + 2f * thirdW, cropRect.bottom, cropGridPaint)
        canvas.drawLine(cropRect.left, cropRect.top + thirdH, cropRect.right, cropRect.top + thirdH, cropGridPaint)
        canvas.drawLine(cropRect.left, cropRect.top + 2f * thirdH, cropRect.right, cropRect.top + 2f * thirdH, cropGridPaint)

        canvas.drawRect(cropRect, cropBorderPaint)
        canvas.drawRect(cropRect, cropOuterPaint)

        val handleR = dpF(7f)
        val corners = arrayOf(
            cropRect.left to cropRect.top,
            cropRect.right to cropRect.top,
            cropRect.left to cropRect.bottom,
            cropRect.right to cropRect.bottom
        )
        for ((cx, cy) in corners) {
            canvas.drawCircle(cx, cy, handleR, cropHandlePaint)
            canvas.drawCircle(cx, cy, handleR, cropHandleRingPaint)
        }

        val label = "${cropRect.width().toInt()} × ${cropRect.height().toInt()} px"
        val tw = cropLabelTextPaint.measureText(label)
        val pillW = tw + dpF(16f)
        val pillH = dpF(22f)
        val cx = safeClamp(cropRect.centerX(), pillW * 0.5f + dpF(6f), w - pillW * 0.5f - dpF(6f))
        val topY = if (cropRect.bottom + pillH + dpF(8f) <= h) {
            cropRect.bottom + dpF(6f)
        } else {
            max(dpF(6f), cropRect.top - pillH - dpF(6f))
        }
        sizeLabelRect.set(cx - pillW * 0.5f, topY, cx + pillW * 0.5f, topY + pillH)
        canvas.drawRoundRect(sizeLabelRect, dpF(11f), dpF(11f), cropLabelBgPaint)
        val fm = cropLabelTextPaint.fontMetrics
        val textY = sizeLabelRect.centerY() - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(label, cx, textY, cropLabelTextPaint)
    }

    private fun ensureCropRectValid() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 40f || h <= 40f) return
        if (!cropInitialized) {
            cropRect.set(w * 0.12f, h * 0.22f, w * 0.88f, h * 0.72f)
            cropInitialized = true
        }
        clampCropRect()
    }

    private fun clampCropRect() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 10f || h <= 10f) return
        val minSize = min(dpF(36f), min(w, h) * 0.5f)
        if (cropRect.left > cropRect.right) {
            val tmp = cropRect.left; cropRect.left = cropRect.right; cropRect.right = tmp
        }
        if (cropRect.top > cropRect.bottom) {
            val tmp = cropRect.top; cropRect.top = cropRect.bottom; cropRect.bottom = tmp
        }
        cropRect.left = safeClamp(cropRect.left, 0f, w - minSize)
        cropRect.top = safeClamp(cropRect.top, 0f, h - minSize)
        cropRect.right = safeClamp(cropRect.right, cropRect.left + minSize, w)
        cropRect.bottom = safeClamp(cropRect.bottom, cropRect.top + minSize, h)
    }

    fun getCropRectOnScreen(): Rect {
        ensureCropRectValid()
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val l = (loc[0] + cropRect.left).roundToInt()
        val t = (loc[1] + cropRect.top).roundToInt()
        val r = (loc[0] + cropRect.right).roundToInt()
        val b = (loc[1] + cropRect.bottom).roundToInt()
        return Rect(l, t, max(l + 4, r), max(t + 4, b))
    }

    private fun detectCropDragMode(x: Float, y: Float): CropDragMode {
        val hit = dpF(26f)
        val nearL = abs(x - cropRect.left) <= hit
        val nearR = abs(x - cropRect.right) <= hit
        val nearT = abs(y - cropRect.top) <= hit
        val nearB = abs(y - cropRect.bottom) <= hit
        val withinX = x >= cropRect.left - hit && x <= cropRect.right + hit
        val withinY = y >= cropRect.top - hit && y <= cropRect.bottom + hit

        return when {
            nearL && nearT -> CropDragMode.CORNER_TL
            nearR && nearT -> CropDragMode.CORNER_TR
            nearL && nearB -> CropDragMode.CORNER_BL
            nearR && nearB -> CropDragMode.CORNER_BR
            nearL && withinY -> CropDragMode.EDGE_L
            nearR && withinY -> CropDragMode.EDGE_R
            nearT && withinX -> CropDragMode.EDGE_T
            nearB && withinX -> CropDragMode.EDGE_B
            cropRect.contains(x, y) -> CropDragMode.MOVE
            else -> CropDragMode.NEW_BOX
        }
    }

    private fun handleCropTouch(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        if (!x.isFinite() || !y.isFinite()) return true
        val w = width.toFloat()
        val h = height.toFloat()
        val minSize = min(dpF(36f), min(w, h) * 0.5f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                ensureCropRectValid()
                cropDragMode = detectCropDragMode(x, y)
                cropAnchorX = x
                cropAnchorY = y
                cropStartRect.set(cropRect)
                if (cropDragMode == CropDragMode.NEW_BOX) {
                    cropRect.set(x, y, x + 2f, y + 2f)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = x - cropAnchorX
                val dy = y - cropAnchorY
                when (cropDragMode) {
                    CropDragMode.MOVE -> {
                        val bw = cropStartRect.width()
                        val bh = cropStartRect.height()
                        val nl = safeClamp(cropStartRect.left + dx, 0f, w - bw)
                        val nt = safeClamp(cropStartRect.top + dy, 0f, h - bh)
                        cropRect.set(nl, nt, nl + bw, nt + bh)
                    }
                    CropDragMode.NEW_BOX -> {
                        val l = safeClamp(min(cropAnchorX, x), 0f, w)
                        val r = safeClamp(max(cropAnchorX, x), 0f, w)
                        val t = safeClamp(min(cropAnchorY, y), 0f, h)
                        val b = safeClamp(max(cropAnchorY, y), 0f, h)
                        cropRect.set(l, t, max(l + 4f, r), max(t + 4f, b))
                    }
                    CropDragMode.CORNER_TL -> {
                        cropRect.left = safeClamp(cropStartRect.left + dx, 0f, cropStartRect.right - minSize)
                        cropRect.top = safeClamp(cropStartRect.top + dy, 0f, cropStartRect.bottom - minSize)
                    }
                    CropDragMode.CORNER_TR -> {
                        cropRect.right = safeClamp(cropStartRect.right + dx, cropStartRect.left + minSize, w)
                        cropRect.top = safeClamp(cropStartRect.top + dy, 0f, cropStartRect.bottom - minSize)
                    }
                    CropDragMode.CORNER_BL -> {
                        cropRect.left = safeClamp(cropStartRect.left + dx, 0f, cropStartRect.right - minSize)
                        cropRect.bottom = safeClamp(cropStartRect.bottom + dy, cropStartRect.top + minSize, h)
                    }
                    CropDragMode.CORNER_BR -> {
                        cropRect.right = safeClamp(cropStartRect.right + dx, cropStartRect.left + minSize, w)
                        cropRect.bottom = safeClamp(cropStartRect.bottom + dy, cropStartRect.top + minSize, h)
                    }
                    CropDragMode.EDGE_L -> {
                        cropRect.left = safeClamp(cropStartRect.left + dx, 0f, cropStartRect.right - minSize)
                    }
                    CropDragMode.EDGE_R -> {
                        cropRect.right = safeClamp(cropStartRect.right + dx, cropStartRect.left + minSize, w)
                    }
                    CropDragMode.EDGE_T -> {
                        cropRect.top = safeClamp(cropStartRect.top + dy, 0f, cropStartRect.bottom - minSize)
                    }
                    CropDragMode.EDGE_B -> {
                        cropRect.bottom = safeClamp(cropStartRect.bottom + dy, cropStartRect.top + minSize, h)
                    }
                    CropDragMode.NONE -> Unit
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                clampCropRect()
                cropDragMode = CropDragMode.NONE
                invalidate()
                return true
            }
        }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return try {
            if (activeTool == Tool.CROP) {
                return handleCropTouch(event)
            }
            val bmp = activeBitmap() ?: return false
            val ptr = nativePtr
            if (ptr == 0L || !InkNative.isLoaded) return false

            val evX = event.x
            val evY = event.y
            if (!evX.isFinite() || !evY.isFinite()) return true

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    didTransform = false
                    if (activeTool == Tool.PAN_ZOOM) {
                        gestureMode = GestureMode.PAN
                        lastPanX = evX
                        lastPanY = evY
                    } else if (activeTool == Tool.ERASER_STROKE) {
                        if (renderScale != viewScale || renderOffsetX != viewOffsetX || renderOffsetY != viewOffsetY) {
                            syncRenderAll()
                        }
                        gestureMode = GestureMode.DRAW
                        drawingActive = false
                        InkNative.nativeBeginEraseGesture(ptr)
                        eraseGestureOpen = true
                        if (InkNative.nativeEraseStrokeAt(
                                ptr, bmp, evX, evY,
                                eraserWidthWorld, viewScale, viewOffsetX, viewOffsetY
                            )
                        ) {
                            invalidate()
                        }
                    } else {
                        if (renderScale != viewScale || renderOffsetX != viewOffsetX || renderOffsetY != viewOffsetY) {
                            syncRenderAll()
                        }
                        val isAreaEraser = activeTool == Tool.ERASER_AREA
                        val started = InkNative.nativeBeginStroke(
                            ptr, bmp,
                            if (isAreaEraser) 1 else 0,
                            penColor,
                            evX, evY, event.eventTime,
                            if (isAreaEraser) eraserWidthWorld else penWidthWorld,
                            wetness,
                            viewScale, viewOffsetX, viewOffsetY
                        )
                        if (started) {
                            gestureMode = GestureMode.DRAW
                            drawingActive = true
                            strokeStartTimeMs = event.eventTime
                            invalidate()
                        } else {
                            // Outside A4 page — ignore drawing, still allow 2-finger pinch/scroll
                            gestureMode = GestureMode.WAIT_UP
                            drawingActive = false
                        }
                    }
                    true
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount >= 2) {
                        if (drawingActive) {
                            val elapsed = event.eventTime - strokeStartTimeMs
                            if (elapsed < 180L) {
                                InkNative.nativeCancelStroke(ptr, bmp, viewScale, viewOffsetX, viewOffsetY)
                            } else {
                                InkNative.nativeEndStroke(ptr, bmp, viewScale, viewOffsetX, viewOffsetY)
                            }
                            drawingActive = false
                            notifyUndoChanged()
                            invalidate()
                        }
                        endEraseGestureSafe()
                        gestureMode = GestureMode.PINCH
                        val x0 = event.getX(0); val y0 = event.getY(0)
                        val x1 = event.getX(1); val y1 = event.getY(1)
                        lastPinchSpan = max(1f, hypot(x1 - x0, y1 - y0))
                        lastPinchMidX = (x0 + x1) * 0.5f
                        lastPinchMidY = (y0 + y1) * 0.5f
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    when (gestureMode) {
                        GestureMode.PINCH -> {
                            if (event.pointerCount >= 2) {
                                val x0 = event.getX(0); val y0 = event.getY(0)
                                val x1 = event.getX(1); val y1 = event.getY(1)
                                val span = max(1f, hypot(x1 - x0, y1 - y0))
                                val midX = (x0 + x1) * 0.5f
                                val midY = (y0 + y1) * 0.5f
                                if (span.isFinite() && midX.isFinite() && midY.isFinite()) {
                                    val rawRatio = safeClamp(span / max(1f, lastPinchSpan), 0.72f, 1.40f)
                                    val newScale = safeClamp(viewScale * rawRatio, MIN_ZOOM, MAX_ZOOM)
                                    val actualRatio = newScale / max(0.05f, viewScale)

                                    viewOffsetX = midX - (lastPinchMidX - viewOffsetX) * actualRatio
                                    viewOffsetY = midY - (lastPinchMidY - viewOffsetY) * actualRatio
                                    viewScale = newScale
                                    clampOffsets()

                                    lastPinchSpan = span
                                    lastPinchMidX = midX
                                    lastPinchMidY = midY
                                    didTransform = true
                                    onZoomChanged?.invoke(viewScale)
                                    invalidate()
                                }
                            }
                        }

                        GestureMode.PAN -> {
                            viewOffsetX += (evX - lastPanX)
                            viewOffsetY += (evY - lastPanY)
                            lastPanX = evX
                            lastPanY = evY
                            clampOffsets()
                            didTransform = true
                            invalidate()
                        }

                        GestureMode.DRAW -> {
                            if (activeTool == Tool.ERASER_STROKE) {
                                var erased = false
                                for (h in 0 until event.historySize) {
                                    val hx = event.getHistoricalX(h)
                                    val hy = event.getHistoricalY(h)
                                    if (hx.isFinite() && hy.isFinite() &&
                                        InkNative.nativeEraseStrokeAt(
                                            ptr, bmp, hx, hy,
                                            eraserWidthWorld, viewScale, viewOffsetX, viewOffsetY
                                        )
                                    ) erased = true
                                }
                                if (InkNative.nativeEraseStrokeAt(
                                        ptr, bmp, evX, evY,
                                        eraserWidthWorld, viewScale, viewOffsetX, viewOffsetY
                                    )
                                ) erased = true
                                if (erased) invalidate()
                            } else if (drawingActive) {
                                val isAreaEraser = activeTool == Tool.ERASER_AREA
                                val widthVal = if (isAreaEraser) eraserWidthWorld else penWidthWorld
                                for (h in 0 until event.historySize) {
                                    val hx = event.getHistoricalX(h)
                                    val hy = event.getHistoricalY(h)
                                    if (hx.isFinite() && hy.isFinite()) {
                                        InkNative.nativeMoveStroke(
                                            ptr, bmp, hx, hy,
                                            event.getHistoricalEventTime(h),
                                            widthVal, wetness,
                                            viewScale, viewOffsetX, viewOffsetY
                                        )
                                    }
                                }
                                InkNative.nativeMoveStroke(
                                    ptr, bmp, evX, evY, event.eventTime,
                                    widthVal, wetness,
                                    viewScale, viewOffsetX, viewOffsetY
                                )
                                invalidate()
                            }
                        }

                        else -> Unit
                    }
                    true
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    if (gestureMode == GestureMode.PINCH) {
                        gestureMode = GestureMode.WAIT_UP
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (drawingActive) {
                        InkNative.nativeEndStroke(ptr, bmp, viewScale, viewOffsetX, viewOffsetY)
                        drawingActive = false
                        notifyUndoChanged()
                        invalidate()
                    }
                    endEraseGestureSafe()
                    if (didTransform) {
                        clampOffsets()
                        syncRenderAll()
                        didTransform = false
                    }
                    gestureMode = GestureMode.NONE
                    true
                }

                else -> super.onTouchEvent(event)
            }
        } catch (_: Throwable) {
            drawingActive = false
            endEraseGestureSafe()
            gestureMode = GestureMode.NONE
            true
        }
    }

    fun addPageAfterCurrent(): Boolean {
        val ptr = nativePtr
        if (ptr == 0L || !InkNative.isLoaded) return false
        return try {
            val insertedIdx = InkNative.nativeAddPage(ptr, currentPageIndex)
            if (insertedIdx >= 0) {
                pageCount = InkNative.nativeGetPageCount(ptr).coerceAtLeast(1)
                currentPageIndex = insertedIdx.coerceIn(0, max(0, pageCount - 1))
                // Scroll smoothly to the newly added blank page
                viewOffsetY = topViewportInsetPx - pageTopWorld(currentPageIndex) * viewScale
                clampOffsets()
                syncRenderAll()
                onPageChanged?.invoke(currentPageIndex + 1, pageCount)
                notifyUndoChanged()
                true
            } else {
                onFeedback?.invoke("Max 20 pages limit")
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun deleteCurrentPage(): Boolean {
        val bmp = activeBitmap() ?: return false
        val ptr = nativePtr
        if (ptr == 0L || !InkNative.isLoaded) return false
        if (pageCount <= 1) {
            onFeedback?.invoke("Kam se kam 1 page rahega")
            return false
        }
        return try {
            val ok = InkNative.nativeDeletePage(ptr, bmp, currentPageIndex, viewScale, viewOffsetX, viewOffsetY)
            if (ok) {
                pageCount = InkNative.nativeGetPageCount(ptr).coerceAtLeast(1)
                currentPageIndex = currentPageIndex.coerceIn(0, max(0, pageCount - 1))
                clampOffsets()
                syncRenderAll()
                onPageChanged?.invoke(currentPageIndex + 1, pageCount)
                notifyUndoChanged()
            }
            ok
        } catch (_: Throwable) {
            false
        }
    }

    fun clearCurrentPage(): Boolean {
        val bmp = activeBitmap() ?: return false
        val ptr = nativePtr
        if (ptr == 0L || !InkNative.isLoaded) return false
        return try {
            endEraseGestureSafe()
            val ok = InkNative.nativeClearPage(ptr, bmp, currentPageIndex, viewScale, viewOffsetX, viewOffsetY)
            if (ok) {
                renderScale = viewScale
                renderOffsetX = viewOffsetX
                renderOffsetY = viewOffsetY
                invalidate()
            }
            notifyUndoChanged()
            ok
        } catch (_: Throwable) {
            false
        }
    }

    fun clearAll() {
        val bmp = activeBitmap() ?: return
        val ptr = nativePtr
        if (ptr == 0L || !InkNative.isLoaded) return
        try {
            endEraseGestureSafe()
            InkNative.nativeClearAll(ptr, bmp)
            renderScale = viewScale
            renderOffsetX = viewOffsetX
            renderOffsetY = viewOffsetY
            notifyUndoChanged()
            invalidate()
        } catch (_: Throwable) {}
    }

    fun undo(): Boolean {
        val bmp = activeBitmap() ?: return false
        val ptr = nativePtr
        if (ptr == 0L || !InkNative.isLoaded) return false
        return try {
            endEraseGestureSafe()
            val ok = InkNative.nativeUndo(ptr, bmp, viewScale, viewOffsetX, viewOffsetY)
            if (ok) {
                pageCount = InkNative.nativeGetPageCount(ptr).coerceAtLeast(1)
                currentPageIndex = currentPageIndex.coerceIn(0, max(0, pageCount - 1))
                clampOffsets()
                syncRenderAll()
                onPageChanged?.invoke(currentPageIndex + 1, pageCount)
            }
            notifyUndoChanged()
            ok
        } catch (_: Throwable) {
            false
        }
    }

    fun fitToContent() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 40f || h <= 40f) return

        val ptr = nativePtr
        var minX = 0f
        var minY = 0f
        var maxX = PAGE_W
        var maxY = PAGE_H
        var hasInk = false

        if (ptr != 0L && InkNative.isLoaded) {
            hasInk = try {
                InkNative.nativeGetInkBounds(ptr, -1, viewScale, viewOffsetX, viewOffsetY, true, inkBoundsScratch)
            } catch (_: Throwable) {
                false
            }
            if (hasInk) {
                minX = min(0f, inkBoundsScratch[0])
                maxX = max(PAGE_W, inkBoundsScratch[2])
                minY = inkBoundsScratch[1]
                maxY = inkBoundsScratch[3]
            }
        }

        if (!hasInk) {
            // Fit current A4 page neatly inside viewport
            minY = pageTopWorld(currentPageIndex)
            maxY = minY + PAGE_H
        }

        val pad = dpF(12f)
        val topPad = max(dpF(20f), topViewportInsetPx)
        val availW = max(24f, w - pad * 2f)
        val availH = max(24f, h - topPad - pad)
        val contentW = max(12f, maxX - minX)
        val contentH = max(12f, maxY - minY)

        viewScale = safeClamp(min(availW / contentW, availH / contentH), MIN_ZOOM, MAX_ZOOM)
        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        viewOffsetX = w * 0.5f - cx * viewScale
        viewOffsetY = topPad + availH * 0.5f - cy * viewScale
        clampOffsets()
        onZoomChanged?.invoke(viewScale)
        syncRenderAll()
    }

    fun resetView() {
        val w = width.toFloat()
        if (w <= 20f) return
        val hMargin = dpF(8f)
        viewScale = safeClamp((w - hMargin * 2f) / PAGE_W, MIN_ZOOM, MAX_ZOOM)
        viewOffsetX = (w - PAGE_W * viewScale) * 0.5f
        viewOffsetY = topViewportInsetPx - pageTopWorld(currentPageIndex) * viewScale
        clampOffsets()
        onZoomChanged?.invoke(viewScale)
        syncRenderAll()
    }

    fun syncRenderAll() {
        val bmp = activeBitmap() ?: return
        val ptr = nativePtr
        if (ptr == 0L || !InkNative.isLoaded) return
        try {
            renderScale = viewScale
            renderOffsetX = viewOffsetX
            renderOffsetY = viewOffsetY
            InkNative.nativeRenderAll(ptr, bmp, renderScale, renderOffsetX, renderOffsetY)
            invalidate()
        } catch (_: Throwable) {}
    }

    fun release() {
        val ptr = nativePtr
        nativePtr = 0L
        if (ptr != 0L && InkNative.isLoaded) {
            try { InkNative.nativeDestroy(ptr) } catch (_: Throwable) {}
        }
        val b = inkBitmap
        inkBitmap = null
        try {
            if (b != null && !b.isRecycled) b.recycle()
        } catch (_: Throwable) {}
    }
}
