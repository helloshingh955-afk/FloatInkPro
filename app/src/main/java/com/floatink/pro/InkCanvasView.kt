package com.floatink.pro

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

class InkCanvasView(context: Context) : View(context) {

    enum class Tool { PEN, ERASER_STROKE, ERASER_AREA, PAN_ZOOM, CROP }

    private enum class GestureMode { NONE, DRAW, PAN, PINCH, WAIT_UP }

    private enum class CropDragMode {
        NONE, MOVE, NEW_BOX,
        CORNER_TL, CORNER_TR, CORNER_BL, CORNER_BR,
        EDGE_L, EDGE_R, EDGE_T, EDGE_B
    }

    companion object {
        const val MIN_ZOOM = 0.15f
        const val MAX_ZOOM = 10.0f
    }

    @Volatile
    private var nativePtr: Long = if (InkNative.isLoaded) InkNative.nativeCreate() else 0L
    private var inkBitmap: Bitmap? = null
    private var capturedBitmap: Bitmap? = null
    private val capturedWorldRect = RectF()

    private val sheetWorldRect = RectF()
    private var baseSheetW = 0f
    private var baseSheetH = 0f
    private var sheetInitialized = false
    private val sheetScreenRect = RectF()
    private val tmpRectF = RectF()
    private val srcRect = Rect()
    private val dstRect = Rect()

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val capturedPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val sheetFillPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val sheetBorderPaint = Paint().apply {
        color = Color.argb(95, 100, 116, 139)
        style = Paint.Style.STROKE
        strokeWidth = dpF(1.2f)
    }
    private val sheetShadowPaint = Paint().apply {
        color = Color.argb(38, 15, 23, 42)
        style = Paint.Style.FILL
    }

    private val drawMatrix = Matrix()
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
    var penWidthPx: Float = 8f
    var wetness: Float = 0.85f
    var eraserWidthPx: Float = 38f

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

    var onZoomChanged: ((Float) -> Unit)? = null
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

    // Crop overlay state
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
        color = Color.argb(100, 255, 255, 255)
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

    private fun activeCapturedBitmap(): Bitmap? {
        val b = capturedBitmap ?: return null
        return if (b.isRecycled) null else b
    }

    fun hasCapturedBitmap(): Boolean = activeCapturedBitmap() != null

    fun setCapturedBitmap(bmp: Bitmap?, resetTransform: Boolean = true) {
        val prev = capturedBitmap
        capturedBitmap = null
        try {
            if (prev != null && prev !== bmp && !prev.isRecycled) {
                prev.recycle()
            }
        } catch (_: Throwable) {}

        if (bmp == null || bmp.isRecycled) {
            capturedWorldRect.setEmpty()
            invalidate()
            return
        }

        capturedBitmap = bmp
        if (resetTransform) {
            viewScale = 1f
            viewOffsetX = 0f
            viewOffsetY = 0f
            onZoomChanged?.invoke(1f)
        }
        val w = if (width > 0) width.toFloat() else bmp.width.toFloat()
        val h = if (height > 0) height.toFloat() else bmp.height.toFloat()
        capturedWorldRect.set(0f, 0f, max(1f, w), max(1f, h))
        if (!sheetInitialized) {
            baseSheetW = w
            baseSheetH = h
            sheetWorldRect.set(0f, 0f, w, h)
            sheetInitialized = true
        } else {
            sheetWorldRect.union(capturedWorldRect)
        }
        syncRenderAll()
    }

    fun clearCapturedBitmap() {
        setCapturedBitmap(null, resetTransform = false)
        if (sheetInitialized && baseSheetW > 0f && baseSheetH > 0f) {
            sheetWorldRect.set(0f, 0f, baseSheetW, baseSheetH)
            expandSheetToInk()
        }
        invalidate()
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

    fun getStrokeCount(): Int {
        val ptr = nativePtr
        if (ptr == 0L || !InkNative.isLoaded) return 0
        return try {
            InkNative.nativeGetStrokeCount(ptr)
        } catch (_: Throwable) {
            0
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

    private fun expandSheetToInk() {
        if (!sheetInitialized) return
        val ptr = nativePtr
        if (ptr == 0L || !InkNative.isLoaded) return
        val hasInk = try {
            InkNative.nativeGetInkBounds(ptr, viewScale, viewOffsetX, viewOffsetY, true, inkBoundsScratch)
        } catch (_: Throwable) {
            false
        }
        if (hasInk) {
            val pad = dpF(24f)
            sheetWorldRect.union(
                inkBoundsScratch[0] - pad,
                inkBoundsScratch[1] - pad,
                inkBoundsScratch[2] + pad,
                inkBoundsScratch[3] + pad
            )
        }
    }

    private fun mapWorldRectToScreen(world: RectF, out: RectF) {
        val s = if (viewScale.isFinite() && viewScale > 0.01f) viewScale else 1f
        out.set(
            world.left * s + viewOffsetX,
            world.top * s + viewOffsetY,
            world.right * s + viewOffsetX,
            world.bottom * s + viewOffsetY
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w < 8 || h < 8) return

        if (!sheetInitialized) {
            baseSheetW = w.toFloat()
            baseSheetH = h.toFloat()
            sheetWorldRect.set(0f, 0f, baseSheetW, baseSheetH)
            sheetInitialized = true
        }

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
                try {
                    cur?.recycle()
                } catch (_: Throwable) {}
                syncRenderAll()
            }
        }
        if (cropInitialized) clampCropRect()
    }

    override fun onDraw(canvas: Canvas) {
        try {
            val cap = activeCapturedBitmap()
            if (cap != null && !capturedWorldRect.isEmpty) {
                mapWorldRectToScreen(capturedWorldRect, tmpRectF)
                canvas.drawBitmap(cap, null, tmpRectF, capturedPaint)
            }

            if (sheetInitialized && !sheetWorldRect.isEmpty) {
                mapWorldRectToScreen(sheetWorldRect, sheetScreenRect)
                val alpha = (sheetOpacity * 255f).toInt().coerceIn(0, 255)
                if (alpha > 0) {
                    val showBorder = !hideVisualGuides &&
                        (sheetScreenRect.left > 0.5f || sheetScreenRect.top > 0.5f ||
                            sheetScreenRect.right < width - 0.5f || sheetScreenRect.bottom < height - 0.5f)
                    if (showBorder && cap == null) {
                        val sh = dpF(3f)
                        tmpRectF.set(
                            sheetScreenRect.left + sh,
                            sheetScreenRect.top + sh,
                            sheetScreenRect.right + sh,
                            sheetScreenRect.bottom + sh
                        )
                        sheetShadowPaint.alpha = (alpha * 38) / 255
                        canvas.drawRect(tmpRectF, sheetShadowPaint)
                    }
                    sheetFillPaint.alpha = alpha
                    canvas.drawRect(sheetScreenRect, sheetFillPaint)
                    if (showBorder) {
                        sheetBorderPaint.alpha = (alpha * 110) / 255
                        canvas.drawRect(sheetScreenRect, sheetBorderPaint)
                    }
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

            if (activeTool == Tool.CROP) {
                drawCropOverlay(canvas)
            }
        } catch (_: Throwable) {
            // Guard UI frame against unexpected draw errors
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
            cropRect.set(w * 0.14f, h * 0.22f, w * 0.86f, h * 0.78f)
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
                                eraserWidthPx, viewScale, viewOffsetX, viewOffsetY
                            )
                        ) {
                            invalidate()
                        }
                    } else {
                        if (renderScale != viewScale || renderOffsetX != viewOffsetX || renderOffsetY != viewOffsetY) {
                            syncRenderAll()
                        }
                        gestureMode = GestureMode.DRAW
                        drawingActive = true
                        strokeStartTimeMs = event.eventTime
                        val isAreaEraser = activeTool == Tool.ERASER_AREA
                        InkNative.nativeBeginStroke(
                            ptr, bmp,
                            if (isAreaEraser) 1 else 0,
                            penColor,
                            evX, evY, event.eventTime,
                            if (isAreaEraser) eraserWidthPx else penWidthPx,
                            wetness,
                            viewScale, viewOffsetX, viewOffsetY
                        )
                        invalidate()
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
                                if (activeTool == Tool.PEN) expandSheetToInk()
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
                            didTransform = true
                            onZoomChanged?.invoke(viewScale)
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
                                            eraserWidthPx, viewScale, viewOffsetX, viewOffsetY
                                        )
                                    ) erased = true
                                }
                                if (InkNative.nativeEraseStrokeAt(
                                        ptr, bmp, evX, evY,
                                        eraserWidthPx, viewScale, viewOffsetX, viewOffsetY
                                    )
                                ) erased = true
                                if (erased) invalidate()
                            } else if (drawingActive) {
                                val isAreaEraser = activeTool == Tool.ERASER_AREA
                                val widthVal = if (isAreaEraser) eraserWidthPx else penWidthPx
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
                        if (activeTool == Tool.PEN) expandSheetToInk()
                        drawingActive = false
                        notifyUndoChanged()
                        invalidate()
                    }
                    endEraseGestureSafe()
                    if (didTransform) {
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

    fun undo(): Boolean {
        val bmp = activeBitmap() ?: return false
        val ptr = nativePtr
        if (ptr == 0L || !InkNative.isLoaded) return false
        return try {
            endEraseGestureSafe()
            val ok = InkNative.nativeUndo(ptr, bmp, viewScale, viewOffsetX, viewOffsetY)
            if (ok) {
                if (sheetInitialized && baseSheetW > 0f && baseSheetH > 0f) {
                    sheetWorldRect.set(0f, 0f, baseSheetW, baseSheetH)
                    if (!capturedWorldRect.isEmpty) sheetWorldRect.union(capturedWorldRect)
                    expandSheetToInk()
                }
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

    fun fitToContent(topPaddingPx: Float = dpF(56f)) {
        val ptr = nativePtr
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 40f || h <= 40f) return

        var hasBounds = false
        var minX = 0f
        var minY = 0f
        var maxX = 0f
        var maxY = 0f

        if (ptr != 0L && InkNative.isLoaded) {
            val found = try {
                InkNative.nativeGetInkBounds(ptr, viewScale, viewOffsetX, viewOffsetY, true, inkBoundsScratch)
            } catch (_: Throwable) {
                false
            }
            if (found) {
                minX = inkBoundsScratch[0]
                minY = inkBoundsScratch[1]
                maxX = inkBoundsScratch[2]
                maxY = inkBoundsScratch[3]
                hasBounds = true
            }
        }

        if (activeCapturedBitmap() != null && !capturedWorldRect.isEmpty) {
            if (!hasBounds) {
                minX = capturedWorldRect.left
                minY = capturedWorldRect.top
                maxX = capturedWorldRect.right
                maxY = capturedWorldRect.bottom
                hasBounds = true
            } else {
                minX = min(minX, capturedWorldRect.left)
                minY = min(minY, capturedWorldRect.top)
                maxX = max(maxX, capturedWorldRect.right)
                maxY = max(maxY, capturedWorldRect.bottom)
            }
        }

        if (!hasBounds) {
            resetView()
            onFeedback?.invoke("Fit: board khali hai")
            return
        }

        val pad = dpF(16f)
        val safeTop = safeClamp(topPaddingPx, 0f, h * 0.45f)
        val availW = max(24f, w - pad * 2f)
        val availH = max(24f, h - safeTop - pad)
        val contentW = max(12f, maxX - minX)
        val contentH = max(12f, maxY - minY)

        val targetScale = safeClamp(min(availW / contentW, availH / contentH), MIN_ZOOM, MAX_ZOOM)
        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        val targetCenterX = w * 0.5f
        val targetCenterY = safeTop + (h - safeTop - pad) * 0.5f

        viewScale = targetScale
        viewOffsetX = targetCenterX - cx * targetScale
        viewOffsetY = targetCenterY - cy * targetScale
        onZoomChanged?.invoke(viewScale)
        syncRenderAll()
    }

    fun autoCropToInk() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 20f || h <= 20f) return

        var found = false
        var l = 0f
        var t = 0f
        var r = 0f
        var b = 0f

        val ptr = nativePtr
        if (ptr != 0L && InkNative.isLoaded) {
            val inkFound = try {
                InkNative.nativeGetInkBounds(ptr, viewScale, viewOffsetX, viewOffsetY, false, inkBoundsScratch)
            } catch (_: Throwable) {
                false
            }
            if (inkFound) {
                l = inkBoundsScratch[0]
                t = inkBoundsScratch[1]
                r = inkBoundsScratch[2]
                b = inkBoundsScratch[3]
                found = true
            }
        }

        if (activeCapturedBitmap() != null && !capturedWorldRect.isEmpty) {
            mapWorldRectToScreen(capturedWorldRect, tmpRectF)
            if (!found) {
                l = tmpRectF.left
                t = tmpRectF.top
                r = tmpRectF.right
                b = tmpRectF.bottom
                found = true
            } else {
                l = min(l, tmpRectF.left)
                t = min(t, tmpRectF.top)
                r = max(r, tmpRectF.right)
                b = max(b, tmpRectF.bottom)
            }
        }

        if (!found) {
            cropInitialized = false
            ensureCropRectValid()
            onFeedback?.invoke("Koi drawing nahi mili")
            invalidate()
            return
        }

        val pad = dpF(16f)
        cropRect.set(
            safeClamp(l - pad, 0f, w),
            safeClamp(t - pad, 0f, h),
            safeClamp(r + pad, 0f, w),
            safeClamp(b + pad, 0f, h)
        )
        cropInitialized = true
        clampCropRect()
        invalidate()
    }

    fun exportCroppedBitmap(saveTransparent: Boolean, includeCaptured: Boolean = true): Bitmap? {
        syncRenderAll()
        val bmp = activeBitmap() ?: return null
        ensureCropRectValid()
        val bw = bmp.width
        val bh = bmp.height
        if (bw < 4 || bh < 4) return null

        val left = cropRect.left.toInt().coerceIn(0, max(0, bw - 1))
        val top = cropRect.top.toInt().coerceIn(0, max(0, bh - 1))
        val right = cropRect.right.toInt().coerceIn(left + 1, bw)
        val bottom = cropRect.bottom.toInt().coerceIn(top + 1, bh)
        val cw = right - left
        val ch = bottom - top
        if (cw < 4 || ch < 4) return null

        return try {
            val out = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            if (!saveTransparent) {
                canvas.drawColor(Color.WHITE)
            }
            val cap = if (includeCaptured) activeCapturedBitmap() else null
            if (cap != null && !capturedWorldRect.isEmpty) {
                mapWorldRectToScreen(capturedWorldRect, tmpRectF)
                tmpRectF.offset(-left.toFloat(), -top.toFloat())
                canvas.drawBitmap(cap, null, tmpRectF, capturedPaint)

                if (sheetOpacity > 0f && !sheetWorldRect.isEmpty) {
                    mapWorldRectToScreen(sheetWorldRect, sheetScreenRect)
                    sheetScreenRect.offset(-left.toFloat(), -top.toFloat())
                    sheetFillPaint.alpha = (sheetOpacity * 255f).toInt().coerceIn(0, 255)
                    canvas.drawRect(sheetScreenRect, sheetFillPaint)
                }
            }
            srcRect.set(left, top, right, bottom)
            dstRect.set(0, 0, cw, ch)
            canvas.drawBitmap(bmp, srcRect, dstRect, null)
            out
        } catch (_: Throwable) {
            onFeedback?.invoke("Crop memory error — chhota area chunein")
            null
        }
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
        } catch (_: Throwable) {
            // Safe ignore
        }
    }

    fun resetView() {
        viewScale = 1f
        viewOffsetX = 0f
        viewOffsetY = 0f
        onZoomChanged?.invoke(1f)
        syncRenderAll()
    }

    fun clearAll() {
        val bmp = activeBitmap() ?: return
        val ptr = nativePtr
        if (ptr == 0L || !InkNative.isLoaded) return
        try {
            endEraseGestureSafe()
            InkNative.nativeClearAll(ptr, bmp)
            if (sheetInitialized && baseSheetW > 0f && baseSheetH > 0f && activeCapturedBitmap() == null) {
                sheetWorldRect.set(0f, 0f, baseSheetW, baseSheetH)
            }
            notifyUndoChanged()
            invalidate()
        } catch (_: Throwable) {
            // Safe ignore
        }
    }

    fun release() {
        val ptr = nativePtr
        nativePtr = 0L
        if (ptr != 0L && InkNative.isLoaded) {
            try {
                InkNative.nativeDestroy(ptr)
            } catch (_: Throwable) {}
        }
        val b = inkBitmap
        inkBitmap = null
        try {
            if (b != null && !b.isRecycled) b.recycle()
        } catch (_: Throwable) {}
        val c = capturedBitmap
        capturedBitmap = null
        try {
            if (c != null && !c.isRecycled) c.recycle()
        } catch (_: Throwable) {}
    }
}

