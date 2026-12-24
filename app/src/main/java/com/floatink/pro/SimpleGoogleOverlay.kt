package com.floatink.pro

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class SimpleGoogleOverlay(
    private val context: Context,
    private val wm: WindowManager,
    private val onToggleInk: () -> Unit,
    private val onRequestScreenLens: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var dockView: LinearLayout? = null
    private var googlePanel: LinearLayout? = null
    private var notesPanel: LinearLayout? = null
    private var webView: WebView? = null
    private var isDockAdded = false
    private var isGoogleOpen = false
    private var isNotesOpen = false

    private fun dp(v: Float): Int = (v * context.resources.displayMetrics.density).toInt()

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    // Sirf Right-side 15dp slim dock dikhao — koi window auto-open mat karo
    fun showDockOnly(showInk: Boolean = true, showGoogle: Boolean = true, showNotes: Boolean = true, showLens: Boolean = true) {
        mainHandler.post {
            if (isDockAdded) return@post
            val dock = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
            }

            fun makeSlimTab(label: String, bgHex: String, textHex: String = "#FFFFFF", onClick: () -> Unit): TextView {
                return TextView(context).apply {
                    text = label
                    textSize = 9.5f
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor(textHex))
                    layoutParams = LinearLayout.LayoutParams(dp(15f), dp(36f)).apply { bottomMargin = dp(4f) }
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(bgHex))
                        cornerRadii = floatArrayOf(
                            dp(5f).toFloat(), dp(5f).toFloat(), 0f, 0f,
                            0f, 0f, dp(5f).toFloat(), dp(5f).toFloat()
                        )
                    }
                    setOnClickListener { onClick() }
                }
            }

            if (showGoogle) dock.addView(makeSlimTab("G", "#E61A73E8") { toggleGoogle() })
            if (showNotes) dock.addView(makeSlimTab("N", "#E6F8FAFC", "#0F172A") { toggleNotes() })
            if (showLens) dock.addView(makeSlimTab("L", "#E6EA580C") {
                closeAllPanels()
                Toast.makeText(context, "Capturing for Lens...", Toast.LENGTH_SHORT).show()
                mainHandler.postDelayed({ onRequestScreenLens() }, 180)
            })
            if (showInk) dock.addView(makeSlimTab("X", "#E60F172A") {
                closeAllPanels()
                onToggleInk()
            })

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }

            try {
                wm.addView(dock, params)
                dockView = dock
                isDockAdded = true
            } catch (_: Throwable) {}
        }
    }

    fun hideDock() {
        mainHandler.post {
            closeAllPanels()
            dockView?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
            dockView = null
            isDockAdded = false
        }
    }

    fun closeAllPanels() {
        if (isGoogleOpen) toggleGoogle()
        if (isNotesOpen) toggleNotes()
    }

    fun toggle() = toggleGoogle()

    fun toggleGoogle() {
        mainHandler.post {
            if (isGoogleOpen) {
                googlePanel?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
                googlePanel = null
                isGoogleOpen = false
                return@post
            }
            if (isNotesOpen) toggleNotes()

            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#F5FFFFFF"))
            }

            val topBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(6f), dp(4f), dp(6f), dp(4f))
                setBackgroundColor(Color.parseColor("#0F172A"))
            }
            val title = TextView(context).apply {
                text = "Google"
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f)
            }
            val appBtn = Button(context).apply {
                text = "App"
                textSize = 11f
                setTextColor(Color.parseColor("#93C5FD"))
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    closeAllPanels()
                    showDockOnly(true, true, true, true)
                }
            }
            val closeBtn = Button(context).apply {
                text = "✕"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { toggleGoogle() }
            }
            topBar.addView(title)
            topBar.addView(appBtn)
            topBar.addView(closeBtn)

            val wv = WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                webViewClient = WebViewClient()
                loadUrl("https://www.google.com")
                layoutParams = LinearLayout.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, dp(360f))
            }
            webView = wv

            root.addView(topBar)
            root.addView(wv)

            val params = WindowManager.LayoutParams(
                (context.resources.displayMetrics.widthPixels * 0.90f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
            }
            try {
                wm.addView(root, params)
                googlePanel = root
                isGoogleOpen = true
            } catch (_: Throwable) {}
        }
    }

    fun toggleNotes() {
        mainHandler.post {
            if (isNotesOpen) {
                notesPanel?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
                notesPanel = null
                isNotesOpen = false
                return@post
            }
            if (isGoogleOpen) toggleGoogle()

            val prefs = context.getSharedPreferences("float_notes_quick", Context.MODE_PRIVATE)
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#F5FFFFFF"))
            }

            val topBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
                setBackgroundColor(Color.parseColor("#1E293B"))
            }
            val title = TextView(context).apply {
                text = "Quick Notes (Auto-save)"
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f)
            }
            val appBtn = Button(context).apply {
                text = "App"
                textSize = 11f
                setTextColor(Color.parseColor("#93C5FD"))
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    closeAllPanels()
                    showDockOnly(true, true, true, true)
                }
            }
            val closeBtn = Button(context).apply {
                text = "✕"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { toggleNotes() }
            }
            topBar.addView(title)
            topBar.addView(appBtn)
            topBar.addView(closeBtn)

            val edit = EditText(context).apply {
                hint = "Yahan likhein..."
                setText(prefs.getString("note_text", ""))
                gravity = Gravity.TOP
                setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
                setTextColor(Color.BLACK)
                setBackgroundColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, dp(260f))
                setOnFocusChangeListener { _, _ ->
                    prefs.edit().putString("note_text", text.toString()).apply()
                }
            }
            val saveBtn = Button(context).apply {
                text = "Save"
                setOnClickListener {
                    prefs.edit().putString("note_text", edit.text.toString()).apply()
                    Toast.makeText(context, "Note saved", Toast.LENGTH_SHORT).show()
                }
            }

            root.addView(topBar)
            root.addView(edit)
            root.addView(saveBtn)

            val params = WindowManager.LayoutParams(
                (context.resources.displayMetrics.widthPixels * 0.88f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
            }
            try {
                wm.addView(root, params)
                notesPanel = root
                isNotesOpen = true
            } catch (_: Throwable) {}
        }
    }

    fun openImageInGoogleLens(uri: Uri) {
        mainHandler.post {
            val packages = listOf("com.google.ar.lens", "com.google.android.googlequicksearchbox")
            for (pkg in packages) {
                try { context.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Throwable) {}
                try {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/*"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newRawUri("lens_img", uri)
                        setPackage(pkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(intent)
                    return@post
                } catch (_: Throwable) {}
            }
            try {
                val fallback = Intent(Intent.ACTION_SEND).apply {
                    type = "image/*"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("lens_img", uri)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(fallback, "Open with Google Lens").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            } catch (e: Throwable) {
                Toast.makeText(context, "Lens error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun openOnly(isNotes: Boolean = false) {
        showDockOnly(true, true, true, true)
        if (isNotes) {
            toggleNotes()
        } else {
            toggleGoogle()
        }
    }

    fun closeAndWipe() {
        mainHandler.post {
            try {
                webView?.loadUrl("about:blank")
                webView?.clearHistory()
            } catch (_: Throwable) {}
            closeAllPanels()
            hideDock()
        }
    }
}
