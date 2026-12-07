package com.inkflow.sudokuoverlay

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
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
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
import kotlin.math.roundToInt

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

        // Material 3 expressive-style tonal palette (dark, high-contrast, playful).
        private val PRIMARY = 0xFF34D399.toInt()
        private val ON_PRIMARY = 0xFF06281C.toInt()
        private val PRIMARY_CONTAINER = 0xFF123B2E.toInt()
        private val ON_PRIMARY_CONTAINER = 0xFFB7F7D4.toInt()
        private val SECONDARY_CONTAINER = 0xFF1B3044.toInt()
        private val ON_SECONDARY_CONTAINER = 0xFFC2E7FF.toInt()
        private val SURFACE = 0xFF101827.toInt()
        private val SURFACE_BRIGHT = 0xFF1B263A.toInt()
        private val OUTLINE = 0xFF3B4A63.toInt()
        private val GREEN_BRIGHT = 0xFF00E676.toInt()
        private val CYAN = 0xFF5DDCFF.toInt()
        private val RED = 0xFFFF8A8A.toInt()
        private val MUTED = 0xFFA8B8CE.toInt()
        private const val TAG = "SudokuOverlay"
        private const val PANEL_SPAN_DP = 190f
        private val BASE_FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureMutex = Mutex()

    private lateinit var windowManager: WindowManager
    private var controlView: View? = null
    private var controlParams: WindowManager.LayoutParams? = null
    private var panelView: LinearLayout? = null
    private var statusLabel: TextView? = null
    private var gridView: GridOverlayView? = null
    private var gridParams: WindowManager.LayoutParams? = null

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var gridReader: GridReader? = null

    private var screenW = 0
    private var screenH = 0
    private var boxRect = RectF()
    private var puzzle: IntArray? = null
    private var solution: IntArray? = null
    private var solutionRect: RectF? = null

    private var scanning = false
    private var autoFilling = false
    private var calibrating = false
    private var calibrationDigit = 0
    private var padPoints: MutableMap<Int, PointF> = mutableMapOf()
    private var padManual = false
    private val pendingPad = mutableMapOf<Int, PointF>()
    private var fillJob: Job? = null
    private var pendingFill = false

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
                showOverlays()
                return START_NOT_STICKY
            }

            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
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
            .setContentText("Tap the floating bubble to scan a board")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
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

    private fun startProjection(resultCode: Int, data: Intent) {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val mediaProjection = manager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("screen capture was not granted")
        mediaProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopSelf() }
            }
        }, mainHandler)

        val bounds = if (Build.VERSION.SDK_INT >= 30) {
            // maximumWindowMetrics is the full display, including system bars. The
            // screenshot and accessibility tap coordinates use that same space.
            windowManager.maximumWindowMetrics.bounds
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        }
        screenW = bounds.width()
        screenH = bounds.height()

        val reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "SudokuOverlayCapture",
            screenW,
            screenH,
            resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        )
        projection = mediaProjection
        loadPad()
    }

    private fun showOverlays() {
        if (controlView != null || gridView != null) return
        // Scan always uses the whole screen. The box is only a fallback drawing
        // surface; the detected board rectangle supplies the real digit positions.
        boxRect = RectF(0f, 0f, screenW.toFloat(), screenH.toFloat())

        val view = GridOverlayView(this).apply {
            box = boxRect
            onPadTapped = { digit, x, y -> handlePadTap(digit, x, y) }
        }
        gridView = view
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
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
        gridParams = params
        windowManager.addView(view, params)

        val control = buildControlView()
        controlView = control
        val controlParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            BASE_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - dp(64f)).coerceAtLeast(dp(8f))
            y = dp(96f)
        }
        this.controlParams = controlParams
        windowManager.addView(control, controlParams)

        setStatus("Ready", MUTED)
    }

    private fun buildControlView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }

        // Material 3 Expressive-inspired floating surface: soft tonal gradient,
        // large corner radius, pill buttons and real vector icons.
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(SURFACE_BRIGHT, SURFACE)
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(28f).toFloat()
                setStroke(dp(1f), OUTLINE)
            }
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            visibility = View.GONE
            alpha = 0f
            translationX = dp(10f).toFloat()
        }
        panelView = panel

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(View(this).apply {
            background = rounded(PRIMARY, 4f)
            layoutParams = LinearLayout.LayoutParams(dp(7f), dp(7f)).apply {
                rightMargin = dp(7f)
            }
        })
        header.addView(TextView(this).apply {
            text = "SUDOKU HELPER"
            textSize = 10.5f
            setTextColor(PRIMARY)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.12f
        })
        panel.addView(header, mmpw())

        val status = TextView(this).apply {
            text = "Ready"
            textSize = 11.5f
            setTextColor(MUTED)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(1.5f).toFloat(), 1f)
            setPadding(0, dp(5f), 0, 0)
        }
        statusLabel = status
        panel.addView(status, mmpw())

        panel.addView(
            actionRow("Scan", R.drawable.ic_action_scan, PRIMARY, ON_PRIMARY) { scanBoard() },
            mmpw(top = 10)
        )
        panel.addView(
            actionRow(
                "Fill answers",
                R.drawable.ic_action_fill,
                SECONDARY_CONTAINER,
                ON_SECONDARY_CONTAINER
            ) { autoFill() },
            mmpw(top = 7)
        )
        panel.addView(
            actionRow(
                "Done · clear",
                R.drawable.ic_action_done,
                PRIMARY_CONTAINER,
                ON_PRIMARY_CONTAINER
            ) { done() },
            mmpw(top = 7)
        )

        val divider = View(this).apply {
            setBackgroundColor(OUTLINE)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1f)
            )
        }
        panel.addView(divider, mmpw(top = 10))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        row.addView(ghostRow("Setup pad", R.drawable.ic_action_pad) { startPadCalibration() })
        row.addView(ghostRow("Exit", R.drawable.ic_action_exit) { stopSelf() })
        panel.addView(row, mmpw(top = 8))

        root.addView(
            panel,
            LinearLayout.LayoutParams(dp(180f), LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { rightMargin = dp(10f) }
        )

        val bubble = BubbleView(this).apply {
            contentDescription = "Sudoku overlay menu"
            setOnTouchListener(makeDragListener(root))
        }
        root.addView(bubble, LinearLayout.LayoutParams(dp(56f), dp(56f)))
        return root
    }

    private fun mmpw(top: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(top.toFloat()) }

    private fun rounded(color: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha shl 24)

    /** Pill button with a tonal icon chip, Material 3 expressive style. */
    private fun actionRow(
        label: String,
        iconRes: Int,
        container: Int,
        content: Int,
        onTap: () -> Unit
    ): LinearLayout {
        val contentColor = ColorStateList.valueOf(content)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onTap()
            }
            background = RippleDrawable(
                ColorStateList.valueOf(withAlpha(content, 0x30)),
                rounded(container, 22f),
                null
            )
            setPadding(dp(9f), dp(7f), dp(11f), dp(7f))

            addView(ImageView(this@SolverService).apply {
                setImageResource(iconRes)
                imageTintList = contentColor
                background = rounded(withAlpha(content, 0x1F), 12f)
                setPadding(dp(7f), dp(7f), dp(7f), dp(7f))
                layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f))
            })

            addView(TextView(this@SolverService).apply {
                text = label
                textSize = 12.5f
                setTextColor(content)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { leftMargin = dp(10f) }
            })
        }
    }

    /** Low-emphasis secondary action. */
    private fun ghostRow(label: String, iconRes: Int, onTap: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onTap()
            }
            background = RippleDrawable(
                ColorStateList.valueOf(0x22FFFFFF),
                rounded(withAlpha(MUTED, 0x12), 14f),
                null
            )
            setPadding(dp(5f), dp(7f), dp(5f), dp(7f))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )

            addView(ImageView(this@SolverService).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(MUTED)
                layoutParams = LinearLayout.LayoutParams(dp(16f), dp(16f))
            })
            addView(TextView(this@SolverService).apply {
                text = label
                textSize = 10f
                setTextColor(MUTED)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(4f) }
            })
        }
    }

    private fun makeDragListener(root: View): View.OnTouchListener {
        return object : View.OnTouchListener {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startX = 0
            private var startY = 0
            private var dragged = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                val params = controlParams ?: return false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = params.x
                        startY = params.y
                        dragged = false
                        v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!dragged && (abs(dx) > dp(4f) || abs(dy) > dp(4f))) {
                            dragged = true
                        }
                        if (dragged) {
                            params.x = (startX + dx).toInt()
                            params.y = (startY + dy).toInt()
                            clampControl(params, root)
                            runCatching { windowManager.updateViewLayout(root, params) }
                        }
                        return true
                    }

                    MotionEvent.ACTION_UP -> {
                        v.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(220)
                            .setInterpolator(OvershootInterpolator(1.4f))
                            .start()
                        if (dragged) {
                            clampControl(params, root)
                            runCatching { windowManager.updateViewLayout(root, params) }
                        } else {
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            togglePanel()
                        }
                        return true
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                        return true
                    }
                }
                return false
            }
        }
    }

    private fun clampControl(params: WindowManager.LayoutParams, root: View) {
        val panelOpen = panelView?.visibility == View.VISIBLE
        val fallbackWidth = if (panelOpen) dp(244f) else dp(52f)
        val fallbackHeight = if (panelOpen) dp(190f) else dp(52f)
        val width = if (root.width > 0) root.width else fallbackWidth
        val height = if (root.height > 0) root.height else fallbackHeight
        params.x = params.x.coerceIn(0, (screenW - width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (screenH - height).coerceAtLeast(0))
    }

    private fun togglePanel() {
        val panel = panelView ?: return
        val root = controlView ?: return
        val params = controlParams ?: return
        val showing = panel.visibility != View.VISIBLE
        if (showing) {
            panel.visibility = View.VISIBLE
            panel.alpha = 0f
            panel.translationX = dp(12f).toFloat()
            panel.scaleX = 0.94f
            panel.scaleY = 0.94f
            panel.animate()
                .alpha(1f)
                .translationX(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(240)
                .setInterpolator(OvershootInterpolator(1.1f))
                .start()
            // Keep the bubble still while the panel opens to its left.
            params.x -= dp(PANEL_SPAN_DP)
        } else {
            panel.visibility = View.GONE
            panel.alpha = 0f
            panel.scaleX = 1f
            panel.scaleY = 1f
            params.x += dp(PANEL_SPAN_DP)
        }
        root.post {
            clampControl(params, root)
            runCatching { windowManager.updateViewLayout(root, params) }
        }
    }

    private fun setStatus(text: String, color: Int = MUTED) {
        statusLabel?.text = text
        statusLabel?.setTextColor(color)
    }

    private fun openPanel() {
        val panel = panelView ?: return
        if (panel.visibility != View.VISIBLE) togglePanel()
    }

    /** Removes the green answers without touching the game or the saved pad. */
    private fun clearAnswers() {
        puzzle = null
        solution = null
        solutionRect = null
        gridView?.puzzle = null
        gridView?.solution = null
        gridView?.solutionRect = null
    }

    /** Done: stop any setup, clear the old answers and get the board out of the way. */
    private fun done() {
        if (scanning || autoFilling) {
            setStatus("Wait for the current action", CYAN)
            return
        }
        if (calibrating) {
            calibrating = false
            calibrationDigit = 0
            gridView?.calibrationMode = false
            gridView?.calibrationDigit = 0
            gridView?.calibrationPoints = emptyMap()
            pendingPad.clear()
        }
        updateGridTouchability()
        pendingFill = false
        clearAnswers()
        setStatus("Done · ready for the next board", MUTED)
        if (panelView?.visibility == View.VISIBLE) togglePanel()
        toast("Overlay cleared")
    }

    private fun updateGridTouchability() {
        val view = gridView ?: return
        val params = gridParams ?: return
        val touchable = calibrating
        params.flags = if (touchable) {
            BASE_FLAGS
        } else {
            BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun scanBoard(thenFill: Boolean = false) {
        if (scanning) {
            setStatus("Already scanning…", CYAN)
            return
        }
        if (autoFilling) {
            setStatus("Auto-fill is running", CYAN)
            return
        }
        if (calibrating) {
            setStatus("Finish number-pad setup first", CYAN)
            return
        }
        val view = gridView ?: return
        if (screenW <= 0 || screenH <= 0) {
            setStatus("Screen capture is not ready", RED)
            return
        }
        val box = RectF(0f, 0f, screenW.toFloat(), screenH.toFloat())
        pendingFill = thenFill
        // Never let last game's answers linger over a new board.
        clearAnswers()
        // Get the menu out of the way so the solved digits are visible.
        if (panelView?.visibility == View.VISIBLE) togglePanel()
        scanning = true
        setStatus("Reading board…", CYAN)
        val startedAt = System.currentTimeMillis()

        val control = controlView
        view.visibility = View.INVISIBLE
        control?.visibility = View.INVISIBLE

        scope.launch {
            delay(90)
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
                        if (result?.error == null && result?.puzzle != null) break
                    }
                    attempt++
                    // A new game can still be animating its clues in. One extra
                    // capture a moment later turns that into a success instead
                    // of an error message.
                    if (attempt < 2) {
                        setStatus("Reading again…", CYAN)
                        delay(220)
                    }
                }

                val shot = bitmap
                val read = result
                val boxInImage = imageBox
                if (shot == null) {
                    setStatus("Capture failed. Try again.", RED)
                    return@launch
                }
                if (read == null || boxInImage == null) {
                    setStatus("Could not read the board", RED)
                    return@launch
                }
                if (read.error != null) {
                    setStatus(read.error, RED)
                    return@launch
                }
                val readPuzzle = read.puzzle
                if (readPuzzle == null) {
                    setStatus("Could not read the board", RED)
                    return@launch
                }

                val analysis = withContext(Dispatchers.Default) { SudokuSolver.analyze(readPuzzle) }
                if (analysis.solutions == 0) {
                    setStatus("No solution — a digit was misread. Scan again.", RED)
                    return@launch
                }
                if (analysis.solutions > 1) {
                    setStatus("Ambiguous board — a clue was misread. Scan again.", RED)
                    return@launch
                }
                val solved = analysis.solution
                if (solved == null) {
                    setStatus("Could not solve the board. Scan again.", RED)
                    return@launch
                }

                puzzle = readPuzzle
                solution = solved
                view.puzzle = readPuzzle
                view.solution = solved
                val renderRect = read.gridRect?.let { rect ->
                    val sx = screenW.toFloat() / shot.width.coerceAtLeast(1)
                    val sy = screenH.toFloat() / shot.height.coerceAtLeast(1)
                    RectF(rect.left * sx, rect.top * sy, rect.right * sx, rect.bottom * sy)
                } ?: box
                solutionRect = renderRect
                view.solutionRect = renderRect

                // Read the game's own pad whenever it is available. Its bounds
                // are exact and follow any layout change. Manual calibration is
                // kept only as a fallback for games that hide the pad from
                // accessibility.
                val gridBottomScreen = (
                    (read.gridRect?.bottom ?: boxInImage.bottom).toFloat() *
                        screenH / shot.height.coerceAtLeast(1)
                ).toInt()
                val livePad = AutoFillService.instance?.findNumberPad(gridBottomScreen)
                    ?.takeIf { it.size == 9 }
                val autoPad = if (livePad == null) {
                    withContext(Dispatchers.Default) {
                        reader.detectNumberPad(shot, read.gridRect ?: boxInImage)
                    }
                } else {
                    null
                }
                if (livePad != null) {
                    Log.d(
                        TAG,
                        "live pad: " + livePad.entries.joinToString {
                            "${it.key}@${it.value.x},${it.value.y}"
                        }
                    )
                }
                if (autoPad != null) {
                    Log.d(
                        TAG,
                        "auto pad: " + autoPad.entries.joinToString {
                            "${it.key}@${it.value.x},${it.value.y}"
                        }
                    )
                }
                when {
                    livePad != null -> {
                        if (!padManual) padPoints = livePad.toMutableMap()
                        setStatus("Solved in ${elapsed(startedAt)} · tap Fill", GREEN_BRIGHT)
                    }
                    autoPad != null && autoPad.size == 9 -> {
                        if (!padManual) {
                            padPoints = autoPad.toMutableMap()
                            padManual = false
                        }
                        setStatus("Solved in ${elapsed(startedAt)} · tap Fill", GREEN_BRIGHT)
                    }
                    padPoints.size == 9 -> {
                        setStatus("Solved in ${elapsed(startedAt)} · tap Fill", GREEN_BRIGHT)
                    }
                    else -> {
                        setStatus("Solved in ${elapsed(startedAt)} · tap Setup pad", GREEN_BRIGHT)
                    }
                }
                success = true
            } catch (t: Throwable) {
                setStatus("Read error: ${t.message ?: "unknown"}", RED)
            } finally {
                view.visibility = View.VISIBLE
                control?.visibility = View.VISIBLE
                scanning = false
                bitmap?.recycle()
                if (!success) {
                    pendingFill = false
                    openPanel()
                } else if (pendingFill) {
                    pendingFill = false
                    startFill()
                }
            }
        }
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

    /** Captures the game without the overlay, then restores the overlay. */
    private suspend fun captureClean(): Bitmap? {
        val view = gridView
        val control = controlView
        view?.visibility = View.INVISIBLE
        control?.visibility = View.INVISIBLE
        return try {
            // Give the compositor time to remove both overlay windows.
            delay(100)
            captureBitmap(fresh = true)
        } finally {
            view?.visibility = View.VISIBLE
            control?.visibility = View.VISIBLE
        }
    }

    private suspend fun captureBitmap(fresh: Boolean = true): Bitmap? = withContext(Dispatchers.IO) {
        captureMutex.withLock {
            val reader = imageReader ?: return@withLock null
            if (fresh) {
                // Drop the frame that was already queued before the overlay hid.
                reader.acquireLatestImage()?.close()
                delay(25)
            }
            var image: Image? = null
            var attempts = 0
            while (image == null && attempts < 6) {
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
        if (autoFilling) {
            setStatus("Fill is already running", CYAN)
            return
        }
        if (scanning) {
            setStatus("Wait for the scan to finish", CYAN)
            return
        }
        if (calibrating) {
            setStatus("Finish number-pad setup first", CYAN)
            return
        }
        if (AutoFillService.instance == null) {
            setStatus("Enable Accessibility, then tap Fill", RED)
            openPanel()
            return
        }
        // Always read the current board. That way a new game can never be
        // filled with the previous game's solution.
        setStatus("Checking board…", CYAN)
        scanBoard(thenFill = true)
    }

    private fun startFill() {
        val given = puzzle
        val solved = solution
        if (given == null || solved == null) {
            setStatus("Scan the board first", RED)
            openPanel()
            return
        }
        val accessibility = AutoFillService.instance
        if (accessibility == null) {
            setStatus("Enable Accessibility, then tap Fill", RED)
            openPanel()
            return
        }
        val gridBox = solutionRect ?: boxRect
        if (gridBox.width() < dp(90f) || gridBox.height() < dp(90f)) {
            setStatus("Scan the board first", RED)
            openPanel()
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

        val boardBottom = gridBox.bottom
        // The game's own button bounds are exact. Fall back to OCR/calibrated points.
        val livePad = accessibility.findNumberPad(boardBottom.toInt())
        if (livePad != null && livePad.size == 9) {
            Log.d(
                TAG,
                "live pad: " + livePad.entries.joinToString {
                    "${it.key}@${it.value.x},${it.value.y}"
                }
            )
        }
        // The game's own button bounds are exact, so they win. A manual
        // calibration is only used when accessibility cannot expose the pad.
        val usingLivePad = livePad != null && livePad.size == 9
        val pad: Map<Int, PointF> = when {
            usingLivePad -> livePad
            padPoints.size == 9 -> padPoints.toMap()
            else -> null
        } ?: run {
            setStatus("Number pad not found · tap Setup pad", CYAN)
            startPadCalibration()
            return
        }
        val padLooksWrong = pad.values.any { point ->
            point.x !in 0f..screenW.toFloat() ||
                point.y !in 0f..screenH.toFloat() ||
                point.y <= boardBottom + dp(6f)
        }
        if (padLooksWrong) {
            setStatus("Pad points look wrong · tap Setup pad", RED)
            openPanel()
            return
        }

        val box = RectF(gridBox)
        val total = empties.size
        // Collapse the panel so it never covers the board while Fill is working.
        if (panelView?.visibility == View.VISIBLE) togglePanel()
        autoFilling = true
        val startedAt = System.currentTimeMillis()
        setStatus("Fill 0/$total", CYAN)

        val params = controlParams
        val control = controlView
        if (params != null && control != null) {
            params.flags = BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            runCatching { windowManager.updateViewLayout(control, params) }
        }

        fillJob = scope.launch {
            var done = 0
            try {
                val liveMistakes = accessibility.readMistakes()
                var baseline = liveMistakes ?: readMistakesFromScreen(gridBox.top.toInt())
                val fastGuard = liveMistakes != null
                if (baseline != null && baseline >= 3) {
                    setStatus("No mistakes left · restart the game", RED)
                    openPanel()
                    return@launch
                }

                val cellW = box.width() / 9f
                val cellH = box.height() / 9f
                var currentPad = pad
                for ((index, value) in empties) {
                    // The pad can move when the game recomposes its bottom bar.
                    // Refresh the game's own bounds regularly instead of trusting
                    // one snapshot for the whole board.
                    if (usingLivePad && done > 0 && done % 6 == 0) {
                        val refreshed = accessibility.findNumberPad(boardBottom.toInt())
                        if (refreshed != null && refreshed.size == 9) {
                            currentPad = refreshed
                        }
                    }
                    val row = index / 9
                    val col = index % 9
                    val cellX = box.left + (col + 0.5f) * cellW
                    val cellY = box.top + (row + 0.5f) * cellH
                    if (!tapWithRetry(accessibility, cellX, cellY)) {
                        throw IllegalStateException("the system refused a tap")
                    }
                    // Let the game finish selecting the cell before the digit.
                    delay(180)
                    val padPoint = currentPad[value]
                        ?: throw IllegalStateException("no pad button for $value")
                    if (!tapWithRetry(accessibility, padPoint.x, padPoint.y)) {
                        throw IllegalStateException("the system refused a tap")
                    }
                    // Let the digit animation finish before the next cell tap.
                    delay(120)
                    done++
                    if (done % 3 == 0 || done == total) {
                        setStatus("Fill $done/$total", CYAN)
                    }

                    val shouldCheck = fastGuard || done % 2 == 0 || done == total
                    if (shouldCheck) {
                        val current = accessibility.readMistakes()
                            ?: readMistakesFromScreen(gridBox.top.toInt())
                        if (current != null) {
                            if (baseline == null) {
                                // The counter was unreadable at the start; use the
                                // first readable value as the reference.
                                baseline = current
                            } else if (current > baseline) {
                                withTimeoutOrNull(1500) { accessibility.clickUndo() }
                                // The solution is no longer trustworthy. Force a
                                // fresh scan so Fill cannot repeat the same mistake.
                                clearAnswers()
                                setStatus("Mistake $current/3 · undo tapped · scan again", RED)
                                toast("Mistake detected · undo tapped")
                                openPanel()
                                return@launch
                            }
                        }
                    }
                }

                // Final check: read the board back with the overlay hidden and
                // compare every cell that Fill was supposed to enter. If a tap
                // was lost and the cell is still empty, retry just that cell.
                setStatus("Checking filled board…", CYAN)
                val verifier = gridReader ?: GridReader(this@SolverService).also { gridReader = it }
                var verified = false
                var remaining: IntArray? = null
                for (round in 0 until 2) {
                    delay(if (round == 0) 180 else 220)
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
                    val wrong = mutableListOf<Int>()
                    for (i in 0 until 81) {
                        if (given[i] != 0) continue
                        if (readBack[i] != solved[i]) wrong.add(i)
                    }
                    if (wrong.isEmpty()) {
                        verified = true
                        break
                    }
                    if (round == 1) {
                        remaining = wrong.toIntArray()
                        break
                    }
                    val emptyCells = wrong.filter { readBack[it] == 0 }
                    if (emptyCells.isEmpty()) {
                        // A visible but different digit is reported, never
                        // overwritten, so the helper cannot create a mistake.
                        remaining = wrong.toIntArray()
                        break
                    }
                    setStatus("Retrying ${emptyCells.size} cell(s)…", CYAN)
                    if (usingLivePad) {
                        accessibility.findNumberPad(boardBottom.toInt())
                            ?.takeIf { it.size == 9 }
                            ?.let { currentPad = it }
                    }
                    for (i in emptyCells) {
                        val row = i / 9
                        val col = i % 9
                        val cellX = box.left + (col + 0.5f) * cellW
                        val cellY = box.top + (row + 0.5f) * cellH
                        if (!tapWithRetry(accessibility, cellX, cellY)) break
                        delay(180)
                        val point = currentPad[solved[i]] ?: break
                        if (!tapWithRetry(accessibility, point.x, point.y)) break
                        delay(120)
                    }
                }
                when {
                    verified -> {
                        setStatus(
                            "Filled & verified $total in ${elapsed(startedAt)}",
                            GREEN_BRIGHT
                        )
                    }
                    remaining != null -> {
                        val cells = remaining!!.take(3)
                            .joinToString(", ") { "R${it / 9 + 1}C${it % 9 + 1}" }
                        setStatus("Filled $total · check $cells", RED)
                        toast("Check the filled board")
                        openPanel()
                    }
                    else -> {
                        setStatus(
                            "Filled $total in ${elapsed(startedAt)} · not verified",
                            GREEN_BRIGHT
                        )
                    }
                }
            } catch (t: Throwable) {
                setStatus("Fill stopped: ${t.message ?: "failed"}", RED)
                toast("Fill stopped")
                openPanel()
            } finally {
                autoFilling = false
                if (params != null && control != null) {
                    params.flags = BASE_FLAGS
                    runCatching { windowManager.updateViewLayout(control, params) }
                }
            }
        }
    }

    /**
     * A gesture callback is occasionally lost while the game is animating. One
     * retry avoids stopping a fill for a tap that never reached the app.
     */
    private suspend fun tapWithRetry(accessibility: AutoFillService, x: Float, y: Float): Boolean {
        if (withTimeoutOrNull(1500) { accessibility.tap(x, y) } == true) return true
        delay(70)
        return withTimeoutOrNull(1500) { accessibility.tap(x, y) } == true
    }

    /** Tries the accessibility counter first, then a cheap OCR of the top strip. */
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
        setStatus("Tap the game's 1 button", CYAN)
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
            setStatus("Pad saved · tap Fill", GREEN_BRIGHT)
        } else {
            // Keep the previous pad instead of losing a good calibration.
            setStatus("Pad setup incomplete", RED)
        }
        pendingPad.clear()
        gridView?.calibrationPoints = emptyMap()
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

    private fun elapsed(startedAt: Long): String {
        return String.format(Locale.US, "%.1fs", (System.currentTimeMillis() - startedAt) / 1000.0)
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        isRunning = false
        fillJob?.cancel()
        scope.cancel()
        runCatching { virtualDisplay?.release() }
        runCatching { projection?.stop() }
        runCatching { imageReader?.close() }
        gridReader?.close()
        gridReader = null
        gridView?.let { runCatching { windowManager.removeView(it) } }
        controlView?.let { runCatching { windowManager.removeView(it) } }
        gridView = null
        controlView = null
        super.onDestroy()
    }
}
