package com.airdive.agent.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.app.NotificationCompat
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
import com.airdive.agent.ui.MainActivity
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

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
    private var hudView: ComposeView? = null
    private var hudParams: WindowManager.LayoutParams? = null

    override fun onCreate() {
        super.onCreate()
        savedStateRegistryController.performAttach()
        savedStateRegistryController.performRestore(null)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        startForegroundWithNotification()
        attachAnnotationLayer()
        attachHudLayer()

        val runtime = AirDiveApp.instance.runtime
        runtime.attachOverlayVisibilityController { visible ->
            val vis = if (visible) View.VISIBLE else View.INVISIBLE
            hudView?.visibility = vis
            annotationView?.visibility = vis
        }
        runtime.setOverlayRunning(true)

        lifecycleScope.launch {
            runtime.uiState.collectLatest { state ->
                annotationView?.updateAnnotations(state.annotations)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun attachAnnotationLayer() {
        val view = AnnotationCanvasView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        annotationView = view
        windowManager.addView(view, params)
    }

    private fun attachHudLayer() {
        val runtime = AirDiveApp.instance.runtime
        val density = resources.displayMetrics.density

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * density).toInt()
            y = (76 * density).toInt()
        }
        hudParams = params

        val callbacks = object : HudCallbacks {
            override fun onDrag(dx: Float, dy: Float) {
                val p = hudParams ?: return
                val view = hudView ?: return
                p.x = (p.x + dx.toInt()).coerceAtLeast(0)
                p.y = (p.y + dy.toInt()).coerceAtLeast(0)
                runCatching { windowManager.updateViewLayout(view, p) }
            }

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

            override fun onInputFocusModeChanged(needsKeyboard: Boolean) {
                val p = hudParams ?: return
                val view = hudView ?: return
                p.flags = if (needsKeyboard) {
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                } else {
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                }
                p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                runCatching { windowManager.updateViewLayout(view, p) }
            }
        }

        val composeView = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@SkydiveOverlayService)
            setViewTreeSavedStateRegistryOwner(this@SkydiveOverlayService)
            setViewTreeViewModelStoreOwner(this@SkydiveOverlayService)
            setContent {
                val state by runtime.uiState.collectAsState()
                SkydiveHudContent(state = state, callbacks = callbacks)
            }
        }
        hudView = composeView
        windowManager.addView(composeView, params)
    }

    override fun onDestroy() {
        val runtime = AirDiveApp.instance.runtime
        runtime.stopCurrentTask()
        runtime.attachOverlayVisibilityController(null)
        runtime.setOverlayRunning(false)

        hudView?.let { runCatching { windowManager.removeView(it) } }
        annotationView?.let { runCatching { windowManager.removeView(it) } }
        hudView = null
        annotationView = null
        store.clear()
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 4102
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
