package com.airdive.agent.accessibility

import com.airdive.agent.model.AgentAction
import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.ScreenSnapshot
import com.airdive.agent.model.UiNodeSnapshot

/** What the agent needs from the phone. Implemented by the accessibility service, faked in tests. */
interface ScreenDevice {
    fun isLocked(): Boolean

    /** True while music, a video or a game is audible, which the mic would mistake for the user. */
    fun isPlayingAudio(): Boolean

    /**
     * Reads the screen. When a screenshot is impossible (e.g. a banking app that blocks them),
     * [allowTextOnly] lets the result carry the element list with an empty image.
     */
    suspend fun captureScreen(
        settings: AgentSettings,
        allowTextOnly: Boolean,
        setOverlayVisible: ((Boolean) -> Unit)?
    ): Result<ScreenSnapshot>

    /** Returns once the screen has stopped changing, after at least [minMs] and at most [maxMs]. */
    suspend fun awaitSettled(minMs: Long, maxMs: Long)

    /** True when [node] is still at the same place with the same label. */
    suspend fun isStillOnScreen(node: UiNodeSnapshot): Boolean

    suspend fun performTap(x: Float, y: Float, durationMs: Long = 80L): Boolean
    suspend fun performDoubleTap(x: Float, y: Float): Boolean
    suspend fun performLongPress(x: Float, y: Float, durationMs: Long = 700L): Boolean
    suspend fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 320L): Boolean
    suspend fun performDirectionalScroll(direction: String): Boolean
    suspend fun performTypeText(text: String, targetX: Float?, targetY: Float?, submit: Boolean): TypeResult
    fun performSystemAction(action: String): Boolean
    fun launchApp(name: String): Result<String>

    /** Runs a one-step phone action such as an alarm or a web page. Null if [action] is not one. */
    fun runShortcut(action: AgentAction): Result<String>?
}

enum class TypeResult { TYPED, TYPED_NOT_SUBMITTED, NO_FIELD, REJECTED }
