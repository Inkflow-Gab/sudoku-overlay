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
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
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
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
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

        private val GREEN = 0xFF0E9F6E.toInt()
        private val GREEN_BRIGHT = 0xFF00E676.toInt()
        private val CYAN = 0xFF00E5FF.toInt()
        private val RED = 0xFFFF6B6B.toInt()
        private val MUTED = 0xFF93A4BC.toInt()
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
    private var hasBox = false
    private var puzzle: IntArray? = null
    private var solution: IntArray? = null
    private var solutionRect: RectF? = null

    private var adjustMode = false
    private var scanning = false
    private var autoFilling = false
    private var calibrating = false
    private var calibrationDigit = 0
    private var padPoints: MutableMap<Int, PointF> = mutableMapOf()
    private var fillJob: Job? = null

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
            windowManager.currentWindowMetrics.bounds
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
        if (!hasBox) {
            val top = screenH * 0.08f
            val bottom = screenH * 0.85f
            boxRect = RectF(0f, top, screenW.toFloat(), bottom)
            hasBox = true
        }

        val view = GridOverlayView(this).apply {
            box = boxRect
            adjustMode = false
            onBoxChanged = { updated ->
                boxRect = RectF(updated)
                hasBox = true
                if (this@SolverService.puzzle != null || this@SolverService.solution != null) {
                    this@SolverService.puzzle = null
                    this@SolverService.solution = null
                    this@SolverService.solutionRect = null
                    this.puzzle = null
                    this.solution = null
                    this.solutionRect = null
                    setStatus("Box moved — scan again.", MUTED)
                }
            }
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
            x = (screenW - dp(70f)).coerceAtLeast(dp(8f))
            y = dp(190f)
        }
        this.controlParams = controlParams
        windowManager.addView(control, controlParams)

        setStatus("Ready. Bubble → Adjust → Scan.", MUTED)
    }

    private fun buildControlView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP or Gravity.START
        }

        val bubble = TextView(this).apply {
            text = "9"
            textSize = 20f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(GREEN)
                setStroke(dp(2f), 0xCC00E5FF.toInt())
            }
            elevation = dp(8f).toFloat()
        }
        root.addView(
            bubble,
            LinearLayout.LayoutParams(dp(54f), dp(54f)).apply { rightMargin = dp(6f) }
        )

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14f).toFloat()
                setColor(0xF2101828.toInt())
                setStroke(dp(1f), 0x5522D3EE)
            }
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            visibility = View.GONE
        }
        panelView = panel

        val status = TextView(this).apply {
            text = "Ready"
            textSize = 10.5f
            setTextColor(MUTED)
            setLineSpacing(dp(1f).toFloat(), 1f)
            setPadding(dp(2f), 0, dp(2f), dp(6f))
        }
        statusLabel = status
        panel.addView(
            status,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val rowOne = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rowOne.addView(makeChip("Scan") { scanBoard() })
        rowOne.addView(makeChip("Adjust") { toggleAdjust() })
        panel.addView(rowOne, rowParams())

        val rowTwo = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rowTwo.addView(makeChip("Fill") { autoFill() })
        rowTwo.addView(makeChip("Pad") { startPadCalibration() })
        panel.addView(rowTwo, rowParams())

        val rowThree = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rowThree.addView(makeChip("Clear") { clearResult() })
        rowThree.addView(makeChip("Exit") { stopSelf() })
        panel.addView(rowThree, rowParams())

        root.addView(panel, LinearLayout.LayoutParams(dp(164f), LinearLayout.LayoutParams.WRAP_CONTENT))
        bubble.setOnTouchListener(makeDragListener(root))
        return root
    }

    private fun rowParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )

    private fun makeChip(label: String, onTap: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(9f).toFloat()
                setColor(0xFF22314A.toInt())
            }
            isClickable = true
            setOnClickListener { onTap() }
            setPadding(dp(4f), dp(8f), dp(4f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { setMargins(dp(2f), dp(2f), dp(2f), dp(2f)) }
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
                        if (dragged) {
                            clampControl(params, root)
                            runCatching { windowManager.updateViewLayout(root, params) }
                        } else {
                            togglePanel()
                        }
                        return true
                    }

                    MotionEvent.ACTION_CANCEL -> return true
                }
                return false
            }
        }
    }

    private fun clampControl(params: WindowManager.LayoutParams, root: View) {
        val width = if (root.width > 0) root.width else dp(230f)
        val height = if (root.height > 0) root.height else dp(220f)
        params.x = params.x.coerceIn(0, (screenW - width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (screenH - height).coerceAtLeast(0))
    }

    private fun togglePanel() {
        val panel = panelView ?: return
        panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        val root = controlView ?: return
        root.post {
            val params = controlParams ?: return@post
            clampControl(params, root)
            runCatching { windowManager.updateViewLayout(root, params) }
        }
    }

    private fun setStatus(text: String, color: Int = MUTED) {
        statusLabel?.text = text
        statusLabel?.setTextColor(color)
    }

    private fun updateGridTouchability() {
        val view = gridView ?: return
        val params = gridParams ?: return
        val touchable = adjustMode || calibrating
        params.flags = if (touchable) {
            BASE_FLAGS
        } else {
            BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun toggleAdjust() {
        if (scanning || autoFilling) {
            setStatus("Wait for the current action", CYAN)
            return
        }
        if (calibrating) {
            setStatus("Finish number-pad setup first", CYAN)
            return
        }
        adjustMode = !adjustMode
        gridView?.adjustMode = adjustMode
        updateGridTouchability()
        if (adjustMode) {
            setStatus("Drag the box / corner dots, then tap Adjust.", CYAN)
        } else {
            setStatus("Box saved. Tap Scan.", MUTED)
        }
    }

    private fun clearResult() {
        if (autoFilling) {
            setStatus("Auto-fill is running", CYAN)
            return
        }
        puzzle = null
        solution = null
        solutionRect = null
        gridView?.puzzle = null
        gridView?.solution = null
        gridView?.solutionRect = null
        setStatus("Cleared", MUTED)
    }

    private fun scanBoard() {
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
        if (adjustMode) {
            setStatus("Tap Adjust to lock the box first", CYAN)
            return
        }
        val view = gridView ?: return
        if (!hasBox || boxRect.width() < dp(90f)) {
            setStatus("Tap Adjust and draw the grid box first", RED)
            return
        }
        val box = RectF(boxRect)
        scanning = true
        setStatus("Reading board…", CYAN)
        val startedAt = System.currentTimeMillis()

        val control = controlView
        view.visibility = View.INVISIBLE
        control?.visibility = View.INVISIBLE

        scope.launch {
            delay(320)
            val bitmap = try {
                captureBitmap()
            } catch (_: Throwable) {
                null
            }
            view.visibility = View.VISIBLE
            control?.visibility = View.VISIBLE

            if (bitmap == null) {
                scanning = false
                setStatus("Capture failed. Try again.", RED)
                return@launch
            }

            try {
                val imageBox = scaleBoxToImage(box, bitmap.width, bitmap.height)
                val reader = gridReader ?: GridReader(this@SolverService).also { gridReader = it }
                val result = withContext(Dispatchers.Default) { reader.read(bitmap, imageBox) }
                if (result.error != null) {
                    setStatus(result.error, RED)
                    return@launch
                }
                val readPuzzle = result.puzzle
                if (readPuzzle == null) {
                    setStatus("Could not read the board", RED)
                    return@launch
                }
                val solved = withContext(Dispatchers.Default) { SudokuSolver.solve(readPuzzle) }
                if (solved == null) {
                    setStatus("No solution — a digit was misread. Adjust and rescan.", RED)
                    return@launch
                }

                puzzle = readPuzzle
                solution = solved
                view.puzzle = readPuzzle
                view.solution = solved
                val renderRect = result.gridRect?.let { rect ->
                    val sx = screenW.toFloat() / bitmap.width.coerceAtLeast(1)
                    val sy = screenH.toFloat() / bitmap.height.coerceAtLeast(1)
                    RectF(rect.left * sx, rect.top * sy, rect.right * sx, rect.bottom * sy)
                } ?: box
                solutionRect = renderRect
                view.solutionRect = renderRect

                val autoPad = withContext(Dispatchers.Default) {
                    reader.detectNumberPad(bitmap, result.gridRect ?: imageBox)
                }
                when {
                    autoPad != null && autoPad.size == 9 -> {
                        padPoints = autoPad.toMutableMap()
                        setStatus("Solved in ${elapsed(startedAt)} · pad found · tap Fill", GREEN_BRIGHT)
                    }
                    padPoints.size == 9 -> {
                        setStatus("Solved in ${elapsed(startedAt)} · saved pad · tap Fill", GREEN_BRIGHT)
                    }
                    else -> {
                        setStatus("Solved in ${elapsed(startedAt)} · tap Pad to set buttons", GREEN_BRIGHT)
                    }
                }
            } catch (t: Throwable) {
                setStatus("Read error: ${t.message ?: "unknown"}", RED)
            } finally {
                scanning = false
                bitmap.recycle()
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

    private suspend fun captureBitmap(): Bitmap? = withContext(Dispatchers.IO) {
        captureMutex.withLock {
            val reader = imageReader ?: return@withLock null
            reader.acquireLatestImage()?.close()
            delay(180)
            var image: Image? = null
            var attempts = 0
            while (image == null && attempts < 10) {
                image = reader.acquireLatestImage()
                if (image == null) delay(70)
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
            setStatus("Auto-fill is already running", CYAN)
            return
        }
        if (scanning) {
            setStatus("Wait for the scan to finish", CYAN)
            return
        }
        if (adjustMode) {
            setStatus("Lock the grid box first", CYAN)
            return
        }
        if (calibrating) {
            setStatus("Finish number-pad setup first", CYAN)
            return
        }
        val given = puzzle
        val solved = solution
        if (given == null || solved == null) {
            setStatus("Scan a board first", RED)
            return
        }
        if (padPoints.size != 9) {
            setStatus("Let's set up the number pad: tap the 1 button next.", CYAN)
            startPadCalibration()
            return
        }
        val accessibility = AutoFillService.instance
        if (accessibility == null) {
            setStatus("Enable Accessibility for Sudoku Overlay, then tap Fill.", RED)
            return
        }
        val gridBox = solutionRect ?: boxRect
        if (gridBox.width() < dp(90f)) {
            setStatus("Scan the board first", RED)
            return
        }

        val empties = mutableListOf<Pair<Int, Int>>()
        for (i in 0 until 81) {
            if (given[i] == 0 && solved[i] != 0) empties.add(i to solved[i])
        }
        if (empties.isEmpty()) {
            setStatus("Nothing left to fill", MUTED)
            return
        }

        val box = RectF(gridBox)
        val pad = padPoints.toMap()
        val total = empties.size
        autoFilling = true
        val startedAt = System.currentTimeMillis()
        setStatus("Auto-fill: 0/$total", CYAN)

        val params = controlParams
        params?.flags = BASE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        params?.let { runCatching { windowManager.updateViewLayout(controlView, it) } }

        fillJob = scope.launch {
            var done = 0
            try {
                val cellW = box.width() / 9f
                val cellH = box.height() / 9f
                for ((index, value) in empties) {
                    val row = index / 9
                    val col = index % 9
                    val cellX = box.left + (col + 0.5f) * cellW
                    val cellY = box.top + (row + 0.5f) * cellH
                    val cellTapped = withTimeoutOrNull(1500) {
                        accessibility.tap(cellX, cellY)
                    } ?: false
                    if (!cellTapped) {
                        throw IllegalStateException("the system refused a tap")
                    }
                    delay(140)
                    val padPoint = pad[value]
                        ?: throw IllegalStateException("no saved pad button for $value")
                    val padTapped = withTimeoutOrNull(1500) {
                        accessibility.tap(padPoint.x, padPoint.y)
                    } ?: false
                    if (!padTapped) {
                        throw IllegalStateException("the system refused a tap")
                    }
                    delay(90)
                    done++
                    if (done % 3 == 0) setStatus("Auto-fill: $done/$total", CYAN)
                }
                if (done == total) {
                    setStatus("Auto-fill done: $total cells in ${elapsed(startedAt)}", GREEN_BRIGHT)
                } else {
                    setStatus("Auto-fill stopped at $done/$total", MUTED)
                }
            } catch (t: Throwable) {
                setStatus("Auto-fill error: ${t.message ?: "failed"}", RED)
            } finally {
                autoFilling = false
                params?.flags = BASE_FLAGS
                params?.let { runCatching { windowManager.updateViewLayout(controlView, it) } }
            }
        }
    }

    private fun startPadCalibration() {
        if (scanning || autoFilling) {
            setStatus("Wait for the current action", CYAN)
            return
        }
        val view = gridView ?: return
        adjustMode = false
        view.adjustMode = false
        calibrating = true
        calibrationDigit = 1
        padPoints.clear()
        view.calibrationMode = true
        view.calibrationDigit = 1
        view.calibrationPoints = emptyMap()
        updateGridTouchability()
        setStatus("Pad setup: tap the '1' button in the game.", CYAN)
    }

    private fun handlePadTap(digit: Int, x: Float, y: Float) {
        if (!calibrating) return
        padPoints[digit] = PointF(x, y)
        gridView?.calibrationPoints = padPoints.toMap()
        if (digit < 9) {
            val next = digit + 1
            calibrationDigit = next
            gridView?.calibrationDigit = next
            setStatus("Saved $digit. Now tap the '$next' button.", CYAN)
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
        if (padPoints.size == 9) {
            savePad()
            setStatus("Number pad saved. Tap Fill to auto-play.", GREEN_BRIGHT)
        } else {
            setStatus("Pad setup incomplete — tap Pad to retry.", RED)
        }
    }

    private fun savePad() {
        val editor = getSharedPreferences(PAD_PREFS, MODE_PRIVATE).edit()
        editor.putInt("screen_w", screenW)
        editor.putInt("screen_h", screenH)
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
            return
        }
        val loaded = mutableMapOf<Int, PointF>()
        for (digit in 1..9) {
            val x = prefs.getFloat("p${digit}x", -1f)
            val y = prefs.getFloat("p${digit}y", -1f)
            if (x >= 0 && y >= 0) loaded[digit] = PointF(x, y)
        }
        if (loaded.size == 9) padPoints = loaded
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
