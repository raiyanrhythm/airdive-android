package com.airdive.agent.agent

import android.content.Context
import android.os.SystemClock
import com.airdive.agent.accessibility.AirDiveAccessibilityService
import com.airdive.agent.accessibility.ScreenDevice
import com.airdive.agent.accessibility.TypeResult
import com.airdive.agent.data.SettingsRepository
import com.airdive.agent.model.AgentAction
import com.airdive.agent.model.AgentMode
import com.airdive.agent.model.AgentPhase
import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.AgentUiState
import com.airdive.agent.model.MessageRole
import com.airdive.agent.model.OverlayAnnotation
import com.airdive.agent.model.PendingConfirmation
import com.airdive.agent.model.ProviderType
import com.airdive.agent.model.ScreenSnapshot
import com.airdive.agent.model.SessionMessage
import com.airdive.agent.voice.Transcriber
import com.airdive.agent.voice.VoiceController
import com.airdive.agent.voice.VoiceEngine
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** The floating HUD, as far as the agent has to know about it. */
interface OverlayController {
    fun setHidden(hidden: Boolean)

    /** True when a touch at this display position would land on the HUD instead of the app below. */
    fun covers(x: Float, y: Float): Boolean
}

/**
 * Central orchestrator for AirDive's real-time voice/text computer-use loop,
 * mid-task steering, safety confirmations, annotations, and TTS feedback.
 */
class AgentRuntime(
    context: Context,
    val settingsRepository: SettingsRepository,
    val llmClient: LlmClient = LlmClient(),
    private val device: () -> ScreenDevice? = { AirDiveAccessibilityService.instance },
    voiceFactory: (VoiceEngine.Listener) -> VoiceEngine = { VoiceController(context, it) }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(AgentUiState())
    val uiState: StateFlow<AgentUiState> = _uiState.asStateFlow()

    @Volatile
    private var latestSettings: AgentSettings = AgentSettings()

    private var overlay: OverlayController? = null

    private var activeTaskJob: Job? = null
    private var confirmationDeferred: CompletableDeferred<Boolean>? = null

    private val steeringQueue = ArrayDeque<String>()
    private val sessionHistory = mutableListOf<AgentPromptBuilder.StepHistoryEntry>()
    private val recentCallTimesMs = ArrayDeque<Long>()

    /** Set when AirDive stopped to wait for the user, so a short answer still means something. */
    private var openQuestion: OpenQuestion? = null

    /** The mic only reopens by itself for people who are talking, not for people who are typing. */
    private var lastInputWasVoice = false

    /** Hands-free: from a spoken command until the user stops it, the mic comes back after every task. */
    private var conversing = false
    private var listenAgainJob: Job? = null
    private var silentSinceMs = 0L
    private var micErrorsInARow = 0

    private data class OpenQuestion(val goal: String, val question: String)

    private val isTaskRunning: Boolean get() = activeTaskJob?.isActive == true

    private val voice: VoiceEngine = voiceFactory(object : VoiceEngine.Listener {
        override fun onPartialText(text: String) {
            _uiState.update { it.copy(partialTranscript = text) }
        }

        override fun onFinalText(text: String) = submitUserInstruction(text, fromVoice = true)

        override fun onListeningChanged(listening: Boolean) {
            _uiState.update { state ->
                when {
                    listening -> state.copy(phase = AgentPhase.LISTENING, statusLine = "Listening…")
                    state.phase != AgentPhase.LISTENING -> state
                    state.pendingConfirmation != null -> state.copy(
                        phase = AgentPhase.WAITING_CONFIRMATION,
                        statusLine = "Confirm: ${state.pendingConfirmation.summary}"
                    )
                    isTaskRunning -> state.copy(phase = AgentPhase.THINKING, statusLine = "Working…")
                    else -> state.copy(phase = AgentPhase.IDLE, statusLine = READY)
                }
            }
        }

        override fun onNothingHeard() {
            micErrorsInARow = 0
            if (listenAgain(silently = true)) return
            if (!isTaskRunning) _uiState.update { it.copy(statusLine = "Didn't catch that. Tap the mic to try again") }
        }

        override fun onError(message: String) {
            // Recognizers fail now and then when reopened quickly. Only a lasting problem ends the conversation.
            if (++micErrorsInARow <= MAX_MIC_ERRORS && listenAgain(silently = true)) return
            conversing = false
            appendMessage(MessageRole.SYSTEM, message)
            _uiState.update {
                it.copy(
                    phase = if (isTaskRunning) it.phase else AgentPhase.ERROR,
                    statusLine = message,
                    lastError = message
                )
            }
        }
    })

    init {
        scope.launch {
            settingsRepository.settingsFlow.collect { settings ->
                latestSettings = settings
                val canTranscribe = settings.provider == ProviderType.GEMINI && settings.hasUsableCredentials
                voice.configure(
                    settings.voiceLanguages,
                    if (canTranscribe) Transcriber { wav, tags -> llmClient.transcribe(settings, wav, tags) } else null,
                    settings.micSound
                )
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

    fun attachOverlay(controller: OverlayController?) {
        overlay = controller
    }

    fun setOverlayRunning(running: Boolean) {
        _uiState.update { it.copy(isOverlayRunning = running) }
    }

    fun toggleVoiceListening() {
        listenAgainJob?.cancel()
        if (voice.isListening) {
            // Ends the conversation, unless the user had just said something.
            conversing = false
            voice.finishListening()
        } else {
            voice.startListening()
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
        openQuestion = null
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
        val deferred = confirmationDeferred ?: return
        confirmationDeferred = null
        voice.stopSpeaking()
        voice.cancelListening()
        _uiState.update {
            it.copy(
                pendingConfirmation = null,
                phase = if (isTaskRunning) AgentPhase.ACTING else AgentPhase.IDLE
            )
        }
        deferred.complete(approved)
    }

    fun stopCurrentTask(announce: Boolean = true) {
        conversing = false
        listenAgainJob?.cancel()
        val wasRunning = isTaskRunning
        voice.cancelListening()
        voice.stopSpeaking()
        confirmationDeferred = null
        openQuestion = null
        steeringQueue.clear()
        activeTaskJob?.cancel()
        activeTaskJob = null
        _uiState.update {
            it.copy(
                phase = AgentPhase.IDLE,
                statusLine = if (wasRunning) "Stopped" else READY,
                partialTranscript = "",
                pendingConfirmation = null,
                currentStep = 0
            )
        }
        if (announce && wasRunning) {
            appendMessage(MessageRole.SYSTEM, "Stopped by you.")
        }
    }

    /**
     * Entry point for both voice transcripts and typed text in the floating HUD or main app.
     * While a task runs, the words answer its pending confirmation or steer it.
     */
    fun submitUserInstruction(rawInstruction: String, fromVoice: Boolean = false) {
        val instruction = rawInstruction.trim()
        if (instruction.isEmpty()) return

        lastInputWasVoice = fromVoice
        conversing = fromVoice && latestSettings.continuousListen
        micErrorsInARow = 0
        listenAgainJob?.cancel()
        appendMessage(MessageRole.USER, instruction)

        // With nothing running, "pause" is about the user's music rather than about AirDive.
        val meansMedia = !isTaskRunning && instruction.lowercase().trim(' ', '.', '!') == "pause"
        if (SafetyGuard.isStopCommand(instruction) && !meansMedia) {
            stopCurrentTask(announce = false)
            speakIfEnabled("Okay, stopped.")
            return
        }

        if (!isTaskRunning) {
            startAgentLoop(instruction)
            return
        }

        if (confirmationDeferred != null) {
            when (SafetyGuard.parseAnswer(instruction)) {
                SafetyGuard.Answer.YES -> return resolveConfirmation(true)
                SafetyGuard.Answer.NO -> return resolveConfirmation(false)
                null -> Unit // anything else is a new direction, so the risky action must not run
            }
        }
        steeringQueue.addLast(instruction)
        _uiState.update { it.copy(statusLine = "Got it: $instruction") }
        resolveConfirmation(false)
    }

    private fun startAgentLoop(instruction: String) {
        activeTaskJob?.cancel()
        voice.stopSpeaking()
        steeringQueue.clear()
        clearAnnotations()

        val goal = openQuestion?.let { open ->
            "${open.goal.takeLast(MAX_CARRIED_GOAL)}\n" +
                "(You then told the user: \"${open.question}\" The user replied: \"$instruction\". " +
                "If that reply is a new, unrelated request, do only the new request.)"
        } ?: instruction
        openQuestion = null

        activeTaskJob = scope.launch {
            try {
                runTask(goal, instruction)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                failTask(goal, t.message ?: "Something went wrong")
            }
        }
    }

    private suspend fun runTask(initialGoal: String, instruction: String) {
        _uiState.update {
            it.copy(phase = AgentPhase.THINKING, statusLine = "Looking at your screen…", lastError = null, currentStep = 1)
        }
        latestSettings = settingsRepository.current()

        val phone = device()
        when {
            !latestSettings.hasUsableCredentials ->
                return failTask(initialGoal, "Add your free Gemini API key in the AirDive app first.")
            phone == null ->
                return failTask(initialGoal, "Turn on AirDive in your phone's Accessibility settings first.")
            phone.isLocked() ->
                return failTask(initialGoal, "Unlock your phone first, then ask me again.")
        }

        val maxSteps = latestSettings.maxStepsPerTurn.coerceIn(3, 40)
        var goal = initialGoal
        var said: String? = instruction
        var step = 0
        var previousFingerprint: Int? = null
        var actedLastStep = false
        var stepsWithoutEffect = 0

        while (step < maxSteps) {
            step++
            var steering: String? = null
            if (steeringQueue.isNotEmpty()) {
                steering = steeringQueue.joinToString("; ")
                steeringQueue.clear()
                goal = "$goal (Updated by user: $steering)"
                said = steering
                step = 1 // a new direction gets a full set of steps
                stepsWithoutEffect = 0
            }

            _uiState.update {
                it.copy(
                    phase = if (it.phase == AgentPhase.LISTENING) it.phase else AgentPhase.THINKING,
                    currentStep = step,
                    maxSteps = maxSteps,
                    statusLine = "Looking at your screen…"
                )
            }

            // The service can be restarted by Android mid-task, so never hold on to an old instance.
            val current = device() ?: return failTask(goal, "Accessibility access was turned off. Turn it on to continue.")
            val snapshot = captureWithRetry(current).getOrElse { err ->
                return failTask(goal, err.message ?: "Could not see the screen")
            }

            if (actedLastStep && previousFingerprint != null) {
                if (snapshot.fingerprint == previousFingerprint) {
                    stepsWithoutEffect++
                    val last = sessionHistory.removeAt(sessionHistory.lastIndex)
                    sessionHistory.add(last.copy(resultSummary = "${last.resultSummary} (the screen did not change)"))
                } else {
                    stepsWithoutEffect = 0
                }
            }
            if (stepsWithoutEffect >= MAX_STEPS_WITHOUT_EFFECT) {
                return pauseFor(goal, "I'm stuck. My last few tries changed nothing on this screen. What should I do?")
            }
            previousFingerprint = snapshot.fingerprint

            waitForRateLimit()

            _uiState.update { it.copy(statusLine = "Thinking…") }
            val turn = llmClient.requestNextStep(
                settings = latestSettings,
                systemPrompt = AgentPromptBuilder.buildSystemPrompt(latestSettings),
                userPrompt = AgentPromptBuilder.buildUserTurnPrompt(goal, steering, snapshot, sessionHistory),
                screenshotJpegBase64 = snapshot.jpegBase64,
                onStatusUpdate = { status -> _uiState.update { it.copy(statusLine = status) } }
            ).getOrElse { err ->
                return failTask(goal, err.message ?: "The AI request failed")
            }

            // The user spoke while the AI was thinking: its answer is about the old request.
            if (steeringQueue.isNotEmpty()) {
                actedLastStep = false
                continue
            }

            // Marks from the previous step point at a screen that may be gone.
            if (step > 1 || turn.actions.isNotEmpty()) clearAnnotations()
            if (turn.overlayNote.isNotBlank()) addOrReplaceNote(turn.overlayNote)

            val batch = executeActions(turn.actions, snapshot)
            actedLastStep = batch.operatedPhone
            // "Done" was written before the actions ran. Unless they were simple background ones that
            // worked, look at the result first: there may be steps left, and nothing is confirmed yet.
            val doneTooSoon = turn.status == "done" && (!batch.completed || batch.operatedPhone)
            val spokenReply = if (doneTooSoon) "" else turn.spokenReply

            sessionHistory.add(
                AgentPromptBuilder.StepHistoryEntry(
                    step = step,
                    userInstruction = said,
                    actionSummary = batch.descriptions.joinToString(", ").ifEmpty { turn.status },
                    resultSummary = batch.results.joinToString("; ").ifEmpty { "ok" },
                    agentSaid = spokenReply.ifBlank { null }
                )
            )
            said = null
            if (sessionHistory.size > MAX_HISTORY) sessionHistory.removeAt(0)

            val message = spokenReply.ifBlank { turn.overlayNote }.ifBlank { turn.thought }
            if (message.isNotBlank()) {
                appendMessage(
                    role = MessageRole.AGENT,
                    text = message,
                    actionSummary = batch.descriptions.takeIf { it.isNotEmpty() }?.joinToString(" · ")
                )
            }

            if (steeringQueue.isEmpty() && !doneTooSoon) {
                when (turn.status) {
                    "done" -> return finish(turn.spokenReply)
                    "ask_user" -> {
                        val question = turn.spokenReply.ifBlank { turn.overlayNote }.ifBlank { "What should I do next?" }
                        return pauseFor(goal, question, alreadyLogged = message == question)
                    }
                }
            }

            // Do not talk over someone who is talking to us.
            if (spokenReply.isNotBlank() && !voice.isListening) speakIfEnabled(spokenReply)

            // Look again as soon as the screen stops moving. A new app can sit still while it loads.
            if (batch.operatedPhone) {
                val maxMs = latestSettings.speedPreset.stepDelayMs
                device()?.awaitSettled(minMs = if (batch.openedScreen) maxMs / 2 else MIN_SETTLE_MS, maxMs = maxMs)
            }
        }

        pauseFor(goal, "I've used all $maxSteps steps for this. Should I keep going?")
    }

    private fun finish(reply: String) {
        _uiState.update {
            it.copy(phase = AgentPhase.IDLE, statusLine = reply.ifBlank { "Done" }, currentStep = 0)
        }
        fadeNoteLater()
        val thisTask = activeTaskJob
        speakIfEnabled(reply) {
            // Not if the user has stopped or started something else while the reply was read out.
            if (activeTaskJob === thisTask) listenAgain()
        }
    }

    /** Ends the turn with a question. The user's next words are read as the answer to it. */
    private fun pauseFor(goal: String, question: String, alreadyLogged: Boolean = false) {
        openQuestion = OpenQuestion(goal, question)
        if (!alreadyLogged) appendMessage(MessageRole.AGENT, question)
        _uiState.update { it.copy(phase = AgentPhase.IDLE, statusLine = question, currentStep = 0) }
        val listenForAnswer = lastInputWasVoice
        val thisTask = activeTaskJob
        speakIfEnabled(question) {
            if (activeTaskJob === thisTask && !listenAgain() && listenForAnswer) voice.startListening()
        }
    }

    /**
     * Opens the mic for the next command of a hands-free conversation. [silently] is for trying again
     * after silence. Returns false when there is no conversation to carry on.
     */
    private fun listenAgain(silently: Boolean = false): Boolean {
        if (!conversing || !latestSettings.continuousListen) return false
        if (!silently) silentSinceMs = SystemClock.elapsedRealtime()
        listenAgainJob?.cancel()
        listenAgainJob = scope.launch {
            delay(MIC_REOPEN_MS)
            val waitingSince = SystemClock.elapsedRealtime()
            while (device()?.isPlayingAudio() == true) {
                if (SystemClock.elapsedRealtime() - waitingSince >= MAX_AUDIO_WAIT_MS) return@launch endConversation()
                if (!isTaskRunning) _uiState.update { it.copy(statusLine = "Mic waits until the sound stops. Tap it to talk now") }
                delay(1000L)
                silentSinceMs = SystemClock.elapsedRealtime()
            }
            when {
                // The mic comes back when the task ends. Until then, only a yes or no is awaited.
                isTaskRunning && confirmationDeferred == null -> Unit
                device()?.isLocked() != false -> endConversation()
                SystemClock.elapsedRealtime() - silentSinceMs >= MAX_SILENCE_MS -> endConversation()
                !voice.isListening -> voice.startListening(silently)
            }
        }
        return true
    }

    private fun endConversation() {
        conversing = false
        if (!isTaskRunning) _uiState.update { it.copy(statusLine = "Mic is off. Tap it to talk") }
    }

    /** Free tiers count requests per minute, so short tasks run at full speed and only long ones wait. */
    private suspend fun waitForRateLimit() {
        val limit = latestSettings.speedPreset.maxCallsPerMinute
        while (recentCallTimesMs.size >= limit) {
            val waitMs = recentCallTimesMs[recentCallTimesMs.size - limit] + MINUTE_MS - SystemClock.elapsedRealtime()
            if (waitMs <= 0L) break
            _uiState.update { it.copy(statusLine = "Pacing for the free tier (${(waitMs + 999) / 1000}s)…") }
            delay(waitMs)
        }
        recentCallTimesMs.addLast(SystemClock.elapsedRealtime())
        while (recentCallTimesMs.size > MAX_TRACKED_CALLS) recentCallTimesMs.removeFirst()
    }

    private class BatchResult(
        val descriptions: List<String>,
        val results: List<String>,
        val operatedPhone: Boolean,
        /** The last action opened another app or screen. */
        val openedScreen: Boolean,
        /** Every action ran and none failed. */
        val completed: Boolean
    )

    private suspend fun executeActions(actions: List<AgentAction>, snapshot: ScreenSnapshot): BatchResult {
        val descriptions = mutableListOf<String>()
        val results = mutableListOf<String>()
        var operatedPhone = false
        var openedScreen = false
        var failed = false
        if (actions.isNotEmpty()) _uiState.update { it.copy(phase = AgentPhase.ACTING) }

        for ((index, action) in actions.take(MAX_ACTIONS_PER_STEP).withIndex()) {
            if (index > 0) delay(BETWEEN_ACTIONS_MS)
            if (steeringQueue.isNotEmpty()) {
                results.add("Interrupted by new user steering")
                break
            }
            val type = action.type.lowercase().trim()
            val phone = device() ?: run {
                results.add("Accessibility access was turned off")
                null
            } ?: break

            // The element list was read before the first action. Later taps in the same step may
            // now sit on a different button, so check before touching anything.
            if (operatedPhone && type in TARGETED_ACTIONS && !isTargetFresh(phone, action, snapshot)) {
                results.add("Rest skipped: the screen changed")
                break
            }

            val summary = describeAction(action, snapshot)
            descriptions.add(summary)
            _uiState.update { it.copy(statusLine = summary) }
            try {
                results.add(executeSingleAction(phone, action, snapshot))
            } catch (e: ActionFailed) {
                failed = true
                results.add(e.message.orEmpty())
            }

            if (type !in VISUAL_ACTIONS && type !in BACKGROUND_ACTIONS && latestSettings.mode == AgentMode.FULL_CONTROL) operatedPhone = true
            if (type in SCREEN_CHANGING_ACTIONS) {
                openedScreen = true
                break
            }
        }
        return BatchResult(descriptions, results, operatedPhone, openedScreen, !failed && descriptions.size == actions.size)
    }

    private suspend fun isTargetFresh(phone: ScreenDevice, action: AgentAction, snapshot: ScreenSnapshot): Boolean {
        // Typing into whatever has focus is fine right after a tap opened a search box.
        if (action.type.lowercase().trim() == "type_text") {
            val target = snapshot.targetOf(action) ?: return true
            return phone.isStillOnScreen(target)
        }
        // Games and canvases expose no elements to compare with.
        val target = snapshot.targetOf(action) ?: return snapshot.nodes.isEmpty()
        return phone.isStillOnScreen(target)
    }

    private suspend fun captureWithRetry(phone: ScreenDevice): Result<ScreenSnapshot> {
        val setVisible: ((Boolean) -> Unit)? = overlay?.let { hud -> { visible -> hud.setHidden(!visible) } }
        val first = phone.captureScreen(latestSettings, allowTextOnly = false, setVisible)
        if (first.isSuccess) return first
        // Android throttles screenshots, so wait and retry once. If the app blocks screenshots
        // altogether, go on with the element list alone.
        delay(950L)
        return phone.captureScreen(latestSettings, allowTextOnly = true, setVisible)
    }

    /** Runs a gesture with the HUD out of the way if it would otherwise catch the touch itself. */
    private suspend fun <T> touching(vararg points: Pair<Float, Float>, gesture: suspend () -> T): T {
        val hud = overlay?.takeIf { o -> points.any { (x, y) -> o.covers(x, y) } } ?: return gesture()
        try {
            hud.setHidden(true)
            delay(HUD_HIDE_MS)
            return gesture()
        } finally {
            hud.setHidden(false)
        }
    }

    /** The message tells the AI what went wrong. */
    private class ActionFailed(message: String) : Exception(message)

    /** Returns what happened, or throws [ActionFailed]. */
    private suspend fun executeSingleAction(
        phone: ScreenDevice,
        action: AgentAction,
        snapshot: ScreenSnapshot
    ): String {
        val settings = latestSettings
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
                val ms = (action.durationMs ?: 1000).toLong().coerceIn(200L, 5000L)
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
                    throw ActionFailed("The user did not allow this action. Do not try it again unless they ask")
                }
                // The user may have taken a while, and the approval was for what was on screen then.
                val target = snapshot.targetOf(action)
                if (target != null && !phone.isStillOnScreen(target)) {
                    throw ActionFailed("Approved, but the screen changed meanwhile, so nothing was tapped")
                }
            }
        }

        val point = ActionResponseParser.resolvePointPx(action, snapshot)
        return when (type) {
            "tap", "tap_element", "double_tap", "long_press" -> {
                if (point == null) throw ActionFailed("Tap failed: unknown target")
                val (x, y) = point
                showTapRipple(x, y)
                val ok = touching(point) {
                    when (type) {
                        "double_tap" -> phone.performDoubleTap(x, y)
                        "long_press" -> phone.performLongPress(x, y, (action.durationMs ?: 700).toLong())
                        else -> phone.performTap(x, y)
                    }
                }
                if (ok) "ok" else throw ActionFailed("The touch was cancelled by Android")
            }
            "type_text" -> {
                val text = action.text.orEmpty()
                if (point != null) showTapRipple(point.first, point.second)
                val result = if (point != null) {
                    touching(point) { phone.performTypeText(text, point.first, point.second, action.submit ?: false) }
                } else {
                    phone.performTypeText(text, null, null, action.submit ?: false)
                }
                when (result) {
                    TypeResult.TYPED -> "Typed"
                    TypeResult.TYPED_NOT_SUBMITTED ->
                        throw ActionFailed("Typed, but could not press enter. Tap the search or send button")
                    TypeResult.NO_FIELD -> throw ActionFailed("No text field took focus")
                    TypeResult.REJECTED -> throw ActionFailed("The text field refused the text")
                }
            }
            "scroll" -> {
                val dir = action.direction ?: "down"
                val w = snapshot.width.toFloat()
                val h = snapshot.height.toFloat()
                val path = if (dir == "left" || dir == "right") {
                    arrayOf(w * 0.2f to h * 0.5f, w * 0.8f to h * 0.5f)
                } else {
                    arrayOf(w * 0.5f to h * 0.27f, w * 0.5f to h * 0.75f)
                }
                val ok = touching(*path) { phone.performDirectionalScroll(dir) }
                if (ok) "Scrolled $dir" else throw ActionFailed("Scroll failed")
            }
            "swipe" -> {
                val x1 = ActionResponseParser.normalizedToPx(action.x ?: 500, snapshot.width)
                val y1 = ActionResponseParser.normalizedToPx(action.y ?: 750, snapshot.height)
                val x2 = ActionResponseParser.normalizedToPx(action.x2 ?: 500, snapshot.width)
                val y2 = ActionResponseParser.normalizedToPx(action.y2 ?: 250, snapshot.height)
                val ok = touching(x1 to y1, x2 to y2) {
                    phone.performSwipe(x1, y1, x2, y2, (action.durationMs ?: 350).toLong())
                }
                if (ok) "Swiped" else throw ActionFailed("Swipe failed")
            }
            "open_app" -> {
                val name = action.appName.orEmpty().ifBlank { action.text.orEmpty() }
                phone.launchApp(name).fold(
                    onSuccess = { it },
                    onFailure = { throw ActionFailed(it.message ?: "Failed to open $name") }
                )
            }
            "back", "home", "recents", "notifications", "open_notifications", "quick_settings", "open_quick_settings" -> {
                val ok = phone.performSystemAction(type)
                if (ok) "System action: $type" else throw ActionFailed("System action $type failed")
            }
            else -> phone.runShortcut(action)?.fold(
                onSuccess = { it },
                onFailure = { throw ActionFailed(it.message ?: "$type failed") }
            ) ?: throw ActionFailed("Unknown action type: $type")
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
        val listenForAnswer = lastInputWasVoice
        speakIfEnabled("$summary. Yes or no?") {
            if (listenForAnswer && confirmationDeferred === deferred) {
                silentSinceMs = SystemClock.elapsedRealtime()
                voice.startListening()
            }
        }
        // No answer counts as no: a forgotten question must never end in a payment.
        val approved = withTimeoutOrNull(CONFIRMATION_TIMEOUT_MS) { deferred.await() }
        if (approved == null) resolveConfirmation(false)
        return approved ?: false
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

    /** Notes are read in a few seconds. Highlights stay until the user clears them or asks again. */
    private fun fadeNoteLater() {
        val note = _uiState.value.annotations.filterIsInstance<OverlayAnnotation.FloatingNote>().lastOrNull() ?: return
        scope.launch {
            delay(NOTE_VISIBLE_MS)
            _uiState.update { state -> state.copy(annotations = state.annotations.filterNot { it.id == note.id }) }
        }
    }

    private fun describeAction(action: AgentAction, snapshot: ScreenSnapshot): String {
        val nodeLabel = snapshot.targetOf(action)?.displayLabel()?.take(60)
            ?.takeIf { it.isNotBlank() }
            ?: action.label?.takeIf { it.isNotBlank() }

        return when (action.type.lowercase()) {
            "tap", "tap_element" -> if (nodeLabel != null) "Tapping \"$nodeLabel\"" else "Tapping screen"
            "double_tap" -> if (nodeLabel != null) "Double-tapping \"$nodeLabel\"" else "Double-tapping"
            "long_press" -> if (nodeLabel != null) "Holding \"$nodeLabel\"" else "Long-pressing"
            "type_text" -> if (snapshot.targetOf(action)?.isPassword == true) "Typing a password" else "Typing \"${action.text.orEmpty().take(24)}\""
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
            "open_url" -> "Opening ${action.url.orEmpty().take(40)}"
            "web_search" -> "Searching for \"${action.query ?: action.text.orEmpty()}\""
            "navigate" -> "Finding ${action.query ?: action.text.orEmpty()} on the map"
            "dial" -> "Opening the dialer"
            "set_alarm" -> "Setting an alarm"
            "set_timer" -> "Setting a timer"
            "media" -> "Music: ${action.command.orEmpty()}"
            "volume" -> "Volume ${action.command.orEmpty()}"
            else -> action.type
        }
    }

    private fun speakIfEnabled(text: String, onDone: (() -> Unit)? = null) {
        if (latestSettings.speakReplies && text.isNotBlank()) {
            voice.speak(text, onDone)
        } else {
            onDone?.invoke()
        }
    }

    /** Reports a problem out loud and keeps the goal, so "try again" picks the task back up. */
    private fun failTask(goal: String, message: String) {
        openQuestion = OpenQuestion(goal, message)
        val thisTask = activeTaskJob
        speakIfEnabled(message) {
            if (activeTaskJob === thisTask) listenAgain()
        }
        appendMessage(MessageRole.SYSTEM, message)
        _uiState.update {
            it.copy(
                phase = AgentPhase.ERROR,
                statusLine = message,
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

    private companion object {
        const val READY = "Tap the mic or type"
        const val MAX_HISTORY = 24
        const val MAX_CARRIED_GOAL = 1500
        const val MAX_ACTIONS_PER_STEP = 12
        const val MAX_STEPS_WITHOUT_EFFECT = 4
        const val CONFIRMATION_TIMEOUT_MS = 90_000L
        const val NOTE_VISIBLE_MS = 12_000L
        const val HUD_HIDE_MS = 60L
        const val BETWEEN_ACTIONS_MS = 240L
        const val MIN_SETTLE_MS = 350L
        const val MINUTE_MS = 60_000L
        const val MIC_REOPEN_MS = 300L
        const val MAX_MIC_ERRORS = 2
        const val MAX_SILENCE_MS = 120_000L
        const val MAX_AUDIO_WAIT_MS = 600_000L
        const val MAX_TRACKED_CALLS = 120

        val VISUAL_ACTIONS = setOf("highlight", "point", "note", "clear_annotations", "wait")

        /** These work without changing what is on screen. */
        val BACKGROUND_ACTIONS = setOf("media", "volume", "set_alarm", "set_timer")
        val TARGETED_ACTIONS = setOf("tap", "tap_element", "double_tap", "long_press", "type_text")

        /** After these, everything read from the old screen is out of date. */
        val SCREEN_CHANGING_ACTIONS = setOf(
            "open_app", "back", "home", "recents", "notifications", "open_notifications", "quick_settings",
            "open_quick_settings", "open_url", "web_search", "navigate", "dial"
        )
    }
}
