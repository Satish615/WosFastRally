package com.example.wosfastrally

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** Minimal persistent Auto Deploy overlay. */
class RallyService : AccessibilityService() {
    private var wm: WindowManager? = null
    private var panel: LinearLayout? = null
    private val idleAlpha = 0.5f
    private val fadePanel = Runnable {
        panel?.animate()?.alpha(idleAlpha)?.setDuration(200L)?.start()
    }
    private var params: WindowManager.LayoutParams? = null
    private val slotViews = mutableMapOf<Int, TextView>()
    private var status: TextView? = null
    private var bodyPanel: LinearLayout? = null
    private var collapseControl: TextView? = null
    private var dragHandle: TextView? = null
    private var collapsed = false
    private var detectionArmed = false
    private var targetAutoArmed = false
    private var targetAutoButton: TextView? = null
    private var waitingForDeployExit = false
    private var deployExitMisses = 0
    private var lastAutoDeployNs = 0L
    private var latencyReport: TextView? = null
    private var screenshotInFlight = false
    private val targetRetry = Runnable { if (targetAutoArmed) probeFormation("target-retry") }
    private var lastProbeMs = 0L
    private var referenceButton: TextView? = null
    private var referencePixels: IntArray? = null
    private var referenceCaptureInFlight = false
    private val mainHandler = Handler(Looper.getMainLooper())
    // Normalized formation centers. F4 follows the spacing between F5 and F6.
    private val formationX = linkedMapOf(4 to 0.40f, 5 to 0.50f, 6 to 0.60f, 7 to 0.705f)
    private fun panelWidth() = dp(if (collapsed) 34 else 132)
    private var selected = 7
    private var testing = false
    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun background(color: Int, radius: Int = 12): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        removePanel()
        val prefs = getSharedPreferences("config", MODE_PRIVATE)
        selected = prefs.getInt("activeFormation", 7).takeIf { it in formationX } ?: 7
        collapsed = prefs.getBoolean("collapsed", false)
        detectionArmed = false
        // Old Deploy reference was accidentally captured on Target. Invalidate it.
        if (!prefs.getBoolean("invalidDeployReferenceClearedV12", false)) {
            prefs.edit().remove("deployTitleReference")
                .putBoolean("invalidDeployReferenceClearedV12", true).apply()
        }
        referencePixels = loadReference()
        targetAutoArmed = prefs.getBoolean("persistentAutoDeploy", false) && referencePixels != null
        detectionArmed = targetAutoArmed
        waitingForDeployExit = false
        deployExitMisses = 0
        if (!Settings.canDrawOverlays(this)) {
            Log.w("WosFastRally", "Overlay permission missing")
            return
        }
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        // Observe the whole gesture without replacing child click or drag listeners.
        val root = object : LinearLayout(this@RallyService) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        mainHandler.removeCallbacks(fadePanel)
                        animate().cancel()
                        alpha = 1f
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (gameActiveNow) mainHandler.postDelayed(fadePanel, 1500L)
                    }
                }
                return super.dispatchTouchEvent(event)
            }
        }.apply {
            // Handle touches on empty padding so the panel also receives their UP.
            isClickable = true
            alpha = idleAlpha
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = background(Color.rgb(24, 37, 47))
        }
        val handle = TextView(this).apply {
            text = "☰ WOS"
            setTextColor(Color.WHITE)
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dp(3), dp(2), dp(3), dp(2))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        header.addView(handle, LinearLayout.LayoutParams(0, dp(22), 1f))
        val toggle = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            isClickable = true
            setOnClickListener {
                collapsed = !collapsed
                prefs.edit().putBoolean("collapsed", collapsed).apply()
                updateCollapsed()
            }
        }
        header.addView(toggle, LinearLayout.LayoutParams(dp(28), dp(22)))
        collapseControl = toggle
        dragHandle = handle
        root.addView(header)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bodyPanel = body
        root.addView(body)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (slot in formationX.keys) {
            val view = TextView(this).apply {
                text = "F$slot"
                textSize = 11f
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                isClickable = true
                isFocusable = true
                contentDescription = "Select formation F$slot"
                setOnClickListener {
                    selected = slot
                    prefs.edit().putInt("activeFormation", slot).apply()
                    refreshSelection()
                    Log.i("WosFastRally", "Selected F$slot at ${SystemClock.elapsedRealtimeNanos()}")
                }
            }
            val lp = LinearLayout.LayoutParams(0, dp(26), 1f)
            if (row.childCount > 0) lp.leftMargin = dp(2)
            row.addView(view, lp)
            slotViews[slot] = view
        }
        body.addView(row)
        status = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 9f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, 0)
        }
        body.addView(status)
        val autoTarget = TextView(this).apply {
            text = if (targetAutoArmed) "AUTO: ON" else "AUTO: OFF"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = background(if (targetAutoArmed) Color.rgb(22, 117, 72) else Color.rgb(140, 65, 40))
            isClickable = true
            setOnClickListener {
                if (targetAutoArmed) {
                    targetAutoArmed = false
                    detectionArmed = false
                    waitingForDeployExit = false
                    deployExitMisses = 0
                    mainHandler.removeCallbacks(targetRetry)
                    getSharedPreferences("config", MODE_PRIVATE).edit()
                        .putBoolean("persistentAutoDeploy", false).apply()
                    text = "AUTO: OFF"
                    background = background(Color.rgb(140, 65, 40))
                    status?.text = "Auto Deploy disabled"
                } else if (referencePixels == null) {
                    status?.text = "Tap SAVE REF first"
                } else {
                    targetAutoArmed = true
                    waitingForDeployExit = false
                    deployExitMisses = 0
                    detectionArmed = true
                    getSharedPreferences("config", MODE_PRIVATE).edit()
                        .putBoolean("persistentAutoDeploy", true).apply()
                    text = "AUTO: ON"
                    background = background(Color.rgb(22, 117, 72))
                    status?.text = "Auto ON • Match ≥96%"
                    probeFormation("auto-deploy-enabled")
                }
            }
        }
        val timingView = TextView(this).apply {
            text = "Last auto timing: awaiting deployment"
            textSize = 10f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(5), dp(4), dp(5))
        }
        latencyReport = timingView
        // Timing stays available in logcat without taking overlay space.
        targetAutoButton = autoTarget
        // Start detection only after confirming the foreground window.
        body.addView(autoTarget, LinearLayout.LayoutParams(-1, dp(24)).apply { topMargin = dp(2) })
        val reference = TextView(this).apply {
            text = if (referencePixels != null) "REF: SAVED ✓" else "SAVE REF"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = background(Color.rgb(70, 82, 94))
            isClickable = true
            setOnClickListener { captureTitleReference() }
        }
        referenceButton = reference
        body.addView(reference, LinearLayout.LayoutParams(-1, dp(24)).apply { topMargin = dp(2) })
        refreshSelection()
        updateCollapsed()
        val windowParams = WindowManager.LayoutParams(
            panelWidth(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("overlayX", dp(12))
            y = prefs.getInt("overlayY", dp(160))
        }
        params = windowParams
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        handle.setOnTouchListener { _: View, event: MotionEvent ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX; downRawY = event.rawY
                    startX = windowParams.x; startY = windowParams.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    windowParams.x = (startX + event.rawX - downRawX).roundToInt().coerceAtLeast(0)
                    windowParams.y = (startY + event.rawY - downRawY).roundToInt().coerceAtLeast(0)
                    wm?.updateViewLayout(root, windowParams)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    prefs.edit().putInt("overlayX", windowParams.x).putInt("overlayY", windowParams.y).apply()
                    true
                }
                else -> false
            }
        }
        var squareDownX = 0f
        var squareDownY = 0f
        var squareStartX = 0
        var squareStartY = 0
        var squareDragged = false
        toggle.setOnTouchListener { v, event ->
            if (!collapsed) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    squareDownX = event.rawX
                    squareDownY = event.rawY
                    squareStartX = windowParams.x
                    squareStartY = windowParams.y
                    squareDragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(event.rawX - squareDownX) > dp(7) ||
                        kotlin.math.abs(event.rawY - squareDownY) > dp(7)) squareDragged = true
                    if (squareDragged) {
                        windowParams.x = (squareStartX + event.rawX - squareDownX).roundToInt().coerceAtLeast(0)
                        windowParams.y = (squareStartY + event.rawY - squareDownY).roundToInt().coerceAtLeast(0)
                        wm?.updateViewLayout(root, windowParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (squareDragged) {
                        prefs.edit().putInt("overlayX", windowParams.x)
                            .putInt("overlayY", windowParams.y).apply()
                    } else v.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
        root.visibility = View.GONE
        try {
            wm?.addView(root, windowParams)
            panel = root
            updateCollapsed()
            setGameActive(gameIsForeground())
        }
        catch (e: Exception) { Log.e("WosFastRally", "Unable to add overlay", e) }
    }

    private fun refreshSelection() {
        slotViews.forEach { (slot, view) ->
            val active = slot == selected
            view.background = background(if (active) Color.rgb(22, 147, 78) else Color.rgb(75, 87, 99))
            view.isSelected = active
        }
        status?.text = "F$selected • Auto ${if (targetAutoArmed) "ON" else "OFF"}"
        if (collapsed) collapseControl?.text = "F$selected"
    }

    private fun updateCollapsed() {
        bodyPanel?.visibility = if (collapsed) View.GONE else View.VISIBLE
        dragHandle?.visibility = if (collapsed) View.GONE else View.VISIBLE
        collapseControl?.apply {
            text = if (collapsed) "F$selected" else "−"
            textSize = if (collapsed) 12f else 14f
            contentDescription = if (collapsed) "Expand overlay, F$selected" else "Collapse overlay"
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                width = dp(if (collapsed) 30 else 28)
                height = dp(if (collapsed) 30 else 22)
            }
        }
        params?.let { p ->
            p.width = panelWidth()
            panel?.let { view ->
                try { wm?.updateViewLayout(view, p) } catch (_: Exception) {}
            }
        }
    }

    private data class DeployTiming(val screenshotStartNs: Long, val screenshotEndNs: Long, val matchEndNs: Long)
    private fun ms(a: Long, b: Long) = (b - a).coerceAtLeast(0L) / 1_000_000L
    private fun selectAndDeploy(timing: DeployTiming? = null) {
        if (testing) return
        val token = session
        if (!inGame(token)) {
            status?.text = "WOS not detected; no taps sent"
            return
        }
        val width = resources.displayMetrics.widthPixels.toFloat()
        val height = resources.displayMetrics.heightPixels.toFloat()
        val formation = selected
        testing = true
        val selectStartNs = SystemClock.elapsedRealtimeNanos()
        status?.text = "Selecting F$formation..."
        sendTap(width * formationX.getValue(formation),
            height * 0.119f, onSuccess = {
                val selectDoneNs = SystemClock.elapsedRealtimeNanos()
                // Delay starts only after Android reports the formation gesture completed.
                mainHandler.postDelayed({
                    if (!inGame(token)) {
                        testing = false
                        status?.text = "Game not detected; Deploy cancelled"
                        return@postDelayed
                    }
                    val deployStartNs = SystemClock.elapsedRealtimeNanos()
                    status?.text = "Sending Deploy..."
                    sendTap(width * 0.76f, height * 0.95f, onSuccess = {
                        testing = false
                        status?.text = "F$formation + Deploy gestures completed"
                        val doneNs = SystemClock.elapsedRealtimeNanos()
                        if (timing != null) {
                            val report = "Capture ${ms(timing.screenshotStartNs, timing.screenshotEndNs)}ms" +
                                " | Match ${ms(timing.screenshotEndNs, timing.matchEndNs)}ms" +
                                " | Select ${ms(selectStartNs, selectDoneNs)}ms" +
                                " | Wait ${ms(selectDoneNs, deployStartNs)}ms" +
                                " | Deploy ${ms(deployStartNs, doneNs)}ms" +
                                " | Total ${ms(timing.screenshotStartNs, doneNs)}ms"
                            latencyReport?.text = report
                            Log.i("WosFastRally", "LATENCY $report")
                        }
                    }, onFailure = {
                        testing = false
                        status?.text = "Deploy gesture cancelled/rejected"
                    })
                }, 200L)
            }, onFailure = {
                testing = false
                status?.text = "Formation gesture failed; Deploy skipped"
            })
    }

    private fun sendTap(x: Float, y: Float, onSuccess: () -> Unit, onFailure: () -> Unit) {
        val gestureSession = session
        if (!inGame(gestureSession)) return onFailure()
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(
                Path().apply { moveTo(x, y) }, 0L, 65L))
            .build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (gestureSession == session) onSuccess()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (gestureSession == session) onFailure()
            }
        }, Handler(Looper.getMainLooper()))
        if (!accepted) onFailure()
    }

    private var gameActiveNow = false
    private var session = 0L

    private fun gameIsForeground() =
        rootInActiveWindow?.packageName?.toString() == "com.gof.global"

    private fun inGame(token: Long) =
        token == session && gameActiveNow && gameIsForeground()

    private fun setGameActive(active: Boolean) {
        if (gameActiveNow == active) return
        gameActiveNow = active
        session++
        panel?.apply {
            animate().cancel()
            alpha = idleAlpha
            visibility = if (active) View.VISIBLE else View.GONE
        }
        mainHandler.removeCallbacksAndMessages(null)
        testing = false
        if (active) scheduleTargetRetry(400L)
    }

    // Fixed-size normalized crop of the top-left title, excluding the back arrow.
    // A reference must be captured on this device on the actual Deploy-title screen.
    private fun titleSamples(bitmap: android.graphics.Bitmap): IntArray {
        val readable = if (bitmap.config == android.graphics.Bitmap.Config.HARDWARE)
            bitmap.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException("Cannot copy screenshot")
        else bitmap
        try {
        val result = IntArray(32 * 12)
        for (y in 0 until 12) for (x in 0 until 32) {
            val px = ((0.125f + (x + 0.5f) / 32f * 0.29f) * readable.width)
                .toInt().coerceIn(0, readable.width - 1)
            val py = ((0.039f + (y + 0.5f) / 12f * 0.047f) * readable.height)
                .toInt().coerceIn(0, readable.height - 1)
            result[y * 32 + x] = readable.getPixel(px, py) and 0x00ffffff
        }
        return result
        } finally { if (readable !== bitmap) readable.recycle() }
    }

    private fun compareTitle(reference: IntArray, current: IntArray): Float {
        if (reference.size != current.size) return 0f
        var difference = 0L
        for (i in reference.indices) {
            val a = reference[i]
            val b = current[i]
            difference += kotlin.math.abs((a shr 16 and 255) - (b shr 16 and 255))
            difference += kotlin.math.abs((a shr 8 and 255) - (b shr 8 and 255))
            difference += kotlin.math.abs((a and 255) - (b and 255))
        }
        return 1f - difference.toFloat() / (reference.size * 765f)
    }

    private fun loadReference(): IntArray? {
        val encoded = getSharedPreferences("config", MODE_PRIVATE)
            .getString("deployTitleReference", null) ?: return null
        return try {
            encoded.split(",").map { it.toInt() }.toIntArray()
                .takeIf { it.size == 32 * 12 }
        } catch (_: Exception) { null }
    }

    private fun captureTitleReference() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            rootInActiveWindow?.packageName?.toString() != "com.gof.global") {
            status?.text = "Open WOS Deploy-title screen first"
            return
        }
        val captureSession = session
        if (!inGame(captureSession)) return
        try {
            takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        try {
                            if (!inGame(captureSession)) return
                            val bitmap = android.graphics.Bitmap.wrapHardwareBuffer(
                                result.hardwareBuffer, result.colorSpace)
                            if (bitmap == null) {
                                status?.text = "Reference capture unavailable"
                                return
                            }
                            val pixels = titleSamples(bitmap)
                            referencePixels = pixels
                            referenceButton?.text = "REF: SAVED ✓"
                            getSharedPreferences("config", MODE_PRIVATE).edit()
                                .putString("deployTitleReference", pixels.joinToString(",")).apply()
                            status?.text = "Reference saved (confirm title was Deploy)"
                        } catch (e: Exception) {
                            status?.text = "Reference capture error: ${e.javaClass.simpleName}"
                            Log.e("WosFastRally", "Deploy capture failed", e)
                        } finally { result.hardwareBuffer.close() }
                    }
                    override fun onFailure(errorCode: Int) {
                        status?.text = "Reference screenshot failed: $errorCode"
                    }
                })
        } catch (e: Exception) {
            status?.text = "Reference failed: ${e.javaClass.simpleName}"
        }
    }

    private fun scheduleTargetRetry(delayMs: Long = 350L) {
        mainHandler.removeCallbacks(targetRetry)
        if (gameActiveNow && targetAutoArmed) mainHandler.postDelayed(targetRetry, delayMs)
    }

    private fun probeFormation(trigger: String) {
        if (!gameActiveNow || !detectionArmed || Build.VERSION.SDK_INT < Build.VERSION_CODES.R || screenshotInFlight) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastProbeMs < 350L) {
            scheduleTargetRetry(350L - (now - lastProbeMs) + 20L)
            return
        }
        lastProbeMs = now
        val root = rootInActiveWindow
        val gameActive = root?.packageName?.toString() == "com.gof.global"
        if (!gameActive) {
            status?.text = "Detection: WOS not foreground"
            setGameActive(false)
            return
        }
        // Unity may not expose the title in its accessibility hierarchy.
        // Inspect only accessible labels, never assume package == formation screen.
        val labels = mutableListOf<String>()
        fun collect(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 12 || labels.size > 150) return
            node.text?.toString()?.let(labels::add)
            node.contentDescription?.toString()?.let(labels::add)
            for (i in 0 until node.childCount) node.getChild(i)?.let { collect(it, depth + 1) }
        }
        root?.let { collect(it, 0) }
        val started = SystemClock.elapsedRealtimeNanos()
        val captureSession = session
        if (!inGame(captureSession)) return
        screenshotInFlight = true
        try {
            takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            if (!inGame(captureSession)) return
                            val bitmap = android.graphics.Bitmap.wrapHardwareBuffer(
                                buffer, result.colorSpace)
                            // Sample Deploy title only; screenshots are not stored or uploaded.
                            val screenshotDoneNs = SystemClock.elapsedRealtimeNanos()
                            val elapsed = (screenshotDoneNs - started) / 1_000_000
                            val reference = referencePixels
                            val score = if (bitmap != null && reference != null)
                                compareTitle(reference, titleSamples(bitmap)) else null
                            status?.text = "Deploy " +
                                (score?.let { "${(it * 100).toInt()}%" } ?: "reference missing")
                            if (targetAutoArmed) {
                                val matchesDeploy = score != null && score >= 0.96f
                                if (waitingForDeployExit) {
                                    // Never deploy twice on the same visible formation.
                                    // Require two non-matching screenshots after the gesture.
                                    if (!testing && !matchesDeploy) deployExitMisses++
                                    else if (matchesDeploy) deployExitMisses = 0
                                    if (deployExitMisses >= 2) {
                                        waitingForDeployExit = false
                                        deployExitMisses = 0
                                        status?.text = "Deploy screen exited • ready for next rally"
                                    }
                                    scheduleTargetRetry(400L)
                                } else if (!testing && matchesDeploy &&
                                    SystemClock.elapsedRealtimeNanos() - lastAutoDeployNs > 1_500_000_000L) {
                                    waitingForDeployExit = true
                                    deployExitMisses = 0
                                    lastAutoDeployNs = SystemClock.elapsedRealtimeNanos()
                                    status?.text = "Deploy ${(score!! * 100).toInt()}%; selecting F$selected"
                                    selectAndDeploy(DeployTiming(started, screenshotDoneNs,
                                        SystemClock.elapsedRealtimeNanos()))
                                    scheduleTargetRetry(400L)
                                } else {
                                    scheduleTargetRetry(400L)
                                }
                            }
                            Log.i("WosFastRally", "v0.6 trigger=${trigger} screenshotMs=${elapsed} labels=${labels.size}")
                        } catch (e: Exception) {
                            status?.text = "Detection error: ${e.javaClass.simpleName}"
                            Log.e("WosFastRally", "Detection screenshot failed", e)
                            scheduleTargetRetry(500L)
                        } finally {
                            buffer.close()
                            screenshotInFlight = false
                        }
                    }
                    override fun onFailure(errorCode: Int) {
                        screenshotInFlight = false
                        status?.text = "Screenshot failed ($errorCode)"
                        Log.w("WosFastRally", "Screenshot failed code=${errorCode}")
                        scheduleTargetRetry(if (errorCode == 3) 650L else 400L)
                    }
                })
        } catch (e: Exception) {
            screenshotInFlight = false
            status?.text = "Screenshot unavailable: ${e.javaClass.simpleName}"
            Log.w("WosFastRally", "Screenshot unavailable", e)
            scheduleTargetRetry(500L)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || panel == null) return
        val fromGame = event.packageName?.toString() == "com.gof.global"
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                fromGame != gameActiveNow)) {
            setGameActive(gameIsForeground())
        }
        if (gameActiveNow && fromGame && detectionArmed) {
            probeFormation("accessibility-event")
        }
    }
    override fun onInterrupt() { setGameActive(false) }
    private fun removePanel() {
        setGameActive(false)
        panel?.let { try { wm?.removeView(it) } catch (_: Exception) {} }
        panel = null
        slotViews.clear()
        status = null
        bodyPanel = null
        collapseControl = null
        dragHandle = null
        referenceButton = null
        detectionArmed = false
        targetAutoArmed = false
        mainHandler.removeCallbacks(targetRetry)
        targetAutoButton = null
    }
    override fun onDestroy() { removePanel(); super.onDestroy() }
}
