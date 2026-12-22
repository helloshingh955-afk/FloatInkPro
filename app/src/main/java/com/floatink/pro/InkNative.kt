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

    external fun nativeBeginStroke(
        ptr: Long,
        bitmap: Bitmap,
        type: Int,
        color: Int,
        sx: Float,
        sy: Float,
        timeMs: Long,
        baseWidthPx: Float,
        wetness: Float,
        viewScale: Float,
        offsetX: Float,
        offsetY: Float
    )

    external fun nativeMoveStroke(
        ptr: Long,
        bitmap: Bitmap,
        sx: Float,
        sy: Float,
        timeMs: Long,
        baseWidthPx: Float,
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
        eraserWidthPx: Float,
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
    external fun nativeGetStrokeCount(ptr: Long): Int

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
        viewScale: Float,
        offsetX: Float,
        offsetY: Float,
        worldSpace: Boolean,
        outBounds: FloatArray
    ): Boolean
}

