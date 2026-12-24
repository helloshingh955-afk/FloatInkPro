package com.floatink.pro

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaScannerConnection
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class FloatingInkService : Service() {

    companion object {
        const val ACTION_CAPTURE_RESULT = "com.floatink.pro.CAPTURE_RESULT"
        const val ACTION_CAPTURE_CANCELLED = "com.floatink.pro.CAPTURE_CANCELLED"
        const val ACTION_STOP = "com.floatink.pro.STOP"
        const val ACTION_APPLY_PREFS = "com.floatink.pro.APPLY_PREFS"
        const val ACTION_OPEN_GOOGLE = "com.floatink.pro.OPEN_GOOGLE"
        const val ACTION_OPEN_NOTES = "com.floatink.pro.OPEN_NOTES"
        const val ACTION_RESET_BOARD = "com.floatink.pro.RESET_BOARD"
        const val ACTION_RESIZE_PRESET = "com.floatink.pro.RESIZE_PRESET"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_PRESET = "preset"

        private const val NOTIF_ID = 101
        private const val CHANNEL_ID = "floatink_channel"
        private const val GOOGLE_HOME_URL = "https://www.google.com"
        private const val GOOGLE_IMAGES_URL = "https://www.google.com/imghp?hl=en"

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private enum class CapturePurpose {
        NONE,
        CROP_TO_GALLERY,
        GOOGLE_SEARCH_SCREEN
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var wm: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var screenW = 1080
    private var screenH = 2400

    // Main overlay window
    private lateinit var expandedRoot: FrameLayout
    private lateinit var expandedParams: WindowManager.LayoutParams
    private lateinit var inkView: InkCanvasView
    private lateinit var barContainer: LinearLayout
    private var quickRow: LinearLayout? = null
    private lateinit var barLayoutParams: FrameLayout.LayoutParams
    private val resizeViews = mutableListOf<View>()

    // Minimize bubble (0.5cm visible dot inside ~0.9cm touch target)
    private lateinit var miniContainer: FrameLayout
    private lateinit var miniDot: View
    private lateinit var miniParams: WindowManager.LayoutParams

    // Combined Hide UI + Tala (Lock) Bubble (own window so it always receives touch!)
    private lateinit var uiBubble: LinearLayout
    private lateinit var uiBubbleLockBtn: TextView
    private lateinit var uiBubbleHideBtn: TextView
    private var uiBubbleGoogleBtn: TextView? = null
    private var simpleGoogle: SimpleGoogleOverlay? = null
    private lateinit var uiBubbleParams: WindowManager.LayoutParams
    private var isUiBubbleAdded = false
    private var hideHintShown = false

    // Lazy floating Google Search tab
    private var googleRoot: LinearLayout? = null
    private var googleParams: WindowManager.LayoutParams? = null
    private var googleWebView: WebView? = null
    private var googleSearchInput: EditText? = null
    private var googleProgressBar: ProgressBar? = null
    private var googleReadyStrip: LinearLayout? = null
    private var googleReadyLabel: TextView? = null
    private var googleAdded = false
    private var googleWasOpenBeforeCapture = false
    private var googleFocusable = false
    private var activeFileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingGoogleImageUri: Uri? = null
    private var lastGoogleImageUri: Uri? = null

    // Toolbar state
    private val penColors = intArrayOf(
        Color.parseColor("#0F172A"),
        Color.parseColor("#0B4FD6"),
        Color.parseColor("#D62828")
    )
    private var selectedPenIndex = 0
    private var lastEraserMode = InkCanvasView.Tool.ERASER_STROKE

    private val pickerHsv = FloatArray(3)
    private val presetSwatches = intArrayOf(
        Color.parseColor("#0F172A"), Color.parseColor("#1E3A8A"), Color.parseColor("#0B4FD6"),
        Color.parseColor("#0284C7"), Color.parseColor("#0F766E"), Color.parseColor("#15803D"),
        Color.parseColor("#D62828"), Color.parseColor("#BE123C"), Color.parseColor("#7E22CE"),
        Color.parseColor("#EA580C"), Color.parseColor("#B45309"), Color.parseColor("#475569")
    )

    private lateinit var penSlots: Array<FrameLayout>
    private lateinit var penDots: Array<View>
    private lateinit var btnEraser: TextView
    private lateinit var btnUndo: TextView
    private lateinit var btnPan: TextView
    private lateinit var btnResize: TextView
    private lateinit var btnGoogle: TextView
    private lateinit var btnMore: TextView

    // Sub-bars
    private lateinit var penSubBar: LinearLayout
    private lateinit var eraserSubBar: LinearLayout
    private lateinit var colorPickerBar: LinearLayout
    private lateinit var moreSubBar: LinearLayout
    private lateinit var cropSubBar: LinearLayout

    private lateinit var lblWidth: TextView
    private lateinit var lblWet: TextView
    private lateinit var seekWidth: SeekBar
    private lateinit var seekWet: SeekBar

    private lateinit var btnStrokeEraser: TextView
    private lateinit var btnAreaEraser: TextView
    private lateinit var lblAreaSize: TextView
    private lateinit var seekAreaSize: SeekBar

    private lateinit var lblOpacity: TextView
    private lateinit var seekOpacity: SeekBar
    private lateinit var lblPageBadge: TextView

    private lateinit var lblPickerTitle: TextView
    private lateinit var pickerPreviewDot: View
    private lateinit var lblPickerHex: TextView
    private lateinit var seekH: SeekBar
    private lateinit var seekS: SeekBar
    private lateinit var seekV: SeekBar

    // Runtime states
    @Volatile
    private var serviceDestroyed = false
    private var isExpanded = false
    private var isAddedMini = false
    private var isAddedExpanded = false
    private var isResizeMode = false
    private var isTouchLocked = false
    private var isUiHidden = false

    // MediaProjection capture resources
    private var captureInProgress = false
    private var capturePurpose = CapturePurpose.NONE
    private var pendingCropRect: Rect? = null
    private var activeProjection: MediaProjection? = null
    private var activeVirtualDisplay: VirtualDisplay? = null
    private var activeImageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureTimeoutRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            // v6.0: Show only right-side 15dp slim dock (G, N, L, X) on start
            if (simpleGoogle == null) {
                simpleGoogle = SimpleGoogleOverlay(
                    this,
                    wm,
                    onToggleInk = {
                        try {
                            barContainer.visibility = if (barContainer.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
                        } catch (_: Throwable) {}
                    },
                    onRequestScreenLens = {
                        beginCaptureFlow(CapturePurpose.GOOGLE_SEARCH_SCREEN)
                    }
                )
            }
            simpleGoogle?.showDockOnly(true, true, true, true)
        }, 400)
        isRunning = true
        prefs = getSharedPreferences("floatink_prefs", MODE_PRIVATE)
        loadPrefs()

        if (!Settings.canDrawOverlays(this)) {
            showToast("Display over other apps permission ON karein")
            stopSelf()
            return
        }
        if (!InkNative.isLoaded) {
            showToast("C++ engine load nahi hua — APK dobara build karein")
            stopSelf()
            return
        }

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        updateScreenMetrics()
        startForegroundCompat(includeProjection = false)

        buildExpandedView()
        buildMiniBubble()
        buildCombinedUiBubble()
        showExpanded()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (serviceDestroyed || !Settings.canDrawOverlays(this) || !::expandedRoot.isInitialized) {
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
            }
            ACTION_APPLY_PREFS -> {
                applyPrefsLive()
            }
            ACTION_OPEN_NOTES -> {
                if (simpleGoogle == null) simpleGoogle = SimpleGoogleOverlay(this, wm,
                    onToggleInk = {
                        try {
                            if (barContainer.visibility == View.VISIBLE) {
                                barContainer.visibility = View.INVISIBLE
                            } else {
                                barContainer.visibility = View.VISIBLE
                            }
                        } catch (_: Throwable) {}
                    },
                    onRequestScreenLens = {
                        beginCaptureFlow(CapturePurpose.GOOGLE_SEARCH_SCREEN)
                    }
                )
                simpleGoogle?.openOnly(isNotes = true)
            }
            ACTION_OPEN_GOOGLE -> {
                if (isTouchLocked) setTouchLock(false)
                if (!isExpanded) showExpanded()
                if (isUiHidden) setUiHidden(false)
                if (!googleAdded) openGoogleTab()
            }
            ACTION_RESET_BOARD -> {
                if (isTouchLocked) setTouchLock(false)
                val targetPages = 1
                inkView.clearAll()
                inkView.configureInitialPages(targetPages)
                inkView.resetView()
                updatePageBadge(inkView.getCurrentPageIndex() + 1, inkView.getPageCount())
                showToast("Board reset — $targetPages A4 pages ready")
            }
            ACTION_RESIZE_PRESET -> {
                val preset = intent.getStringExtra(EXTRA_PRESET) ?: "full"
                if (!isExpanded) showExpanded()
                applyWindowPreset(preset, save = true)
            }
            ACTION_CAPTURE_RESULT -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (code == Activity.RESULT_OK && data != null) {
                    performOneShotCapture(code, data)
                } else {
                    restoreAfterCapture("Capture cancel hua")
                }
            }
            ACTION_CAPTURE_CANCELLED -> {
                restoreAfterCapture("Capture cancel hua")
            }
            else -> {
                if (isTouchLocked) {
                    setTouchLock(false)
                } else if (!isExpanded && isAddedMini) {
                    showExpanded()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        try {
            updateScreenMetrics()
            if (::expandedParams.isInitialized) {
                clampExpandedWindowParams()
                if (isAddedExpanded) wm.updateViewLayout(expandedRoot, expandedParams)
                applyBarTopMargin()
                clampBarPosition()
            }
            if (::miniParams.isInitialized) {
                clampMiniPosition()
                if (isAddedMini) wm.updateViewLayout(miniContainer, miniParams)
            }
            if (::uiBubbleParams.isInitialized) {
                clampUiBubblePosition()
                if (isUiBubbleAdded) wm.updateViewLayout(uiBubble, uiBubbleParams)
            }
            googleParams?.let { gp ->
                clampGoogleParams(gp)
                val gr = googleRoot
                if (googleAdded && gr != null) wm.updateViewLayout(gr, gp)
            }
        } catch (_: Throwable) {}
    }

    private fun updateScreenMetrics() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                screenW = bounds.width().coerceAtLeast(320)
                screenH = bounds.height().coerceAtLeast(480)
            } else {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                screenW = dm.widthPixels.coerceAtLeast(320)
                screenH = dm.heightPixels.coerceAtLeast(480)
            }
        } catch (_: Throwable) {
            val dm = resources.displayMetrics
            screenW = dm.widthPixels.coerceAtLeast(320)
            screenH = dm.heightPixels.coerceAtLeast(480)
        }
    }

    private fun loadPrefs() {
        penColors[0] = prefs.getInt("pen_color_0", Color.parseColor("#0F172A"))
        penColors[1] = prefs.getInt("pen_color_1", Color.parseColor("#0B4FD6"))
        penColors[2] = prefs.getInt("pen_color_2", Color.parseColor("#D62828"))
        selectedPenIndex = prefs.getInt("pen_slot", 0).coerceIn(0, 2)
    }

    private fun savePrefs() {
        if (!::inkView.isInitialized) return
        try {
            prefs.edit()
                .putInt("pen_color_0", penColors[0])
                .putInt("pen_color_1", penColors[1])
                .putInt("pen_color_2", penColors[2])
                .putInt("pen_slot", selectedPenIndex)
                .putFloat("pen_width_world", inkView.penWidthWorld)
                .putFloat("pen_wetness", inkView.wetness)
                .putFloat("eraser_width_world", inkView.eraserWidthWorld)
                .putFloat("sheet_opacity", inkView.sheetOpacity)
                .apply()
        } catch (_: Throwable) {}
    }

    private fun applyPrefsLive() {
        loadPrefs()
        val savedWidth = prefs.getFloat("pen_width_world", 5.0f).coerceIn(1.5f, 40f)
        val savedWet = prefs.getFloat("pen_wetness", 0.70f).coerceIn(0f, 1f)
        val savedEraser = prefs.getFloat("eraser_width_world", 40f).coerceIn(12f, 120f)
        val savedOpacity = prefs.getFloat("sheet_opacity", 1.0f).coerceIn(0f, 1f)

        inkView.penColor = penColors[selectedPenIndex]
        inkView.penWidthWorld = savedWidth
        inkView.wetness = savedWet
        inkView.eraserWidthWorld = savedEraser
        inkView.sheetOpacity = savedOpacity

        seekWidth.progress = widthToProgress(savedWidth)
        lblWidth.text = String.format(Locale.US, "Motai: %.1f", savedWidth)
        seekWet.progress = (savedWet * 100f).roundToInt().coerceIn(0, 100)
        lblWet.text = "Wetness: ${seekWet.progress}%"
        seekAreaSize.progress = (savedEraser.roundToInt() - 12).coerceIn(0, 108)
        lblAreaSize.text = "Eraser Size: ${savedEraser.roundToInt()}"
        seekOpacity.progress = (savedOpacity * 100f).roundToInt().coerceIn(0, 100)
        lblOpacity.text = "Sheet Opacity: ${seekOpacity.progress}%"
        refreshToolbarState()
    }

    private fun progressToWidth(p: Int): Float = ((p + 3) * 0.5f).coerceIn(1.5f, 40f)
    private fun widthToProgress(w: Float): Int = ((w * 2f).roundToInt() - 3).coerceIn(0, 77)

    private fun showToast(msg: String) {
        mainHandler.post {
            if (!serviceDestroyed) {
                try {
                    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {}
            }
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "FloatInk Overlay", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_ink)
            .setContentTitle("FloatInk Pro v2.0 active")
            .setContentText("Control Room kholne ke liye tap karein")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    private fun startForegroundCompat(includeProjection: Boolean) {
        try {
            val notif = buildNotification()
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                    val fgsType = if (includeProjection) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    }
                    startForeground(NOTIF_ID, notif, fgsType)
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                    if (includeProjection) {
                        startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                    } else {
                        startForeground(NOTIF_ID, notif)
                    }
                }
                else -> startForeground(NOTIF_ID, notif)
            }
        } catch (_: Throwable) {}
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun mmPx(mm: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_MM, mm, resources.displayMetrics).toInt()

    private fun roundedBg(
        color: Int,
        radiusDp: Float,
        strokeColor: Int = Color.TRANSPARENT,
        strokeDp: Float = 0f
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0f) setStroke(max(1, dp(strokeDp)), strokeColor)
        }
    }

    private fun tintSeekBar(sb: SeekBar, accent: Int) {
        val csl = ColorStateList.valueOf(accent)
        sb.progressTintList = csl
        sb.thumbTintList = csl
    }

    private fun makeSmallBtn(
        label: String,
        bg: Int = Color.parseColor("#EEF2F7"),
        fg: Int = Color.parseColor("#111827"),
        padHDp: Float = 5f,
        textSp: Float = 11f
    ): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            maxLines = 1
            gravity = Gravity.CENTER
            background = roundedBg(bg, 8f)
            setPadding(dp(padHDp), dp(3f), dp(padHDp), dp(3f))
        }
    }

    private fun hideAllSubBars() {
        penSubBar.visibility = View.GONE
        eraserSubBar.visibility = View.GONE
        colorPickerBar.visibility = View.GONE
        moreSubBar.visibility = View.GONE
        cropSubBar.visibility = View.GONE
    }

    // =========================================================================
    // 1. EXPANDED WINDOW (A4 CONTINUOUS SHEET + TOGGLE RESIZER)
    // =========================================================================

    private fun computePresetBounds(preset: String): Rect {
        return when (preset) {
            "half" -> {
                val h = (screenH * 0.52f).roundToInt().coerceIn(min(screenH, dp(220f)), screenH)
                val y = ((screenH - h) / 2).coerceAtLeast(0)
                Rect(0, y, screenW, y + h)
            }
            "compact" -> {
                val w = (screenW * 0.88f).roundToInt().coerceIn(min(screenW, dp(240f)), screenW)
                val h = (screenH * 0.44f).roundToInt().coerceIn(min(screenH, dp(220f)), screenH)
                val x = ((screenW - w) / 2).coerceAtLeast(0)
                val y = dp(76f).coerceIn(0, (screenH - h).coerceAtLeast(0))
                Rect(x, y, x + w, y + h)
            }
            else -> Rect(0, 0, screenW, screenH)
        }
    }

    private fun buildExpandedView() {
        val startPreset = prefs.getString("window_preset", "full") ?: "full"
        val r = computePresetBounds(startPreset)

        expandedParams = WindowManager.LayoutParams(
            r.width(),
            r.height(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = r.left
            y = r.top
        }

        expandedRoot = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(max(1, dp(1.5f)), Color.parseColor("#8838BDF8"))
                cornerRadius = dp(6f).toFloat()
            }
        }

        val savedWidth = prefs.getFloat("pen_width_world", 5.0f).coerceIn(1.5f, 40f)
        val savedWet = prefs.getFloat("pen_wetness", 0.70f).coerceIn(0f, 1f)
        val savedEraser = prefs.getFloat("eraser_width_world", 40f).coerceIn(12f, 120f)
        val savedOpacity = prefs.getFloat("sheet_opacity", 1.0f).coerceIn(0f, 1f)
        val defaultPages = 1

        inkView = InkCanvasView(this).apply {
            penColor = penColors[selectedPenIndex]
            penWidthWorld = savedWidth
            wetness = savedWet
            eraserWidthWorld = savedEraser
            sheetOpacity = savedOpacity
            topViewportInsetPx = if (r.top <= dp(20f)) dp(72f).toFloat() else dp(44f).toFloat()
            configureInitialPages(defaultPages)
            onPageChanged = { current, total ->
                updatePageBadge(current, total)
            }
            onUndoStateChanged = { canUndo ->
                if (::btnUndo.isInitialized) btnUndo.alpha = 1.0f
            }
            onFeedback = { msg -> showToast(msg) }
        }
        expandedRoot.addView(
            inkView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Toggle-only Resize Chrome (default GONE -> zero accidental resizes!)
        buildResizeChrome()
        setResizeChromeVisible(isResizeMode && !isUiHidden && !isTouchLocked)

        // Main draggable horizontal pill toolbar
        barContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val pillScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val mainPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(Color.parseColor("#F4FFFFFF"), 18f, Color.parseColor("#CBD5E1"), 1f)
            elevation = dp(6f).toFloat()
            setPadding(dp(5f), dp(3f), dp(5f), dp(3f))
        }

        val dragHandle = TextView(this).apply {
            text = "⋮"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            includeFontPadding = false
            setPadding(dp(3f), dp(2f), dp(4f), dp(2f))
        }
        mainPill.addView(dragHandle)
        attachBarDrag(dragHandle)

        // 3 Color Dots directly visible (Tap = select / Width, Hold = Color Picker)
        penDots = Array(3) {
            View(this).apply {
                layoutParams = FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.CENTER)
                isClickable = false; isFocusable = false
            }
        }
        penSlots = Array(3) { i ->
            FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(24f), dp(26f)).apply {
                    marginEnd = dp(1f)
                }
                addView(penDots[i])
                setOnClickListener {
                    if (inkView.activeTool == InkCanvasView.Tool.PEN && selectedPenIndex == i) {
                        val showWidth = penSubBar.visibility != View.VISIBLE
                        hideAllSubBars()
                        penSubBar.visibility = if (showWidth) View.VISIBLE else View.GONE
                    } else {
                        selectedPenIndex = i
                        inkView.penColor = penColors[i]
                        inkView.activeTool = InkCanvasView.Tool.PEN
                        hideAllSubBars()
                        savePrefs()
                    }
                    refreshToolbarState()
                }
                setOnLongClickListener {
                    try { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) } catch (_: Throwable) {}
                    openColorPicker(i)
                    true
                }
            }
        }
        penSlots.forEach { mainPill.addView(it) }

        // Eraser (E)
        btnEraser = makeSmallBtn("E", padHDp = 6f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(25f)).apply {
                marginStart = dp(2f)
                marginEnd = dp(3f)
            }
            setOnClickListener {
                if (inkView.activeTool == InkCanvasView.Tool.ERASER_STROKE ||
                    inkView.activeTool == InkCanvasView.Tool.ERASER_AREA
                ) {
                    val show = eraserSubBar.visibility != View.VISIBLE
                    hideAllSubBars()
                    eraserSubBar.visibility = if (show) View.VISIBLE else View.GONE
                } else {
                    inkView.activeTool = lastEraserMode
                    hideAllSubBars()
                    eraserSubBar.visibility = View.VISIBLE
                }
                refreshToolbarState()
            }
        }
        mainPill.addView(btnEraser)

        // PNG Crop button — placed directly on the LEFT side of 'Clr'
        val btnCropToolbar = makeSmallBtn("✂", Color.parseColor("#E0F2FE"), Color.parseColor("#0B4FD6"), padHDp = 5f, textSp = 11f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(25f), dp(25f)).apply {
                marginEnd = dp(3f)
            }
            setOnClickListener {
                hideAllSubBars()
                if (isResizeMode) setResizeMode(false)
                expandedParams.x = 0; expandedParams.y = 0
                expandedParams.width = screenW; expandedParams.height = screenH
                if (isAddedExpanded) {
                    try { wm.updateViewLayout(expandedRoot, expandedParams) } catch (_: Throwable) {}
                }
                inkView.hideCropChrome = false
                inkView.activeTool = InkCanvasView.Tool.CROP
                cropSubBar.visibility = View.VISIBLE
                refreshToolbarState()
            }
        }
        mainPill.addView(btnCropToolbar)

        // Always-visible Erase All (replaces Undo)
        btnUndo = makeSmallBtn("Clr", Color.parseColor("#FEE2E2"), Color.parseColor("#DC2626"), padHDp = 5f, textSp = 10f).apply {
            alpha = 1.0f
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(25f)).apply {
                marginEnd = dp(3f)
            }
            setOnClickListener {
                inkView.clearAll()
                showToast("Saaf ho gaya!")
            }
        }
        mainPill.addView(btnUndo)

        // Hide Annotation toggle (distinct eye symbol 👁 / 🙈)
        val btnHideToolbar = makeSmallBtn("👁", Color.parseColor("#EEF2F7"), Color.parseColor("#0F172A"), padHDp = 4f, textSp = 11f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(25f), dp(25f)).apply {
                marginEnd = dp(3f)
            }
            setOnClickListener {
                val nowHidden = !inkView.hideAnnotations
                inkView.hideAnnotations = nowHidden
                text = if (nowHidden) "🙈" else "👁"
                background = roundedBg(if (nowHidden) Color.parseColor("#0B4FD6") else Color.parseColor("#EEF2F7"), 8f)
                setTextColor(if (nowHidden) Color.WHITE else Color.parseColor("#0F172A"))
            }
        }
        mainPill.addView(btnHideToolbar)

        // Pan / Continuous Scroll (✋)
        btnPan = makeSmallBtn("✋", padHDp = 3f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(25f), dp(25f)).apply {
                marginEnd = dp(3f)
            }
            setOnClickListener {
                inkView.activeTool = InkCanvasView.Tool.PAN_ZOOM
                hideAllSubBars()
                refreshToolbarState()
            }
        }
        mainPill.addView(btnPan)

        // Toggle Window Resizer (⤢)
        btnResize = makeSmallBtn("⤢", padHDp = 4f, textSp = 12.5f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(25f), dp(25f)).apply {
                marginEnd = dp(3f)
            }
            setOnClickListener {
                hideAllSubBars()
                setResizeMode(!isResizeMode)
            }
        }
        mainPill.addView(btnResize)

        // Floating Google Search Tab (G)
        btnGoogle = makeSmallBtn("G", Color.parseColor("#E0F2FE"), Color.parseColor("#0B4FD6"), padHDp = 6f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(25f), dp(25f)).apply {
                marginEnd = dp(3f)
            }
            setOnClickListener {
                hideAllSubBars()
                toggleGoogleTab()
            }
        }
        // Google button removed

        // Main-bar Lock (🔒) — tap to pass touches straight to background app
        val btnLockMain = makeSmallBtn("🔒", Color.parseColor("#0F172A"), Color.WHITE, padHDp = 4f, textSp = 11f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(25f), dp(25f)).apply {
                marginEnd = dp(3f)
            }
            setOnClickListener {
                hideAllSubBars()
                setTouchLock(true)
            }
        }
        // Single Lock button lives beside Hide

        // More Menu (⋯)
        btnMore = makeSmallBtn("⋯", padHDp = 5f, textSp = 12f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(25f), dp(25f)).apply {
                marginEnd = dp(3f)
            }
            setOnClickListener {
                val show = moreSubBar.visibility != View.VISIBLE
                hideAllSubBars()
                if (show) {
                    syncMoreSubBarUi()
                    moreSubBar.visibility = View.VISIBLE
                }
            }
        }
        mainPill.addView(btnMore)

        // Minimize -> 0.5 cm × 0.5 cm dot
        val btnMin = makeSmallBtn("–", Color.parseColor("#E2E8F0"), Color.parseColor("#0F172A"), padHDp = 5f, textSp = 12f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(23f), dp(25f)).apply {
                marginEnd = dp(3f)
            }
            setOnClickListener { showMinimized() }
        }
        mainPill.addView(btnMin)

        // 1-Click Close
        val btnClose = makeSmallBtn("✕", Color.parseColor("#FEE2E2"), Color.parseColor("#DC2626"), padHDp = 5f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(23f), dp(25f))
            setOnClickListener { stopSelf() }
        }
        mainPill.addView(btnClose)

        pillScroll.addView(mainPill)
        barContainer.addView(pillScroll)

        buildPenSubBar()
        buildColorPickerSubBar()
        buildEraserSubBar()
        buildMoreSubBar()
        buildCropSubBar()

        barContainer.addView(penSubBar)
        barContainer.addView(colorPickerBar)
        barContainer.addView(eraserSubBar)
        barContainer.addView(moreSubBar)
        barContainer.addView(cropSubBar)

        barLayoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = if (expandedParams.y <= dp(20f)) dp(34f) else dp(8f)
            leftMargin = dp(6f)
            rightMargin = dp(6f)
        }
        expandedRoot.addView(barContainer, barLayoutParams)

        refreshToolbarState()
    }

    private fun attachBarDrag(handle: View) {
        var dStartX = 0f
        var dStartY = 0f
        var tStartX = 0f
        var tStartY = 0f
        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dStartX = ev.rawX
                    dStartY = ev.rawY
                    tStartX = barContainer.translationX
                    tStartY = barContainer.translationY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    barContainer.translationX = tStartX + (ev.rawX - dStartX)
                    barContainer.translationY = tStartY + (ev.rawY - dStartY)
                    clampBarPosition()
                    true
                }
                else -> false
            }
        }
    }

    // Standard floating-app style resize frame — shown ONLY when ⤢ toggle is ON
    @SuppressLint("ClickableViewAccessibility")
    private fun buildResizeChrome() {
        val frameBorder = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#140B4FD6"))
                setStroke(dp(2.5f), Color.parseColor("#38BDF8"))
                cornerRadius = dp(6f).toFloat()
            }
            isClickable = false; isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        frameBorder.setOnTouchListener { _, _ -> false }
        expandedRoot.addView(frameBorder)
        resizeViews.add(frameBorder)

        // Top drag & preset bar inside resize mode
        val resizeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(Color.parseColor("#EE0F172A"), 14f, Color.parseColor("#38BDF8"), 1.2f)
            elevation = dp(8f).toFloat()
            setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(38f)
            }
        }

        val moveLabel = TextView(this).apply {
            text = "✥ Move"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(2f), dp(2f), dp(8f), dp(2f))
        }
        var mDownX = 0f
        var mDownY = 0f
        var mStartX = 0
        var mStartY = 0
        moveLabel.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mDownX = ev.rawX; mDownY = ev.rawY
                    mStartX = expandedParams.x; mStartY = expandedParams.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    expandedParams.x = mStartX + (ev.rawX - mDownX).roundToInt()
                    expandedParams.y = mStartY + (ev.rawY - mDownY).roundToInt()
                    clampExpandedWindowParams()
                    if (isAddedExpanded) {
                        try {
                            wm.updateViewLayout(expandedRoot, expandedParams)
                        } catch (_: Throwable) {}
                    }
                    true
                }
                else -> false
            }
        }

        val btnFull = makeSmallBtn("Full", Color.parseColor("#1E293B"), Color.WHITE, padHDp = 7f, textSp = 10.5f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(25f)).apply { marginEnd = dp(4f) }
            setOnClickListener { applyWindowPreset("full", save = true) }
        }
        val btnHalf = makeSmallBtn("Half", Color.parseColor("#1E293B"), Color.WHITE, padHDp = 7f, textSp = 10.5f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(25f)).apply { marginEnd = dp(4f) }
            setOnClickListener { applyWindowPreset("half", save = true) }
        }
        val btnSmall = makeSmallBtn("Small", Color.parseColor("#1E293B"), Color.WHITE, padHDp = 7f, textSp = 10.5f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(25f)).apply { marginEnd = dp(5f) }
            setOnClickListener { applyWindowPreset("compact", save = true) }
        }
        val btnDone = makeSmallBtn("Done", Color.parseColor("#0B4FD6"), Color.WHITE, padHDp = 9f, textSp = 10.5f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(25f))
            setOnClickListener { setResizeMode(false) }
        }

        resizeBar.addView(moveLabel)
        resizeBar.addView(btnFull)
        resizeBar.addView(btnHalf)
        resizeBar.addView(btnSmall)
        resizeBar.addView(btnDone)
        expandedRoot.addView(resizeBar)
        resizeViews.add(resizeBar)

        val edgeThick = dp(12f)
        val cornerMargin = dp(30f)
        val cornerTouch = dp(30f)

        fun addEdge(gravity: Int, w: Int, h: Int, edgeMask: Int, lm: Int = 0, tm: Int = 0, rm: Int = 0, bm: Int = 0) {
            val v = View(this).apply {
                setBackgroundColor(Color.TRANSPARENT)
                layoutParams = FrameLayout.LayoutParams(w, h, gravity).apply {
                    leftMargin = lm; topMargin = tm; rightMargin = rm; bottomMargin = bm
                }
            }
            attachWindowResize(v, edgeMask)
            expandedRoot.addView(v)
            resizeViews.add(v)
        }

        addEdge(Gravity.START or Gravity.FILL_VERTICAL, edgeThick, FrameLayout.LayoutParams.MATCH_PARENT, 1, tm = cornerMargin, bm = cornerMargin)
        addEdge(Gravity.END or Gravity.FILL_VERTICAL, edgeThick, FrameLayout.LayoutParams.MATCH_PARENT, 2, tm = cornerMargin, bm = cornerMargin)
        addEdge(Gravity.TOP or Gravity.FILL_HORIZONTAL, FrameLayout.LayoutParams.MATCH_PARENT, edgeThick, 4, lm = cornerMargin, rm = cornerMargin)
        addEdge(Gravity.BOTTOM or Gravity.FILL_HORIZONTAL, FrameLayout.LayoutParams.MATCH_PARENT, edgeThick, 8, lm = cornerMargin, rm = cornerMargin)

        fun addCorner(gravity: Int, edgeMask: Int, dotGravity: Int) {
            val wrap = FrameLayout(this).apply {
                layoutParams = FrameLayout.LayoutParams(cornerTouch, cornerTouch, gravity)
            }
            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                    setStroke(dp(2.2f), Color.parseColor("#0B4FD6"))
                }
                layoutParams = FrameLayout.LayoutParams(dp(14f), dp(14f), dotGravity).apply {
                    setMargins(dp(3f), dp(3f), dp(3f), dp(3f))
                }
            }
            wrap.addView(dot)
            attachWindowResize(wrap, edgeMask)
            expandedRoot.addView(wrap)
            resizeViews.add(wrap)
        }

        // Clean video-style resizer: only bottom-right corner & bottom edge active
        addCorner(Gravity.BOTTOM or Gravity.END, 2 or 8, Gravity.BOTTOM or Gravity.END)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachWindowResize(handle: View, edgeMask: Int) {
        var downRawX = 0f
        var downRawY = 0f
        var startL = 0
        var startT = 0
        var startR = 0
        var startB = 0
        var lastAppliedL = 0
        var lastAppliedT = 0
        var lastAppliedW = 0
        var lastAppliedH = 0
        val stepPx = dp(6f)

        handle.setOnTouchListener { _, ev ->
            if (!isAddedExpanded || !isResizeMode || isTouchLocked || isUiHidden) return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startL = expandedParams.x
                    startT = expandedParams.y
                    startR = startL + expandedParams.width
                    startB = startT + expandedParams.height
                    lastAppliedL = startL
                    lastAppliedT = startT
                    lastAppliedW = expandedParams.width
                    lastAppliedH = expandedParams.height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val minW = min(screenW, dp(220f))
                    val minH = min(screenH, dp(220f))
                    val dx = (ev.rawX - downRawX).roundToInt()
                    val dy = (ev.rawY - downRawY).roundToInt()

                    var newL = startL
                    var newT = startT
                    var newR = startR
                    var newB = startB

                    if ((edgeMask and 1) != 0) newL = (startL + dx).coerceIn(0, startR - minW)
                    if ((edgeMask and 2) != 0) newR = (startR + dx).coerceIn(startL + minW, screenW)
                    if ((edgeMask and 4) != 0) newT = (startT + dy).coerceIn(0, startB - minH)
                    if ((edgeMask and 8) != 0) newB = (startB + dy).coerceIn(startT + minH, screenH)

                    val newW = newR - newL
                    val newH = newB - newT

                    if (abs(newL - lastAppliedL) >= stepPx || abs(newT - lastAppliedT) >= stepPx ||
                        abs(newW - lastAppliedW) >= stepPx || abs(newH - lastAppliedH) >= stepPx
                    ) {
                        expandedParams.x = newL
                        expandedParams.y = newT
                        expandedParams.width = newW
                        expandedParams.height = newH
                        lastAppliedL = newL; lastAppliedT = newT
                        lastAppliedW = newW; lastAppliedH = newH
                        try {
                            wm.updateViewLayout(expandedRoot, expandedParams)
                            applyBarTopMargin()
                            clampBarPosition()
                        } catch (_: Throwable) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    applyBarTopMargin()
                    clampBarPosition()
                    true
                }
                else -> false
            }
        }
    }

    private fun setResizeMode(enabled: Boolean) {
        if (isTouchLocked) return
        isResizeMode = enabled
        if (enabled && inkView.activeTool == InkCanvasView.Tool.CROP) {
            inkView.activeTool = InkCanvasView.Tool.PEN
        }
        setResizeChromeVisible(enabled && !isUiHidden && !isTouchLocked)
        barContainer.visibility = if (enabled || isUiHidden) View.GONE else View.VISIBLE
        if (!enabled) {
            applyBarTopMargin()
            clampBarPosition()
        }
        refreshToolbarState()
    }

    private fun applyWindowPreset(preset: String, save: Boolean) {
        val r = computePresetBounds(preset)
        expandedParams.x = r.left
        expandedParams.y = r.top
        expandedParams.width = r.width()
        expandedParams.height = r.height()
        clampExpandedWindowParams()
        if (isAddedExpanded) {
            try { wm.updateViewLayout(expandedRoot, expandedParams) } catch (_: Throwable) {}
        }
        applyBarTopMargin()
        clampBarPosition()
        if (save) {
            try { prefs.edit().putString("window_preset", preset).apply() } catch (_: Throwable) {}
        }
    }

    private fun setResizeChromeVisible(visible: Boolean) {
        val vis = if (visible) View.VISIBLE else View.GONE
        for (v in resizeViews) v.visibility = vis
    }

    private fun applyBarTopMargin() {
        val topIsEdge = expandedParams.y <= dp(20f)
        val wantTop = if (topIsEdge) dp(34f) else dp(8f)
        if (barLayoutParams.topMargin != wantTop) {
            barLayoutParams.topMargin = wantTop
            barContainer.layoutParams = barLayoutParams
        }
        inkView.topViewportInsetPx = if (topIsEdge) dp(72f).toFloat() else dp(44f).toFloat()
    }

    private fun clampExpandedWindowParams() {
        val minW = min(screenW, dp(220f))
        val minH = min(screenH, dp(220f))
        expandedParams.width = expandedParams.width.coerceIn(minW, screenW)
        expandedParams.height = expandedParams.height.coerceIn(minH, screenH)
        expandedParams.x = expandedParams.x.coerceIn(0, (screenW - expandedParams.width).coerceAtLeast(0))
        expandedParams.y = expandedParams.y.coerceIn(0, (screenH - expandedParams.height).coerceAtLeast(0))
    }

    private fun clampBarPosition() {
        val winW = expandedParams.width.toFloat().coerceAtLeast(220f)
        val winH = expandedParams.height.toFloat().coerceAtLeast(220f)
        val maxShiftX = (winW * 0.35f).coerceAtLeast(40f)
        val minY = -dp(24f).toFloat()
        val maxY = (winH - dp(84f)).coerceAtLeast(40f)
        barContainer.translationX = barContainer.translationX.coerceIn(-maxShiftX, maxShiftX)
        barContainer.translationY = barContainer.translationY.coerceIn(minY, maxY)
    }

    // =========================================================================
    // 2. SUB-BARS (PEN, COLOR PICKER, ERASER, MORE, CROP PNG)
    // =========================================================================

    private fun buildPenSubBar() {
        penSubBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundedBg(Color.parseColor("#F7FFFFFF"), 14f, Color.parseColor("#CBD5E1"), 1f)
            elevation = dp(6f).toFloat()
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            layoutParams = LinearLayout.LayoutParams(dp(236f), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f)
            }
        }

        lblWidth = TextView(this).apply {
            text = String.format(Locale.US, "Motai: %.1f (zoom ratio fixed)", inkView.penWidthWorld)
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
        }
        seekWidth = SeekBar(this).apply {
            max = 77 // 1.5 .. 40.0 step 0.5
            progress = widthToProgress(inkView.penWidthWorld)
            tintSeekBar(this, Color.parseColor("#0B4FD6"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(28f))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = progressToWidth(p)
                    inkView.penWidthWorld = v
                    lblWidth.text = String.format(Locale.US, "Motai: %.1f (zoom ratio fixed)", v)
                    savePrefs()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        lblWet = TextView(this).apply {
            text = "Wetness: ${(inkView.wetness * 100f).roundToInt()}%"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
        }
        seekWet = SeekBar(this).apply {
            max = 100
            progress = (inkView.wetness * 100f).roundToInt().coerceIn(0, 100)
            tintSeekBar(this, Color.parseColor("#0284C7"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(28f))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    inkView.wetness = p / 100f
                    lblWet.text = "Wetness: $p%"
                    savePrefs()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        penSubBar.addView(lblWidth)
        penSubBar.addView(seekWidth)
        penSubBar.addView(lblWet)
        penSubBar.addView(seekWet)
    }

    private fun buildEraserSubBar() {
        eraserSubBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundedBg(Color.parseColor("#F7FFFFFF"), 14f, Color.parseColor("#CBD5E1"), 1f)
            elevation = dp(6f).toFloat()
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            layoutParams = LinearLayout.LayoutParams(dp(248f), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f)
            }
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        btnStrokeEraser = makeSmallBtn("Stroke", padHDp = 8f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(27f), 1f).apply { marginEnd = dp(4f) }
            setOnClickListener {
                lastEraserMode = InkCanvasView.Tool.ERASER_STROKE
                inkView.activeTool = lastEraserMode
                refreshToolbarState()
            }
        }
        btnAreaEraser = makeSmallBtn("Area", padHDp = 8f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(27f), 1f).apply { marginEnd = dp(4f) }
            setOnClickListener {
                lastEraserMode = InkCanvasView.Tool.ERASER_AREA
                inkView.activeTool = lastEraserMode
                refreshToolbarState()
            }
        }
        val btnClearPage = makeSmallBtn("Erase All", Color.parseColor("#FEE2E2"), Color.parseColor("#DC2626"), padHDp = 7f, textSp = 10.5f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(27f))
            setOnClickListener {
                inkView.clearCurrentPage()
                eraserSubBar.visibility = View.GONE
                showToast("Current page saaf — ↩ se wapas aayega")
            }
        }
        btnRow.addView(btnStrokeEraser)
        btnRow.addView(btnAreaEraser)
        btnRow.addView(btnClearPage)

        lblAreaSize = TextView(this).apply {
            text = "Eraser Size: ${inkView.eraserWidthWorld.roundToInt()}"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
        }
        seekAreaSize = SeekBar(this).apply {
            max = 108 // 12 .. 120
            progress = (inkView.eraserWidthWorld.roundToInt() - 12).coerceIn(0, 108)
            tintSeekBar(this, Color.parseColor("#0F172A"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(28f))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = (p + 12).toFloat()
                    inkView.eraserWidthWorld = v
                    lblAreaSize.text = "Eraser Size: ${v.roundToInt()}"
                    savePrefs()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        eraserSubBar.addView(btnRow)
        eraserSubBar.addView(lblAreaSize)
        eraserSubBar.addView(seekAreaSize)
    }

    private fun buildColorPickerSubBar() {
        colorPickerBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundedBg(Color.parseColor("#F8FFFFFF"), 16f, Color.parseColor("#CBD5E1"), 1f)
            elevation = dp(8f).toFloat()
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(dp(256f), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f)
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        pickerPreviewDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(20f), dp(20f)).apply { marginEnd = dp(7f) }
        }
        lblPickerTitle = TextView(this).apply {
            text = "Pen 1"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(7f) }
        }
        lblPickerHex = TextView(this).apply {
            text = "#0F172A"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnDone = makeSmallBtn("Done", Color.parseColor("#0B4FD6"), Color.WHITE, padHDp = 9f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(25f))
            setOnClickListener { colorPickerBar.visibility = View.GONE }
        }
        header.addView(pickerPreviewDot)
        header.addView(lblPickerTitle)
        header.addView(lblPickerHex)
        header.addView(btnDone)
        colorPickerBar.addView(header)

        for (rowIdx in 0..1) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6f) }
            }
            for (colIdx in 0..5) {
                val swatchColor = presetSwatches[rowIdx * 6 + colIdx]
                val dot = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(swatchColor)
                        setStroke(max(1, dp(1f)), Color.parseColor("#CBD5E1"))
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply {
                        marginStart = dp(4f)
                        marginEnd = dp(4f)
                    }
                    setOnClickListener {
                        penColors[selectedPenIndex] = swatchColor
                        inkView.penColor = swatchColor
                        savePrefs()
                        syncColorPickerUi()
                        refreshToolbarState()
                    }
                }
                row.addView(dot)
            }
            colorPickerBar.addView(row)
        }

        val hueColors = intArrayOf(
            Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA, Color.RED
        )
        val lblH = TextView(this).apply {
            text = "Shade"
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        seekH = SeekBar(this).apply {
            max = 360
            progressDrawable = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, hueColors).apply {
                cornerRadius = dp(6f).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(28f)).apply {
                topMargin = dp(2f); bottomMargin = dp(2f)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) applyPickerColor()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val lblS = TextView(this).apply {
            text = "Depth (Saturation)"
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        seekS = SeekBar(this).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(26f))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) applyPickerColor()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val lblV = TextView(this).apply {
            text = "Brightness"
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        seekV = SeekBar(this).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(26f))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) applyPickerColor()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        colorPickerBar.addView(lblH)
        colorPickerBar.addView(seekH)
        colorPickerBar.addView(lblS)
        colorPickerBar.addView(seekS)
        colorPickerBar.addView(lblV)
        colorPickerBar.addView(seekV)
    }

    private fun buildMoreSubBar() {
        moreSubBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundedBg(Color.parseColor("#F7FFFFFF"), 14f, Color.parseColor("#CBD5E1"), 1f)
            elevation = dp(7f).toFloat()
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(dp(274f), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f)
            }
        }

        // Row 1: Opacity slider + 0% / 100%
        val opHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lblOpacity = TextView(this).apply {
            text = "Sheet Opacity: ${(inkView.sheetOpacity * 100f).roundToInt()}%"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnOp0 = makeSmallBtn("0%", padHDp = 6f, textSp = 10f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(22f)).apply { marginEnd = dp(4f) }
            setOnClickListener { setSheetOpacity(0f) }
        }
        val btnOp100 = makeSmallBtn("100%", padHDp = 6f, textSp = 10f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(22f))
            setOnClickListener { setSheetOpacity(1f) }
        }
        opHeader.addView(lblOpacity)
        opHeader.addView(btnOp0)
        opHeader.addView(btnOp100)

        seekOpacity = SeekBar(this).apply {
            max = 100
            progress = (inkView.sheetOpacity * 100f).roundToInt().coerceIn(0, 100)
            tintSeekBar(this, Color.parseColor("#0B4FD6"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(28f)).apply {
                bottomMargin = dp(6f)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    inkView.sheetOpacity = p / 100f
                    lblOpacity.text = "Sheet Opacity: $p%"
                    savePrefs()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        // Row 2: A4 Page Controls (+ Page, Del Pg, Clear All)
        val pageRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(5f) }
        }
        lblPageBadge = TextView(this).apply {
            text = "A4 ${inkView.getCurrentPageIndex() + 1}/${inkView.getPageCount()}"
            setTextColor(Color.parseColor("#0B4FD6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f)
        }
        val btnAddPage = makeSmallBtn("+ Page", Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), padHDp = 7f, textSp = 10.5f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(26f)).apply { marginEnd = dp(4f) }
            setOnClickListener {
                if (inkView.addPageAfterCurrent()) {
                    showToast("Naya A4 page joda (${inkView.getCurrentPageIndex() + 1}/${inkView.getPageCount()})")
                }
            }
        }
        val btnDelPage = makeSmallBtn("Del Pg", Color.parseColor("#FEE2E2"), Color.parseColor("#DC2626"), padHDp = 7f, textSp = 10.5f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(26f)).apply { marginEnd = dp(4f) }
            setOnClickListener {
                if (inkView.deleteCurrentPage()) {
                    showToast("Page hataya — ↩ se wapas aayega")
                }
            }
        }
        val btnClearAll = makeSmallBtn("Erase All", Color.parseColor("#FEE2E2"), Color.parseColor("#991B1B"), padHDp = 6f, textSp = 10f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(26f))
            setOnClickListener {
                inkView.clearAll()
                moreSubBar.visibility = View.GONE
                showToast("Saare pages saaf — ↩ se wapas aayenge")
            }
        }
        pageRow.addView(lblPageBadge)
        pageRow.addView(btnAddPage)
        pageRow.addView(btnDelPage)
        pageRow.addView(btnClearAll)

        // Row 3: View + Bubble Controls (Fit, 1x, Hide UI, Lock)
        val viewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(5f) }
        }
        val btnFit = makeSmallBtn("Fit", Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), padHDp = 7f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(27f), 1f).apply { marginEnd = dp(4f) }
            setOnClickListener {
                moreSubBar.visibility = View.GONE
                inkView.fitToContent()
            }
        }
        val btnReset = makeSmallBtn("1x", padHDp = 7f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(27f), 0.9f).apply { marginEnd = dp(4f) }
            setOnClickListener {
                moreSubBar.visibility = View.GONE
                inkView.resetView()
            }
        }
        val btnHideUi = makeSmallBtn("Hide UI", padHDp = 7f, textSp = 10.5f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(27f), 1.3f).apply { marginEnd = dp(4f) }
            setOnClickListener {
                hideAllSubBars()
                setUiHidden(true)
            }
        }
        val btnLock = makeSmallBtn("🔒 Lock", Color.parseColor("#0F172A"), Color.WHITE, padHDp = 7f, textSp = 10.5f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(27f), 1.3f)
            setOnClickListener {
                hideAllSubBars()
                setTouchLock(true)
            }
        }
        viewRow.addView(btnFit)
        viewRow.addView(btnReset)
        viewRow.addView(btnHideUi)
        viewRow.addView(btnLock)

        // Row 4: Full-screen Crop PNG (no Auto!) + Control Room
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnCropPng = makeSmallBtn("✂ Crop PNG (Full Screen)", Color.parseColor("#0B4FD6"), Color.WHITE, padHDp = 8f, textSp = 10.5f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(28f), 1.8f).apply { marginEnd = dp(4f) }
            setOnClickListener {
                hideAllSubBars()
                if (isResizeMode) setResizeMode(false)
                expandedParams.x = 0
                expandedParams.y = 0
                expandedParams.width = screenW
                expandedParams.height = screenH
                if (isAddedExpanded) {
                    try { wm.updateViewLayout(expandedRoot, expandedParams) } catch (_: Throwable) {}
                }
                inkView.hideCropChrome = false
                inkView.activeTool = InkCanvasView.Tool.CROP
                cropSubBar.visibility = View.VISIBLE
                refreshToolbarState()
            }
        }
        val btnRoom = makeSmallBtn("⚙ Room", Color.parseColor("#1E293B"), Color.WHITE, padHDp = 8f, textSp = 10.5f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(28f), 1f)
            setOnClickListener {
                hideAllSubBars()
                try {
                    startActivity(Intent(this@FloatingInkService, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    })
                } catch (_: Throwable) {}
            }
        }
        actionRow.addView(btnCropPng)
        actionRow.addView(btnRoom)

        moreSubBar.addView(opHeader)
        moreSubBar.addView(seekOpacity)
        moreSubBar.addView(pageRow)
        moreSubBar.addView(viewRow)
        moreSubBar.addView(actionRow)
    }

    // NO Auto button — captures EVERYTHING inside the crop box including background screen!
    private fun buildCropSubBar() {
        cropSubBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = roundedBg(Color.parseColor("#F7FFFFFF"), 14f, Color.parseColor("#CBD5E1"), 1f)
            elevation = dp(7f).toFloat()
            setPadding(dp(9f), dp(6f), dp(9f), dp(6f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4f) }
        }

        val hint = TextView(this).apply {
            text = "Box set karein"
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(2f), 0, dp(8f), 0)
        }
        val btnSave = makeSmallBtn("Save PNG", Color.parseColor("#0B4FD6"), Color.WHITE, padHDp = 10f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(27f)).apply {
                marginEnd = dp(5f)
            }
            setOnClickListener {
                val rect = inkView.getCropRectOnScreen()
                pendingCropRect = rect
                hideAllSubBars()
                beginCaptureFlow(CapturePurpose.CROP_TO_GALLERY)
            }
        }
        val btnCancel = makeSmallBtn("✕", Color.parseColor("#FEE2E2"), Color.parseColor("#DC2626"), padHDp = 8f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(27f))
            setOnClickListener {
                inkView.activeTool = InkCanvasView.Tool.PEN
                hideAllSubBars()
                refreshToolbarState()
            }
        }
        cropSubBar.addView(hint)
        cropSubBar.addView(btnSave)
        cropSubBar.addView(btnCancel)
    }

    private fun updatePageBadge(current: Int, total: Int) {
        if (::lblPageBadge.isInitialized) {
            lblPageBadge.text = "A4 $current/$total"
        }
    }

    private fun setSheetOpacity(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        inkView.sheetOpacity = clamped
        val pct = (clamped * 100f).roundToInt()
        if (::seekOpacity.isInitialized) seekOpacity.progress = pct
        if (::lblOpacity.isInitialized) lblOpacity.text = "Sheet Opacity: $pct%"
        savePrefs()
    }

    private fun syncMoreSubBarUi() {
        val pct = (inkView.sheetOpacity * 100f).roundToInt().coerceIn(0, 100)
        seekOpacity.progress = pct
        lblOpacity.text = "Sheet Opacity: $pct%"
        updatePageBadge(inkView.getCurrentPageIndex() + 1, inkView.getPageCount())
    }

    private fun openColorPicker(slot: Int) {
        selectedPenIndex = slot
        inkView.penColor = penColors[slot]
        inkView.activeTool = InkCanvasView.Tool.PEN
        hideAllSubBars()
        syncColorPickerUi()
        colorPickerBar.visibility = View.VISIBLE
        refreshToolbarState()
    }

    private fun syncColorPickerUi() {
        val c = penColors[selectedPenIndex]
        Color.colorToHSV(c, pickerHsv)
        lblPickerTitle.text = "Pen ${selectedPenIndex + 1}"
        seekH.progress = pickerHsv[0].toInt().coerceIn(0, 360)
        seekS.progress = (pickerHsv[1] * 100f).roundToInt().coerceIn(0, 100)
        seekV.progress = (pickerHsv[2] * 100f).roundToInt().coerceIn(0, 100)
        updatePickerPreview(c)
    }

    private fun applyPickerColor() {
        pickerHsv[0] = seekH.progress.toFloat().coerceIn(0f, 359.9f)
        pickerHsv[1] = (seekS.progress / 100f).coerceIn(0f, 1f)
        pickerHsv[2] = (seekV.progress / 100f).coerceIn(0f, 1f)
        val col = Color.HSVToColor(pickerHsv)
        penColors[selectedPenIndex] = col
        inkView.penColor = col
        savePrefs()
        updatePickerPreview(col)
        refreshToolbarState()
    }

    private fun updatePickerPreview(c: Int) {
        pickerPreviewDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(c)
            setStroke(max(1, dp(1.2f)), Color.parseColor("#64748B"))
        }
        lblPickerHex.text = String.format(Locale.US, "#%06X", 0xFFFFFF and c)
    }

    private fun refreshToolbarState() {
        val tool = inkView.activeTool
        for (i in 0 until 3) {
            val active = (tool == InkCanvasView.Tool.PEN && selectedPenIndex == i)
            penDots[i].background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(penColors[i])
                if (active) {
                    setStroke(dp(2.5f), Color.parseColor("#38BDF8"))
                } else {
                    setStroke(max(1, dp(1f)), Color.parseColor("#94A3B8"))
                }
            }
        }

        val isStroke = tool == InkCanvasView.Tool.ERASER_STROKE
        val isArea = tool == InkCanvasView.Tool.ERASER_AREA
        btnEraser.text = if (lastEraserMode == InkCanvasView.Tool.ERASER_AREA) "EA" else "E"
        btnEraser.background = roundedBg(
            if (isStroke || isArea) Color.parseColor("#0F172A") else Color.parseColor("#EEF2F7"), 8f
        )
        btnEraser.setTextColor(if (isStroke || isArea) Color.WHITE else Color.parseColor("#111827"))

        btnStrokeEraser.background = roundedBg(
            if (isStroke) Color.parseColor("#0F172A") else Color.parseColor("#E2E8F0"), 8f
        )
        btnStrokeEraser.setTextColor(if (isStroke) Color.WHITE else Color.parseColor("#111827"))

        btnAreaEraser.background = roundedBg(
            if (isArea) Color.parseColor("#0F172A") else Color.parseColor("#E2E8F0"), 8f
        )
        btnAreaEraser.setTextColor(if (isArea) Color.WHITE else Color.parseColor("#111827"))

        btnPan.background = roundedBg(
            if (tool == InkCanvasView.Tool.PAN_ZOOM) Color.parseColor("#0F172A") else Color.parseColor("#EEF2F7"), 8f
        )
        btnPan.setTextColor(if (tool == InkCanvasView.Tool.PAN_ZOOM) Color.WHITE else Color.parseColor("#111827"))

        btnResize.background = roundedBg(
            if (isResizeMode) Color.parseColor("#0B4FD6") else Color.parseColor("#EEF2F7"), 8f
        )
        btnResize.setTextColor(if (isResizeMode) Color.WHITE else Color.parseColor("#111827"))

        btnGoogle.background = roundedBg(
            if (googleAdded) Color.parseColor("#0B4FD6") else Color.parseColor("#E0F2FE"), 8f
        )
        btnGoogle.setTextColor(if (googleAdded) Color.WHITE else Color.parseColor("#0B4FD6"))

        btnUndo.alpha = 1.0f

        if (::miniDot.isInitialized) {
            miniDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#EB0F172A"))
                setStroke(max(1, dp(1.4f)), penColors[selectedPenIndex])
            }
        }
        updateUiBubbleVisual()
    }

    // =========================================================================
    // 3. MINIMIZE (0.5cm DOT) & COMBINED HIDE-UI + TALA (LOCK) BUBBLE
    // =========================================================================

    private fun buildMiniBubble() {
        val visualSize = mmPx(5f).coerceAtLeast(22)
        val touchSize = mmPx(9f).coerceAtLeast(42)

        miniParams = WindowManager.LayoutParams(
            touchSize,
            touchSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("mini_x", dp(16f))
            y = prefs.getInt("mini_y", dp(200f))
        }
        clampMiniPosition()

        miniContainer = FrameLayout(this)
        miniDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#EB0F172A"))
                setStroke(max(1, dp(1.4f)), penColors[selectedPenIndex])
            }
            elevation = dp(4f).toFloat()
            layoutParams = FrameLayout.LayoutParams(visualSize, visualSize, Gravity.CENTER)
        }
        miniContainer.addView(miniDot)

        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false

        miniContainer.setOnTouchListener { _, ev ->
            try {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = miniParams.x; startY = miniParams.y
                        downRawX = ev.rawX; downRawY = ev.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (ev.rawX - downRawX).toInt()
                        val dy = (ev.rawY - downRawY).toInt()
                        if (abs(dx) > slop || abs(dy) > slop) moved = true
                        if (moved) {
                            miniParams.x = startX + dx
                            miniParams.y = startY + dy
                            clampMiniPosition()
                            if (isAddedMini) wm.updateViewLayout(miniContainer, miniParams)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            showExpanded()
                        } else {
                            prefs.edit().putInt("mini_x", miniParams.x).putInt("mini_y", miniParams.y).apply()
                        }
                        true
                    }
                    else -> false
                }
            } catch (_: Throwable) { true }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildCombinedUiBubble() {
        val sizePx = dp(34f)
        uiBubbleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - dp(116f)).coerceAtLeast(0)
            y = dp(76f)
        }
        clampUiBubblePosition()

        uiBubbleHideBtn = TextView(this).apply {
            text = "👁"
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(dp(32f), dp(32f)).apply {
                marginEnd = dp(4f)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E60F172A"))
                setStroke(dp(1.4f), Color.parseColor("#38BDF8"))
            }
            setOnClickListener {
                val nowHidden = !inkView.hideAnnotations
                inkView.hideAnnotations = nowHidden
                updateUiBubbleVisual()
            }
        }
        uiBubbleLockBtn = TextView(this).apply {
            text = "🔓"
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(dp(32f), dp(32f))
        }
        uiBubble = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = dp(6f).toFloat()
            uiBubbleGoogleBtn = TextView(this@FloatingInkService).apply {
                text = "G"
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                layoutParams = LinearLayout.LayoutParams(dp(32f), dp(32f)).apply {
                    marginEnd = dp(4f)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#E60B4FD6"))
                    setStroke(dp(1.4f), Color.parseColor("#93C5FD"))
                }
                setOnClickListener {
                    if (simpleGoogle == null) simpleGoogle = SimpleGoogleOverlay(this@FloatingInkService, wm,
                    onToggleInk = {
                        try {
                            if (barContainer.visibility == View.VISIBLE) {
                                barContainer.visibility = View.INVISIBLE
                            } else {
                                barContainer.visibility = View.VISIBLE
                            }
                        } catch (_: Throwable) {}
                    },
                    onRequestScreenLens = {
                        beginCaptureFlow(CapturePurpose.GOOGLE_SEARCH_SCREEN)
                    }
                )
                    simpleGoogle?.toggle()
                }
            }
            addView(uiBubbleGoogleBtn)
            addView(uiBubbleHideBtn)
            addView(uiBubbleLockBtn)
        }
        updateUiBubbleVisual()

        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false
        var longPressed = false

        val longPressRunnable = Runnable {
            if (!moved && isUiBubbleAdded) {
                longPressed = true
                try { uiBubble.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) } catch (_: Throwable) {}
                setTouchLock(!isTouchLocked)
            }
        }

        uiBubbleLockBtn.setOnTouchListener { _, ev ->
            try {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = uiBubbleParams.x
                        startY = uiBubbleParams.y
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        moved = false
                        longPressed = false
                        mainHandler.postDelayed(longPressRunnable, 420L)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (ev.rawX - downRawX).toInt()
                        val dy = (ev.rawY - downRawY).toInt()
                        if (abs(dx) > slop || abs(dy) > slop) {
                            moved = true
                            mainHandler.removeCallbacks(longPressRunnable)
                        }
                        if (moved) {
                            uiBubbleParams.x = startX + dx
                            uiBubbleParams.y = startY + dy
                            clampUiBubblePosition()
                            if (isUiBubbleAdded) wm.updateViewLayout(uiBubble, uiBubbleParams)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        mainHandler.removeCallbacks(longPressRunnable)
                        if (moved) {
                            prefs.edit()
                                .putInt("uibubble_x", uiBubbleParams.x)
                                .putInt("uibubble_y", uiBubbleParams.y)
                                .apply()
                        } else if (!longPressed) {
                            setTouchLock(!isTouchLocked)
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        mainHandler.removeCallbacks(longPressRunnable)
                        true
                    }
                    else -> false
                }
            } catch (_: Throwable) { true }
        }
    }

    private fun updateUiBubbleVisual() {
        if (!::uiBubbleLockBtn.isInitialized) return
        if (isTouchLocked) {
            uiBubbleLockBtn.text = "🔒"
            uiBubbleLockBtn.alpha = 0.95f
            uiBubbleLockBtn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E60F172A"))
                setStroke(dp(1.8f), Color.parseColor("#F59E0B"))
            }
        } else {
            uiBubbleLockBtn.text = "🔓"
            uiBubbleLockBtn.alpha = 0.72f
            uiBubbleLockBtn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#CC0F172A"))
                setStroke(dp(1.4f), Color.parseColor("#38BDF8"))
            }
        }
        if (::uiBubbleHideBtn.isInitialized && ::inkView.isInitialized) {
            val hidden = inkView.hideAnnotations
            uiBubbleHideBtn.text = if (hidden) "🙈" else "👁"
            uiBubbleHideBtn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (hidden) Color.parseColor("#0B4FD6") else Color.parseColor("#E60F172A"))
                setStroke(dp(1.4f), if (hidden) Color.WHITE else Color.parseColor("#38BDF8"))
            }
        }
    }

    private fun syncUiBubbleVisibility() {
        val wantBubble = isAddedExpanded && !captureInProgress
        if (wantBubble && !isUiBubbleAdded) {
            try {
                clampUiBubblePosition()
                wm.addView(uiBubble, uiBubbleParams)
                isUiBubbleAdded = true
            } catch (_: Throwable) {}
        } else if (!wantBubble && isUiBubbleAdded) {
            try { wm.removeView(uiBubble) } catch (_: Throwable) {}
            isUiBubbleAdded = false
        }
        updateUiBubbleVisual()
    }

    private fun clampMiniPosition() {
        val maxX = (screenW - miniParams.width).coerceAtLeast(0)
        val maxY = (screenH - miniParams.height).coerceAtLeast(0)
        miniParams.x = miniParams.x.coerceIn(0, maxX)
        miniParams.y = miniParams.y.coerceIn(0, maxY)
    }

    private fun clampUiBubblePosition() {
        val maxX = (screenW - uiBubbleParams.width).coerceAtLeast(0)
        val maxY = (screenH - uiBubbleParams.height).coerceAtLeast(0)
        uiBubbleParams.x = uiBubbleParams.x.coerceIn(0, maxX)
        uiBubbleParams.y = uiBubbleParams.y.coerceIn(0, maxY)
    }

    private fun setUiHidden(hide: Boolean) {
        isUiHidden = hide
        inkView.hideVisualGuides = hide
        barContainer.visibility = if (hide || isResizeMode || isTouchLocked) View.GONE else View.VISIBLE
        quickRow?.visibility = if (hide || isTouchLocked) View.GONE else View.VISIBLE
        setResizeChromeVisible(isResizeMode && !hide && !isTouchLocked)
        if (hide) {
            hideAllSubBars()
            if (!hideHintShown) {
                hideHintShown = true
                showToast("Tap = UI wapas · Hold = Tala (Lock) · Drag = kone me rakhein")
            }
        }
        syncUiBubbleVisibility()
    }

    private fun setTouchLock(locked: Boolean) {
        if (!isAddedExpanded || isTouchLocked == locked) return
        isTouchLocked = locked
        try {
            if (locked) {
                hideAllSubBars()
                isResizeMode = false
                if (inkView.activeTool == InkCanvasView.Tool.CROP) {
                    inkView.activeTool = InkCanvasView.Tool.PEN
                }
                expandedParams.flags = expandedParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                expandedRoot.background = null
                wm.updateViewLayout(expandedRoot, expandedParams)
                barContainer.visibility = View.GONE
                setResizeChromeVisible(isResizeMode && !isUiHidden && !isTouchLocked)
                inkView.hideVisualGuides = true
                showToast("Tala ON — tap 🔒 to unlock")
            } else {
                expandedParams.flags = expandedParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                expandedRoot.background = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    setStroke(max(1, dp(1.5f)), Color.parseColor("#8838BDF8"))
                    cornerRadius = dp(6f).toFloat()
                }
                wm.updateViewLayout(expandedRoot, expandedParams)
                isUiHidden = false
                inkView.hideVisualGuides = false
                barContainer.visibility = View.VISIBLE
                setResizeChromeVisible(isResizeMode && !isUiHidden && !isTouchLocked)
                refreshToolbarState()
            }
            syncUiBubbleVisibility()
        } catch (_: Throwable) {}
    }

    private fun showExpanded() {
        if (serviceDestroyed || !::wm.isInitialized) return
        if (isAddedMini) {
            try { wm.removeView(miniContainer) } catch (_: Throwable) {}
            isAddedMini = false
        }
        if (!isAddedExpanded) {
            try {
                clampExpandedWindowParams()
                wm.addView(expandedRoot, expandedParams)
                isAddedExpanded = true
            } catch (_: Throwable) {
                isAddedExpanded = true
            }
        }
        expandedRoot.visibility = View.VISIBLE
        googleRoot?.visibility = View.VISIBLE
        isExpanded = true
        syncUiBubbleVisibility()
        refreshToolbarState()
    }

    private fun showMinimized() {
        if (serviceDestroyed || !::wm.isInitialized) return
        hideAllSubBars()
        if (isTouchLocked) setTouchLock(false)
        if (isUiHidden) setUiHidden(false)
        if (isResizeMode) setResizeMode(false)
        if (inkView.activeTool == InkCanvasView.Tool.CROP) {
            inkView.activeTool = InkCanvasView.Tool.PEN
        }
        setGoogleFocusable(false)
        googleRoot?.visibility = View.GONE

        if (isAddedExpanded) {
            expandedRoot.visibility = View.GONE
        }
        syncUiBubbleVisibility()
        if (!isAddedMini) {
            try {
                clampMiniPosition()
                wm.addView(miniContainer, miniParams)
                isAddedMini = true
            } catch (_: Throwable) {
                stopSelf()
                return
            }
        }
        isExpanded = false
        refreshToolbarState()
    }

    // =========================================================================
    // 4. FLOATING GOOGLE TAB (TEXT + CLIPBOARD IMAGE + DIRECT SCREEN SEARCH)
    // =========================================================================

    private fun toggleGoogleTab() {
        if (googleAdded) {
            destroyGoogleTab()
            refreshToolbarState()
        } else {
            openGoogleTab()
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun openGoogleTab() {
        if (serviceDestroyed || googleAdded) return

        val gw = (screenW * 0.92f).toInt().coerceIn(min(screenW, dp(250f)), min(screenW, dp(440f)))
        val gh = (screenH * 0.50f).toInt().coerceIn(min(screenH, dp(250f)), (screenH * 0.85f).toInt())

        val gp = WindowManager.LayoutParams(
            gw,
            gh,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((screenW - gw) / 2).coerceAtLeast(0)
            y = (screenH - gh - dp(24f)).coerceAtLeast(dp(64f))
        }
        googleParams = gp
        googleFocusable = false

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.WHITE, 14f, Color.parseColor("#64748B"), 1.2f)
            elevation = dp(10f).toFloat()
            clipToOutline = true
        }

        // Row 1: Header + search bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(5f), dp(4f), dp(5f), dp(3f))
        }

        val dragBadge = TextView(this).apply {
            text = "⋮ G"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4f), dp(4f), dp(6f), dp(4f))
        }
        val btnBack = makeSmallBtn("‹", Color.parseColor("#1E293B"), Color.WHITE, padHDp = 6f, textSp = 13f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { marginEnd = dp(4f) }
            setOnClickListener {
                googleWebView?.let { wv -> if (wv.canGoBack()) wv.goBack() }
            }
        }
        val searchInput = EditText(this).apply {
            hint = "Search Google..."
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = roundedBg(Color.WHITE, 8f)
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
            layoutParams = LinearLayout.LayoutParams(0, dp(28f), 1f).apply { marginEnd = dp(4f) }
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    setGoogleFocusable(true)
                    postDelayed({
                        try {
                            requestFocus()
                            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                            imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                        } catch (_: Throwable) {}
                    }, 90L)
                }
                false
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_GO) {
                    val q = text?.toString()?.trim().orEmpty()
                    if (q.isNotEmpty()) loadGoogleQuery(q)
                    setGoogleFocusable(false)
                    true
                } else false
            }
        }
        googleSearchInput = searchInput

        val btnReload = makeSmallBtn("⟳", Color.parseColor("#1E293B"), Color.WHITE, padHDp = 5f, textSp = 12f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(25f), dp(26f)).apply { marginEnd = dp(4f) }
            setOnClickListener { googleWebView?.reload() }
        }
        val btnCloseG = makeSmallBtn("✕", Color.parseColor("#DC2626"), Color.WHITE, padHDp = 6f, textSp = 11f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(25f), dp(26f))
            setOnClickListener {
                destroyGoogleTab()
                refreshToolbarState()
            }
        }

        header.addView(dragBadge)
        header.addView(btnBack)
        header.addView(searchInput)
        header.addView(btnReload)
        header.addView(btnCloseG)
        attachGoogleDrag(dragBadge, gp, root)

        // Row 2: Action chips (Paste Text, Clipboard Image, Direct Screen Search, Upload page, Share backup)
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#162033"))
            setPadding(dp(5f), dp(3f), dp(5f), dp(4f))
        }
        val btnPasteText = makeSmallBtn("Paste Txt", Color.parseColor("#1E293B"), Color.WHITE, padHDp = 6f, textSp = 10f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(24f), 1.1f).apply { marginEnd = dp(3f) }
            setOnClickListener { pasteTextAndSearchGoogle() }
        }
        val btnClipImg = makeSmallBtn("Clip Img", Color.parseColor("#0B4FD6"), Color.WHITE, padHDp = 6f, textSp = 10f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(24f), 1.05f).apply { marginEnd = dp(3f) }
            setOnClickListener { loadClipboardImageForGoogle() }
        }
        val btnScreenSearch = makeSmallBtn("Screen", Color.parseColor("#0284C7"), Color.WHITE, padHDp = 6f, textSp = 10f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(24f), 0.95f).apply { marginEnd = dp(3f) }
            setOnClickListener { beginCaptureFlow(CapturePurpose.GOOGLE_SEARCH_SCREEN) }
        }
        val btnImgPage = makeSmallBtn("Upload", Color.parseColor("#334155"), Color.WHITE, padHDp = 6f, textSp = 10f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(24f), 0.95f).apply { marginEnd = dp(3f) }
            setOnClickListener {
                setGoogleFocusable(false)
                googleWebView?.loadUrl(GOOGLE_IMAGES_URL)
                showToast("Google camera/upload icon tap karein")
            }
        }
        val btnShareImg = makeSmallBtn("Share", Color.parseColor("#0F766E"), Color.WHITE, padHDp = 6f, textSp = 10f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(24f), 0.9f)
            setOnClickListener { shareLastGoogleImage() }
        }
        chipRow.addView(btnPasteText)
        chipRow.addView(btnClipImg)
        chipRow.addView(btnScreenSearch)
        chipRow.addView(btnImgPage)
        chipRow.addView(btnShareImg)

        // Ready image status banner
        val readyStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#DCFCE7"))
            setPadding(dp(8f), dp(3f), dp(6f), dp(3f))
        }
        val readyLabel = TextView(this).apply {
            text = "Image ready ✓ — Upload/camera icon tap karein (auto-attach)"
            setTextColor(Color.parseColor("#166534"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClearReady = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#166534"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6f), 0, dp(2f), 0)
            setOnClickListener {
                pendingGoogleImageUri = null
                updateGoogleReadyBanner()
            }
        }
        readyStrip.addView(readyLabel)
        readyStrip.addView(btnClearReady)
        googleReadyStrip = readyStrip
        googleReadyLabel = readyLabel

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2.5f))
        }
        googleProgressBar = progress

        val wvContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val wv = try {
            WebView(this).apply {
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowContentAccess = true
                    allowFileAccess = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    setSupportMultipleWindows(false)
                    useWideViewPort = true
                    loadWithOverviewMode = true
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        val pb = googleProgressBar ?: return
                        pb.progress = newProgress
                        pb.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                    }

                    override fun onShowFileChooser(
                        webView: WebView?,
                        filePathCallback: ValueCallback<Array<Uri>>?,
                        fileChooserParams: FileChooserParams?
                    ): Boolean {
                        if (filePathCallback == null) return false

                        // Auto-attach clipboard or screen capture image directly without opening Gallery!
                        val ready = pendingGoogleImageUri
                        if (ready != null) {
                            pendingGoogleImageUri = null
                            updateGoogleReadyBanner()
                            try {
                                filePathCallback.onReceiveValue(arrayOf(ready))
                                showToast("Image Google me attach ho gayi ✓")
                            } catch (_: Throwable) {
                                try { filePathCallback.onReceiveValue(null) } catch (_: Throwable) {}
                            }
                            return true
                        }

                        // Otherwise open system Gallery / File picker safely via FilePickerActivity
                        try { activeFileCallback?.onReceiveValue(null) } catch (_: Throwable) {}
                        activeFileCallback = filePathCallback
                        FilePickerActivity.setPendingHandler { uris ->
                            mainHandler.post {
                                val cb = activeFileCallback
                                activeFileCallback = null
                                if (cb != null) {
                                    try { cb.onReceiveValue(uris) } catch (_: Throwable) {}
                                }
                            }
                        }
                        return try {
                            startActivity(Intent(this@FloatingInkService, FilePickerActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                            })
                            true
                        } catch (_: Throwable) {
                            FilePickerActivity.setPendingHandler(null)
                            activeFileCallback = null
                            try { filePathCallback.onReceiveValue(null) } catch (_: Throwable) {}
                            showToast("File picker open nahi ho paya")
                            false
                        }
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val scheme = request?.url?.scheme?.lowercase(Locale.US) ?: return true
                        return scheme != "http" && scheme != "https"
                    }

                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                        mainHandler.post {
                            showToast("Google tab reset hua — dubara G dabayein")
                            destroyGoogleTab()
                            refreshToolbarState()
                        }
                        return true
                    }
                }
                loadUrl(GOOGLE_HOME_URL)
            }
        } catch (_: Throwable) {
            showToast("System WebView available nahi hai")
            return
        }
        googleWebView = wv
        wvContainer.addView(
            wv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val gripBL = TextView(this).apply {
            text = "◣"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.BOTTOM or Gravity.START
            setPadding(dp(4f), 0, 0, dp(1f))
            layoutParams = FrameLayout.LayoutParams(dp(28f), dp(24f), Gravity.BOTTOM or Gravity.START)
        }
        val gripBR = TextView(this).apply {
            text = "◢"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.BOTTOM or Gravity.END
            setPadding(0, 0, dp(4f), dp(1f))
            layoutParams = FrameLayout.LayoutParams(dp(28f), dp(24f), Gravity.BOTTOM or Gravity.END)
        }
        attachGoogleResize(gripBL, gp, root, fromLeft = true)
        attachGoogleResize(gripBR, gp, root, fromLeft = false)
        wvContainer.addView(gripBL)
        wvContainer.addView(gripBR)

        root.addView(header)
        root.addView(chipRow)
        root.addView(readyStrip)
        root.addView(progress)
        root.addView(wvContainer)

        try {
            wm.addView(root, gp)
            googleRoot = root
            googleAdded = true
            updateGoogleReadyBanner()
            refreshToolbarState()
        } catch (_: Throwable) {
            destroyGoogleTab()
        }
    }

    private fun updateGoogleReadyBanner(customText: String? = null) {
        val strip = googleReadyStrip ?: return
        val lbl = googleReadyLabel ?: return
        if (pendingGoogleImageUri != null) {
            lbl.text = customText ?: "Image ready ✓ — Upload/camera icon tap karein (auto-attach)"
            strip.visibility = View.VISIBLE
        } else {
            strip.visibility = View.GONE
        }
    }

    private fun setGoogleFocusable(focusable: Boolean) {
        val root = googleRoot ?: return
        val gp = googleParams ?: return
        if (!googleAdded || googleFocusable == focusable) return
        googleFocusable = focusable
        try {
            if (focusable) {
                gp.flags = (gp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            } else {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                googleSearchInput?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
                gp.flags = gp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            }
            wm.updateViewLayout(root, gp)
        } catch (_: Throwable) {}
    }

    private fun attachGoogleDrag(handle: View, gp: WindowManager.LayoutParams, root: View) {
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    setGoogleFocusable(false)
                    startX = gp.x; startY = gp.y
                    downRawX = ev.rawX; downRawY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    gp.x = startX + (ev.rawX - downRawX).toInt()
                    gp.y = startY + (ev.rawY - downRawY).toInt()
                    clampGoogleParams(gp)
                    if (googleAdded) {
                        try { wm.updateViewLayout(root, gp) } catch (_: Throwable) {}
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun attachGoogleResize(handle: View, gp: WindowManager.LayoutParams, root: View, fromLeft: Boolean) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startW = 0
        var startH = 0
        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    setGoogleFocusable(false)
                    downRawX = ev.rawX; downRawY = ev.rawY
                    startX = gp.x; startW = gp.width; startH = gp.height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val minW = min(screenW, dp(250f))
                    val minH = min(screenH, dp(240f))
                    val dx = (ev.rawX - downRawX).roundToInt()
                    val dy = (ev.rawY - downRawY).roundToInt()
                    if (fromLeft) {
                        val rightEdge = startX + startW
                        val newX = (startX + dx).coerceIn(0, rightEdge - minW)
                        gp.x = newX
                        gp.width = (rightEdge - newX).coerceIn(minW, screenW)
                    } else {
                        gp.width = (startW + dx).coerceIn(minW, (screenW - gp.x).coerceAtLeast(minW))
                    }
                    gp.height = (startH + dy).coerceIn(minH, (screenH - gp.y).coerceAtLeast(minH))
                    if (googleAdded) {
                        try { wm.updateViewLayout(root, gp) } catch (_: Throwable) {}
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun clampGoogleParams(gp: WindowManager.LayoutParams) {
        val minW = min(screenW, dp(250f))
        val minH = min(screenH, dp(240f))
        gp.width = gp.width.coerceIn(minW, screenW)
        gp.height = gp.height.coerceIn(minH, (screenH * 0.90f).toInt().coerceAtLeast(minH))
        gp.x = gp.x.coerceIn(0, (screenW - gp.width).coerceAtLeast(0))
        gp.y = gp.y.coerceIn(0, (screenH - gp.height).coerceAtLeast(0))
    }

    private fun pasteTextAndSearchGoogle() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            val raw = if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this)?.toString()?.trim().orEmpty()
            } else ""
            if (raw.isEmpty()) {
                showToast("Clipboard me text nahi hai")
                return
            }
            val q = if (raw.length > 400) raw.take(400) else raw
            googleSearchInput?.setText(q)
            setGoogleFocusable(false)
            loadGoogleQuery(q)
        } catch (_: Throwable) {
            showToast("Clipboard read nahi ho paya")
        }
    }

    private fun loadClipboardImageForGoogle() {
        ioExecutor.execute {
            val uri = try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    val item = clip.getItemAt(0)
                    val directUri = item.uri
                    if (directUri != null) {
                        TempImageProvider.copyUriToTempFile(this, directUri, "clip")
                    } else {
                        val txt = item.text?.toString()?.trim().orEmpty()
                        if (txt.startsWith("content://")) {
                            TempImageProvider.copyUriToTempFile(this, Uri.parse(txt), "clip")
                        } else null
                    }
                } else null
            } catch (_: Throwable) {
                null
            }

            mainHandler.post {
                if (serviceDestroyed) return@post
                if (uri != null) {
                    pendingGoogleImageUri = uri
                    lastGoogleImageUri = uri
                    updateGoogleReadyBanner("Clipboard img ready ✓ — camera/upload tap karein")
                    setGoogleFocusable(false)
                    googleWebView?.loadUrl(GOOGLE_IMAGES_URL)
                    showToast("Image ready ✓ — Upload/camera ya Share button dabayein")
                } else {
                    showToast("Clipboard me image nahi mili — 'Screen' button try karein")
                }
            }
        }
    }

    private fun shareLastGoogleImage() {
        val uri = pendingGoogleImageUri ?: lastGoogleImageUri
        if (uri == null) {
            showToast("Pehle 'Clip Img' ya 'Screen' dabayein")
            return
        }
        try {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(sendIntent, "Image search / share karein").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(chooser)
        } catch (_: Throwable) {
            showToast("Share sheet open nahi ho paya")
        }
    }

    private fun loadGoogleQuery(query: String) {
        val wv = googleWebView ?: return
        try {
            val url = if (query.startsWith("http://") || query.startsWith("https://")) {
                query
            } else {
                val enc = URLEncoder.encode(query, "UTF-8")
                "https://www.google.com/search?q=$enc"
            }
            wv.loadUrl(url)
        } catch (_: Throwable) {
            showToast("Search load nahi ho paya")
        }
    }

    private fun destroyGoogleTab() {
        googleFocusable = false
        try { activeFileCallback?.onReceiveValue(null) } catch (_: Throwable) {}
        activeFileCallback = null
        FilePickerActivity.setPendingHandler(null)
        pendingGoogleImageUri = null

        val wv = googleWebView
        googleWebView = null
        val root = googleRoot
        googleRoot = null
        googleParams = null
        googleSearchInput = null
        googleProgressBar = null
        googleReadyStrip = null
        googleReadyLabel = null

        if (wv != null) {
            try {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                (wv.parent as? FrameLayout)?.removeView(wv)
                wv.destroy()
            } catch (_: Throwable) {}
        }
        if (googleAdded && root != null) {
            try { wm.removeView(root) } catch (_: Throwable) {}
        }
        googleAdded = false
    }

    // =========================================================================
    // 5. FULL-SCREEN CAPTURE ENGINE (CROP PNG + GOOGLE DIRECT SCREEN SEARCH)
    // =========================================================================

    private var cachedProjection: MediaProjection? = null

    private fun beginCaptureFlow(purpose: CapturePurpose) {
        if (captureInProgress) return
        captureInProgress = true
        capturePurpose = purpose

        googleWasOpenBeforeCapture = googleAdded
        setGoogleFocusable(false)
        googleRoot?.visibility = View.INVISIBLE

        // Keep inkView VISIBLE so annotations + transparent sheet appear inside the screenshot!
        barContainer.visibility = View.INVISIBLE
        setResizeChromeVisible(isResizeMode && !isUiHidden && !isTouchLocked)
        inkView.hideCropChrome = true
        inkView.hideVisualGuides = true
        if (isUiBubbleAdded) {
            try { wm.removeView(uiBubble) } catch (_: Throwable) {}
            isUiBubbleAdded = false
        }

        mainHandler.postDelayed({
            if (serviceDestroyed) return@postDelayed
            val existing = cachedProjection
            if (existing != null) {
                runCaptureWithProjection(existing)
            } else {
                try {
                    val i = Intent(this, CaptureRequestActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    }
                    startActivity(i)
                } catch (_: Throwable) {
                    restoreAfterCapture("Capture dialog open nahi hua")
                }
            }
        }, 110L)
    }

    private fun restoreAfterCapture(toastMsg: String?) {
        val purpose = capturePurpose
        captureInProgress = false
        capturePurpose = CapturePurpose.NONE
        pendingCropRect = null

        inkView.hideCropChrome = false
        inkView.hideVisualGuides = isUiHidden || isTouchLocked
        barContainer.visibility = if (isUiHidden || isResizeMode || isTouchLocked) View.GONE else View.VISIBLE
        setResizeChromeVisible(isResizeMode && !isUiHidden && !isTouchLocked)
        if (googleWasOpenBeforeCapture) {
            googleRoot?.visibility = View.VISIBLE
        }
        googleWasOpenBeforeCapture = false

        if (purpose == CapturePurpose.CROP_TO_GALLERY && inkView.activeTool == InkCanvasView.Tool.CROP) {
            inkView.activeTool = InkCanvasView.Tool.PEN
        }
        syncUiBubbleVisibility()
        refreshToolbarState()
        if (!toastMsg.isNullOrEmpty()) showToast(toastMsg)
    }

    private fun performOneShotCapture(resultCode: Int, resultData: Intent) {
        val purpose = capturePurpose
        val cropRectSnapshot = pendingCropRect?.let { Rect(it) }
        startForegroundCompat(includeProjection = true)

        val mp = try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mgr.getMediaProjection(resultCode, resultData)
        } catch (_: Throwable) {
            null
        }
        if (mp == null) {
            startForegroundCompat(includeProjection = false)
            restoreAfterCapture("Capture start nahi ho paya")
            return
        }
        activeProjection = mp
        cachedProjection = mp

        updateScreenMetrics()
        val capW = screenW.coerceAtLeast(320)
        val capH = screenH.coerceAtLeast(480)
        val density = resources.displayMetrics.densityDpi

        val thread = HandlerThread("FloatInkCapture").also { it.start() }
        captureThread = thread
        val bgHandler = Handler(thread.looper)

        val capturedOnce = AtomicBoolean(false)

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (capturedOnce.compareAndSet(false, true)) {
                    mainHandler.post {
                        simpleGoogle?.closeAndWipe()
        cleanupCaptureResources()
                        restoreAfterCapture("Capture ruk gaya")
                    }
                }
            }
        }, bgHandler)

        val timeout = Runnable {
            if (capturedOnce.compareAndSet(false, true)) {
                cleanupCaptureResources()
                restoreAfterCapture("Capture timeout — dubara try karein")
            }
        }
        captureTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 4500L)

        // Wait ~380ms so system capture permission dialog completely disappears
        mainHandler.postDelayed({
            if (serviceDestroyed || capturedOnce.get()) return@postDelayed
            try {
                val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
                activeImageReader = reader
                reader.setOnImageAvailableListener({ ir ->
                    val img = try { ir.acquireLatestImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
                    if (!capturedOnce.compareAndSet(false, true)) {
                        try { img.close() } catch (_: Throwable) {}
                        return@setOnImageAvailableListener
                    }

                    val finalBmp = try {
                        val plane = img.planes[0]
                        val buf = plane.buffer
                        val pxStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPad = (rowStride - pxStride * capW).coerceAtLeast(0)
                        val padW = capW + (if (pxStride > 0) rowPad / pxStride else 0)
                        val rawBmp = Bitmap.createBitmap(padW, capH, Bitmap.Config.ARGB_8888)
                        rawBmp.copyPixelsFromBuffer(buf)
                        val fullBmp = if (padW != capW) {
                            Bitmap.createBitmap(rawBmp, 0, 0, capW, capH).also { rawBmp.recycle() }
                        } else rawBmp

                        val processed = if (purpose == CapturePurpose.CROP_TO_GALLERY && cropRectSnapshot != null) {
                            val sx = fullBmp.width.toFloat() / capW.toFloat()
                            val sy = fullBmp.height.toFloat() / capH.toFloat()
                            val l = (cropRectSnapshot.left * sx).roundToInt().coerceIn(0, fullBmp.width - 2)
                            val t = (cropRectSnapshot.top * sy).roundToInt().coerceIn(0, fullBmp.height - 2)
                            val r = (cropRectSnapshot.right * sx).roundToInt().coerceIn(l + 2, fullBmp.width)
                            val b = (cropRectSnapshot.bottom * sy).roundToInt().coerceIn(t + 2, fullBmp.height)
                            val cw = r - l
                            val ch = b - t
                            Bitmap.createBitmap(fullBmp, l, t, cw, ch).also {
                                if (it !== fullBmp) fullBmp.recycle()
                            }
                        } else {
                            // Downscale for fast Google upload if screenshot is very large
                            val maxDim = max(fullBmp.width, fullBmp.height)
                            if (maxDim > 1600) {
                                val ratio = 1600f / maxDim.toFloat()
                                val sw = (fullBmp.width * ratio).roundToInt().coerceAtLeast(1)
                                val sh = (fullBmp.height * ratio).roundToInt().coerceAtLeast(1)
                                Bitmap.createScaledBitmap(fullBmp, sw, sh, true).also {
                                    if (it !== fullBmp) fullBmp.recycle()
                                }
                            } else fullBmp
                        }
                        processed
                    } catch (_: Throwable) {
                        null
                    } finally {
                        try { img.close() } catch (_: Throwable) {}
                    }

                    mainHandler.post {
                        cleanupCaptureResources()
                        if (finalBmp == null) {
                            restoreAfterCapture("Screenshot process nahi hua")
                        } else if (purpose == CapturePurpose.CROP_TO_GALLERY) {
                            restoreAfterCapture(null)
                            saveBitmapToGallery(finalBmp)
                        } else {
                            val tempUri = TempImageProvider.saveBitmapAsTempPng(this, finalBmp, "screen")
                            try { if (!finalBmp.isRecycled) finalBmp.recycle() } catch (_: Throwable) {}
                            restoreAfterCapture(null)
                            if (tempUri != null) {
                                pendingGoogleImageUri = tempUri
                                lastGoogleImageUri = tempUri
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    try {
                                        if (simpleGoogle == null) simpleGoogle = SimpleGoogleOverlay(this@FloatingInkService, wm,
                    onToggleInk = {
                        try {
                            if (barContainer.visibility == View.VISIBLE) {
                                barContainer.visibility = View.INVISIBLE
                            } else {
                                barContainer.visibility = View.VISIBLE
                            }
                        } catch (_: Throwable) {}
                    },
                    onRequestScreenLens = {
                        beginCaptureFlow(CapturePurpose.GOOGLE_SEARCH_SCREEN)
                    }
                )
                                        simpleGoogle?.openImageInGoogleLens(tempUri)
                                    } catch (e: Throwable) {
                                        showToast("Lens launch fail: ${e.message}")
                                    }
                                }
                            } else {
                                showToast("Screen image cache nahi ho payi")
                            }
                        }
                    }
                }, bgHandler)

                activeVirtualDisplay = mp.createVirtualDisplay(
                    "FloatInkShot",
                    capW,
                    capH,
                    density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface,
                    null,
                    bgHandler
                )
            } catch (_: Throwable) {
                if (capturedOnce.compareAndSet(false, true)) {
                    cleanupCaptureResources()
                    restoreAfterCapture("Screen capture error")
                }
            }
        }, 380L)
    }

    private fun runCaptureWithProjection(mp: MediaProjection) {
        val purpose = capturePurpose
        val cropRectSnapshot = pendingCropRect?.let { Rect(it) }
        startForegroundCompat(includeProjection = true)
        updateScreenMetrics()
        val capW = screenW.coerceAtLeast(320)
        val capH = screenH.coerceAtLeast(480)
        val density = resources.displayMetrics.densityDpi
        val thread = HandlerThread("FloatInkCapture").also { it.start() }
        captureThread = thread
        val bgHandler = Handler(thread.looper)
        val capturedOnce = AtomicBoolean(false)

        mainHandler.postDelayed({
            if (serviceDestroyed || capturedOnce.get()) return@postDelayed
            try {
                val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
                activeImageReader = reader
                reader.setOnImageAvailableListener({ ir ->
                    val img = try { ir.acquireLatestImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
                    if (!capturedOnce.compareAndSet(false, true)) { try { img.close() } catch (_: Throwable) {}; return@setOnImageAvailableListener }
                    val finalBmp = try {
                        val plane = img.planes[0]
                        val buf = plane.buffer
                        val pxStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPad = (rowStride - pxStride * capW).coerceAtLeast(0)
                        val padW = capW + (if (pxStride > 0) rowPad / pxStride else 0)
                        val rawBmp = Bitmap.createBitmap(padW, capH, Bitmap.Config.ARGB_8888)
                        rawBmp.copyPixelsFromBuffer(buf)
                        val fullBmp = if (padW != capW) Bitmap.createBitmap(rawBmp, 0, 0, capW, capH).also { rawBmp.recycle() } else rawBmp
                        if (purpose == CapturePurpose.CROP_TO_GALLERY && cropRectSnapshot != null) {
                            val sx = fullBmp.width.toFloat() / capW.toFloat()
                            val sy = fullBmp.height.toFloat() / capH.toFloat()
                            val l = (cropRectSnapshot.left * sx).roundToInt().coerceIn(0, fullBmp.width - 2)
                            val t = (cropRectSnapshot.top * sy).roundToInt().coerceIn(0, fullBmp.height - 2)
                            val r = (cropRectSnapshot.right * sx).roundToInt().coerceIn(l + 2, fullBmp.width)
                            val b = (cropRectSnapshot.bottom * sy).roundToInt().coerceIn(t + 2, fullBmp.height)
                            Bitmap.createBitmap(fullBmp, l, t, r - l, b - t).also { if (it !== fullBmp) fullBmp.recycle() }
                        } else fullBmp
                    } catch (_: Throwable) { null } finally { try { img.close() } catch (_: Throwable) {} }

                    mainHandler.post {
                        cleanupCaptureResources()
                        if (finalBmp == null) {
                            restoreAfterCapture("Capture fail hua")
                        } else if (purpose == CapturePurpose.CROP_TO_GALLERY) {
                            restoreAfterCapture(null)
                            saveBitmapToGallery(finalBmp)
                        } else {
                            val tempUri = TempImageProvider.saveBitmapAsTempPng(this, finalBmp, "screen")
                            try { if (!finalBmp.isRecycled) finalBmp.recycle() } catch (_: Throwable) {}
                            restoreAfterCapture(null)
                            if (tempUri != null) {
                                pendingGoogleImageUri = tempUri
                                lastGoogleImageUri = tempUri
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    try {
                                        if (simpleGoogle == null) simpleGoogle = SimpleGoogleOverlay(this@FloatingInkService, wm,
                    onToggleInk = {
                        try {
                            if (barContainer.visibility == View.VISIBLE) {
                                barContainer.visibility = View.INVISIBLE
                            } else {
                                barContainer.visibility = View.VISIBLE
                            }
                        } catch (_: Throwable) {}
                    },
                    onRequestScreenLens = {
                        beginCaptureFlow(CapturePurpose.GOOGLE_SEARCH_SCREEN)
                    }
                )
                                        simpleGoogle?.openImageInGoogleLens(tempUri)
                                    } catch (e: Throwable) {
                                        showToast("Lens launch fail: ${e.message}")
                                    }
                                }
                            }
                        }
                    }
                }, bgHandler)
                activeVirtualDisplay = mp.createVirtualDisplay(
                    "FloatInkShot", capW, capH, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface, null, bgHandler
                )
            } catch (_: Throwable) {
                cachedProjection = null
                cleanupCaptureResources()
                restoreAfterCapture("Permission dobara dein")
            }
        }, 160L)
    }

    private fun cleanupCaptureResources() {
        captureTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        captureTimeoutRunnable = null

        try { activeVirtualDisplay?.release() } catch (_: Throwable) {}
        activeVirtualDisplay = null
        try { activeImageReader?.close() } catch (_: Throwable) {}
        activeImageReader = null
        // Keep cachedProjection alive for single-permission session reuse
        activeProjection = null
        try { captureThread?.quitSafely() } catch (_: Throwable) {}
        captureThread = null

        startForegroundCompat(includeProjection = false)
    }

    // =========================================================================
    // 6. SAVE CROPPED FULL-SCREEN PNG TO GALLERY
    // =========================================================================

    private fun saveBitmapToGallery(bitmap: Bitmap) {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "FloatInk_$timeStamp.png"
        ioExecutor.execute {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/FloatInkPro")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val resolver = contentResolver
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("MediaStore insert failed")
                    try {
                        resolver.openOutputStream(uri)?.use { out ->
                            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                                throw IllegalStateException("PNG compress failed")
                            }
                        } ?: throw IllegalStateException("OutputStream null")
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                        showToast("Saved: Pictures/FloatInkPro/$fileName")
                    } catch (e: Throwable) {
                        try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
                        throw e
                    }
                } else {
                    val hasLegacyPerm = checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                        PackageManager.PERMISSION_GRANTED
                    val dir = if (hasLegacyPerm) {
                        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "FloatInkPro")
                    } else {
                        File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "FloatInkPro")
                    }
                    if (!dir.exists()) dir.mkdirs()
                    val file = File(dir, fileName)
                    FileOutputStream(file).use { out ->
                        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                            throw IllegalStateException("PNG compress failed")
                        }
                    }
                    MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), arrayOf("image/png"), null)
                    showToast("Saved: ${if (hasLegacyPerm) "Pictures/FloatInkPro/$fileName" else file.name}")
                }
            } catch (_: Throwable) {
                showToast("PNG save nahi ho paya — storage check karein")
            } finally {
                try {
                    if (!bitmap.isRecycled) bitmap.recycle()
                } catch (_: Throwable) {}
            }
        }
    }

    override fun onDestroy() {
        isRunning = false
        serviceDestroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        cleanupCaptureResources()
        try { cachedProjection?.stop() } catch (_: Throwable) {}
        cachedProjection = null
        destroyGoogleTab()

        if (::wm.isInitialized) {
            if (isUiBubbleAdded) {
                try { wm.removeView(uiBubble) } catch (_: Throwable) {}
                isUiBubbleAdded = false
            }
            if (isAddedExpanded) {
                try { wm.removeView(expandedRoot) } catch (_: Throwable) {}
                isAddedExpanded = false
            }
            if (isAddedMini) {
                try { wm.removeView(miniContainer) } catch (_: Throwable) {}
                isAddedMini = false
            }
        }
        if (::inkView.isInitialized) {
            inkView.release()
        }
        ioExecutor.shutdown()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {}
        super.onDestroy()
    }
}
