package com.airdive.agent.agent

import android.content.Context
import com.airdive.agent.accessibility.AirDiveAccessibilityService
import com.airdive.agent.accessibility.AppLauncher
import com.airdive.agent.data.SettingsRepository
import com.airdive.agent.model.AgentAction
import com.airdive.agent.model.AgentMode
import com.airdive.agent.model.AgentPhase
import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.AgentUiState
import com.airdive.agent.model.MessageRole
import com.airdive.agent.model.OverlayAnnotation
import com.airdive.agent.model.PendingConfirmation
import com.airdive.agent.model.ScreenSnapshot
import com.airdive.agent.model.SessionMessage
import com.airdive.agent.voice.VoiceController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Central orchestrator for AirDive's real-time voice/text computer-use loop,
 * mid-task steering, safety confirmations, annotations, and TTS feedback.
 */
class AgentRuntime(
    private val context: Context,
    val settingsRepository: SettingsRepository,
    val llmClient: LlmClient = LlmClient()
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(AgentUiState())
    val uiState: StateFlow<AgentUiState> = _uiState.asStateFlow()

    @Volatile
    private var latestSettings: AgentSettings = AgentSettings()

    @Volatile
    private var overlayVisibilityController: ((Boolean) -> Unit)? = null

    private var activeTaskJob: Job? = null
    private var confirmationDeferred: CompletableDeferred<Boolean>? = null

    private val steeringLock = Any()
    private val steeringQueue = ArrayDeque<String>()
    private val sessionHistory = mutableListOf<AgentPromptBuilder.StepHistoryEntry>()
    private var lastApiCallTimestampMs: Long = 0L

    private val voiceController = VoiceController(
        context = context,
        onPartialText = { partial ->
            _uiState.update { it.copy(partialTranscript = partial) }
        },
        onFinalText = { finalText ->
            _uiState.update { it.copy(partialTranscript = "") }
            submitUserInstruction(finalText)
        },
        onListeningChanged = { listening ->
            _uiState.update { state ->
                if (listening) {
                    state.copy(
                        phase = AgentPhase.LISTENING,
                        statusLine = "Listening…"
                    )
                } else if (state.phase == AgentPhase.LISTENING) {
                    state.copy(
                        phase = if (activeTaskJob?.isActive == true) AgentPhase.THINKING else AgentPhase.IDLE,
                        statusLine = if (activeTaskJob?.isActive == true) state.statusLine else "Ready — tap mic or type"
                    )
                } else {
                    state
                }
            }
        },
        onError = { err ->
            appendMessage(MessageRole.SYSTEM, err)
            _uiState.update {
                it.copy(
                    phase = if (activeTaskJob?.isActive == true) it.phase else AgentPhase.ERROR,
                    statusLine = err,
                    lastError = err
                )
            }
        }
    )

    init {
        scope.launch {
            settingsRepository.settingsFlow.collect { settings ->
                latestSettings = settings
                _uiState.update {
                    it.copy(
                        mode = settings.mode,
                        maxSteps = settings.maxStepsPerTurn
                    )
                }
            }
        }
        scope.launch {
            AirDiveAccessibilityService.isConnected.collect { connected ->
                _uiState.update { it.copy(isAccessibilityConnected = connected) }
            }
        }
    }

    fun attachOverlayVisibilityController(controller: ((Boolean) -> Unit)?) {
        overlayVisibilityController = controller
    }

    fun setOverlayRunning(running: Boolean) {
        _uiState.update { it.copy(isOverlayRunning = running) }
    }

    fun toggleVoiceListening() {
        if (voiceController.isListening) {
            voiceController.stopListening()
        } else {
            voiceController.startListening()
        }
    }

    fun toggleAgentMode() {
        scope.launch {
            val next = if (latestSettings.mode == AgentMode.FULL_CONTROL) {
                AgentMode.GUIDE_ONLY
            } else {
                AgentMode.FULL_CONTROL
            }
            settingsRepository.update { it.copy(mode = next) }
            _uiState.update { it.copy(statusLine = "Switched to ${next.shortLabel}") }
        }
    }

    fun clearAnnotations() {
        _uiState.update { it.copy(annotations = emptyList()) }
    }

    fun clearSessionHistory() {
        sessionHistory.clear()
        _uiState.update {
            it.copy(
                messages = emptyList(),
                annotations = emptyList(),
                lastError = null,
                statusLine = "Session cleared"
            )
        }
    }

    fun resolveConfirmation(approved: Boolean) {
        val deferred = confirmationDeferred
        confirmationDeferred = null
        _uiState.update {
            it.copy(
                pendingConfirmation = null,
                phase = if (activeTaskJob?.isActive == true) AgentPhase.ACTING else AgentPhase.IDLE
            )
        }
        deferred?.complete(approved)
    }

    fun stopCurrentTask(announce: Boolean = true) {
        voiceController.stopListening()
        voiceController.stopSpeaking()
        confirmationDeferred?.complete(false)
        confirmationDeferred = null
        synchronized(steeringLock) { steeringQueue.clear() }
        activeTaskJob?.cancel()
        activeTaskJob = null
        _uiState.update {
            it.copy(
                phase = AgentPhase.IDLE,
                statusLine = "Stopped — ready",
                partialTranscript = "",
                pendingConfirmation = null,
                currentStep = 0
            )
        }
        if (announce) {
            appendMessage(MessageRole.SYSTEM, "Stopped by user.")
        }
    }

    /**
     * Entry point for both voice transcripts and typed text in the floating HUD or main app.
     * Supports seamless mid-task steering while an agent loop is already running!
     */
    fun submitUserInstruction(rawInstruction: String) {
        val instruction = rawInstruction.trim()
        if (instruction.isEmpty()) return

        appendMessage(MessageRole.USER, instruction)

        // Check immediate verbal stop command
        if (SafetyGuard.isStopCommand(instruction)) {
            stopCurrentTask(announce = false)
            speakIfEnabled("Okay, stopped.")
            return
        }

        // If a task is already running, steer it live mid-flight!
        if (activeTaskJob?.isActive == true) {
            synchronized(steeringLock) {
                steeringQueue.addLast(instruction)
            }
            _uiState.update {
                it.copy(statusLine = "Steering: ${instruction.take(36)}")
            }
            return
        }

        startAgentLoop(initialGoal = instruction)
    }

    private fun startAgentLoop(initialGoal: String) {
        activeTaskJob?.cancel()
        activeTaskJob = scope.launch {
            var currentGoal = initialGoal
            val settingsSnapshot = settingsRepository.current()
            latestSettings = settingsSnapshot

            if (settingsSnapshot.apiKey.isBlank() &&
                !settingsSnapshot.openAiBaseUrl.contains("localhost", ignoreCase = true) &&
                !settingsSnapshot.openAiBaseUrl.contains("127.0.0.1")
            ) {
                val msg = "Add your free Gemini API key in AirDive Settings first."
                failTask(msg)
                speakIfEnabled(msg)
                return@launch
            }

            val accessibility = AirDiveAccessibilityService.instance
            if (accessibility == null) {
                val msg = "Enable the AirDive Accessibility Service in Android Settings first."
                failTask(msg)
                speakIfEnabled(msg)
                return@launch
            }

            val maxSteps = settingsSnapshot.maxStepsPerTurn.coerceIn(3, 40)
            var step = 0
            var pendingSteering: String? = null

            try {
                while (isActive && step < maxSteps) {
                    step++

                    // Pull any mid-task steering instructions queued by the user
                    synchronized(steeringLock) {
                        if (steeringQueue.isNotEmpty()) {
                            val combined = steeringQueue.joinToString("; ")
                            steeringQueue.clear()
                            pendingSteering = combined
                            currentGoal = "$currentGoal (Updated by user: $combined)"
                        }
                    }

                    val settings = latestSettings
                    _uiState.update {
                        it.copy(
                            phase = AgentPhase.THINKING,
                            currentStep = step,
                            maxSteps = maxSteps,
                            statusLine = "Seeing screen…",
                            lastError = null
                        )
                    }

                    // 1. Capture live screen + Set-of-Mark UI tree
                    val snapshotResult = captureWithRetry(accessibility, settings)
                    val snapshot = snapshotResult.getOrElse { err ->
                        failTask(err.message ?: "Could not capture screen")
                        return@launch
                    }

                    // 2. Respect rate-limit pacing for free-tier keys
                    val now = System.currentTimeMillis()
                    val elapsed = now - lastApiCallTimestampMs
                    val minInterval = settings.speedPreset.minApiIntervalMs
                    if (lastApiCallTimestampMs > 0L && elapsed < minInterval) {
                        val waitMs = minInterval - elapsed
                        _uiState.update { it.copy(statusLine = "Pacing (${(waitMs + 999) / 1000}s)…") }
                        delay(waitMs)
                    }

                    // 3. Call Gemini / OpenAI-compatible vision model
                    _uiState.update { it.copy(statusLine = "Thinking (${settings.activeModel})…") }
                    val systemPrompt = AgentPromptBuilder.buildSystemPrompt(settings)
                    val userPrompt = AgentPromptBuilder.buildUserTurnPrompt(
                        goal = currentGoal,
                        latestSteering = pendingSteering,
                        snapshot = snapshot,
                        history = sessionHistory
                    )
                    val consumedSteering = pendingSteering
                    pendingSteering = null

                    lastApiCallTimestampMs = System.currentTimeMillis()
                    val turnResult = llmClient.requestNextStep(
                        settings = settings,
                        systemPrompt = systemPrompt,
                        userPrompt = userPrompt,
                        screenshotJpegBase64 = snapshot.jpegBase64,
                        onStatusUpdate = { status ->
                            _uiState.update { it.copy(statusLine = status) }
                        }
                    )

                    val turn = turnResult.getOrElse { err ->
                        failTask(err.message ?: "AI request failed")
                        return@launch
                    }

                    // 4. Show optional floating Skydive note
                    if (turn.overlayNote.isNotBlank()) {
                        addOrReplaceNote(turn.overlayNote)
                    }

                    // 5. Execute actions (with safety confirmations and Guide-Only protection)
                    val actionSummaries = mutableListOf<String>()
                    val resultSummaries = mutableListOf<String>()

                    if (turn.actions.isNotEmpty()) {
                        _uiState.update { it.copy(phase = AgentPhase.ACTING) }
                        for (action in turn.actions) {
                            if (!isActive) break
                            // If user steered mid-batch, stop executing stale actions immediately!
                            val hasSteering = synchronized(steeringLock) { steeringQueue.isNotEmpty() }
                            if (hasSteering) {
                                resultSummaries.add("Interrupted by new user steering")
                                break
                            }

                            val summary = describeAction(action, snapshot)
                            actionSummaries.add(summary)
                            _uiState.update { it.copy(statusLine = summary) }

                            val outcome = executeSingleAction(
                                accessibility = accessibility,
                                action = action,
                                snapshot = snapshot,
                                settings = latestSettings
                            )
                            resultSummaries.add(outcome)
                            delay(240L)
                        }
                    }

                    val stepActionSummary = actionSummaries.joinToString(", ").ifEmpty { turn.status }
                    val stepResultSummary = resultSummaries.joinToString("; ").ifEmpty { "ok" }
                    sessionHistory.add(
                        AgentPromptBuilder.StepHistoryEntry(
                            step = step,
                            userInstruction = consumedSteering ?: if (step == 1) initialGoal else null,
                            actionSummary = stepActionSummary,
                            resultSummary = stepResultSummary
                        )
                    )
                    if (sessionHistory.size > 24) {
                        sessionHistory.removeAt(0)
                    }

                    // 6. Report spoken / visible message
                    val displayMsg = turn.spokenReply.ifBlank { turn.overlayNote }.ifBlank { turn.thought }
                    if (displayMsg.isNotBlank()) {
                        appendMessage(
                            role = MessageRole.AGENT,
                            text = displayMsg,
                            actionSummary = actionSummaries.takeIf { it.isNotEmpty() }?.joinToString(" · ")
                        )
                    }

                    // 7. Check completion / ask_user status
                    val status = turn.status.lowercase().trim()
                    val moreSteeringQueued = synchronized(steeringLock) { steeringQueue.isNotEmpty() }
                    if (!moreSteeringQueued && (status == "done" || status == "ask_user")) {
                        val doneLine = turn.spokenReply.ifBlank {
                            if (status == "ask_user") "Waiting for your reply" else "Done"
                        }
                        _uiState.update {
                            it.copy(
                                phase = AgentPhase.IDLE,
                                statusLine = doneLine.take(52),
                                currentStep = 0
                            )
                        }
                        if (turn.spokenReply.isNotBlank()) {
                            speakIfEnabled(turn.spokenReply) {
                                if (latestSettings.continuousListen || status == "ask_user") {
                                    voiceController.startListening()
                                }
                            }
                        } else if (status == "ask_user") {
                            voiceController.startListening()
                        }
                        return@launch
                    }

                    // Wait briefly for Android UI transitions before next screenshot
                    delay(latestSettings.speedPreset.stepDelayMs)
                }

                // Reached step cap
                val capMsg = "Reached $maxSteps steps. Tell me if you want me to continue."
                appendMessage(MessageRole.AGENT, capMsg)
                _uiState.update {
                    it.copy(
                        phase = AgentPhase.IDLE,
                        statusLine = "Paused at step limit",
                        currentStep = 0
                    )
                }
                speakIfEnabled(capMsg)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                failTask(t.message ?: "Unexpected agent error")
            }
        }
    }

    private suspend fun captureWithRetry(
        accessibility: AirDiveAccessibilityService,
        settings: AgentSettings
    ): Result<ScreenSnapshot> {
        val first = accessibility.captureScreen(settings, overlayVisibilityController)
        if (first.isSuccess) return first
        // Android throttles takeScreenshot to ~1/sec; retry once after a short wait
        delay(950L)
        return accessibility.captureScreen(settings, overlayVisibilityController)
    }

    private suspend fun executeSingleAction(
        accessibility: AirDiveAccessibilityService,
        action: AgentAction,
        snapshot: ScreenSnapshot,
        settings: AgentSettings
    ): String {
        val type = action.type.lowercase().trim()

        // Visual annotation actions work in BOTH Full Control and Guide-Only modes
        when (type) {
            "highlight" -> {
                val bounds = ActionResponseParser.resolveBoundsPx(action, snapshot)
                    ?: return "Highlight skipped (missing bounds)"
                val box = OverlayAnnotation.HighlightBox(
                    id = UUID.randomUUID().toString(),
                    leftPx = bounds[0],
                    topPx = bounds[1],
                    rightPx = bounds[2],
                    bottomPx = bounds[3],
                    label = action.label.orEmpty(),
                    colorHex = action.color ?: "#38BDF8"
                )
                addAnnotation(box)
                return "Highlighted ${action.label ?: "element"}"
            }
            "point" -> {
                val pt = ActionResponseParser.resolvePointPx(action, snapshot)
                    ?: return "Point skipped (missing coordinates)"
                addAnnotation(
                    OverlayAnnotation.PointerCallout(
                        id = UUID.randomUUID().toString(),
                        xPx = pt.first,
                        yPx = pt.second,
                        label = action.label.orEmpty(),
                        colorHex = action.color ?: "#A78BFA"
                    )
                )
                return "Pointed to ${action.label ?: "target"}"
            }
            "note" -> {
                val noteText = action.text.orEmpty().ifBlank { action.label.orEmpty() }
                if (noteText.isNotBlank()) {
                    val pt = ActionResponseParser.resolvePointPx(action, snapshot)
                    addOrReplaceNote(noteText, pt?.first, pt?.second, action.color ?: "#38BDF8")
                    return "Displayed note"
                }
                return "Empty note skipped"
            }
            "clear_annotations" -> {
                clearAnnotations()
                return "Cleared annotations"
            }
            "wait" -> {
                val ms = (action.durationMs ?: 1000L).coerceIn(200L, 5000L)
                delay(ms)
                return "Waited ${ms}ms"
            }
        }

        // Enforce Guide-Only mode: convert any interactive action into a visual pointer/highlight instead!
        if (settings.mode == AgentMode.GUIDE_ONLY) {
            val pt = ActionResponseParser.resolvePointPx(action, snapshot)
            if (pt != null) {
                addAnnotation(
                    OverlayAnnotation.PointerCallout(
                        id = UUID.randomUUID().toString(),
                        xPx = pt.first,
                        yPx = pt.second,
                        label = describeAction(action, snapshot),
                        colorHex = "#38BDF8"
                    )
                )
            }
            return "Guide-Only mode: highlighted instead of acting"
        }

        // Safety guard check for payments / deletions / sensitive clicks
        if (settings.confirmSensitiveActions) {
            val riskReason = SafetyGuard.checkSensitiveAction(action, snapshot)
            if (riskReason != null) {
                val approved = awaitUserConfirmation(action, describeAction(action, snapshot), riskReason)
                if (!approved) {
                    return "Skipped sensitive action by user"
                }
            }
        }

        // Execute physical device action
        return when (type) {
            "tap", "tap_element" -> {
                val pt = ActionResponseParser.resolvePointPx(action, snapshot)
                    ?: return "Tap failed: unknown target"
                showTapRipple(pt.first, pt.second)
                val ok = accessibility.performTap(pt.first, pt.second)
                if (ok) "Tapped (${pt.first.toInt()}, ${pt.second.toInt()})" else "Tap gesture cancelled"
            }
            "double_tap" -> {
                val pt = ActionResponseParser.resolvePointPx(action, snapshot)
                    ?: return "Double-tap failed: unknown target"
                showTapRipple(pt.first, pt.second)
                val ok = accessibility.performDoubleTap(pt.first, pt.second)
                if (ok) "Double-tapped" else "Double-tap failed"
            }
            "long_press" -> {
                val pt = ActionResponseParser.resolvePointPx(action, snapshot)
                    ?: return "Long-press failed: unknown target"
                showTapRipple(pt.first, pt.second)
                val ok = accessibility.performLongPress(pt.first, pt.second, action.durationMs ?: 700L)
                if (ok) "Long-pressed" else "Long-press failed"
            }
            "type_text" -> {
                val text = action.text.orEmpty()
                val pt = ActionResponseParser.resolvePointPx(action, snapshot)
                if (pt != null) showTapRipple(pt.first, pt.second)
                val ok = accessibility.performTypeText(
                    text = text,
                    targetX = pt?.first,
                    targetY = pt?.second,
                    submit = action.submit ?: false
                )
                if (ok) "Typed \"${text.take(30)}\"" else "Could not find editable text field"
            }
            "scroll" -> {
                val dir = action.direction ?: "down"
                val ok = accessibility.performDirectionalScroll(dir)
                if (ok) "Scrolled $dir" else "Scroll failed"
            }
            "swipe" -> {
                val x1 = ActionResponseParser.normalizedToPx(action.x ?: 500, snapshot.width)
                val y1 = ActionResponseParser.normalizedToPx(action.y ?: 750, snapshot.height)
                val x2 = ActionResponseParser.normalizedToPx(action.x2 ?: 500, snapshot.width)
                val y2 = ActionResponseParser.normalizedToPx(action.y2 ?: 250, snapshot.height)
                val ok = accessibility.performSwipe(x1, y1, x2, y2, action.durationMs ?: 350L)
                if (ok) "Swiped" else "Swipe failed"
            }
            "open_app" -> {
                val name = action.appName.orEmpty().ifBlank { action.text.orEmpty() }
                AppLauncher.launch(context, name).fold(
                    onSuccess = { it },
                    onFailure = { it.message ?: "Failed to open $name" }
                )
            }
            "back", "home", "recents", "notifications", "open_notifications", "quick_settings", "open_quick_settings" -> {
                val ok = accessibility.performSystemAction(type)
                if (ok) "System action: $type" else "System action $type failed"
            }
            else -> "Unknown action type: $type"
        }
    }

    private suspend fun awaitUserConfirmation(
        action: AgentAction,
        summary: String,
        reason: String
    ): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        confirmationDeferred = deferred
        _uiState.update {
            it.copy(
                phase = AgentPhase.WAITING_CONFIRMATION,
                statusLine = "Confirm: $summary",
                pendingConfirmation = PendingConfirmation(action, summary, reason)
            )
        }
        speakIfEnabled("Please confirm: $summary")
        return deferred.await()
    }

    private fun showTapRipple(xPx: Float, yPx: Float) {
        val ripple = OverlayAnnotation.TapRipple(
            id = UUID.randomUUID().toString(),
            xPx = xPx,
            yPx = yPx
        )
        addAnnotation(ripple)
        scope.launch {
            delay(850L)
            _uiState.update { state ->
                state.copy(annotations = state.annotations.filterNot { it.id == ripple.id })
            }
        }
    }

    private fun addAnnotation(annotation: OverlayAnnotation) {
        _uiState.update { state ->
            state.copy(annotations = (state.annotations + annotation).takeLast(10))
        }
    }

    private fun addOrReplaceNote(
        text: String,
        xPx: Float? = null,
        yPx: Float? = null,
        colorHex: String = "#38BDF8"
    ) {
        val note = OverlayAnnotation.FloatingNote(
            id = UUID.randomUUID().toString(),
            xPx = xPx,
            yPx = yPx,
            text = text,
            colorHex = colorHex
        )
        _uiState.update { state ->
            val withoutOldNotes = state.annotations.filterNot { it is OverlayAnnotation.FloatingNote }
            state.copy(annotations = withoutOldNotes + note)
        }
    }

    private fun describeAction(action: AgentAction, snapshot: ScreenSnapshot): String {
        val nodeLabel = action.elementId
            ?.let { id -> snapshot.nodes.firstOrNull { it.id == id }?.displayLabel() }
            ?.takeIf { it.isNotBlank() }
            ?: action.label?.takeIf { it.isNotBlank() }

        return when (action.type.lowercase()) {
            "tap", "tap_element" -> if (nodeLabel != null) "Tapping \"$nodeLabel\"" else "Tapping screen"
            "double_tap" -> if (nodeLabel != null) "Double-tapping \"$nodeLabel\"" else "Double-tapping"
            "long_press" -> if (nodeLabel != null) "Holding \"$nodeLabel\"" else "Long-pressing"
            "type_text" -> "Typing \"${action.text.orEmpty().take(24)}\""
            "scroll" -> "Scrolling ${action.direction ?: "down"}"
            "swipe" -> "Swiping screen"
            "open_app" -> "Opening ${action.appName ?: action.text ?: "app"}"
            "back" -> "Going back"
            "home" -> "Going home"
            "recents" -> "Opening recents"
            "highlight" -> "Highlighting ${nodeLabel ?: "area"}"
            "point" -> "Pointing to ${nodeLabel ?: "target"}"
            "note" -> "Posting on-screen note"
            "clear_annotations" -> "Clearing screen marks"
            "wait" -> "Waiting…"
            else -> action.type
        }
    }

    private fun speakIfEnabled(text: String, onDone: (() -> Unit)? = null) {
        if (latestSettings.speakReplies && !_uiState.value.isMuted) {
            voiceController.speak(text, onDone)
        } else {
            onDone?.invoke()
        }
    }

    private fun failTask(message: String) {
        appendMessage(MessageRole.SYSTEM, message)
        _uiState.update {
            it.copy(
                phase = AgentPhase.ERROR,
                statusLine = message.take(56),
                lastError = message,
                currentStep = 0,
                pendingConfirmation = null
            )
        }
    }

    private fun appendMessage(role: MessageRole, text: String, actionSummary: String? = null) {
        _uiState.update { state ->
            val updated = (state.messages + SessionMessage(role = role, text = text, actionSummary = actionSummary))
                .takeLast(60)
            state.copy(messages = updated)
        }
    }
}
