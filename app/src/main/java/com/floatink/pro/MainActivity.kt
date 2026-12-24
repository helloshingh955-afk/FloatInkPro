package com.floatink.pro

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private data class SavedCrop(
        val name: String,
        val uri: Uri,
        val legacyFile: File? = null
    )

    // Dark-Navy Control Room Palette
    private val bgDark = Color.parseColor("#0B1220")
    private val cardBg = Color.parseColor("#131D31")
    private val cardBorder = Color.parseColor("#233454")
    private val accentBlue = Color.parseColor("#0B4FD6")
    private val accentCyan = Color.parseColor("#38BDF8")
    private val textPrimary = Color.parseColor("#F1F5F9")
    private val textMuted = Color.parseColor("#94A3B8")
    private val chipDark = Color.parseColor("#1E293B")
    private val greenOk = Color.parseColor("#10B981")
    private val redDanger = Color.parseColor("#EF4444")

    private lateinit var prefs: SharedPreferences
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private lateinit var rootFrame: FrameLayout
    private lateinit var lblStatus: TextView
    private lateinit var btnStartStop: TextView
    private lateinit var permCard: LinearLayout
    private lateinit var permStatusText: TextView
    private lateinit var btnGrantOverlay: TextView
    private lateinit var btnGrantOther: TextView

    private val penColors = IntArray(3)
    private lateinit var colorDots: Array<View>
    private lateinit var pickerCard: LinearLayout
    private lateinit var pickerPreview: View
    private lateinit var lblPickerTitle: TextView
    private lateinit var lblPickerHex: TextView
    private lateinit var seekH: SeekBar
    private lateinit var seekS: SeekBar
    private lateinit var seekV: SeekBar
    private var editingSlot = 0
    private val hsvScratch = FloatArray(3)

    private lateinit var lblDefWidth: TextView
    private lateinit var seekDefWidth: SeekBar
    private lateinit var lblDefWet: TextView
    private lateinit var seekDefWet: SeekBar
    private lateinit var lblDefEraser: TextView
    private lateinit var seekDefEraser: SeekBar
    private lateinit var lblDefOpacity: TextView
    private lateinit var seekDefOpacity: SeekBar
    private lateinit var lblDefPages: TextView
    private lateinit var presetBtns: Map<String, TextView>

    private lateinit var galleryGrid: GridLayout
    private lateinit var lblGalleryEmpty: TextView
    private lateinit var crashLogBox: LinearLayout
    private lateinit var lblCrashText: TextView

    private var previewOverlay: FrameLayout? = null
    private var activePreviewBmp: Bitmap? = null

    private val presetSwatches = intArrayOf(
        Color.parseColor("#0F172A"), Color.parseColor("#1E3A8A"), Color.parseColor("#0B4FD6"),
        Color.parseColor("#0284C7"), Color.parseColor("#0F766E"), Color.parseColor("#15803D"),
        Color.parseColor("#D62828"), Color.parseColor("#BE123C"), Color.parseColor("#7E22CE"),
        Color.parseColor("#EA580C"), Color.parseColor("#B45309"), Color.parseColor("#475569")
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.statusBarColor = bgDark
            window.navigationBarColor = bgDark
        } catch (_: Throwable) {}

        prefs = getSharedPreferences("floatink_prefs", MODE_PRIVATE)
        loadColors()

        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(bgDark)
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(14f), dp(14f), dp(28f))
        }

        content.addView(buildHeaderCard())
        content.addView(buildPermissionsCard())
        content.addView(buildDefaultsCard())
        content.addView(buildActionsCard())
        content.addView(buildGalleryCard())

        scroll.addView(content)
        rootFrame.addView(
            scroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(rootFrame)
    }

    override fun onResume() {
        super.onResume()
        refreshRuntimeStatus()
        refreshPermissionCard()
        syncDefaultsUi()
        loadGalleryThumbnails()
        refreshCrashLogIndicator()
    }

    override fun onDestroy() {
        closePreviewOverlay()
        ioExecutor.shutdown()
        super.onDestroy()
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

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

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(cardBg, 16f, cardBorder, 1f)
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12f) }
        }
    }

    private fun makeSectionTitle(title: String): TextView {
        return TextView(this).apply {
            text = title
            setTextColor(accentCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8f) }
        }
    }

    private fun makeButton(label: String, bg: Int, fg: Int = textPrimary, textSp: Float = 12.5f): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedBg(bg, 11f)
            setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
        }
    }

    private fun tintSeekBar(sb: SeekBar, color: Int) {
        val csl = ColorStateList.valueOf(color)
        sb.progressTintList = csl
        sb.thumbTintList = csl
    }

    private fun loadColors() {
        penColors[0] = prefs.getInt("pen_color_0", Color.parseColor("#0F172A"))
        penColors[1] = prefs.getInt("pen_color_1", Color.parseColor("#0B4FD6"))
        penColors[2] = prefs.getInt("pen_color_2", Color.parseColor("#D62828"))
    }

    private fun sendServiceCommand(action: String?, extraPreset: String? = null) {
        val intent = Intent(this, FloatingInkService::class.java).apply {
            if (action != null) this.action = action
            if (extraPreset != null) putExtra(FloatingInkService.EXTRA_PRESET, extraPreset)
        }
        try {
            if (action == FloatingInkService.ACTION_STOP) {
                stopService(intent)
            } else if (action == null || action == FloatingInkService.ACTION_OPEN_GOOGLE || action == FloatingInkService.ACTION_OPEN_NOTES) {
                startForegroundService(intent)
            } else if (FloatingInkService.isRunning) {
                startService(intent)
            }
        } catch (_: Throwable) {
            try { startService(intent) } catch (_: Throwable) {}
        }
    }

    private fun progressToWidth(p: Int): Float = ((p + 3) * 0.5f).coerceIn(1.5f, 40f)
    private fun widthToProgress(w: Float): Int = ((w * 2f).roundToInt() - 3).coerceIn(0, 77)

    // =========================================================================
    // 1. HEADER & LAUNCHER CARD
    // =========================================================================

    private fun buildHeaderCard(): LinearLayout {
        val card = makeCard()
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12f) }
        }

        val icon = ImageView(this).apply {
            try { setImageResource(R.mipmap.ic_launcher) } catch (_: Throwable) {}
            layoutParams = LinearLayout.LayoutParams(dp(48f), dp(48f)).apply { marginEnd = dp(12f) }
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(this).apply {
            text = "FloatInk Pro"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val subtitle = TextView(this).apply {
            text = "v2.0 Control Room · C++17 A4 Ink Engine"
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        titleCol.addView(title)
        titleCol.addView(subtitle)

        lblStatus = TextView(this).apply {
            text = "● STOPPED"
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(chipDark, 12f)
            setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
        }

        topRow.addView(icon)
        topRow.addView(titleCol)
        topRow.addView(lblStatus)
        card.addView(topRow)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnStartStop = makeButton("X: Ink", accentBlue).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42f), 1.4f).apply { marginEnd = dp(8f) }
            setOnClickListener {
                if (FloatingInkService.isRunning) {
                    sendServiceCommand(FloatingInkService.ACTION_STOP)
                    mainHandler.postDelayed({ refreshRuntimeStatus() }, 250L)
                } else {
                    launchFloatingWithChecks(openGoogle = false)
                }
            }
        }
        val btnGoogle = makeButton("Y: Google", chipDark, accentCyan).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42f), 1f)
            setOnClickListener { launchFloatingWithChecks(openGoogle = true) }
        }
        btnRow.addView(btnStartStop)
        btnRow.addView(btnGoogle)
        card.addView(btnRow)
        return card
    }

    private fun launchFloatingWithChecks(openGoogle: Boolean) {
        if (!InkNative.isLoaded) {
            Toast.makeText(this, "C++ engine load fail hua — APK check karein", Toast.LENGTH_LONG).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Pehle Display over other apps ON karein", Toast.LENGTH_LONG).show()
            openOverlaySettings()
            return
        }
        sendServiceCommand(if (openGoogle) FloatingInkService.ACTION_OPEN_GOOGLE else null)
        mainHandler.postDelayed({ refreshRuntimeStatus() }, 300L)
        if (!openGoogle) {
            moveTaskToBack(true)
        }
    }

    private fun refreshRuntimeStatus() {
        val active = FloatingInkService.isRunning
        lblStatus.text = if (active) "● ACTIVE" else "● STOPPED"
        lblStatus.setTextColor(if (active) greenOk else textMuted)
        btnStartStop.text = if (active) "Stop Ink" else "X: Ink"
        btnStartStop.background = roundedBg(if (active) redDanger else accentBlue, 11f)
    }

    // =========================================================================
    // 2. PERMISSIONS CARD
    // =========================================================================

    private fun buildPermissionsCard(): LinearLayout {
        permCard = makeCard()
        permCard.addView(makeSectionTitle("PERMISSIONS"))

        permStatusText = TextView(this).apply {
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8f) }
        }
        permCard.addView(permStatusText)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnGrantOverlay = makeButton("Overlay ON", accentBlue, textPrimary, 11.5f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36f), 1f).apply { marginEnd = dp(8f) }
            setOnClickListener { openOverlaySettings() }
        }
        btnGrantOther = makeButton("Allow Media/Notif", chipDark, accentCyan, 11.5f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36f), 1f)
            setOnClickListener { requestMissingRuntimePerms() }
        }
        row.addView(btnGrantOverlay)
        row.addView(btnGrantOther)
        permCard.addView(row)
        return permCard
    }

    private fun missingRuntimePerms(): List<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.READ_MEDIA_IMAGES)
        } else if (Build.VERSION.SDK_INT in 29..32 &&
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        } else if (Build.VERSION.SDK_INT <= 28 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list
    }

    private fun refreshPermissionCard() {
        val overlayOk = Settings.canDrawOverlays(this)
        val missing = missingRuntimePerms()
        if (overlayOk && missing.isEmpty()) {
            permCard.visibility = View.GONE
            return
        }
        permCard.visibility = View.VISIBLE
        val lines = mutableListOf<String>()
        lines.add("Overlay: ${if (overlayOk) "OK ✓" else "Missing ✕"}")
        lines.add("Notifications & Gallery: ${if (missing.isEmpty()) "OK ✓" else "${missing.size} pending"}")
        permStatusText.text = lines.joinToString("  ·  ")
        btnGrantOverlay.visibility = if (overlayOk) View.GONE else View.VISIBLE
        btnGrantOther.visibility = if (missing.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun openOverlaySettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            } catch (_: Throwable) {
                Toast.makeText(this, "Settings se Display over other apps ON karein", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun requestMissingRuntimePerms() {
        val missing = missingRuntimePerms()
        if (missing.isNotEmpty()) {
            try { requestPermissions(missing.toTypedArray(), 21) } catch (_: Throwable) {}
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshPermissionCard()
        loadGalleryThumbnails()
    }

    // =========================================================================
    // 3. DEFAULTS & LIVE SYNC CARD
    // =========================================================================

    private fun buildDefaultsCard(): LinearLayout {
        val card = makeCard()
        card.addView(makeSectionTitle("PEN, SHEET & WINDOW DEFAULTS"))

        // 3 Color Slots Row
        val colorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10f) }
        }
        val colorLbl = TextView(this).apply {
            text = "3 Pen Colors (tap to edit)"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        colorRow.addView(colorLbl)

        colorDots = Array(3) { i ->
            View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(30f), dp(30f)).apply { marginStart = dp(10f) }
                setOnClickListener { openInlinePicker(i) }
            }
        }
        colorDots.forEach { colorRow.addView(it) }
        card.addView(colorRow)

        // Inline color picker panel (collapsed until a dot is tapped)
        pickerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundedBg(Color.parseColor("#0D1526"), 12f, cardBorder, 1f)
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10f) }
        }
        val pHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        pickerPreview = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(22f), dp(22f)).apply { marginEnd = dp(8f) }
        }
        lblPickerTitle = TextView(this).apply {
            text = "Pen 1"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8f)
            }
        }
        lblPickerHex = TextView(this).apply {
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnPDone = makeButton("Done", accentBlue, textPrimary, 11f).apply {
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            setOnClickListener { pickerCard.visibility = View.GONE }
        }
        pHead.addView(pickerPreview); pHead.addView(lblPickerTitle); pHead.addView(lblPickerHex); pHead.addView(btnPDone)
        pickerCard.addView(pHead)

        for (rIdx in 0..1) {
            val sRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6f) }
            }
            for (cIdx in 0..5) {
                val sw = presetSwatches[rIdx * 6 + cIdx]
                val dot = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(sw)
                        setStroke(max(1, dp(1f)), Color.parseColor("#64748B"))
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply {
                        marginStart = dp(4f); marginEnd = dp(4f)
                    }
                    setOnClickListener {
                        penColors[editingSlot] = sw
                        saveAndSyncColor(editingSlot, sw)
                        syncInlinePickerUi()
                    }
                }
                sRow.addView(dot)
            }
            pickerCard.addView(sRow)
        }

        val hueColors = intArrayOf(Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA, Color.RED)
        seekH = SeekBar(this).apply {
            max = 360
            progressDrawable = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, hueColors).apply {
                cornerRadius = dp(6f).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(28f))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) applyInlinePickerHsv()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        seekS = SeekBar(this).apply {
            max = 100
            tintSeekBar(this, accentCyan)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(26f))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) applyInlinePickerHsv()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        seekV = SeekBar(this).apply {
            max = 100
            tintSeekBar(this, accentCyan)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(26f))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) applyInlinePickerHsv()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        pickerCard.addView(makeMiniLabel("Shade"))
        pickerCard.addView(seekH)
        pickerCard.addView(makeMiniLabel("Depth (Saturation)"))
        pickerCard.addView(seekS)
        pickerCard.addView(makeMiniLabel("Brightness"))
        pickerCard.addView(seekV)
        card.addView(pickerCard)

        // Pen Motai Slider
        lblDefWidth = makeSliderLabel()
        seekDefWidth = SeekBar(this).apply {
            max = 77
            tintSeekBar(this, accentCyan)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = progressToWidth(p)
                    lblDefWidth.text = String.format(Locale.US, "Pen Motai (zoom ratio fixed): %.1f", v)
                    prefs.edit().putFloat("pen_width_world", v).apply()
                    sendServiceCommand(FloatingInkService.ACTION_APPLY_PREFS)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        card.addView(lblDefWidth)
        card.addView(seekDefWidth)

        // Wetness Slider
        lblDefWet = makeSliderLabel()
        seekDefWet = SeekBar(this).apply {
            max = 100
            tintSeekBar(this, accentCyan)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    lblDefWet.text = "Ink Wetness: $p%"
                    prefs.edit().putFloat("pen_wetness", p / 100f).apply()
                    sendServiceCommand(FloatingInkService.ACTION_APPLY_PREFS)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        card.addView(lblDefWet)
        card.addView(seekDefWet)

        // Area Eraser Size Slider
        lblDefEraser = makeSliderLabel()
        seekDefEraser = SeekBar(this).apply {
            max = 108
            tintSeekBar(this, accentCyan)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = (p + 12).toFloat()
                    lblDefEraser.text = "Area Eraser Size: ${v.roundToInt()}"
                    prefs.edit().putFloat("eraser_width_world", v).apply()
                    sendServiceCommand(FloatingInkService.ACTION_APPLY_PREFS)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        card.addView(lblDefEraser)
        card.addView(seekDefEraser)

        // Default Sheet Opacity Slider
        lblDefOpacity = makeSliderLabel()
        seekDefOpacity = SeekBar(this).apply {
            max = 100
            tintSeekBar(this, accentCyan)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    lblDefOpacity.text = "Default Sheet Opacity: $p%"
                    prefs.edit().putFloat("sheet_opacity", p / 100f).apply()
                    sendServiceCommand(FloatingInkService.ACTION_APPLY_PREFS)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        card.addView(lblDefOpacity)
        card.addView(seekDefOpacity)

        // Default A4 Page Count Stepper
        val pageRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8f); bottomMargin = dp(8f) }
        }
        val pageTitle = TextView(this).apply {
            text = "Default A4 Pages (on start / reset)"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnMinus = makeButton("−", chipDark, textPrimary, 14f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(32f))
            setPadding(0, 0, 0, 0)
            setOnClickListener { changeDefaultPages(-1) }
        }
        lblDefPages = TextView(this).apply {
            text = "1"
            setTextColor(accentCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(32f))
        }
        val btnPlus = makeButton("+", chipDark, textPrimary, 14f).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(32f))
            setPadding(0, 0, 0, 0)
            setOnClickListener { changeDefaultPages(1) }
        }
        pageRow.addView(pageTitle); pageRow.addView(btnMinus); pageRow.addView(lblDefPages); pageRow.addView(btnPlus)
        card.addView(pageRow)

        // Window Size Presets
        val presetLabel = makeMiniLabel("Window Size Preset")
        card.addView(presetLabel)
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4f) }
        }
        val map = LinkedHashMap<String, TextView>()
        val items = listOf("full" to "Full", "half" to "Half", "compact" to "Compact")
        for ((key, label) in items) {
            val b = makeButton(label, chipDark, textPrimary, 11.5f).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(34f), 1f).apply {
                    if (key != "compact") marginEnd = dp(6f)
                }
                setPadding(dp(4f), dp(6f), dp(4f), dp(6f))
                setOnClickListener {
                    prefs.edit().putString("window_preset", key).apply()
                    updatePresetChips(key)
                    if (FloatingInkService.isRunning) {
                        sendServiceCommand(FloatingInkService.ACTION_RESIZE_PRESET, extraPreset = key)
                    }
                }
            }
            map[key] = b
            presetRow.addView(b)
        }
        presetBtns = map
        card.addView(presetRow)

        return card
    }

    private fun makeSliderLabel(): TextView {
        return TextView(this).apply {
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6f) }
        }
    }

    private fun makeMiniLabel(txt: String): TextView {
        return TextView(this).apply {
            text = txt
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
    }

    private fun openInlinePicker(slot: Int) {
        editingSlot = slot
        pickerCard.visibility = View.VISIBLE
        syncInlinePickerUi()
    }

    private fun syncInlinePickerUi() {
        val c = penColors[editingSlot]
        Color.colorToHSV(c, hsvScratch)
        lblPickerTitle.text = "Pen ${editingSlot + 1}"
        seekH.progress = hsvScratch[0].toInt().coerceIn(0, 360)
        seekS.progress = (hsvScratch[1] * 100f).roundToInt().coerceIn(0, 100)
        seekV.progress = (hsvScratch[2] * 100f).roundToInt().coerceIn(0, 100)
        updateColorDotVisuals()
        pickerPreview.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(c)
            setStroke(max(1, dp(1.2f)), Color.parseColor("#64748B"))
        }
        lblPickerHex.text = String.format(Locale.US, "#%06X", 0xFFFFFF and c)
    }

    private fun applyInlinePickerHsv() {
        hsvScratch[0] = seekH.progress.toFloat().coerceIn(0f, 359.9f)
        hsvScratch[1] = (seekS.progress / 100f).coerceIn(0f, 1f)
        hsvScratch[2] = (seekV.progress / 100f).coerceIn(0f, 1f)
        val c = Color.HSVToColor(hsvScratch)
        penColors[editingSlot] = c
        saveAndSyncColor(editingSlot, c)
        pickerPreview.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(c)
            setStroke(max(1, dp(1.2f)), Color.parseColor("#64748B"))
        }
        lblPickerHex.text = String.format(Locale.US, "#%06X", 0xFFFFFF and c)
    }

    private fun saveAndSyncColor(slot: Int, color: Int) {
        prefs.edit().putInt("pen_color_$slot", color).apply()
        updateColorDotVisuals()
        sendServiceCommand(FloatingInkService.ACTION_APPLY_PREFS)
    }

    private fun updateColorDotVisuals() {
        for (i in 0..2) {
            colorDots[i].background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(penColors[i])
                setStroke(
                    dp(if (pickerCard.visibility == View.VISIBLE && editingSlot == i) 2.5f else 1.2f),
                    if (pickerCard.visibility == View.VISIBLE && editingSlot == i) accentCyan else Color.parseColor("#64748B")
                )
            }
        }
    }

    private fun changeDefaultPages(delta: Int) {
        val cur = 1
        val next = (cur + delta).coerceIn(1, 20)
        prefs.edit().putInt("default_pages", next).apply()
        lblDefPages.text = "$next"
    }

    private fun updatePresetChips(activeKey: String) {
        for ((k, tv) in presetBtns) {
            val active = k == activeKey
            tv.background = roundedBg(if (active) accentBlue else chipDark, 10f)
            tv.setTextColor(if (active) textPrimary else textMuted)
        }
    }

    private fun syncDefaultsUi() {
        loadColors()
        updateColorDotVisuals()

        val w = prefs.getFloat("pen_width_world", 5.0f).coerceIn(1.5f, 40f)
        seekDefWidth.progress = widthToProgress(w)
        lblDefWidth.text = String.format(Locale.US, "Pen Motai (zoom ratio fixed): %.1f", w)

        val wet = (prefs.getFloat("pen_wetness", 0.70f).coerceIn(0f, 1f) * 100f).roundToInt()
        seekDefWet.progress = wet
        lblDefWet.text = "Ink Wetness: $wet%"

        val er = prefs.getFloat("eraser_width_world", 40f).coerceIn(12f, 120f).roundToInt()
        seekDefEraser.progress = (er - 12).coerceIn(0, 108)
        lblDefEraser.text = "Area Eraser Size: $er"

        val op = (prefs.getFloat("sheet_opacity", 1.0f).coerceIn(0f, 1f) * 100f).roundToInt()
        seekDefOpacity.progress = op
        lblDefOpacity.text = "Default Sheet Opacity: $op%"

        val pages = 1.coerceIn(1, 20)
        lblDefPages.text = "$pages"

        updatePresetChips(prefs.getString("window_preset", "full") ?: "full")
    }

    // =========================================================================
    // 4. NOTEBOOK ACTIONS & CRASH LOG
    // =========================================================================

    private fun buildActionsCard(): LinearLayout {
        val card = makeCard()
        card.addView(makeSectionTitle("NOTEBOOK & DIAGNOSTICS"))

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnResetBoard = makeButton("Reset Board", chipDark, textPrimary, 11.5f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36f), 1f).apply { marginEnd = dp(6f) }
            setOnClickListener {
                if (FloatingInkService.isRunning) {
                    sendServiceCommand(FloatingInkService.ACTION_RESET_BOARD)
                } else {
                    Toast.makeText(this@MainActivity, "Overlay band hai — Start par fresh khulega", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val btnClearCache = makeButton("Clear Cache", chipDark, textMuted, 11.5f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36f), 1f).apply { marginEnd = dp(6f) }
            setOnClickListener {
                ioExecutor.execute {
                    try {
                        TempImageProvider.getSharedDir(this@MainActivity).listFiles()?.forEach {
                            try { it.delete() } catch (_: Throwable) {}
                        }
                    } catch (_: Throwable) {}
                    mainHandler.post {
                        Toast.makeText(this@MainActivity, "Temp image cache saaf ho gaya", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        val btnLog = makeButton("Crash Log", chipDark, accentCyan, 11.5f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36f), 1f)
            setOnClickListener { toggleCrashLogBox() }
        }
        row.addView(btnResetBoard); row.addView(btnClearCache); row.addView(btnLog)
        card.addView(row)

        crashLogBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundedBg(Color.parseColor("#0D1526"), 10f, cardBorder, 1f)
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8f) }
        }
        lblCrashText = TextView(this).apply {
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            maxLines = 14
        }
        val logBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6f) }
        }
        val btnCopyLog = makeButton("Copy", accentBlue, textPrimary, 11f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(32f), 1f).apply { marginEnd = dp(6f) }
            setPadding(0, dp(4f), 0, dp(4f))
            setOnClickListener {
                val txt = lblCrashText.text?.toString().orEmpty()
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("FloatInkCrash", txt))
                Toast.makeText(this@MainActivity, "Crash log copied", Toast.LENGTH_SHORT).show()
            }
        }
        val btnClrLog = makeButton("Clear Log", redDanger, textPrimary, 11f).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(32f), 1f)
            setPadding(0, dp(4f), 0, dp(4f))
            setOnClickListener {
                try { File(filesDir, "last_crash.txt").delete() } catch (_: Throwable) {}
                lblCrashText.text = "No crashes recorded."
                Toast.makeText(this@MainActivity, "Crash log cleared", Toast.LENGTH_SHORT).show()
            }
        }
        logBtns.addView(btnCopyLog); logBtns.addView(btnClrLog)
        crashLogBox.addView(lblCrashText)
        crashLogBox.addView(logBtns)
        card.addView(crashLogBox)
        return card
    }

    private fun refreshCrashLogIndicator() {
        val f = File(filesDir, "last_crash.txt")
        if (crashLogBox.visibility == View.VISIBLE) {
            lblCrashText.text = if (f.exists() && f.length() > 0L) {
                try { f.readText().take(2500) } catch (_: Throwable) { "Read error" }
            } else "No crashes recorded."
        }
    }

    private fun toggleCrashLogBox() {
        if (crashLogBox.visibility == View.VISIBLE) {
            crashLogBox.visibility = View.GONE
        } else {
            crashLogBox.visibility = View.VISIBLE
            refreshCrashLogIndicator()
        }
    }

    // =========================================================================
    // 5. SAVED CROPS GALLERY (Pictures/FloatInkPro)
    // =========================================================================

    private fun buildGalleryCard(): LinearLayout {
        val card = makeCard()
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8f) }
        }
        val title = TextView(this).apply {
            text = "SAVED CROPS (Pictures/FloatInkPro)"
            setTextColor(accentCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnRef = makeButton("Refresh", chipDark, textPrimary, 10.5f).apply {
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            setOnClickListener { loadGalleryThumbnails() }
        }
        head.addView(title); head.addView(btnRef)
        card.addView(head)

        lblGalleryEmpty = TextView(this).apply {
            text = "Abhi koi crop saved nahi hai — overlay me ⋯ → Crop PNG use karein."
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(8f), 0, dp(8f))
        }
        card.addView(lblGalleryEmpty)

        galleryGrid = GridLayout(this).apply {
            columnCount = 3
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        card.addView(galleryGrid)
        return card
    }

    private fun loadGalleryThumbnails() {
        val cellSize = ((resources.displayMetrics.widthPixels - dp(68f)) / 3).coerceIn(dp(72f), dp(140f))
        ioExecutor.execute {
            val items = querySavedCrops()
            val thumbs = items.map { it to decodeSampledBitmap(it, cellSize) }
            mainHandler.post {
                if (isFinishing || isDestroyed) {
                    thumbs.forEach { (_, bmp) -> try { bmp?.recycle() } catch (_: Throwable) {} }
                    return@post
                }
                galleryGrid.removeAllViews()
                if (thumbs.isEmpty()) {
                    lblGalleryEmpty.visibility = View.VISIBLE
                    return@post
                }
                lblGalleryEmpty.visibility = View.GONE
                for ((item, bmp) in thumbs) {
                    val img = ImageView(this).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = roundedBg(chipDark, 10f, cardBorder, 1f)
                        clipToOutline = true
                        if (bmp != null) setImageBitmap(bmp)
                        layoutParams = GridLayout.LayoutParams().apply {
                            width = cellSize
                            height = cellSize
                            setMargins(dp(3f), dp(3f), dp(3f), dp(3f))
                        }
                        setOnClickListener { openPreviewOverlay(item) }
                    }
                    galleryGrid.addView(img)
                }
            }
        }
    }

    private fun querySavedCrops(): List<SavedCrop> {
        val out = mutableListOf<SavedCrop>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val proj = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME)
            val sel = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("%FloatInkPro%")
            val sort = "${MediaStore.Images.Media.DATE_ADDED} DESC"
            try {
                contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    proj, sel, args, sort
                )?.use { cur ->
                    val idCol = cur.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    val nameCol = cur.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                    while (cur.moveToNext() && out.size < 24) {
                        val id = cur.getLong(idCol)
                        val name = cur.getString(nameCol) ?: "FloatInk.png"
                        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                        out.add(SavedCrop(name, uri, null))
                    }
                }
            } catch (_: Throwable) {}
        } else {
            try {
                val dirs = listOfNotNull(
                    File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "FloatInkPro"),
                    getExternalFilesDir(Environment.DIRECTORY_PICTURES)?.let { File(it, "FloatInkPro") }
                )
                val files = dirs.flatMap { d ->
                    d.listFiles()?.filter { it.isFile && it.name.endsWith(".png", ignoreCase = true) }.orEmpty()
                }.sortedByDescending { it.lastModified() }.take(24)
                for (f in files) {
                    out.add(SavedCrop(f.name, Uri.fromFile(f), f))
                }
            } catch (_: Throwable) {}
        }
        return out
    }

    private fun decodeSampledBitmap(item: SavedCrop, maxPx: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (item.legacyFile != null) {
                BitmapFactory.decodeFile(item.legacyFile.absolutePath, bounds)
            } else {
                contentResolver.openInputStream(item.uri)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
            }
            var sample = 1
            val maxDim = max(bounds.outWidth, bounds.outHeight)
            while (maxDim / sample > maxPx * 2 && sample < 32) sample *= 2

            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            if (item.legacyFile != null) {
                BitmapFactory.decodeFile(item.legacyFile.absolutePath, opts)
            } else {
                contentResolver.openInputStream(item.uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun openPreviewOverlay(item: SavedCrop) {
        closePreviewOverlay()
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(238, 6, 10, 20))
            isClickable = true
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(22f), dp(14f), dp(22f))
        }
        val nameTv = TextView(this).apply {
            text = item.name
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10f) }
        }
        val previewImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12f) }
        }
        val btnShare = makeButton("Share", accentBlue, textPrimary).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40f), 1f).apply { marginEnd = dp(6f) }
            setOnClickListener { shareSavedCrop(item) }
        }
        val btnDel = makeButton("Delete", redDanger, textPrimary).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40f), 1f).apply { marginEnd = dp(6f) }
            setOnClickListener {
                deleteSavedCrop(item)
                closePreviewOverlay()
            }
        }
        val btnClose = makeButton("Close", chipDark, textPrimary).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40f), 1f)
            setOnClickListener { closePreviewOverlay() }
        }
        btnRow.addView(btnShare); btnRow.addView(btnDel); btnRow.addView(btnClose)
        box.addView(nameTv); box.addView(previewImg); box.addView(btnRow)
        overlay.addView(
            box,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        rootFrame.addView(overlay)
        previewOverlay = overlay

        ioExecutor.execute {
            val bmp = decodeSampledBitmap(item, 900)
            mainHandler.post {
                if (previewOverlay === overlay && !isFinishing && !isDestroyed) {
                    activePreviewBmp = bmp
                    if (bmp != null) previewImg.setImageBitmap(bmp)
                } else {
                    try { bmp?.recycle() } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun closePreviewOverlay() {
        val ov = previewOverlay
        previewOverlay = null
        if (ov != null) {
            try { rootFrame.removeView(ov) } catch (_: Throwable) {}
        }
        val bmp = activePreviewBmp
        activePreviewBmp = null
        try { if (bmp != null && !bmp.isRecycled) bmp.recycle() } catch (_: Throwable) {}
    }

    private fun shareSavedCrop(item: SavedCrop) {
        ioExecutor.execute {
            val shareUri: Uri? = if (item.legacyFile != null) {
                TempImageProvider.copyUriToTempFile(this, Uri.fromFile(item.legacyFile), "share")
            } else {
                item.uri
            }
            mainHandler.post {
                if (shareUri == null) {
                    Toast.makeText(this, "Share URI tayyar nahi hui", Toast.LENGTH_SHORT).show()
                    return@post
                }
                try {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, shareUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "Share PNG"))
                } catch (_: Throwable) {
                    Toast.makeText(this, "Share nahi ho paya", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun deleteSavedCrop(item: SavedCrop) {
        ioExecutor.execute {
            val deleted = try {
                if (item.legacyFile != null) {
                    item.legacyFile.delete()
                } else {
                    contentResolver.delete(item.uri, null, null) > 0
                }
            } catch (_: Throwable) {
                false
            }
            mainHandler.post {
                if (deleted) {
                    Toast.makeText(this, "Deleted: ${item.name}", Toast.LENGTH_SHORT).show()
                    loadGalleryThumbnails()
                } else {
                    Toast.makeText(this, "Delete nahi hua — Gallery app se hatayein", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showNotesFolderDialog() {
        val active = FloatingNotesStore.getActiveNotes(this)
        val bin = FloatingNotesStore.getBinNotes(this)
        val lines = mutableListOf<String>()
        val actions = mutableListOf<Pair<Boolean, SavedNoteFile>>()
        active.forEach { n ->
            val preview = n.content.replace("\n", " ").take(45)
            lines.add("📝 $preview")
            actions.add(false to n)
        }
        bin.forEach { n ->
            val preview = n.content.replace("\n", " ").take(40)
            lines.add("🗑️ [Bin] $preview")
            actions.add(true to n)
        }
        if (lines.isEmpty()) {
            android.app.AlertDialog.Builder(this)
                .setTitle("ABC — Notes Folder")
                .setMessage("SavedNotes folder abhi khali hai. Floating Notes mein likhte hi auto-save hoga.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("ABC — Notes Folder (${active.size} saved, ${bin.size} bin)")
            .setItems(lines.toTypedArray()) { _, idx ->
                val (inBin, note) = actions[idx]
                if (!inBin) {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Saved Note")
                        .setMessage(note.content)
                        .setPositiveButton("Copy") { _, _ ->
                            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("FloatInk Note", note.content))
                        }
                        .setNegativeButton("Move to Bin") { _, _ ->
                            FloatingNotesStore.moveToBin(this, note.id)
                            showNotesFolderDialog()
                        }
                        .setNeutralButton("Close", null)
                        .show()
                } else {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Bin Note")
                        .setMessage(note.content)
                        .setPositiveButton("Restore") { _, _ ->
                            FloatingNotesStore.restoreFromBin(this, note.id)
                            showNotesFolderDialog()
                        }
                        .setNegativeButton("Delete Forever") { _, _ ->
                            FloatingNotesStore.deletePermanently(this, note.id)
                            showNotesFolderDialog()
                        }
                        .setNeutralButton("Close", null)
                        .show()
                }
            }
            .setPositiveButton("Close", null)
            .show()
    }

}
