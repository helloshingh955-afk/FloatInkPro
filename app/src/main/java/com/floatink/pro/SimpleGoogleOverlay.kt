package com.floatink.pro

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.net.URLEncoder

class SimpleGoogleOverlay(private val context: Context, private val wm: WindowManager) {

    private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var webView: WebView? = null
    private var searchBox: EditText? = null
    private var isShown = false

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics).toInt()

    private fun roundBg(color: Int, radiusDp: Float, strokeColor: Int = Color.TRANSPARENT, strokeDp: Float = 0f) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0f) setStroke(dp(strokeDp), strokeColor)
        }

    fun isVisible(): Boolean = isShown

    fun toggle() {
        if (isShown) closeAndWipe() else show()
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun show() {
        if (isShown) return
        val dm = context.resources.displayMetrics
        val winW = (dm.widthPixels * 0.90f).toInt()
        val winH = (dm.heightPixels * 0.52f).toInt()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val lp = WindowManager.LayoutParams(
            winW,
            winH,
            type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(115f)
            alpha = 0.95f
        }
        params = lp

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(Color.parseColor("#FFFFFF"), 14f, Color.parseColor("#38BDF8"), 1.5f)
            elevation = dp(10f).toFloat()
            clipToOutline = true
        }

        // Top drag + search + close row
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(6f), dp(8f), dp(4f))
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        // Drag handle
        val drag = TextView(context).apply {
            text = "⋮"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 18f
            setPadding(dp(4f), 0, dp(6f), 0)
        }
        var dX = 0f; var dY = 0f; var sX = 0; var sY = 0
        drag.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dX = ev.rawX; dY = ev.rawY
                    sX = lp.x; sY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = sX + (ev.rawX - dX).toInt()
                    lp.y = (sY + (ev.rawY - dY).toInt()).coerceAtLeast(dp(24f))
                    try { wm.updateViewLayout(container, lp) } catch (_: Throwable) {}
                    true
                }
                else -> false
            }
        }

        val input = EditText(context).apply {
            hint = "Search Google (All)..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#0F172A"))
            textSize = 13f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = roundBg(Color.WHITE, 8f)
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            layoutParams = LinearLayout.LayoutParams(0, dp(32f), 1f).apply {
                marginEnd = dp(6f)
            }
        }
        searchBox = input

        val goBtn = TextView(context).apply {
            text = "Go"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            background = roundBg(Color.parseColor("#0B4FD6"), 8f)
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(32f)).apply {
                marginEnd = dp(6f)
            }
            setOnClickListener { runSearch(input.text?.toString().orEmpty()) }
        }

        val closeBtn = TextView(context).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            background = roundBg(Color.parseColor("#DC2626"), 8f)
            layoutParams = LinearLayout.LayoutParams(dp(32f), dp(32f))
            setOnClickListener { closeAndWipe() }
        }

        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                runSearch(input.text?.toString().orEmpty())
                true
            } else false
        }

        header.addView(drag)
        header.addView(input)
        header.addView(goBtn)
        header.addView(closeBtn)

        // Slim opacity slider row
        val opacityRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(2f), dp(10f), dp(4f))
            setBackgroundColor(Color.parseColor("#1E293B"))
        }
        val opLabel = TextView(context).apply {
            text = "Opacity 95%"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 10.5f
            layoutParams = LinearLayout.LayoutParams(dp(74f), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val opSlider = SeekBar(context).apply {
            max = 80 // 20% to 100%
            progress = 75
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                    val pct = 20 + p
                    lp.alpha = pct / 100f
                    opLabel.text = "Opacity $pct%"
                    try { wm.updateViewLayout(container, lp) } catch (_: Throwable) {}
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        opacityRow.addView(opLabel)
        opacityRow.addView(opSlider)

        // Minimal clean WebView (All/Web section only, no AI)
        val wv = WebView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            webViewClient = WebViewClient()
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                saveFormData = false
            }
            loadUrl("https://www.google.com/webhp?udm=14")
        }
        webView = wv

        container.addView(header)
        container.addView(opacityRow)
        container.addView(wv)

        root = container
        try {
            wm.addView(container, lp)
            isShown = true
        } catch (_: Throwable) {
            isShown = false
        }
    }

    private fun runSearch(raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) return
        val enc = URLEncoder.encode(q, "UTF-8")
        // udm=14 forces Google "All/Web" results without AI Overview
        webView?.loadUrl("https://www.google.com/search?udm=14&q=$enc")
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(searchBox?.windowToken, 0)
        } catch (_: Throwable) {}
    }

    fun closeAndWipe() {
        val wv = webView
        if (wv != null) {
            try {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                wv.clearCache(true)
                wv.clearFormData()
                wv.removeAllViews()
                wv.destroy()
            } catch (_: Throwable) {}
        }
        try {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        } catch (_: Throwable) {}
        webView = null
        searchBox?.setText("")
        searchBox = null
        root?.let {
            try { wm.removeView(it) } catch (_: Throwable) {}
        }
        root = null
        params = null
        isShown = false
    }
}
