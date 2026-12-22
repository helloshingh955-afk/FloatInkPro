package com.floatink.pro

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle

class CaptureRequestActivity : Activity() {

    companion object {
        private const val REQ_CAPTURE = 401
        private const val KEY_LAUNCHED = "launched"
    }

    private var launched = false
    private var resultDelivered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)

        launched = savedInstanceState?.getBoolean(KEY_LAUNCHED, false) ?: false
        if (!launched) {
            launched = true
            try {
                val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                @Suppress("DEPRECATION")
                startActivityForResult(mgr.createScreenCaptureIntent(), REQ_CAPTURE)
            } catch (_: Throwable) {
                sendCancelled()
                finish()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_LAUNCHED, launched)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return

        resultDelivered = true
        if (resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, FloatingInkService::class.java).apply {
                action = FloatingInkService.ACTION_CAPTURE_RESULT
                putExtra(FloatingInkService.EXTRA_RESULT_CODE, resultCode)
                putExtra(FloatingInkService.EXTRA_RESULT_DATA, data)
            }
            dispatchToService(svc)
        } else {
            sendCancelled()
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun sendCancelled() {
        if (resultDelivered) return
        resultDelivered = true
        val svc = Intent(this, FloatingInkService::class.java).apply {
            action = FloatingInkService.ACTION_CAPTURE_CANCELLED
        }
        dispatchToService(svc)
    }

    private fun dispatchToService(intent: Intent) {
        try {
            startService(intent)
        } catch (_: Throwable) {
            try {
                startForegroundService(intent)
            } catch (_: Throwable) {}
        }
    }

    override fun onDestroy() {
        if (!resultDelivered && isFinishing) {
            sendCancelled()
        }
        super.onDestroy()
    }
}

