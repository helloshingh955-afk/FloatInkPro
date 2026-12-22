package com.floatink.pro

import android.graphics.Bitmap

object InkNative {
    @Volatile
    var isLoaded: Boolean = false
        private set

    init {
        isLoaded = try {
            System.loadLibrary("inkengine")
            true
        } catch (_: Throwable) {
            false
        }
    }

    external fun nativeCreate(): Long
    external fun nativeDestroy(ptr: Long)

    external fun nativeConfigureLayout(
        ptr: Long,
        pageW: Float,
        pageH: Float,
        pageGap: Float,
        initialPages: Int
    )

    external fun nativeGetPageCount(ptr: Long): Int
    external fun nativeAddPage(ptr: Long, insertAfterIndex: Int): Int

    external fun nativeDeletePage(
        ptr: Long,
        bitmap: Bitmap,
        pageIndex: Int,
        viewScale: Float,
        offsetX: Float,
        offsetY: Float
    ): Boolean

    external fun nativeClearPage(
        ptr: Long,
        bitmap: Bitmap,
        pageIndex: Int,
        viewScale: Float,
        offsetX: Float,
        offsetY: Float
    ): Boolean

    external fun nativeBeginStroke(
        ptr: Long,
        bitmap: Bitmap,
        type: Int,
        color: Int,
        sx: Float,
        sy: Float,
        timeMs: Long,
        baseWidthWorld: Float,
        wetness: Float,
        viewScale: Float,
        offsetX: Float,
        offsetY: Float
    ): Boolean

    external fun nativeMoveStroke(
        ptr: Long,
        bitmap: Bitmap,
        sx: Float,
        sy: Float,
        timeMs: Long,
        baseWidthWorld: Float,
        wetness: Float,
        viewScale: Float,
        offsetX: Float,
        offsetY: Float
    )

    external fun nativeEndStroke(
        ptr: Long,
        bitmap: Bitmap,
        viewScale: Float,
        offsetX: Float,
        offsetY: Float
    )

    external fun nativeCancelStroke(
        ptr: Long,
        bitmap: Bitmap,
        viewScale: Float,
        offsetX: Float,
        offsetY: Float
    )

    external fun nativeBeginEraseGesture(ptr: Long)
    external fun nativeEndEraseGesture(ptr: Long)

    external fun nativeEraseStrokeAt(
        ptr: Long,
        bitmap: Bitmap,
        sx: Float,
        sy: Float,
        eraserWidthWorld: Float,
        viewScale: Float,
        offsetX: Float,
        offsetY: Float
    ): Boolean

    external fun nativeUndo(
        ptr: Long,
        bitmap: Bitmap,
        viewScale: Float,
        offsetX: Float,
        offsetY: Float
    ): Boolean

    external fun nativeCanUndo(ptr: Long): Boolean
    external fun nativeGetStrokeCount(ptr: Long, pageIndex: Int): Int

    external fun nativeRenderAll(
        ptr: Long,
        bitmap: Bitmap,
        viewScale: Float,
        offsetX: Float,
        offsetY: Float
    )

    external fun nativeClearAll(ptr: Long, bitmap: Bitmap)

    external fun nativeGetInkBounds(
        ptr: Long,
        pageIndex: Int,
        viewScale: Float,
        offsetX: Float,
        offsetY: Float,
        worldSpace: Boolean,
        outBounds: FloatArray
    ): Boolean
}
