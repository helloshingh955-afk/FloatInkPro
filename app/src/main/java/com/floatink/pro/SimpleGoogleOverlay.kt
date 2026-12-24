package com.floatink.pro

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.text.Editable
import android.text.TextWatcher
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
import android.widget.Toast
import java.net.URLEncoder

class SimpleGoogleOverlay(
    private val context: Context,
    private val wm: WindowManager,
    private val onRequestScreenImage: (() -> Unit)? = null
) {
    private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var edgeHandle: TextView? = null
    private var unlockBubble: TextView? = null

    private var webView: WebView? = null
    private var searchBox: EditText? = null
    private var notesBox: EditText? = null
    private var googleSection: LinearLayout? = null
    private var notesSection: LinearLayout? = null
    private var pastedImageBanner: TextView? = null
    private var pendingImageUri: Uri? = null

    private var isAdded = false
    private var isCollapsedToEdge = false
    private var isLocked = false
    private var currentNoteId: String? = null

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics).toInt()

    private fun roundBg(color: Int, radiusDp: Float, strokeColor: Int = Color.TRANSPARENT, strokeDp: Float = 0f) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0f) setStroke(dp(strokeDp), strokeColor)
        }

    fun isVisible(): Boolean = isAdded && !isCollapsedToEdge

    fun toggle(startOnNotes: Boolean = false) {
        if (!isAdded) show(startOnNotes)
        else if (isCollapsedToEdge) expandFromEdge(startOnNotes)
        else collapseToEdge()
    }

    private fun setOverlayLocked(lock: Boolean) {
        val lp = params ?: return
        val container = root ?: return
        isLocked = lock
        if (lock) {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            unlockBubble?.visibility = View.VISIBLE
            Toast.makeText(context, "Locked — peeche ki app chalayein", Toast.LENGTH_SHORT).show()
        } else {
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv() and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            unlockBubble?.visibility = View.GONE
        }
        try { wm.updateViewLayout(container, lp) } catch (_: Throwable) {}
    }

    fun attachCapturedImage(uri: Uri) {
        pendingImageUri = uri
        if (!isAdded) show(false) else expandFromEdge(false)
        pastedImageBanner?.apply {
            text = "Image ready ✓ — Tap to search on Google"
            visibility = View.VISIBLE
        }
        openImageInGoogle(uri)
    }

    private fun openImageInGoogle(uri: Uri) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                setPackage("com.google.android.googlequicksearchbox")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
        } catch (_: Throwable) {
            try {
                val fallback = Intent(Intent.ACTION_SEND).apply {
                    type = "image/*"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(fallback, "Search image with Google").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Throwable) {
                Toast.makeText(context, "Image search app nahi mila", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun show(startOnNotes: Boolean = false) {
        if (isAdded) {
            expandFromEdge(startOnNotes)
            return
        }
        val dm = context.resources.displayMetrics
        val winW = (dm.widthPixels * 0.90f).toInt()
        val winH = (dm.heightPixels * 0.56f).toInt()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val lp = WindowManager.LayoutParams(
            winW, winH, type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(90f)
            alpha = 0.96f
        }
        params = lp

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(Color.WHITE, 14f, Color.parseColor("#CBD5E1"), 1.2f)
            elevation = dp(8f).toFloat()
            clipToOutline = true
        }

        // Header: Drag + Tabs + Lock + Minimize to edge + Close
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(6f), dp(8f), dp(5f))
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        val drag = TextView(context).apply {
            text = "⋮"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 18f
            setPadding(dp(4f), 0, dp(6f), 0)
        }
        var dX = 0f; var dY = 0f; var sX = 0; var sY = 0
        drag.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dX = ev.rawX; dY = ev.rawY; sX = lp.x; sY = lp.y; true }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = sX + (ev.rawX - dX).toInt()
                    lp.y = (sY + (ev.rawY - dY).toInt()).coerceAtLeast(dp(24f))
                    try { wm.updateViewLayout(container, lp) } catch (_: Throwable) {}
                    true
                }
                else -> false
            }
        }

        val tabGoogle = TextView(context).apply {
            text = "Google"
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28f)).apply { marginEnd = dp(4f) }
        }
        val tabNotes = TextView(context).apply {
            text = "Notes"
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28f))
        }
        fun switchTab(notesActive: Boolean) {
            googleSection?.visibility = if (notesActive) View.GONE else View.VISIBLE
            notesSection?.visibility = if (notesActive) View.VISIBLE else View.GONE
            tabGoogle.background = roundBg(if (notesActive) Color.parseColor("#1E293B") else Color.parseColor("#0B4FD6"), 8f)
            tabGoogle.setTextColor(Color.WHITE)
            tabNotes.background = roundBg(if (notesActive) Color.parseColor("#E6EB9E") else Color.parseColor("#1E293B"), 8f)
            tabNotes.setTextColor(if (notesActive) Color.parseColor("#1C1917") else Color.WHITE)
        }
        tabGoogle.setOnClickListener { switchTab(false) }
        tabNotes.setOnClickListener { switchTab(true) }

        val spacer = View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }

        val lockBtn = TextView(context).apply {
            text = "🔓"
            textSize = 12f
            gravity = Gravity.CENTER
            background = roundBg(Color.parseColor("#334155"), 8f)
            layoutParams = LinearLayout.LayoutParams(dp(28f), dp(28f)).apply { marginEnd = dp(4f) }
            setOnClickListener { setOverlayLocked(true) }
        }
        val sideBtn = TextView(context).apply {
            text = "▸"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            background = roundBg(Color.parseColor("#334155"), 8f)
            layoutParams = LinearLayout.LayoutParams(dp(28f), dp(28f)).apply { marginEnd = dp(4f) }
            setOnClickListener { collapseToEdge() }
        }
        val closeBtn = TextView(context).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            background = roundBg(Color.parseColor("#DC2626"), 8f)
            layoutParams = LinearLayout.LayoutParams(dp(28f), dp(28f))
            setOnClickListener { closeAndWipe() }
        }

        header.addView(drag)
        header.addView(tabGoogle)
        header.addView(tabNotes)
        header.addView(spacer)
        header.addView(lockBtn)
        header.addView(sideBtn)
        header.addView(closeBtn)

        // Opacity slider row
        val opacityRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(2f), dp(10f), dp(4f))
            setBackgroundColor(Color.parseColor("#1E293B"))
        }
        val opLabel = TextView(context).apply {
            text = "Opacity 96%"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 10.5f
            layoutParams = LinearLayout.LayoutParams(dp(74f), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val opSlider = SeekBar(context).apply {
            max = 80
            progress = 76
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

        // === GOOGLE SECTION ===
        val gSec = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            setBackgroundColor(Color.parseColor("#F1F5F9"))
        }
        val input = EditText(context).apply {
            hint = "Search or paste image..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#0F172A"))
            textSize = 13f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = roundBg(Color.WHITE, 8f, Color.parseColor("#CBD5E1"), 1f)
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            layoutParams = LinearLayout.LayoutParams(0, dp(32f), 1f).apply { marginEnd = dp(5f) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            input.setOnReceiveContentListener(arrayOf("image/*")) { _, payload ->
                val clip = payload.clip
                for (i in 0 until clip.itemCount) {
                    val uri = clip.getItemAt(i).uri
                    if (uri != null) {
                        attachCapturedImage(uri)
                        return@setOnReceiveContentListener null
                    }
                }
                payload
            }
        }
        searchBox = input

        val imgBtn = TextView(context).apply {
            text = "Img"
            setTextColor(Color.WHITE)
            textSize = 11f
            gravity = Gravity.CENTER
            background = roundBg(Color.parseColor("#0284C7"), 8f)
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(32f)).apply { marginEnd = dp(5f) }
            setOnClickListener {
                collapseToEdge()
                onRequestScreenImage?.invoke()
            }
        }
        val goBtn = TextView(context).apply {
            text = "Go"
            setTextColor(Color.WHITE)
            textSize = 11.5f
            gravity = Gravity.CENTER
            background = roundBg(Color.parseColor("#0B4FD6"), 8f)
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(32f))
            setOnClickListener { runSearch(input.text?.toString().orEmpty()) }
        }
        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) { runSearch(input.text?.toString().orEmpty()); true } else false
        }
        searchRow.addView(input)
        searchRow.addView(imgBtn)
        searchRow.addView(goBtn)

        val imgBanner = TextView(context).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#0C4A6E"))
            setBackgroundColor(Color.parseColor("#E0F2FE"))
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            visibility = View.GONE
            setOnClickListener { pendingImageUri?.let { openImageInGoogle(it) } }
        }
        pastedImageBanner = imgBanner

        val wv = WebView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            webViewClient = WebViewClient()
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
            }
            loadUrl("https://www.google.com/webhp?udm=14")
        }
        webView = wv
        gSec.addView(searchRow)
        gSec.addView(imgBanner)
        gSec.addView(wv)
        googleSection = gSec

        // === SOFT MUTED YELLOW NOTES SECTION (auto-saves to SavedNotes folder) ===
        val nSec = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F1F4B5"))
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val noteActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6f))
        }
        val noteTitle = TextView(context).apply {
            text = "Auto-Saved Note"
            setTextColor(Color.parseColor("#3F3F20"))
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val copyAllBtn = TextView(context).apply {
            text = "Copy All"
            setTextColor(Color.WHITE)
            textSize = 11f
            gravity = Gravity.CENTER
            background = roundBg(Color.parseColor("#0F172A"), 8f)
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28f))
            setOnClickListener {
                val txt = notesBox?.text?.toString().orEmpty()
                if (txt.isNotEmpty()) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("FloatInk Note", txt))
                    Toast.makeText(context, "Copied all text!", Toast.LENGTH_SHORT).show()
                }
            }
        }
        noteActions.addView(noteTitle)
        noteActions.addView(copyAllBtn)

        val nBox = EditText(context).apply {
            hint = "Type or paste notes here (saved in SavedNotes folder)..."
            setHintTextColor(Color.parseColor("#78716C"))
            setTextColor(Color.parseColor("#1C1917"))
            textSize = 14f
            gravity = Gravity.TOP or Gravity.START
            background = roundBg(Color.parseColor("#F8FAD9"), 10f, Color.parseColor("#D9DE8E"), 1f)
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val txt = s?.toString().orEmpty()
                    if (txt.isNotBlank()) {
                        val saved = FloatingNotesStore.saveNote(context, currentNoteId, txt)
                        currentNoteId = saved.id
                    }
                }
            })
        }
        notesBox = nBox
        nSec.addView(noteActions)
        nSec.addView(nBox)
        notesSection = nSec

        container.addView(header)
        container.addView(opacityRow)
        container.addView(gSec)
        container.addView(nSec)

        switchTab(startOnNotes)
        root = container

        // Slim side edge handle
        val eLp = WindowManager.LayoutParams(
            dp(22f), dp(38f), type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            y = dp(160f)
        }
        val handle = TextView(context).apply {
            text = "💡"
            textSize = 11f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6F1F4B5"))
                cornerRadii = floatArrayOf(dp(8f).toFloat(), dp(8f).toFloat(), 0f, 0f, 0f, 0f, dp(8f).toFloat(), dp(8f).toFloat())
                setStroke(dp(1f), Color.parseColor("#C7CD7D"))
            }
            elevation = dp(4f).toFloat()
            visibility = View.GONE
            setOnClickListener { expandFromEdge(false) }
        }
        edgeHandle = handle

        // Unlock bubble (visible only when Google/Notes window is locked)
        val uLp = WindowManager.LayoutParams(
            dp(34f), dp(34f), type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12f)
            y = dp(94f)
        }
        val uBubble = TextView(context).apply {
            text = "🔒"
            textSize = 13f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E60F172A"))
                setStroke(dp(1.8f), Color.parseColor("#F59E0B"))
            }
            visibility = View.GONE
            elevation = dp(12f).toFloat()
            setOnClickListener { setOverlayLocked(false) }
        }
        unlockBubble = uBubble

        try {
            wm.addView(container, lp)
            wm.addView(handle, eLp)
            wm.addView(uBubble, uLp)
            isAdded = true
            isCollapsedToEdge = false
        } catch (_: Throwable) {
            isAdded = false
        }
    }

    private fun collapseToEdge() {
        root?.visibility = View.GONE
        unlockBubble?.visibility = View.GONE
        edgeHandle?.visibility = View.VISIBLE
        isCollapsedToEdge = true
    }

    private fun expandFromEdge(openNotes: Boolean) {
        edgeHandle?.visibility = View.GONE
        root?.visibility = View.VISIBLE
        if (isLocked) unlockBubble?.visibility = View.VISIBLE
        googleSection?.visibility = if (openNotes) View.GONE else View.VISIBLE
        notesSection?.visibility = if (openNotes) View.VISIBLE else View.GONE
        isCollapsedToEdge = false
    }

    private fun runSearch(raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) return
        val enc = URLEncoder.encode(q, "UTF-8")
        webView?.loadUrl("https://www.google.com/search?udm=14&q=$enc")
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(searchBox?.windowToken, 0)
        } catch (_: Throwable) {}
    }

    fun closeAndWipe() {
        val txt = notesBox?.text?.toString().orEmpty()
        if (txt.isNotBlank()) FloatingNotesStore.saveNote(context, currentNoteId, txt)
        currentNoteId = null
        pendingImageUri = null
        isLocked = false

        webView?.let { wv ->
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
        searchBox = null
        notesBox = null
        root?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        edgeHandle?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        unlockBubble?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        root = null
        edgeHandle = null
        unlockBubble = null
        isAdded = false
        isCollapsedToEdge = false
    }
}
