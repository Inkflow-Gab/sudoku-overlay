package com.inkflow.sudokuoverlay

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Floating scanner controller.
 *
 * The bubble and the menu live in separate overlay windows. Opening the menu
 * never shifts or re-clamps the bubble (which used to make it jump across the
 * screen), and the menu is measured before placement and kept inside the safe
 * display insets on both sides of the bubble with a compact, fixed-line layout.
 */
class SolverService : Service() {

    companion object {
        const val ACTION_START = "com.inkflow.sudokuoverlay.action.START"
        const val ACTION_STOP = "com.inkflow.sudokuoverlay.action.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        @Volatile
        var isRunning: Boolean = false
            private set

        private const val CHANNEL_ID = "sudoku_overlay"
        private const val NOTIFICATION_ID = 41
        private const val PAD_PREFS = "sudoku_overlay_pad"
        private const val UI_PREFS = "sudoku_overlay_ui"

        private val PRIMARY = 0xFF34D399.toInt()
        private val ON_PRIMARY = 0xFF06281C.toInt()
        private val PRIMARY_CONTAINER = 0xFF123B2E.toInt()
        private val SECONDARY_CONTAINER = 0xFF1B3044.toInt()
        private val ON_SECONDARY_CONTAINER = 0xFFC2E7FF.toInt()
        private val ERROR_CONTAINER = 0xFF3B1A24.toInt()
        private val ON_ERROR_CONTAINER = 0xFFFFB4B4.toInt()
        private val SURFACE = 0xF5101827.toInt()
        private val SURFACE_BRIGHT = 0xF51D2A3E.toInt()
        private val OUTLINE = 0xFF3B4A63.toInt()
        private val GREEN_BRIGHT = 0xFF00E676.toInt()
        private val CYAN = 0xFF5DDCFF.toInt()
        private val RED = 0xFFFF8A8A.toInt()
        private val TEXT = 0xFFE8EFF8.toInt()
        private val MUTED = 0xFFA8B8CE.toInt()

        private const val TAG = "SudokuOverlay"
        private const val BUBBLE_DP = 56f
        private const val PANEL_WIDTH_DP = 206f
        private const val EDGE_MARGIN_DP = 8f
        private const val PANEL_GAP_DP = 8f

        private val WINDOW_FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        private val GRID_FLAGS = WINDOW_FLAGS or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureMutex = Mutex()

    private lateinit var windowManager: WindowManager
    private var bubbleView: BubbleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panelWindow: FrameLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var panelCard: LinearLayout? = null
    private var gridView: GridOverlayView? = null
    private var gridParams: WindowManager.LayoutParams? = null

    private var statusDot: View? = null
    private var statusLabel: TextView? = null
    private var progressBar: ProgressBar? = null
    private var scanRow: LinearLayout? = null
    private var scanLabel: TextView? = null
    private var fillRow: LinearLayout? = null
    private var fillLabel: TextView? = null
    private var fillIcon: ImageView? = null
    private var padChipLabel: TextView? = null

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var gridReader: GridReader? = null

    private var screenW = 0
    private var screenH = 0
    private val safeFrame = Rect()
    private var boxRect = RectF()
    private var puzzle: IntArray? = null
    private var solution: IntArray? = null
    private var solutionRect: RectF? = null

    private var panelOpen = false
    private var panelMeasuredWidth = 0
    private var lastError = false
    private var answerCount = 0
    private var scanning = false
    private var autoFilling = false
    private var calibrating = false
    private var calibrationDigit = 0
    private var padPoints: MutableMap<Int, PointF> = mutableMapOf()
    private var padManual = false
    private val pendingPad = mutableMapOf<Int, PointF>()
    private var scanJob: Job? = null
    private var fillJob: Job? = null
    private var pendingFill = false
    private var snapAnimator: ValueAnimator? = null

    private val panelLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        if (panelOpen) placePanel()
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        gridReader = GridReader(this)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                ensureForeground()
                if (!Settings.canDrawOverlays(this)) {
                    toast("Overlay permission is missing")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (projection == null) {
                    val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    @Suppress("DEPRECATION")
                    val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                    if (data == null) {
                        toast("Screen capture permission is missing")
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    try {
                        startProjection(resultCode, data)
                    } catch (t: Throwable) {
                        toast("Could not start screen capture: ${t.message}")
                        stopSelf()
                        return START_NOT_STICKY
                    }
                }
                updateDisplayBounds()
                showOverlays()
                loadPad()
                scope.launch(Dispatchers.Default) { DigitTemplates.get() }
                setStatus("Ready · tap Scan", MUTED)
                refreshUi()
                return START_NOT_STICKY
            }

            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.post { handleDisplayChange() }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Floating overlay",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the Sudoku scanner available over other apps"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun ensureForeground() {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SolverService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_sudoku)
            .setContentTitle("Sudoku Overlay")
            .setContentText("Tap the bubble to scan your Sudoku board")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_action_close),
                    "Stop",
                    stopIntent
                ).build()
            )
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /** Recomputes full capture size and safe (system-bar / cutout aware) UI bounds. */
    private fun updateDisplayBounds(): Boolean {
        val oldW = screenW
        val oldH = screenH
        val oldSafe = Rect(safeFrame)
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = windowManager.currentWindowMetrics
            val bounds = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            screenW = bounds.width()
            screenH = bounds.height()
            safeFrame.set(
                max(0, bounds.left + insets.left),
                max(0, bounds.top + insets.top),
                min(screenW, bounds.right - insets.right),
                min(screenH, bounds.bottom - insets.bottom)
            )
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            screenW = metrics.widthPixels
            screenH = metrics.heightPixels
            val statusBar = systemDimen("status_bar_height")
            val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            val navBar = systemDimen("navigation_bar_height")
            safeFrame.set(0, statusBar, screenW, if (portrait) screenH - navBar else screenH)
        }
        if (safeFrame.width() < dp(120f) || safeFrame.height() < dp(160f)) {
            safeFrame.set(0, 0, screenW, screenH)
        }
        return oldW != screenW || oldH != screenH || oldSafe != safeFrame
    }

    private fun systemDimen(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        updateDisplayBounds()
        val manager = getSystemService(MediaProjectionManager::class.java)
        val mediaProjection = manager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("screen capture was not granted")
        mediaProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopSelf() }
            }
        }, mainHandler)
        projection = mediaProjection
        createCaptureTarget(mediaProjection, reuseDisplay = false)
    }

    private fun createCaptureTarget(mediaProjection: MediaProjection, reuseDisplay: Boolean) {
        val w = screenW.coerceAtLeast(2)
        val h = screenH.coerceAtLeast(2)
        val dpi = resources.displayMetrics.densityDpi
        val oldReader = imageReader
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        val display = virtualDisplay
        if (reuseDisplay && display != null) {
            try {
                display.resize(w, h, dpi)
                display.setSurface(reader.surface)
                oldReader?.close()
                return
            } catch (t: Throwable) {
                Log.w(TAG, "VirtualDisplay resize failed; recreating", t)
                runCatching { display.release() }
                virtualDisplay = null
            }
        }
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "SudokuOverlayCapture",
            w,
            h,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        )
        oldReader?.close()
    }

    private fun handleDisplayChange() {
        val oldW = screenW
        val oldH = screenH
        val changed = updateDisplayBounds()
        if (!changed) {
            val v = bubbleView
            val p = bubbleParams
            if (v != null && p != null) {
                clampBubbleParams(p, v)
                runCatching { windowManager.updateViewLayout(v, p) }
            }
            if (panelOpen) placePanel()
            return
        }
        val mp = projection
        if (mp != null && screenW > 0 && screenH > 0) {
            val targetW = screenW
            val targetH = screenH
            scope.launch(Dispatchers.IO) {
                captureMutex.withLock {
                    if (projection !== mp || screenW != targetW || screenH != targetH) {
                        return@withLock
                    }
                    runCatching { createCaptureTarget(mp, reuseDisplay = true) }
                }
            }
        }
        boxRect = RectF(0f, 0f, screenW.toFloat(), screenH.toFloat())
        gridView?.contentWidth = screenW
        gridView?.contentHeight = screenH
        if (solution != null) {
            clearAnswers()
            setStatus("Screen changed · tap Scan", CYAN)
        }
        closePanel()
        val bubble = bubbleView
        val params = bubbleParams
        if (bubble != null && params != null) {
            val size = params.width.takeIf { it > 0 } ?: dp(BUBBLE_DP)
            val sizeH = params.height.takeIf { it > 0 } ?: dp(BUBBLE_DP)
            val point = if (oldW > 0 && oldH > 0 && (oldW != screenW || oldH != screenH)) {
                OverlayGeometry.rescaleBubble(
                    safeBounds(), params.x, params.y, oldW, oldH,
                    size, sizeH, dp(EDGE_MARGIN_DP)
                )
            } else {
                OverlayGeometry.clampBubble(
                    safeBounds(), params.x, params.y, size, sizeH, dp(EDGE_MARGIN_DP)
                )
            }
            params.x = point.x
            params.y = point.y
            runCatching { windowManager.updateViewLayout(bubble, params) }
            saveBubblePosition()
        }
    }

    private fun showOverlays() {
        if (bubbleView != null || gridView != null) return
        boxRect = RectF(0f, 0f, screenW.toFloat(), screenH.toFloat())
        val bubbleSize = dp(BUBBLE_DP)
        val margin = dp(EDGE_MARGIN_DP)

        // 1) Full-screen answer layer (bottom).
        val grid = GridOverlayView(this).apply {
            contentWidth = screenW
            contentHeight = screenH
            onPadTapped = { digit, x, y -> handlePadTap(digit, x, y) }
        }
        gridView = grid
        val gParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            GRID_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        gridParams = gParams
        windowManager.addView(grid, gParams)

        // 2) Bubble window (independent of the menu so menu toggles never move it).
        val bubble = BubbleView(this).apply {
            contentDescription = "Sudoku overlay menu"
            setOnTouchListener(makeBubbleDragListener())
        }
        bubbleView = bubble
        val bParams = WindowManager.LayoutParams(
            bubbleSize,
            bubbleSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WINDOW_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        restoreBubblePosition(bParams, bubbleSize, margin)
        bubbleParams = bParams
        windowManager.addView(bubble, bParams)

        // 3) Menu window (topmost, attached once, explicitly sized before placement).
        val menu = buildPanelWindow()
        val pParams = WindowManager.LayoutParams(
            computePanelWidth(bubbleSize, margin),
            dp(240f),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WINDOW_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = safeFrame.left + margin
            y = safeFrame.top + margin
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        panelParams = pParams
        menu.visibility = View.GONE
        menu.viewTreeObserver.addOnGlobalLayoutListener(panelLayoutListener)
        windowManager.addView(menu, pParams)
    }

    private fun safeBounds(): OverlayGeometry.Bounds = OverlayGeometry.Bounds(
        safeFrame.left, safeFrame.top, safeFrame.right, safeFrame.bottom
    )

    private fun restoreBubblePosition(params: WindowManager.LayoutParams, size: Int, margin: Int) {
        val prefs = getSharedPreferences(UI_PREFS, MODE_PRIVATE)
        val safe = safeBounds()
        val savedW = prefs.getInt("screen_w", 0)
        val savedH = prefs.getInt("screen_h", 0)
        val point = when {
            savedW == screenW && savedH == screenH && prefs.contains("bx") ->
                OverlayGeometry.clampBubble(
                    safe,
                    prefs.getInt("bx", safe.right),
                    prefs.getInt("by", safe.top + dp(104f)),
                    size,
                    size,
                    margin
                )
            prefs.contains("bx") -> OverlayGeometry.rescaleBubble(
                safe,
                prefs.getInt("bx", savedW),
                prefs.getInt("by", savedH / 3),
                savedW,
                savedH,
                size,
                size,
                margin
            )
            else -> OverlayGeometry.clampBubble(
                safe,
                safe.right,
                safe.top + dp(112f),
                size,
                size,
                margin
            )
        }
        params.x = point.x
        params.y = point.y
    }

    private fun saveBubblePosition() {
        val p = bubbleParams ?: return
        getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
            .putInt("screen_w", screenW)
            .putInt("screen_h", screenH)
            .putInt("bx", p.x)
            .putInt("by", p.y)
            .apply()
    }

    private fun computePanelWidth(bubbleSize: Int, margin: Int): Int =
        OverlayGeometry.panelWidth(
            safe = safeBounds(),
            desiredWidth = dp(PANEL_WIDTH_DP),
            minWidth = dp(158f),
            bubbleWidth = bubbleSize,
            margin = margin,
            gap = dp(PANEL_GAP_DP)
        )

    private fun buildPanelWindow(): FrameLayout {
        val host = FrameLayout(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(SURFACE_BRIGHT, SURFACE)
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22f).toFloat()
                setStroke(dp(1f), OUTLINE)
            }
            setPadding(dp(12f), dp(11f), dp(12f), dp(11f))
            clipToOutline = true
        }
        panelCard = card
        host.addView(
            card,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(this).apply {
            background = rounded(PRIMARY, 4f)
        }
        statusDot = dot
        header.addView(dot, LinearLayout.LayoutParams(dp(7f), dp(7f)).apply {
            rightMargin = dp(7f)
        })
        header.addView(autoText("Sudoku Helper", 11f, PRIMARY, bold = true).apply {
            letterSpacing = 0.08f
        }, LinearLayout.LayoutParams(0, dp(28f), 1f).apply {
            gravity = Gravity.CENTER_VERTICAL
        })
        val close = ImageView(this).apply {
            setImageResource(R.drawable.ic_action_close)
            imageTintList = ColorStateList.valueOf(MUTED)
            contentDescription = "Close menu"
            background = RippleDrawable(
                ColorStateList.valueOf(0x26FFFFFF),
                rounded(withAlpha(TEXT, 0x10), 14f),
                null
            )
            setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                closePanel()
            }
        }
        header.addView(close, LinearLayout.LayoutParams(dp(28f), dp(28f)))
        card.addView(header, mmpw())

        val status = autoText("Ready · tap Scan", 11.5f, MUTED).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(1f).toFloat(), 1f)
            setPadding(0, dp(4f), 0, 0)
        }
        // Allow exactly two lines for status messages without wrapping action labels.
        status.setAutoSizeTextTypeWithDefaults(TextView.AUTO_SIZE_TEXT_TYPE_NONE)
        status.textSize = 11.5f
        statusLabel = status
        card.addView(status, mmpw())

        val progressHolder = FrameLayout(this).apply {
            setPadding(0, dp(6f), 0, 0)
        }
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
            progressTintList = ColorStateList.valueOf(CYAN)
            progressBackgroundTintList = ColorStateList.valueOf(withAlpha(CYAN, 0x22))
            indeterminateTintList = ColorStateList.valueOf(CYAN)
        }
        progressBar = progress
        progressHolder.addView(
            progress,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(3f)).apply {
                topMargin = dp(2f)
                bottomMargin = dp(2f)
            }
        )
        progressHolder.visibility = View.GONE
        card.addView(progressHolder, mmpw())

        val scan = actionRow("Scan", R.drawable.ic_action_scan, PRIMARY, ON_PRIMARY) {
            if (!scanning) scanBoard()
        }
        scanRow = scan.first
        scanLabel = scan.second
        card.addView(scan.first, mmpw(top = 8))

        val fill = actionRow(
            "Fill answers",
            R.drawable.ic_action_fill,
            SECONDARY_CONTAINER,
            ON_SECONDARY_CONTAINER
        ) {
            if (autoFilling) stopFill() else autoFill()
        }
        fillRow = fill.first
        fillLabel = fill.second
        fillIcon = fill.third
        card.addView(fill.first, mmpw(top = 6))

        val divider = View(this).apply { setBackgroundColor(withAlpha(OUTLINE, 0xB0)) }
        card.addView(
            divider,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1f)).apply {
                topMargin = dp(9f)
                bottomMargin = dp(7f)
            }
        )

        val utilities = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        utilities.addView(
            chipButton("Clear", R.drawable.ic_action_done) { done() }.first,
            LinearLayout.LayoutParams(0, dp(42f), 1f)
        )
        val padChip = chipButton("Pad", R.drawable.ic_action_pad) {
            if (calibrating) cancelCalibration() else startPadCalibration()
        }
        padChipLabel = padChip.second
        utilities.addView(padChip.first, LinearLayout.LayoutParams(0, dp(42f), 1f).apply {
            leftMargin = dp(5f)
            rightMargin = dp(5f)
        })
        utilities.addView(
            chipButton("Exit", R.drawable.ic_action_exit) { stopSelf() }.first,
            LinearLayout.LayoutParams(0, dp(42f), 1f)
        )
        card.addView(utilities, mmpw())
        panelWindow = host
        return host
    }

    private fun mmpw(top: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(top.toFloat()) }

    private fun autoText(
        label: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
        minSp: Int = 8
    ): TextView = TextView(this).apply {
        text = label
        textSize = sizeSp
        maxLines = 1
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(color)
        typeface = Typeface.create("sans-serif-medium", if (bold) Typeface.BOLD else Typeface.NORMAL)
        setAutoSizeTextTypeUniformWithConfiguration(
            minSp,
            sizeSp.roundToInt(),
            1,
            TypedValue.COMPLEX_UNIT_SP
        )
    }

    private fun rounded(color: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha shl 24)

    private fun tonalRipple(container: Int, content: Int, radiusDp: Float): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(withAlpha(content, 0x30)),
            rounded(container, radiusDp),
            null
        )

    private fun actionRow(
        label: String,
        iconRes: Int,
        container: Int,
        content: Int,
        onTap: () -> Unit
    ): Triple<LinearLayout, TextView, ImageView> {
        val icon = ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(content)
            background = rounded(withAlpha(content, 0x22), 11f)
            setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
        }
        val text = autoText(label, 12.5f, content, bold = true, minSp = 9)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            minimumHeight = dp(42f)
            setOnClickListener {
                if (!isEnabled) return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onTap()
            }
            background = tonalRipple(container, content, 18f)
            setPadding(dp(8f), dp(5f), dp(10f), dp(5f))
            addView(icon, LinearLayout.LayoutParams(dp(30f), dp(30f)))
            addView(text, LinearLayout.LayoutParams(0, dp(30f), 1f).apply {
                leftMargin = dp(9f)
                gravity = Gravity.CENTER_VERTICAL
            })
        }
        return Triple(row, text, icon)
    }

    private fun chipButton(
        label: String,
        iconRes: Int,
        onTap: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val text = autoText(label, 9.5f, MUTED, bold = false, minSp = 7).apply {
            gravity = Gravity.CENTER
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onTap()
            }
            background = RippleDrawable(
                ColorStateList.valueOf(0x22FFFFFF),
                rounded(withAlpha(MUTED, 0x12), 12f),
                null
            )
            setPadding(dp(3f), dp(4f), dp(3f), dp(4f))
            addView(ImageView(this@SolverService).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(MUTED)
            }, LinearLayout.LayoutParams(dp(15f), dp(15f)))
            addView(text, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(16f)
            ).apply { topMargin = dp(2f) })
        }
        return row to text
    }

    private fun makeBubbleDragListener(): View.OnTouchListener {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        return object : View.OnTouchListener {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startX = 0
            private var startY = 0
            private var dragged = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                val params = bubbleParams ?: return false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        snapAnimator?.cancel()
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = params.x
                        startY = params.y
                        dragged = false
                        v.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90).start()
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!dragged && hypot(dx, dy) > touchSlop) {
                            dragged = true
                            if (panelOpen) closePanel()
                        }
                        if (dragged) {
                            params.x = (startX + dx).roundToInt()
                            params.y = (startY + dy).roundToInt()
                            clampBubbleParams(params, v)
                            runCatching { windowManager.updateViewLayout(v, params) }
                        }
                        return true
                    }

                    MotionEvent.ACTION_UP -> {
                        v.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(200)
                            .setInterpolator(OvershootInterpolator(1.3f))
                            .start()
                        if (dragged) {
                            snapBubbleToEdge(v, params)
                        } else {
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            if (calibrating) {
                                cancelCalibration()
                                openPanel()
                            } else {
                                togglePanel()
                            }
                        }
                        return true
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                        if (dragged) saveBubblePosition()
                        return true
                    }
                }
                return false
            }
        }
    }

    private fun clampBubbleParams(params: WindowManager.LayoutParams, view: View) {
        val size = if (view.width > 0) view.width else dp(BUBBLE_DP)
        val sizeH = if (view.height > 0) view.height else dp(BUBBLE_DP)
        val point = OverlayGeometry.clampBubble(
            safeBounds(), params.x, params.y, size, sizeH, dp(EDGE_MARGIN_DP)
        )
        params.x = point.x
        params.y = point.y
    }

    private fun snapBubbleToEdge(view: View, params: WindowManager.LayoutParams) {
        val size = if (view.width > 0) view.width else dp(BUBBLE_DP)
        val margin = dp(EDGE_MARGIN_DP)
        val targetX = OverlayGeometry.snapBubbleX(safeBounds(), params.x, size, margin)
        clampBubbleParams(params, view)
        if (targetX == params.x) {
            runCatching { windowManager.updateViewLayout(view, params) }
            saveBubblePosition()
            return
        }
        val fromX = params.x
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(fromX, targetX).apply {
            duration = 160L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                params.x = it.animatedValue as Int
                runCatching { windowManager.updateViewLayout(view, params) }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    saveBubblePosition()
                }
            })
            start()
        }
    }

    private fun togglePanel() {
        if (panelOpen) closePanel() else openPanel()
    }

    private fun openPanel() {
        val panel = panelWindow ?: return
        val params = panelParams ?: return
        if (panelOpen) {
            placePanel()
            return
        }
        panelOpen = true
        panel.animate().cancel()
        panel.visibility = View.VISIBLE
        params.flags = WINDOW_FLAGS
        val placement = placePanel(force = true)
        panel.pivotX = if (placement?.openedLeft == true) panelMeasuredWidth.toFloat() else 0f
        panel.pivotY = dp(26f).toFloat()
        panel.alpha = 0f
        panel.scaleX = 0.94f
        panel.scaleY = 0.94f
        panel.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(170L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun closePanel() {
        val panel = panelWindow ?: return
        val params = panelParams ?: return
        if (!panelOpen && panel.visibility == View.GONE) return
        panelOpen = false
        panel.animate().cancel()
        panel.alpha = 1f
        panel.scaleX = 1f
        panel.scaleY = 1f
        panel.visibility = View.GONE
        params.flags = WINDOW_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { windowManager.updateViewLayout(panel, params) }
    }

    /**
     * Measures the compact card first, opens to whichever side of the bubble has
     * room, and clamps X/Y to the safe display frame. Never touches bubbleParams.
     */
    private fun placePanel(force: Boolean = false): OverlayGeometry.PanelPlacement? {
        if (!panelOpen && !force) return null
        val panel = panelWindow ?: return null
        val params = panelParams ?: return null
        val bParams = bubbleParams ?: return null
        val bubbleSize = bParams.width.takeIf { it > 0 } ?: dp(BUBBLE_DP)
        val bubbleHeight = bParams.height.takeIf { it > 0 } ?: dp(BUBBLE_DP)
        val margin = dp(EDGE_MARGIN_DP)
        val gap = dp(PANEL_GAP_DP)
        val width = computePanelWidth(bubbleSize, margin)
        val maxHeight = max(1, safeFrame.height() - margin * 2)
        panel.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST)
        )
        val measuredHeight = panel.measuredHeight.takeIf { it > 0 } ?: dp(240f)
        val placement = OverlayGeometry.placePanel(
            safe = safeBounds(),
            bubbleX = bParams.x,
            bubbleY = bParams.y,
            bubbleWidth = bubbleSize,
            bubbleHeight = bubbleHeight,
            measuredWidth = width,
            measuredHeight = measuredHeight,
            margin = margin,
            gap = gap
        )
        panelMeasuredWidth = placement.width

        if (force || params.x != placement.x || params.y != placement.y ||
            params.width != placement.width || params.height != placement.height
        ) {
            params.x = placement.x
            params.y = placement.y
            params.width = placement.width
            params.height = placement.height
            runCatching { windowManager.updateViewLayout(panel, params) }
        }
        return placement
    }

    private fun setWindowsHidden(hidden: Boolean) {
        gridView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        bubbleView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        panelWindow?.visibility = when {
            hidden -> View.INVISIBLE
            panelOpen -> View.VISIBLE
            else -> View.GONE
        }
    }

    private fun setStatus(text: String, color: Int = MUTED) {
        statusLabel?.text = text
        statusLabel?.setTextColor(color)
        statusDot?.background = rounded(color, 4f)
        if (panelOpen) placePanel()
    }

    private fun refreshUi() {
        val busy = scanning || autoFilling
        val bubble = bubbleView
        bubble?.state = when {
            busy -> BubbleView.State.BUSY
            lastError -> BubbleView.State.ERROR
            solution != null -> BubbleView.State.SOLVED
            else -> BubbleView.State.IDLE
        }
        bubble?.badgeCount = answerCount
        bubble?.contentDescription = when {
            scanning -> "Sudoku overlay, scanning"
            autoFilling -> "Sudoku overlay, filling answers"
            calibrating -> "Sudoku overlay, tap to cancel pad setup"
            else -> "Sudoku overlay menu"
        }

        scanRow?.isEnabled = !busy && !calibrating
        scanRow?.alpha = if (scanRow?.isEnabled == true) 1f else 0.55f
        scanLabel?.text = if (scanning) "Scanning…" else "Scan"

        fillRow?.isEnabled = autoFilling || (!scanning && !calibrating)
        fillRow?.alpha = if (fillRow?.isEnabled == true) 1f else 0.55f
        if (autoFilling) {
            fillLabel?.text = "Stop fill"
            fillLabel?.setTextColor(ON_ERROR_CONTAINER)
            fillIcon?.setImageResource(R.drawable.ic_action_stop)
            fillIcon?.imageTintList = ColorStateList.valueOf(ON_ERROR_CONTAINER)
            fillIcon?.background = rounded(withAlpha(ON_ERROR_CONTAINER, 0x22), 11f)
            fillRow?.background = tonalRipple(ERROR_CONTAINER, ON_ERROR_CONTAINER, 18f)
        } else {
            fillLabel?.text = "Fill answers"
            fillLabel?.setTextColor(ON_SECONDARY_CONTAINER)
            fillIcon?.setImageResource(R.drawable.ic_action_fill)
            fillIcon?.imageTintList = ColorStateList.valueOf(ON_SECONDARY_CONTAINER)
            fillIcon?.background = rounded(withAlpha(ON_SECONDARY_CONTAINER, 0x22), 11f)
            fillRow?.background = tonalRipple(SECONDARY_CONTAINER, ON_SECONDARY_CONTAINER, 18f)
        }
        padChipLabel?.text = if (calibrating) "Cancel" else "Pad"

        val bar = progressBar
        val holder = bar?.parent as? View
        if (bar != null && holder != null) {
            when {
                scanning -> {
                    holder.visibility = View.VISIBLE
                    bar.isIndeterminate = true
                    bar.progressTintList = ColorStateList.valueOf(CYAN)
                    bar.indeterminateTintList = ColorStateList.valueOf(CYAN)
                }
                autoFilling -> {
                    holder.visibility = View.VISIBLE
                    bar.progressTintList = ColorStateList.valueOf(GREEN_BRIGHT)
                }
                else -> holder.visibility = View.GONE
            }
        }
        if (panelOpen) placePanel()
    }

    private fun setFillProgress(doneCount: Int, total: Int) {
        val bar = progressBar ?: return
        if (bar.isIndeterminate || bar.max != total) {
            bar.isIndeterminate = false
            bar.max = total.coerceAtLeast(1)
        }
        bar.progress = doneCount.coerceIn(0, bar.max)
    }

    private fun clearAnswers() {
        puzzle = null
        solution = null
        solutionRect = null
        answerCount = 0
        gridView?.puzzle = null
        gridView?.solution = null
        gridView?.solutionRect = null
        gridView?.solutionCols = null
        gridView?.solutionRows = null
    }

    private fun done() {
        if (autoFilling) stopFill()
        if (calibrating) cancelCalibration()
        pendingFill = false
        lastError = false
        clearAnswers()
        setStatus("Cleared · ready for next board", MUTED)
        refreshUi()
        if (panelOpen) closePanel()
        toast("Overlay cleared")
    }

    private fun updateGridTouchability() {
        val view = gridView ?: return
        val params = gridParams ?: return
        params.flags = if (calibrating) {
            GRID_FLAGS
        } else {
            GRID_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun scanBoard(thenFill: Boolean = false) {
        if (scanning) {
            setStatus("Already scanning…", CYAN)
            return
        }
        if (autoFilling) {
            setStatus("Fill is running · tap Stop fill first", CYAN)
            openPanel()
            return
        }
        if (calibrating) {
            setStatus("Finish or cancel pad setup first", CYAN)
            return
        }
        val view = gridView ?: return
        handleDisplayChange()
        if (screenW <= 0 || screenH <= 0 || imageReader == null) {
            setStatus("Screen capture is not ready", RED)
            lastError = true
            refreshUi()
            return
        }
        val box = RectF(0f, 0f, screenW.toFloat(), screenH.toFloat())
        pendingFill = thenFill
        lastError = false
        clearAnswers()
        if (panelOpen) closePanel()
        scanning = true
        setStatus(if (thenFill) "Checking board…" else "Reading board…", CYAN)
        refreshUi()
        val startedAt = System.currentTimeMillis()

        setWindowsHidden(true)
        scanJob = scope.launch {
            delay(70)
            var bitmap: Bitmap? = null
            var result: GridReader.Result? = null
            var imageBox: Rect? = null
            var success = false
            try {
                val reader = gridReader ?: GridReader(this@SolverService).also { gridReader = it }
                var attempt = 0
                while (attempt < 2) {
                    bitmap?.recycle()
                    bitmap = try {
                        captureBitmap()
                    } catch (_: Throwable) {
                        null
                    }
                    val shot = bitmap
                    if (shot != null) {
                        val boxInImage = scaleBoxToImage(box, shot.width, shot.height)
                        imageBox = boxInImage
                        result = withContext(Dispatchers.Default) { reader.read(shot, boxInImage) }
                        val done = result
                        // Only re-capture when the frame/grid itself failed. Re-running a full
                        // OCR+solve on an already-snapped board just doubled scan latency.
                        if (done != null && done.snapped) break
                    }
                    attempt++
                    if (attempt < 2) {
                        setStatus("Capturing again…", CYAN)
                        delay(140)
                    }
                }

                val shot = bitmap
                val read = result
                val boxInImage = imageBox
                if (shot == null) {
                    failScan("Capture failed · try Scan again")
                    return@launch
                }
                if (read == null || boxInImage == null) {
                    failScan("Couldn't read the board")
                    return@launch
                }
                if (read.error != null) {
                    failScan(read.error)
                    return@launch
                }
                val readPuzzle = read.puzzle
                if (readPuzzle == null) {
                    failScan("Couldn't read the board")
                    return@launch
                }

                val analysis = withContext(Dispatchers.Default) {
                    SudokuSolver.analyze(readPuzzle, timeoutMs = 3_000L)
                }
                if (analysis.solutions == 0) {
                    failScan("No solution · a digit was misread")
                    return@launch
                }
                val solved = analysis.solution
                if (analysis.solutions > 1 || solved == null) {
                    failScan("Board looks ambiguous · scan again")
                    return@launch
                }

                puzzle = readPuzzle
                solution = solved
                view.puzzle = readPuzzle
                view.solution = solved
                val sx = screenW.toFloat() / shot.width.coerceAtLeast(1)
                val sy = screenH.toFloat() / shot.height.coerceAtLeast(1)
                val renderRect = read.gridRect?.let { rect ->
                    RectF(rect.left * sx, rect.top * sy, rect.right * sx, rect.bottom * sy)
                } ?: box
                solutionRect = renderRect
                view.solutionRect = renderRect
                view.solutionCols = read.gridCols?.let { cols -> FloatArray(10) { cols[it] * sx } }
                view.solutionRows = read.gridRows?.let { rows -> FloatArray(10) { rows[it] * sy } }
                answerCount = (0 until 81).count { readPuzzle[it] == 0 && solved[it] != 0 }

                val screenGrid = Rect(
                    renderRect.left.roundToInt(),
                    renderRect.top.roundToInt(),
                    renderRect.right.roundToInt(),
                    renderRect.bottom.roundToInt()
                )
                val livePad = AutoFillService.instance?.let { service ->
                    withContext(Dispatchers.Default) { service.findNumberPad(screenGrid) }
                }?.takeIf { it.size == 9 }
                val autoPad = if (livePad == null) {
                    withContext(Dispatchers.Default) {
                        reader.detectNumberPad(shot, read.gridRect ?: boxInImage)
                    }?.mapValues { (_, p) -> PointF(p.x * sx, p.y * sy) }
                } else {
                    null
                }
                if (livePad != null && !padManual) {
                    padPoints = livePad.toMutableMap()
                } else if (autoPad != null && autoPad.size == 9 && !padManual) {
                    padPoints = autoPad.toMutableMap()
                    padManual = false
                }
                val time = elapsed(startedAt)
                when {
                    answerCount == 0 -> setStatus("Board is already complete · $time", GREEN_BRIGHT)
                    livePad != null || (autoPad?.size == 9) || padPoints.size == 9 ->
                        setStatus("$answerCount answers · $time · ready to Fill", GREEN_BRIGHT)
                    else -> setStatus("$answerCount answers · $time · set Pad to fill", GREEN_BRIGHT)
                }
                success = true
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.w(TAG, "scan failed", t)
                failScan("Read error · try Scan again")
            } finally {
                setWindowsHidden(false)
                scanning = false
                bitmap?.recycle()
                refreshUi()
                if (!success) {
                    pendingFill = false
                } else if (pendingFill) {
                    pendingFill = false
                    startFill()
                }
            }
        }
    }

    private fun failScan(message: String) {
        lastError = true
        setStatus(message, RED)
        refreshUi()
        openPanel()
    }

    private fun scaleBoxToImage(box: RectF, imageW: Int, imageH: Int): Rect {
        val sx = imageW.toFloat() / screenW.coerceAtLeast(1)
        val sy = imageH.toFloat() / screenH.coerceAtLeast(1)
        val left = (box.left * sx).roundToInt().coerceIn(0, imageW - 2)
        val top = (box.top * sy).roundToInt().coerceIn(0, imageH - 2)
        val right = (box.right * sx).roundToInt().coerceIn(left + 2, imageW)
        val bottom = (box.bottom * sy).roundToInt().coerceIn(top + 2, imageH)
        return Rect(left, top, right, bottom)
    }

    /** Captures the game with all overlay windows temporarily hidden. */
    private suspend fun captureClean(): Bitmap? {
        setWindowsHidden(true)
        return try {
            delay(100)
            captureBitmap(fresh = true)
        } finally {
            setWindowsHidden(false)
        }
    }

    private suspend fun captureBitmap(fresh: Boolean = true): Bitmap? = withContext(Dispatchers.IO) {
        captureMutex.withLock {
            val mp = projection
            val current = imageReader
            if (mp != null && current != null &&
                (current.width != screenW || current.height != screenH) &&
                screenW > 1 && screenH > 1
            ) {
                runCatching { createCaptureTarget(mp, reuseDisplay = true) }
            }
            val reader = imageReader ?: return@withLock null
            if (fresh) {
                reader.acquireLatestImage()?.close()
                delay(25)
            }
            var image: Image? = null
            var attempts = 0
            while (image == null && attempts < 8) {
                image = reader.acquireLatestImage()
                if (image == null) delay(20)
                attempts++
            }
            val captured = image ?: return@withLock null
            try {
                imageToBitmap(captured)
            } finally {
                captured.close()
            }
        }
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        val rowPadding = rowStride - pixelStride * width
        val raw = Bitmap.createBitmap(
            width + rowPadding / pixelStride,
            height,
            Bitmap.Config.ARGB_8888
        )
        buffer.rewind()
        raw.copyPixelsFromBuffer(buffer)
        if (rowPadding == 0) return raw
        val cropped = Bitmap.createBitmap(raw, 0, 0, width, height)
        raw.recycle()
        return cropped
    }

    private fun autoFill() {
        if (autoFilling || scanning || calibrating) return
        if (AutoFillService.instance == null) {
            lastError = true
            setStatus("Enable Accessibility in Settings to use Fill", RED)
            refreshUi()
            openPanel()
            return
        }
        // Always re-read the live board so a new game never gets old answers.
        scanBoard(thenFill = true)
    }

    private fun stopFill() {
        if (!autoFilling) return
        fillJob?.cancel()
        autoFilling = false
        setStatus("Fill stopped · check board before resuming", CYAN)
        refreshUi()
    }

    private fun startFill() {
        val given = puzzle
        val solved = solution
        if (given == null || solved == null) {
            failScan("Scan the board first")
            return
        }
        val accessibility = AutoFillService.instance
        if (accessibility == null) {
            failScan("Enable Accessibility, then tap Fill")
            return
        }
        val gridBox = solutionRect ?: boxRect
        if (gridBox.width() < dp(90f) || gridBox.height() < dp(90f)) {
            failScan("Scan the board first")
            return
        }

        val empties = mutableListOf<Pair<Int, Int>>()
        for (i in 0 until 81) {
            if (given[i] == 0 && solved[i] != 0) empties.add(i to solved[i])
        }
        if (empties.isEmpty()) {
            setStatus("Nothing left to fill", MUTED)
            openPanel()
            return
        }

        val boardRect = Rect(
            gridBox.left.roundToInt(),
            gridBox.top.roundToInt(),
            gridBox.right.roundToInt(),
            gridBox.bottom.roundToInt()
        )
        val livePad = accessibility.findNumberPad(boardRect)?.takeIf { it.size == 9 }
        val usingLivePad = livePad != null
        val pad: Map<Int, PointF> = when {
            livePad != null -> livePad
            padPoints.size == 9 -> padPoints.toMap()
            else -> null
        } ?: run {
            setStatus("Number pad not found · tap 1–9 on the pad", CYAN)
            startPadCalibration()
            return
        }
        val boardHit = RectF(gridBox).apply { inset(-dp(4f).toFloat(), -dp(4f).toFloat()) }
        val padLooksWrong = pad.values.any { point ->
            point.x < 0f || point.y < 0f ||
                point.x > screenW.toFloat() || point.y > screenH.toFloat() ||
                boardHit.contains(point.x, point.y)
        }
        if (padLooksWrong) {
            failScan("Pad points overlap the board · set Pad again")
            return
        }

        val box = RectF(gridBox)
        val total = empties.size
        if (panelOpen) closePanel()
        autoFilling = true
        lastError = false
        val startedAt = System.currentTimeMillis()
        setStatus("Filling 0/$total…", CYAN)
        refreshUi()
        setFillProgress(0, total)

        fillJob = scope.launch {
            var doneCount = 0
            try {
                val liveMistakes = withContext(Dispatchers.Default) { accessibility.readMistakes() }
                var baseline = liveMistakes ?: readMistakesFromScreen(boardRect.top)
                val fastGuard = liveMistakes != null
                if (baseline != null && baseline >= 3) {
                    failScan("No mistakes left · start a new game")
                    return@launch
                }
                // ~205-245ms per cell+digit pair (plus gesture completion), roughly half
                // the old cadence while still letting Easybrain commit each selection.
                val cellSettleMs = if (fastGuard) 85L else 105L
                val digitSettleMs = if (fastGuard) 55L else 75L

                val cellW = box.width() / 9f
                val cellH = box.height() / 9f
                var currentPad = pad
                for ((index, value) in empties) {
                    if (usingLivePad && doneCount > 0 && doneCount % 10 == 0) {
                        withContext(Dispatchers.Default) { accessibility.findNumberPad(boardRect) }
                            ?.takeIf { it.size == 9 }
                            ?.let { currentPad = it }
                    }
                    val row = index / 9
                    val col = index % 9
                    val cellX = box.left + (col + 0.5f) * cellW
                    val cellY = box.top + (row + 0.5f) * cellH
                    if (!tapWithRetry(accessibility, cellX, cellY)) {
                        throw IllegalStateException("tap was blocked")
                    }
                    delay(cellSettleMs)
                    val padPoint = currentPad[value]
                        ?: throw IllegalStateException("missing pad button $value")
                    if (!tapWithRetry(accessibility, padPoint.x, padPoint.y)) {
                        throw IllegalStateException("tap was blocked")
                    }
                    delay(digitSettleMs)
                    doneCount++
                    setFillProgress(doneCount, total)
                    if (doneCount % 5 == 0 || doneCount == total) {
                        setStatus("Filling $doneCount/$total…", CYAN)
                    }

                    val shouldCheck = fastGuard || doneCount % 4 == 0 || doneCount == total
                    if (shouldCheck) {
                        val live = withContext(Dispatchers.Default) { accessibility.readMistakes() }
                        val current = live ?: if (!fastGuard) readMistakesFromScreen(boardRect.top) else null
                        if (current != null) {
                            if (baseline == null) {
                                baseline = current
                            } else if (current > baseline) {
                                withTimeoutOrNull(1500) { accessibility.clickUndo() }
                                clearAnswers()
                                failScan("Mistake $current/3 · Undo tapped · scan again")
                                toast("Mistake detected · Undo tapped")
                                return@launch
                            }
                        }
                    }
                }

                setStatus("Verifying filled board…", CYAN)
                val verifier = gridReader ?: GridReader(this@SolverService).also { gridReader = it }
                var verified = false
                var verifiedBoard: IntArray? = null
                var remaining: IntArray? = null
                for (round in 0 until 2) {
                    delay(if (round == 0) 130 else 170)
                    val shot = captureClean() ?: break
                    val check = try {
                        withContext(Dispatchers.Default) {
                            verifier.readLenient(shot, Rect(0, 0, shot.width, shot.height))
                        }
                    } finally {
                        shot.recycle()
                    }
                    val readBack = check.puzzle
                    if (check.error != null || readBack == null) {
                        Log.w(TAG, "verify read failed: ${check.error}")
                        break
                    }
                    val wrong = (0 until 81).filter { i ->
                        given[i] == 0 && readBack[i] != solved[i]
                    }
                    if (wrong.isEmpty()) {
                        verified = true
                        verifiedBoard = readBack
                        break
                    }
                    if (round == 1) {
                        remaining = wrong.toIntArray()
                        break
                    }
                    val emptyCells = wrong.filter { readBack[it] == 0 }
                    if (emptyCells.isEmpty()) {
                        remaining = wrong.toIntArray()
                        break
                    }
                    setStatus("Retrying ${emptyCells.size} cell(s)…", CYAN)
                    if (usingLivePad) {
                        withContext(Dispatchers.Default) { accessibility.findNumberPad(boardRect) }
                            ?.takeIf { it.size == 9 }
                            ?.let { currentPad = it }
                    }
                    for (i in emptyCells) {
                        val cellX = box.left + (i % 9 + 0.5f) * cellW
                        val cellY = box.top + (i / 9 + 0.5f) * cellH
                        if (!tapWithRetry(accessibility, cellX, cellY)) break
                        delay(cellSettleMs + 15L)
                        val point = currentPad[solved[i]] ?: break
                        if (!tapWithRetry(accessibility, point.x, point.y)) break
                        delay(digitSettleMs + 15L)
                    }
                }
                when {
                    verified -> {
                        // The game now shows these digits itself: stop double-painting them.
                        val filled = verifiedBoard
                        if (filled != null) {
                            puzzle = filled
                            gridView?.puzzle = filled
                            answerCount = (0 until 81).count { filled[it] == 0 && solved[it] != 0 }
                            if (answerCount == 0) clearAnswers()
                        }
                        lastError = false
                        setStatus("Filled & verified · ${elapsed(startedAt)}", GREEN_BRIGHT)
                    }
                    remaining != null -> {
                        lastError = true
                        val cells = remaining!!.take(3).joinToString(", ") { "R${it / 9 + 1}C${it % 9 + 1}" }
                        setStatus("Filled · check $cells", RED)
                        toast("Check the highlighted cells")
                        openPanel()
                    }
                    else -> {
                        setStatus("Filled $total · ${elapsed(startedAt)} (unverified)", GREEN_BRIGHT)
                    }
                }
            } catch (_: CancellationException) {
                setStatus("Fill stopped", CYAN)
            } catch (t: Throwable) {
                failScan("Fill stopped: ${t.message ?: "failed"}")
                toast("Fill stopped")
            } finally {
                autoFilling = false
                refreshUi()
            }
        }
    }

    private suspend fun tapWithRetry(accessibility: AutoFillService, x: Float, y: Float): Boolean {
        if (withTimeoutOrNull(1_200L) { accessibility.tap(x, y) } == true) return true
        delay(45)
        return withTimeoutOrNull(1_200L) { accessibility.tap(x, y) } == true
    }

    private suspend fun readMistakesFromScreen(gridTop: Int): Int? {
        val shot = try {
            captureBitmap(fresh = true)
        } catch (_: Throwable) {
            null
        } ?: return null
        return try {
            val reader = gridReader ?: return null
            withContext(Dispatchers.Default) { reader.readMistakes(shot, gridTop) }
        } catch (_: Throwable) {
            null
        } finally {
            shot.recycle()
        }
    }

    private fun startPadCalibration() {
        if (scanning || autoFilling) {
            setStatus("Wait for the current action", CYAN)
            return
        }
        val view = gridView ?: return
        calibrating = true
        calibrationDigit = 1
        pendingPad.clear()
        view.calibrationMode = true
        view.calibrationDigit = 1
        view.calibrationPoints = emptyMap()
        updateGridTouchability()
        if (panelOpen) closePanel()
        setStatus("Tap 1 on the game pad · bubble cancels", CYAN)
        toast("Tap the game's 1 button (bubble cancels)")
        refreshUi()
    }

    private fun cancelCalibration() {
        if (!calibrating) return
        calibrating = false
        calibrationDigit = 0
        gridView?.calibrationMode = false
        gridView?.calibrationDigit = 0
        gridView?.calibrationPoints = emptyMap()
        pendingPad.clear()
        updateGridTouchability()
        setStatus("Pad setup cancelled", MUTED)
        refreshUi()
    }

    private fun handlePadTap(digit: Int, x: Float, y: Float) {
        if (!calibrating) return
        pendingPad[digit] = PointF(x, y)
        gridView?.calibrationPoints = pendingPad.toMap()
        if (digit < 9) {
            val next = digit + 1
            calibrationDigit = next
            gridView?.calibrationDigit = next
            setStatus("Saved $digit · tap $next", CYAN)
        } else {
            finishPadCalibration()
        }
    }

    private fun finishPadCalibration() {
        calibrating = false
        calibrationDigit = 0
        gridView?.calibrationMode = false
        gridView?.calibrationDigit = 0
        updateGridTouchability()
        if (pendingPad.size == 9) {
            padPoints = pendingPad.toMutableMap()
            padManual = true
            savePad()
            lastError = false
            setStatus("Pad saved · tap Fill answers", GREEN_BRIGHT)
            toast("Number pad saved")
        } else {
            setStatus("Pad setup incomplete", RED)
        }
        pendingPad.clear()
        gridView?.calibrationPoints = emptyMap()
        refreshUi()
        openPanel()
    }

    private fun savePad() {
        val editor = getSharedPreferences(PAD_PREFS, MODE_PRIVATE).edit()
        editor.putInt("screen_w", screenW)
        editor.putInt("screen_h", screenH)
        editor.putBoolean("manual", true)
        for (digit in 1..9) {
            val point = padPoints[digit]
            editor.putFloat("p${digit}x", point?.x ?: -1f)
            editor.putFloat("p${digit}y", point?.y ?: -1f)
        }
        editor.apply()
    }

    private fun loadPad() {
        if (padPoints.size == 9) return
        val prefs = getSharedPreferences(PAD_PREFS, MODE_PRIVATE)
        if (prefs.getInt("screen_w", 0) != screenW || prefs.getInt("screen_h", 0) != screenH) {
            padPoints.clear()
            padManual = false
            return
        }
        val loaded = mutableMapOf<Int, PointF>()
        for (digit in 1..9) {
            val x = prefs.getFloat("p${digit}x", -1f)
            val y = prefs.getFloat("p${digit}y", -1f)
            if (x >= 0 && y >= 0) loaded[digit] = PointF(x, y)
        }
        if (loaded.size == 9) {
            padPoints = loaded
            padManual = prefs.getBoolean("manual", true)
        }
    }

    private fun elapsed(startedAt: Long): String =
        String.format(Locale.US, "%.1fs", (System.currentTimeMillis() - startedAt) / 1000.0)

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        isRunning = false
        snapAnimator?.cancel()
        scanJob?.cancel()
        fillJob?.cancel()
        scope.cancel()
        panelWindow?.viewTreeObserver?.removeOnGlobalLayoutListener(panelLayoutListener)
        runCatching { virtualDisplay?.release() }
        runCatching { projection?.stop() }
        runCatching { imageReader?.close() }
        virtualDisplay = null
        projection = null
        imageReader = null
        gridReader?.close()
        gridReader = null
        panelWindow?.let { runCatching { windowManager.removeView(it) } }
        bubbleView?.let { runCatching { windowManager.removeView(it) } }
        gridView?.let { runCatching { windowManager.removeView(it) } }
        panelWindow = null
        bubbleView = null
        gridView = null
        super.onDestroy()
    }
}
