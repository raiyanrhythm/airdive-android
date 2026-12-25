package com.airdive.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.ScreenSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Core AccessibilityService powering AirDive's real-time vision (API 30+ takeScreenshot),
 * UI tree extraction, and gesture/text automation across all Android apps.
 */
class AirDiveAccessibilityService : AccessibilityService() {

    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var currentPackageName: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            currentPackageName = pkg
        }
    }

    override fun onInterrupt() {
        // No-op; agent runtime manages cancellation cleanly.
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        screenshotExecutor.shutdownNow()
    }

    fun getScreenMetrics(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            @Suppress("DEPRECATION")
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    /**
     * Captures the current screen (API 30+ AccessibilityService.takeScreenshot) along with
     * the live Accessibility UI tree. Optionally hides AirDive's overlay briefly so the AI
     * sees an unobstructed screen.
     */
    suspend fun captureScreen(
        settings: AgentSettings,
        setOverlayVisible: ((Boolean) -> Unit)? = null
    ): Result<ScreenSnapshot> {
        val (width, height) = getScreenMetrics()
        val root = rootInActiveWindow
        val activePkg = root?.packageName?.toString()?.takeIf { it != packageName } ?: currentPackageName
        val nodes = try {
            ScreenTreeExtractor.extract(root, width, height)
        } finally {
            root?.recycle()
        }

        if (setOverlayVisible != null) {
            withContext(Dispatchers.Main) { setOverlayVisible(false) }
            delay(85L)
        }

        val bitmapResult = captureRawBitmap()

        if (setOverlayVisible != null) {
            withContext(Dispatchers.Main) { setOverlayVisible(true) }
        }

        return bitmapResult.mapCatching { hardwareCopy ->
            try {
                val base64 = withContext(Dispatchers.Default) {
                    SetOfMarkRenderer.encodeScreenshot(
                        source = hardwareCopy,
                        screenWidth = width,
                        screenHeight = height,
                        nodes = nodes,
                        drawBadges = settings.useSetOfMark,
                        maxDimension = settings.speedPreset.maxImageDimension,
                        jpegQuality = settings.speedPreset.jpegQuality
                    )
                }
                ScreenSnapshot(
                    width = width,
                    height = height,
                    packageName = activePkg,
                    jpegBase64 = base64,
                    nodes = nodes
                )
            } finally {
                hardwareCopy.recycle()
            }
        }
    }

    private suspend fun captureRawBitmap(): Result<Bitmap> =
        suspendCancellableCoroutine { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hardwareBuffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        try {
                            val wrapped = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                            if (wrapped == null) {
                                cont.resume(Result.failure(IllegalStateException("Failed to decode screenshot buffer")))
                                return
                            }
                            val softwareCopy = wrapped.copy(Bitmap.Config.ARGB_8888, false)
                            wrapped.recycle()
                            if (softwareCopy == null) {
                                cont.resume(Result.failure(IllegalStateException("Failed to copy screenshot bitmap")))
                            } else {
                                cont.resume(Result.success(softwareCopy))
                            }
                        } catch (t: Throwable) {
                            cont.resume(Result.failure(t))
                        } finally {
                            hardwareBuffer.close()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        val reason = when (errorCode) {
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "Screenshot interval too short — retrying"
                            ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "Accessibility screenshot permission missing"
                            ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "Invalid display for screenshot"
                            else -> "Screenshot failed (code $errorCode)"
                        }
                        cont.resume(Result.failure(IllegalStateException(reason)))
                    }
                }
            )
        }

    suspend fun performTap(x: Float, y: Float, durationMs: Long = 80L): Boolean {
        val (w, h) = getScreenMetrics()
        val cx = x.coerceIn(2f, (w - 2).toFloat())
        val cy = y.coerceIn(2f, (h - 2).toFloat())
        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(40L, 2000L))
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun performDoubleTap(x: Float, y: Float): Boolean {
        val ok1 = performTap(x, y, 60L)
        delay(90L)
        val ok2 = performTap(x, y, 60L)
        return ok1 && ok2
    }

    suspend fun performLongPress(x: Float, y: Float, durationMs: Long = 700L): Boolean {
        return performTap(x, y, durationMs.coerceIn(500L, 2500L))
    }

    suspend fun performSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = 320L
    ): Boolean {
        val (w, h) = getScreenMetrics()
        val sx = x1.coerceIn(2f, (w - 2).toFloat())
        val sy = y1.coerceIn(2f, (h - 2).toFloat())
        val ex = x2.coerceIn(2f, (w - 2).toFloat())
        val ey = y2.coerceIn(2f, (h - 2).toFloat())
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(120L, 1800L))
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun performDirectionalScroll(direction: String): Boolean {
        val (w, h) = getScreenMetrics()
        val cx = w * 0.5f
        val cy = h * 0.5f
        return when (direction.lowercase().trim()) {
            "down" -> performSwipe(cx, h * 0.75f, cx, h * 0.25f, 360L)
            "up" -> performSwipe(cx, h * 0.28f, cx, h * 0.78f, 360L)
            "left" -> performSwipe(w * 0.80f, cy, w * 0.20f, cy, 320L)
            "right" -> performSwipe(w * 0.20f, cy, w * 0.80f, cy, 320L)
            else -> performSwipe(cx, h * 0.72f, cx, h * 0.28f, 360L)
        }
    }

    /**
     * Types text into an editable field. If targetCenter is given, taps it first to focus,
     * then sets text via ACTION_SET_TEXT (with clipboard paste fallback) and optional IME enter.
     */
    suspend fun performTypeText(
        text: String,
        targetX: Float? = null,
        targetY: Float? = null,
        submit: Boolean = false
    ): Boolean {
        if (targetX != null && targetY != null) {
            performTap(targetX, targetY)
            delay(280L)
        }

        val root = rootInActiveWindow ?: return false
        try {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findEditableNode(root, targetX, targetY)
                ?: return false

            try {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                var typed = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (!typed) {
                    // Fallback: copy to clipboard and invoke ACTION_PASTE
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("airdive_input", text))
                    focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    typed = focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }
                if (typed && submit) {
                    delay(180L)
                    focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
                return typed
            } finally {
                focused.recycle()
            }
        } finally {
            root.recycle()
        }
    }

    private fun findEditableNode(
        root: AccessibilityNodeInfo,
        targetX: Float?,
        targetY: Float?
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(AccessibilityNodeInfo.obtain(root))
        var fallbackEditable: AccessibilityNodeInfo? = null

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isEditable && node.isVisibleToUser) {
                if (targetX != null && targetY != null) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (rect.contains(targetX.toInt(), targetY.toInt())) {
                        fallbackEditable?.recycle()
                        queue.forEach { it.recycle() }
                        return node
                    }
                }
                if (fallbackEditable == null) {
                    fallbackEditable = node
                    continue
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
            node.recycle()
        }
        return fallbackEditable
    }

    fun performSystemAction(action: String): Boolean {
        val code = when (action.lowercase().trim()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications", "open_notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings", "open_quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return false
        }
        return performGlobalAction(code)
    }

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }

    companion object {
        @Volatile
        var instance: AirDiveAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
    }
}
