package com.inkflow.sudokuoverlay

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        private const val REQ_CAPTURE = 1001
        private const val REQ_NOTIFICATIONS = 1002

        private val BG = 0xFF0B1220.toInt()
        private val CARD = 0xFF121B2E.toInt()
        private val CARD_STROKE = 0x3338BDF8
        private val GREEN = 0xFF0E9F6E.toInt()
        private val GREEN_BRIGHT = 0xFF00E676.toInt()
        private val CYAN = 0xFF00E5FF.toInt()
        private val TEXT = 0xFFE6EDF7.toInt()
        private val MUTED = 0xFF93A4BC.toInt()
        private val RED = 0xFFFF6B6B.toInt()
        private val SLATE = 0xFF334155.toInt()
    }

    private lateinit var overlayStatus: TextView
    private lateinit var autoFillStatus: TextView
    private lateinit var serviceStatus: TextView
    private lateinit var overlayButton: Button
    private lateinit var autoFillButton: Button
    private lateinit var startButton: Button
    private lateinit var stopButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        setContentView(buildUi())

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22f), dp(28f), dp(22f), dp(40f))
        }
        scroll.addView(
            root,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        root.addView(TextView(this).apply {
            text = "Sudoku Overlay"
            textSize = 30f
            setTextColor(TEXT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })

        root.addView(TextView(this).apply {
            text = "Scan · solve · show · auto-fill"
            textSize = 14f
            setTextColor(CYAN)
            setPadding(0, dp(4f), 0, dp(10f))
        })

        root.addView(TextView(this).apply {
            text = "A floating scanner reads the Sudoku board from your screen and solves it offline. Green answers are painted over the empty cells. If you enable Accessibility, the Fill button can also tap the board for you."
            textSize = 14f
            setTextColor(MUTED)
            setLineSpacing(dp(3f).toFloat(), 1f)
        })

        val setup = card()
        root.addView(setup)

        overlayStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(MUTED)
        }
        setup.addView(overlayStatus, mmpw())

        overlayButton = button("1 · Grant floating overlay permission", GREEN) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Throwable) {
                toast("Could not open overlay settings")
            }
        }
        setup.addView(overlayButton, mmpw(top = 10))

        autoFillStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(MUTED)
            setPadding(0, dp(12f), 0, 0)
        }
        setup.addView(autoFillStatus, mmpw())

        autoFillButton = button("Enable auto-fill (optional)", SLATE) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                toast("Find Sudoku Overlay and turn it on")
            } catch (_: Throwable) {
                toast("Open Settings → Accessibility → Sudoku Overlay")
            }
        }
        setup.addView(autoFillButton, mmpw(top = 8))

        startButton = button("2 · Start overlay", GREEN) { startCapture() }
        setup.addView(startButton, mmpw(top = 14))

        stopButton = button("Stop overlay", SLATE) {
            stopService(Intent(this, SolverService::class.java))
            refresh()
        }
        setup.addView(stopButton, mmpw(top = 8))

        serviceStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(MUTED)
            setPadding(0, dp(12f), 0, 0)
        }
        setup.addView(serviceStatus)

        root.addView(sectionTitle("How to use"))
        root.addView(stepCard("1", "Start & position the bubble", "Allow screen capture and choose Entire screen. Drag the bubble anywhere — it snaps neatly to the nearest edge. Tap it to open or close the compact menu beside it."))
        root.addView(stepCard("2", "Scan", "Tap the bubble → Scan. It finds the 9×9 grid automatically on Sudoku.com / Easybrain (light or dark) and other standard boards, ignores highlights and pencil notes, checks for a unique solution, then paints green answers in each empty cell."))
        root.addView(stepCard("3", "Fill answers (optional)", "Enable Sudoku Overlay in Accessibility, then tap Fill answers. It re-reads the live board first, finds the game's number pad (below or beside the board) and watches the mistake counter. Tap the bubble anytime for Stop fill. If the pad isn't exposed to Accessibility, tap Pad and touch the game's 1–9 buttons once."))
        root.addView(stepCard("4", "Clear for the next puzzle", "Tap Clear when starting a new game to remove painted answers without losing your pad setup. Exit closes the overlay completely."))

        root.addView(sectionTitle("Good to know"))
        root.addView(note(
            "• Works with selected-cell / row / column highlights, blue player digits vs dark givens, thick 3×3 borders, faint inner lines and missing outer borders.\n" +
            "• v1.8 reads crisp digit shapes first (often well under a second) and only calls OCR for uncertain cells; Fill taps faster and checks accessibility trees off the main thread.\n" +
            "• Highlights, blue player digits and thick 3×3 borders are handled per cell; strict scans reject conflicts or ambiguous boards instead of guessing.\n" +
            "• Fill answers re-reads the board every time, fills cell by cell and checks the result afterward, retrying cells that stayed empty.\n" +
            "• If the mistake counter goes up, Fill stops immediately and taps Undo.\n" +
            "• Pencil notes are ignored automatically, but turning Notes / Auto-notes off gives the cleanest scan.\n" +
            "• Keep the whole board on screen while scanning; after rotating the phone, tap Scan once more.\n" +
            "• Everything runs on-device. No network permission, no accounts, no ads."
        ))

        root.addView(TextView(this).apply {
            text = "Sudoku Overlay v1.8 · built by Inkflow-Gab · open source on GitHub, APK built by GitHub Actions."
            textSize = 12f
            setTextColor(0xFF64748B.toInt())
            setPadding(0, dp(20f), 0, 0)
        })

        return scroll
    }

    private fun refresh() {
        val canOverlay = Settings.canDrawOverlays(this)
        val accessibility = AutoFillService.isServiceEnabled(this)
        val running = SolverService.isRunning

        overlayStatus.text = if (canOverlay) {
            "✓ Floating overlay is allowed"
        } else {
            "Floating overlay permission is needed."
        }
        overlayStatus.setTextColor(if (canOverlay) GREEN_BRIGHT else RED)

        overlayButton.isEnabled = !canOverlay
        overlayButton.alpha = if (canOverlay) 0.6f else 1f
        overlayButton.text = if (canOverlay) {
            "✓ Overlay permission granted"
        } else {
            "1 · Grant floating overlay permission"
        }

        autoFillStatus.text = if (accessibility) {
            "✓ Auto-fill is enabled (Accessibility service)"
        } else {
            "Optional: enable auto-fill to let the app tap the board for you."
        }
        autoFillStatus.setTextColor(if (accessibility) GREEN_BRIGHT else MUTED)
        autoFillButton.text = if (accessibility) {
            "Auto-fill enabled · manage in Settings"
        } else {
            "Enable auto-fill (optional)"
        }

        startButton.isEnabled = canOverlay && !running
        startButton.alpha = if (startButton.isEnabled) 1f else 0.55f
        startButton.text = if (running) "Overlay is running" else "2 · Start overlay"
        stopButton.visibility = if (running) View.VISIBLE else View.GONE

        serviceStatus.text = when {
            running -> "Floating bubble is active. Switch to your Sudoku app."
            !canOverlay -> "Grant the overlay permission to continue."
            else -> "Ready when you are."
        }
    }

    private fun startCapture() {
        if (!Settings.canDrawOverlays(this)) {
            toast("Grant the floating overlay permission first")
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            toast("Screen capture permission is required")
            return
        }
        val intent = Intent(this, SolverService::class.java)
            .setAction(SolverService.ACTION_START)
            .putExtra(SolverService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(SolverService.EXTRA_RESULT_DATA, data)
        try {
            startForegroundService(intent)
            serviceStatus.text = "Starting floating overlay…"
        } catch (t: Throwable) {
            toast("Could not start overlay: ${t.message}")
        }
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Float, stroke: Int? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (stroke != null) setStroke(dp(1f), stroke)
        }
    }

    private fun card(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 18f, CARD_STROKE)
            setPadding(dp(16f), dp(16f), dp(16f), dp(16f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18f) }
        }
    }

    private fun button(label: String, background: Int, onTap: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            this.background = rounded(background, 14f)
            backgroundTintList = null
            stateListAnimator = null
            elevation = 0f
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            setOnClickListener { onTap() }
        }
    }

    private fun sectionTitle(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 12f
            letterSpacing = 0.12f
            setTextColor(CYAN)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(26f), 0, dp(10f))
        }
    }

    private fun stepCard(number: String, title: String, body: String): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(CARD, 16f)
            setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8f) }
        }
        val badge = TextView(this).apply {
            text = number
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(GREEN, 12f)
            layoutParams = LinearLayout.LayoutParams(dp(30f), dp(30f)).apply {
                marginEnd = dp(12f)
            }
        }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(TextView(this).apply {
            text = title
            textSize = 14f
            setTextColor(TEXT)
            typeface = Typeface.DEFAULT_BOLD
        })
        column.addView(TextView(this).apply {
            text = body
            textSize = 13f
            setTextColor(MUTED)
            setLineSpacing(dp(2f).toFloat(), 1f)
            setPadding(0, dp(3f), 0, 0)
        })
        card.addView(badge)
        card.addView(
            column,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        return card
    }

    private fun note(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(MUTED)
            setLineSpacing(dp(3f).toFloat(), 1f)
            background = rounded(CARD, 16f)
            setPadding(dp(16f), dp(16f), dp(16f), dp(16f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun mmpw(top: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(top.toFloat()) }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
