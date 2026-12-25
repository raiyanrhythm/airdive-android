package com.airdive.agent.overlay

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.input.InputManager
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.core.app.NotificationCompat
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.airdive.agent.AirDiveApp
import com.airdive.agent.R
import com.airdive.agent.accessibility.AirDiveAccessibilityService
import com.airdive.agent.agent.OverlayController
import com.airdive.agent.model.AgentPhase
import com.airdive.agent.ui.MainActivity
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Foreground service hosting two system overlay layers:
 * 1) Full-screen touch-passthrough AnnotationCanvasView (pointers, highlights, notes, tap ripples)
 * 2) Draggable interactive Skydive floating HUD pill & expandable text/voice drawer
 */
class SkydiveOverlayService : LifecycleService(), SavedStateRegistryOwner, ViewModelStoreOwner {

    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    private val store = ViewModelStore()
    override val viewModelStore: ViewModelStore
        get() = store

    private lateinit var windowManager: WindowManager
    private var annotationView: AnnotationCanvasView? = null
    private var hudView: View? = null
    private val hudExpanded = mutableStateOf(false)
    private var hudX = 0f
    private var hudY = 0f
    private var overlayType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    private var hudParams: WindowManager.LayoutParams? = null

    override fun onCreate() {
        super.onCreate()
        savedStateRegistryController.performAttach()
        savedStateRegistryController.performRestore(null)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        startForegroundWithNotification()
        if (!Settings.canDrawOverlays(this)) {
            // Android restarts this service by itself, possibly after the permission was taken away.
            stopSelf()
            return
        }
        hudX = 16 * resources.displayMetrics.density
        hudY = 76 * resources.displayMetrics.density

        val runtime = AirDiveApp.instance.runtime
        runtime.attachOverlay(object : OverlayController {
            override fun setHidden(hidden: Boolean) {
                val visibility = if (hidden) View.INVISIBLE else View.VISIBLE
                hudView?.visibility = visibility
                annotationView?.setHidden(hidden)
            }

            override fun covers(x: Float, y: Float): Boolean {
                val view = hudView?.takeIf { it.isVisible } ?: return false
                val origin = IntArray(2).also(view::getLocationOnScreen)
                return x >= origin[0] && x <= origin[0] + view.width && y >= origin[1] && y <= origin[1] + view.height
            }
        })
        runtime.setOverlayRunning(true)

        lifecycleScope.launch {
            AirDiveAccessibilityService.isConnected.collect { attachWindows() }
        }
        lifecycleScope.launch {
            runtime.uiState.collectLatest { state ->
                annotationView?.updateAnnotations(state.annotations)
                keepScreenOn(state.phase in BUSY_PHASES)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Started again while running: the microphone may have been allowed in the meantime.
        startForegroundWithNotification()
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // After a rotation the old position can be off screen.
        hudView?.post { moveHudBy(0f, 0f) }
    }

    /** Long tasks run without anyone touching the phone, which would otherwise lock itself. */
    private fun keepScreenOn(on: Boolean) {
        val params = hudParams ?: return
        val flags = if (on) {
            params.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        } else {
            params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
        }
        if (flags == params.flags) return
        params.flags = flags
        hudView?.let { runCatching { windowManager.updateViewLayout(it, params) } }
    }

    private fun moveHudBy(dx: Float, dy: Float) {
        val params = hudParams ?: return
        val view = hudView ?: return
        val screen = windowManager.currentWindowMetrics
        val bars = screen.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
        val maxX = (screen.bounds.width() - view.width).coerceAtLeast(0).toFloat()
        val minY = bars.top.toFloat()
        val maxY = (screen.bounds.height() - bars.bottom - view.height).toFloat().coerceAtLeast(minY)
        hudX = (hudX + dx).coerceIn(0f, maxX)
        hudY = (hudY + dy).coerceIn(minY, maxY)
        params.x = hudX.roundToInt()
        params.y = hudY.roundToInt()
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun setHudExpanded(expanded: Boolean) {
        hudExpanded.value = expanded
        val params = hudParams ?: return
        // The text box needs a focusable window. Otherwise the app below keeps the keyboard and Back.
        params.flags = if (expanded) {
            (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        hudView?.let { runCatching { windowManager.updateViewLayout(it, params) } }
    }

    private fun startForegroundWithNotification() {
        val channelId = "airdive_overlay_channel"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            channelId,
            getString(R.string.overlay_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SkydiveOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.overlay_notification_title))
            .setContentText(getString(R.string.overlay_notification_text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "Stop AirDive", stopIntent)
            .build()

        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        if (hasMic) {
            // The microphone type is what lets the HUD listen while another app is open. Android refuses
            // it when it restarts the service in the background, and then the HUD still works for typing.
            val withMic = base or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (runCatching { startForeground(NOTIFICATION_ID, notification, withMic) }.isSuccess) return
        }
        startForeground(NOTIFICATION_ID, notification, base)
    }

    /**
     * Shows both layers, through the accessibility service whenever it is on. Settings, banking and
     * other protected apps hide ordinary overlays, and with them the Stop and Allow / Skip buttons.
     * Runs again when accessibility is switched on or off, because the windows belong to it.
     */
    private fun attachWindows() {
        detachWindows()
        val accessibility = AirDiveAccessibilityService.instance
        if (accessibility != null) {
            windowManager = accessibility.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            overlayType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            val attached = runCatching {
                attachAnnotationLayer()
                attachHudLayer()
            }.isSuccess
            if (attached) return showCurrentState()
            detachWindows()
        }
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        overlayType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        attachAnnotationLayer()
        attachHudLayer()
        showCurrentState()
    }

    private fun showCurrentState() {
        val state = AirDiveApp.instance.runtime.uiState.value
        annotationView?.updateAnnotations(state.annotations)
        keepScreenOn(state.phase in BUSY_PHASES)
    }

    private fun detachWindows() {
        hudView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        annotationView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        hudView = null
        annotationView = null
        hudExpanded.value = false
    }

    private fun attachAnnotationLayer() {
        val view = AnnotationCanvasView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            // Android 12+ blocks the user's own touches on other apps under a more opaque overlay.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val input = getSystemService(Context.INPUT_SERVICE) as InputManager
                alpha = input.maximumObscuringOpacityForTouch
            }
        }
        annotationView = view
        windowManager.addView(view, params)
    }

    private fun attachHudLayer() {
        val runtime = AirDiveApp.instance.runtime
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = hudX.roundToInt()
            y = hudY.roundToInt()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        hudParams = params

        val callbacks = object : HudCallbacks {
            override fun onDrag(dx: Float, dy: Float) = moveHudBy(dx, dy)

            override fun onToggleListening() {
                runtime.toggleVoiceListening()
            }

            override fun onSubmitText(text: String) {
                runtime.submitUserInstruction(text)
            }

            override fun onStopAgent() {
                runtime.stopCurrentTask()
            }

            override fun onClearAnnotations() {
                runtime.clearAnnotations()
            }

            override fun onToggleMode() {
                runtime.toggleAgentMode()
            }

            override fun onApproveConfirmation(approved: Boolean) {
                runtime.resolveConfirmation(approved)
            }

            override fun onOpenMainApp() {
                val intent = Intent(this@SkydiveOverlayService, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            }

            override fun onCloseOverlay() {
                stopSelf()
            }

            override fun onExpandedChange(expanded: Boolean) = setHudExpanded(expanded)
        }

        val composeView = ComposeView(this).apply {
            setContent {
                val state by runtime.uiState.collectAsState()
                val expanded by hudExpanded
                SkydiveHudContent(state = state, expanded = expanded, callbacks = callbacks)
            }
        }
        // The wrapper turns the Back button into "collapse" while the text box is open.
        val container = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && hudExpanded.value) {
                    if (event.action == KeyEvent.ACTION_UP) setHudExpanded(false)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }

            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                post { moveHudBy(0f, 0f) }
            }
        }.apply {
            setViewTreeLifecycleOwner(this@SkydiveOverlayService)
            setViewTreeSavedStateRegistryOwner(this@SkydiveOverlayService)
            setViewTreeViewModelStoreOwner(this@SkydiveOverlayService)
            addView(composeView)
        }
        hudView = container
        windowManager.addView(container, params)
    }

    override fun onDestroy() {
        val runtime = AirDiveApp.instance.runtime
        runtime.stopCurrentTask()
        runtime.attachOverlay(null)
        runtime.setOverlayRunning(false)

        detachWindows()
        store.clear()
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 4102
        private val BUSY_PHASES = setOf(
            AgentPhase.LISTENING, AgentPhase.THINKING, AgentPhase.ACTING, AgentPhase.WAITING_CONFIRMATION
        )
        const val ACTION_STOP = "com.airdive.agent.overlay.STOP"

        fun start(context: Context) {
            val intent = Intent(context, SkydiveOverlayService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, SkydiveOverlayService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
