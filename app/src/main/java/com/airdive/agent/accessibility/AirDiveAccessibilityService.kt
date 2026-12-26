package com.airdive.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.Display
import android.media.AudioManager
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.airdive.agent.model.AgentAction
import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.ScreenSnapshot
import com.airdive.agent.model.UiNodeSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Core AccessibilityService powering AirDive's real-time vision (API 30+ takeScreenshot),
 * UI tree extraction, and gesture/text automation across all Android apps.
 */
class AirDiveAccessibilityService : AccessibilityService(), ScreenDevice {

    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var currentPackageName: String = ""

    @Volatile
    private var lastScreenChangeMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            currentPackageName = pkg
            lastScreenChangeMs = SystemClock.uptimeMillis()
        }
    }

    override fun onInterrupt() {
        // No-op; agent runtime manages cancellation cleanly.
    }

    override fun onDestroy() {
        super.onDestroy()
        disconnect()
        screenshotExecutor.shutdownNow()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    private fun disconnect() {
        if (instance === this) {
            instance = null
            _isConnected.value = false
        }
    }

    /** Full display size. Gestures and node bounds use display coordinates, even in split screen. */
    private fun getScreenMetrics(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = wm.maximumWindowMetrics.bounds
        return bounds.width() to bounds.height()
    }

    override fun isPlayingAudio(): Boolean =
        (getSystemService(Context.AUDIO_SERVICE) as AudioManager).isMusicActive

    override fun isLocked(): Boolean =
        (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked

    /**
     * Root of the window the user is working in. rootInActiveWindow is AirDive's own HUD while its
     * text box has focus, so look through all windows and skip AirDive's own, the keyboard and the
     * navigation bar. Null when there is none, e.g. while an app is still opening.
     */
    private fun findTargetRoot(): AccessibilityNodeInfo? {
        rootInActiveWindow?.takeIf { it.packageName != packageName }?.let { return it }

        val screenHeight = getScreenMetrics().second
        val bounds = Rect()
        return windows
            .filter { window ->
                window.getBoundsInScreen(bounds)
                when (window.type) {
                    AccessibilityWindowInfo.TYPE_APPLICATION -> true
                    // The notification shade is worth reading. Status and navigation bars are not.
                    AccessibilityWindowInfo.TYPE_SYSTEM -> bounds.height() > screenHeight / 2
                    else -> false
                }
            }
            .sortedByDescending { it.layer }
            .firstNotNullOfOrNull { window -> window.root?.takeIf { it.packageName != packageName } }
    }

    private fun isOwnAppInFront(): Boolean = windows.any {
        it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName == packageName
    }

    /** Gives an app that is just opening a moment to show its first window. */
    private suspend fun awaitTargetRoot(): AccessibilityNodeInfo? {
        repeat(WINDOW_POLLS) {
            findTargetRoot()?.let { root -> return root }
            if (isOwnAppInFront()) return null
            delay(WINDOW_POLL_MS)
        }
        return findTargetRoot()
    }

    /**
     * Captures the current screen (API 30+ AccessibilityService.takeScreenshot) along with
     * the live Accessibility UI tree. Optionally hides AirDive's overlay briefly so the AI
     * sees an unobstructed screen.
     */
    override suspend fun captureScreen(
        settings: AgentSettings,
        allowTextOnly: Boolean,
        setOverlayVisible: ((Boolean) -> Unit)?
    ): Result<ScreenSnapshot> {
        val (width, height) = getScreenMetrics()
        val root = awaitTargetRoot()
        val activePkg = root?.packageName?.toString()
            ?: if (isOwnAppInFront()) "$packageName (AirDive's own settings screen)" else currentPackageName
        val nodes = ScreenTreeExtractor.extract(root, width, height)

        val bitmapResult = try {
            if (setOverlayVisible != null) {
                withContext(Dispatchers.Main.immediate) { setOverlayVisible(false) }
                delay(85L)
            }
            withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) { captureRawBitmap() }
                ?: Result.failure(IllegalStateException("Screenshot timed out"))
        } finally {
            // Must run even when the task is stopped mid-capture, or the HUD stays invisible.
            if (setOverlayVisible != null) {
                withContext(NonCancellable + Dispatchers.Main.immediate) { setOverlayVisible(true) }
            }
        }

        val textOnly = ScreenSnapshot(width, height, activePkg, jpegBase64 = "", nodes = nodes)
        return bitmapResult.fold(
            onSuccess = { bitmap ->
                try {
                    val base64 = withContext(Dispatchers.Default) {
                        SetOfMarkRenderer.encodeScreenshot(
                            source = bitmap,
                            screenWidth = width,
                            screenHeight = height,
                            nodes = nodes,
                            drawBadges = settings.useSetOfMark,
                            maxDimension = settings.speedPreset.maxImageDimension,
                            jpegQuality = settings.speedPreset.jpegQuality
                        )
                    }
                    Result.success(textOnly.copy(jpegBase64 = base64))
                } finally {
                    bitmap.recycle()
                }
            },
            onFailure = { err ->
                if (allowTextOnly && nodes.isNotEmpty()) Result.success(textOnly) else Result.failure(err)
            }
        )
    }

    override suspend fun awaitSettled(minMs: Long, maxMs: Long) {
        val start = SystemClock.uptimeMillis()
        delay(minMs)
        while (true) {
            val now = SystemClock.uptimeMillis()
            if (now - lastScreenChangeMs >= QUIET_MS || now - start >= maxMs) return
            delay(QUIET_POLL_MS)
        }
    }

    override suspend fun isStillOnScreen(node: UiNodeSnapshot): Boolean {
        val (width, height) = getScreenMetrics()
        return ScreenTreeExtractor.extract(findTargetRoot(), width, height).any {
            it.left == node.left && it.top == node.top && it.right == node.right && it.bottom == node.bottom &&
                it.displayLabel() == node.displayLabel()
        }
    }

    override fun launchApp(name: String): Result<String> = AppLauncher.launch(this, name)

    override fun runShortcut(action: AgentAction): Result<String>? = PhoneShortcuts.run(this, action)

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
                            ERROR_SECURE_WINDOW -> "This app does not allow screenshots"
                            else -> "Screenshot failed (code $errorCode)"
                        }
                        cont.resume(Result.failure(IllegalStateException(reason)))
                    }
                }
            )
        }

    override suspend fun performTap(x: Float, y: Float, durationMs: Long): Boolean {
        val (w, h) = getScreenMetrics()
        val cx = x.coerceIn(2f, (w - 2).toFloat())
        val cy = y.coerceIn(2f, (h - 2).toFloat())
        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(40L, 2000L))
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    override suspend fun performDoubleTap(x: Float, y: Float): Boolean {
        val ok1 = performTap(x, y, 60L)
        delay(90L)
        val ok2 = performTap(x, y, 60L)
        return ok1 && ok2
    }

    override suspend fun performLongPress(x: Float, y: Float, durationMs: Long): Boolean {
        return performTap(x, y, durationMs.coerceIn(500L, 2500L))
    }

    override suspend fun performSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long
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

    override suspend fun performDirectionalScroll(direction: String): Boolean {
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
     * Types into an editable field. If a target is given, taps it first and waits for a field to take
     * focus: many search bars are plain buttons that open a new screen with the real text box.
     */
    override suspend fun performTypeText(
        text: String,
        targetX: Float?,
        targetY: Float?,
        submit: Boolean
    ): TypeResult {
        if (targetX != null && targetY != null) {
            performTap(targetX, targetY, 80L)
            delay(280L)
        }

        val field = awaitEditableField(targetX, targetY) ?: return TypeResult.NO_FIELD
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var typed = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!typed) {
            // Fallback: copy to clipboard and invoke ACTION_PASTE
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("airdive_input", text))
            field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            typed = field.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
        if (!typed) return TypeResult.REJECTED
        if (!submit) return TypeResult.TYPED

        delay(180L)
        val submitted = field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return if (submitted) TypeResult.TYPED else TypeResult.TYPED_NOT_SUBMITTED
    }

    private suspend fun awaitEditableField(targetX: Float?, targetY: Float?): AccessibilityNodeInfo? {
        repeat(FIELD_POLLS) { attempt ->
            findTargetRoot()?.let { root ->
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                // Fall back to an unfocused field only once focus has had time to settle.
                (focused ?: if (attempt >= 3) findEditableNode(root, targetX, targetY) else null)
                    ?.let { return it }
            }
            delay(FIELD_POLL_MS)
        }
        return null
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

    override fun performSystemAction(action: String): Boolean {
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
        private const val SCREENSHOT_TIMEOUT_MS = 4000L
        private const val QUIET_MS = 250L
        private const val QUIET_POLL_MS = 50L
        private const val WINDOW_POLLS = 8
        private const val WINDOW_POLL_MS = 200L
        private const val FIELD_POLLS = 9
        private const val FIELD_POLL_MS = 220L

        /** AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW, added in API 34. */
        private const val ERROR_SECURE_WINDOW = 6

        @Volatile
        var instance: AirDiveAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
    }
}
