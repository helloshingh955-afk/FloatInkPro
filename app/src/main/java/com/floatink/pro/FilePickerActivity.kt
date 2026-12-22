package com.floatink.pro

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle

class FilePickerActivity : Activity() {

    companion object {
        private const val REQ_PICK_IMAGE = 502
        private const val KEY_LAUNCHED = "picker_launched"

        @Volatile
        private var pendingHandler: ((Array<Uri>?) -> Unit)? = null

        fun setPendingHandler(handler: ((Array<Uri>?) -> Unit)?) {
            val prev = pendingHandler
            pendingHandler = handler
            if (prev != null && prev !== handler) {
                try { prev.invoke(null) } catch (_: Throwable) {}
            }
        }

        private fun deliverResult(uris: Array<Uri>?) {
            val handler = pendingHandler
            pendingHandler = null
            if (handler != null) {
                try { handler.invoke(uris) } catch (_: Throwable) {}
            }
        }
    }

    private var launched = false
    private var delivered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)

        launched = savedInstanceState?.getBoolean(KEY_LAUNCHED, false) ?: false
        if (!launched) {
            launched = true
            launchPicker()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_LAUNCHED, launched)
    }

    private fun launchPicker() {
        try {
            val openDoc = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
            }
            @Suppress("DEPRECATION")
            startActivityForResult(openDoc, REQ_PICK_IMAGE)
        } catch (_: Throwable) {
            try {
                val getContent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                }
                @Suppress("DEPRECATION")
                startActivityForResult(Intent.createChooser(getContent, "Image chunein"), REQ_PICK_IMAGE)
            } catch (_: Throwable) {
                finishWith(null)
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_IMAGE) return

        val uris: Array<Uri>? = if (resultCode == RESULT_OK && data != null) {
            val single = data.data
            if (single != null) {
                arrayOf(single)
            } else {
                val clip = data.clipData
                if (clip != null && clip.itemCount > 0) {
                    val itemUri = clip.getItemAt(0)?.uri
                    if (itemUri != null) arrayOf(itemUri) else null
                } else null
            }
        } else {
            null
        }
        finishWith(uris)
    }

    private fun finishWith(uris: Array<Uri>?) {
        if (!delivered) {
            delivered = true
            deliverResult(uris)
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onDestroy() {
        if (!delivered && isFinishing) {
            delivered = true
            deliverResult(null)
        }
        super.onDestroy()
    }
}

