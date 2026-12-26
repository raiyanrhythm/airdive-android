package com.airdive.agent

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.airdive.agent.accessibility.ScreenDevice
import com.airdive.agent.accessibility.TypeResult
import com.airdive.agent.agent.AgentRuntime
import com.airdive.agent.agent.LlmClient
import com.airdive.agent.agent.OverlayController
import com.airdive.agent.data.SettingsRepository
import com.airdive.agent.model.AgentAction
import com.airdive.agent.model.AgentPhase
import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.ScreenSnapshot
import com.airdive.agent.model.SpeedPreset
import com.airdive.agent.model.UiNodeSnapshot
import com.airdive.agent.voice.Transcriber
import com.airdive.agent.voice.VoiceEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

/** Runs whole tasks through the real agent loop, with a fake phone, voice and AI server. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AgentRuntimeTest {

    private val server = MockWebServer()
    private val replies = LinkedBlockingQueue<String>()
    private val prompts = CopyOnWriteArrayList<String>()
    private val phone = FakePhone()
    private val voice = FakeVoice()
    private val hud = FakeHud()
    private lateinit var runtime: AgentRuntime

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                prompts.add(request.body.readUtf8())
                val text = replies.poll() ?: """{"status":"done","spoken_reply":"All done"}"""
                return MockResponse().setBody("""{"candidates":[{"content":{"parts":[{"text":${JsonPrimitive(text)}}]}}]}""")
            }
        }
        server.start()
        val context = ApplicationProvider.getApplicationContext<Application>()
        val settings = SettingsRepository(context)
        runBlocking { settings.update { AgentSettings(apiKey = "k", speedPreset = SpeedPreset.TURBO) } }
        runtime = AgentRuntime(
            context, settings, LlmClient(server.url("/v1beta").toString()),
            device = { phone }, voiceFactory = { voice.also { v -> v.listener = it } }
        )
        runtime.attachOverlay(hud)
    }

    @After
    fun tearDown() {
        runtime.stopCurrentTask()
        server.shutdown()
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for: $what. State: ${runtime.uiState.value}" }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(3)
        }
    }

    private fun waitForIdle() = waitUntil("task to end") { phase == AgentPhase.IDLE || phase == AgentPhase.ERROR }

    private val phase get() = runtime.uiState.value.phase

    private fun tap(id: Int) = """{"status":"continue","actions":[{"type":"tap","element_id":$id}]}"""

    @Test
    fun yesSpokenAloudAllowsASensitiveTap() {
        phone.show(node(1, "Pay ₹500"))
        replies.add(tap(1))
        runtime.submitUserInstruction("pay the bill", fromVoice = true)
        waitUntil("confirmation") { runtime.uiState.value.pendingConfirmation != null && voice.isListening }
        assertTrue(phone.log.isEmpty())
        voice.hearNothing()
        waitUntil("mic to come back for the answer") { voice.isListening }

        voice.hear("Yes, please")
        waitUntil("reply") { "All done" in voice.spoken }
        assertEquals(listOf("tap 100,140"), phone.log)
    }

    @Test
    fun anythingButYesBlocksTheTapAndSteersTheTask() {
        phone.show(node(1, "Delete chat"))
        replies.add(tap(1))
        runtime.submitUserInstruction("clean up")
        waitUntil("confirmation") { phase == AgentPhase.WAITING_CONFIRMATION }
        runtime.submitUserInstruction("archive it instead")
        waitForIdle()
        assertTrue(phone.log.isEmpty())
        assertTrue(prompts.last().contains("archive it instead"))
    }

    @Test
    fun anUnansweredConfirmationCountsAsNo() {
        phone.show(node(1, "Buy now"))
        replies.add(tap(1))
        runtime.submitUserInstruction("look at this shoe")
        waitUntil("confirmation") { phase == AgentPhase.WAITING_CONFIRMATION }
        waitUntil("timeout") { phase == AgentPhase.IDLE }
        assertTrue(phone.log.isEmpty())
    }

    private val alarmAndDone =
        """{"status":"done","spoken_reply":"Alarm set","actions":[{"type":"set_alarm","hour":6,"minute":30}]}"""

    @Test
    fun aShortcutFinishesWithASingleRequest() {
        replies.add(alarmAndDone)
        runtime.submitUserInstruction("wake me at 6:30")
        waitUntil("reply") { "Alarm set" in voice.spoken }
        waitForIdle()
        assertEquals(1, prompts.size)
    }

    @Test
    fun aFailedShortcutIsNeverReportedAsDone() {
        phone.shortcutsWork = false
        replies.add(alarmAndDone)
        runtime.submitUserInstruction("wake me at 6:30")
        waitUntil("second reply") { "All done" in voice.spoken }
        assertFalse("Alarm set" in voice.spoken)
        assertTrue(prompts.last().contains("No clock app"))
    }

    @Test
    fun aShortTaskIsNotPacedButALongOneIs() {
        runBlocking { runtime.settingsRepository.update { it.copy(speedPreset = SpeedPreset.FREE_TIER_SAFE) } }
        phone.onTouch = { phone.show(node(1, "Page ${phone.log.size}")) }
        repeat(5) { replies.add(tap(1)) }
        val start = android.os.SystemClock.elapsedRealtime()
        runtime.submitUserInstruction("tap five times")
        waitUntil("five taps") { phone.log.size == 5 }
        val fiveSteps = android.os.SystemClock.elapsedRealtime() - start
        assertTrue("took $fiveSteps ms", fiveSteps < 20_000)
        waitUntil("the sixth request") { "All done" in voice.spoken }
        assertTrue(android.os.SystemClock.elapsedRealtime() - start >= 60_000)
    }

    @Test
    fun aShortAnswerKeepsTheOriginalGoal() {
        replies.add("""{"status":"ask_user","spoken_reply":"Which Rahim?"}""")
        runtime.submitUserInstruction("text Rahim that I am late", fromVoice = true)
        waitUntil("question") { voice.isListening }
        voice.hear("Rahim from work")
        waitForIdle()
        listOf("text Rahim that I am late", "Which Rahim?", "Rahim from work").forEach {
            assertTrue(it, prompts.last().contains(it))
        }
    }

    private fun sayAndFinish(text: String) {
        runtime.submitUserInstruction(text, fromVoice = true)
        waitUntil("mic to come back") { voice.isListening }
    }

    private fun letPass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test
    fun theMicComesBackAfterEveryCommandAndSilence() {
        sayAndFinish("open youtube")
        voice.hear("search for songs")
        waitUntil("mic after the second command") { voice.isListening }
        assertEquals(2, prompts.size)
        voice.hearNothing()
        waitUntil("mic after silence") { voice.isListening }
        voice.fail()
        waitUntil("mic after a hiccup") { voice.isListening }

        voice.hear("stop")
        letPass(5000)
        assertFalse(voice.isListening)
    }

    @Test
    fun aTapOrLongSilenceEndsTheConversation() {
        sayAndFinish("open youtube")
        runtime.toggleVoiceListening()
        voice.hearNothing()
        letPass(5000)
        assertFalse(voice.isListening)

        sayAndFinish("open maps")
        letPass(121_000)
        voice.hearNothing()
        letPass(5000)
        assertFalse(voice.isListening)
        assertTrue(runtime.uiState.value.statusLine.contains("Mic is off"))
    }

    @Test
    fun aMicThatKeepsFailingIsReportedOnce() {
        sayAndFinish("open youtube")
        repeat(2) {
            voice.fail()
            waitUntil("retry") { voice.isListening }
        }
        voice.fail()
        letPass(5000)
        assertFalse(voice.isListening)
        assertEquals("busy", runtime.uiState.value.lastError)
    }

    @Test
    fun theMicWaitsWhileMusicPlaysAndStaysOffOnALockedPhone() {
        phone.playing = true
        runtime.submitUserInstruction("play a song", fromVoice = true)
        waitUntil("reply") { "All done" in voice.spoken }
        letPass(200_000)
        assertFalse(voice.isListening)
        phone.playing = false
        waitUntil("mic after the song") { voice.isListening }

        phone.locked = true
        voice.hearNothing()
        letPass(5000)
        assertFalse(voice.isListening)
    }

    @Test
    fun openingAnAppIsNotTheEndOfTheTask() {
        replies.add("""{"status":"done","spoken_reply":"Opened","actions":[{"type":"open_app","app_name":"YouTube"}]}""")
        replies.add(tap(1))
        runtime.submitUserInstruction("open youtube and play a song")
        waitUntil("the tap after opening") { "All done" in voice.spoken }
        assertEquals(listOf("open YouTube", "tap 100,140"), phone.log)
        assertFalse("Opened" in voice.spoken)
    }

    @Test
    fun typedTasksNeverOpenTheMicrophone() {
        replies.add("""{"status":"ask_user","spoken_reply":"Which one?"}""")
        runtime.submitUserInstruction("open the file")
        waitForIdle()
        assertFalse(voice.isListening)
    }

    @Test
    fun stoppingMidCaptureBringsTheHudBack() {
        phone.captureMs = 5_000
        runtime.submitUserInstruction("do something")
        waitUntil("capture") { hud.hidden }
        runtime.submitUserInstruction("stop")
        waitUntil("HUD visible") { !hud.hidden }
        assertEquals(AgentPhase.IDLE, phase)
        assertTrue(prompts.isEmpty())
    }

    @Test
    fun hidesTheHudOnlyForTouchesItWouldCatch() {
        phone.show(node(1, "Under the HUD"), node(5, "Elsewhere"))
        phone.onTouch = { hud.hiddenDuringTouch.add(hud.hidden) }
        hud.coveredY = 100f..200f
        replies.add(tap(1))
        replies.add(tap(5))
        runtime.submitUserInstruction("tap both")
        waitForIdle()
        assertEquals(listOf(true, false), hud.hiddenDuringTouch.toList())
        assertFalse(hud.hidden)
    }

    @Test
    fun doesNotTapAStaleTargetAfterTheScreenChanged() {
        phone.show(node(1, "Next"), node(2, "Continue"))
        phone.onTouch = { phone.show(node(1, "Pay"), node(2, "Pay everything")) }
        replies.add("""{"status":"continue","actions":[{"type":"tap","element_id":1},{"type":"tap","element_id":2}]}""")
        runtime.submitUserInstruction("go on")
        waitForIdle()
        assertEquals(1, phone.log.size)
    }

    @Test
    fun asksForHelpWhenNothingItDoesHasAnEffect() {
        phone.show(node(1, "Broken button"))
        repeat(10) { replies.add(tap(1)) }
        runtime.submitUserInstruction("press it")
        waitForIdle()
        assertEquals(4, phone.log.size)
        assertTrue(runtime.uiState.value.statusLine.contains("stuck"))
    }

    @Test
    fun runsPhoneShortcutsWithoutCallingThemStuck() {
        repeat(6) { replies.add("""{"status":"continue","actions":[{"type":"volume","command":"up"}]}""") }
        runtime.submitUserInstruction("much louder")
        waitForIdle()
        assertEquals(6, phone.log.count { it == "shortcut volume" })
        assertEquals("All done", runtime.uiState.value.statusLine)
    }

    @Test
    fun explainsALockedPhone() {
        phone.locked = true
        runtime.submitUserInstruction("open maps")
        waitForIdle()
        assertTrue(voice.spoken.last().contains("Unlock"))
    }
}

private class FakeHud : OverlayController {
    @Volatile
    @get:JvmName("isHiddenNow")
    var hidden = false
        private set
    var coveredY = 0f..0f
    val hiddenDuringTouch = CopyOnWriteArrayList<Boolean>()
    override fun setHidden(hidden: Boolean) {
        this.hidden = hidden
    }

    override fun covers(x: Float, y: Float) = !hidden && y in coveredY && coveredY.endInclusive > 0f
}

private class FakeVoice : VoiceEngine {
    lateinit var listener: VoiceEngine.Listener
    val spoken = CopyOnWriteArrayList<String>()
    override var isListening = false

    fun hear(text: String) {
        set(false)
        listener.onFinalText(text)
    }

    private fun set(listening: Boolean) {
        if (isListening == listening) return
        isListening = listening
        listener.onListeningChanged(listening)
    }

    override fun configure(languages: List<String>, transcriber: Transcriber?, micSound: Boolean) = Unit
    override fun startListening(silently: Boolean) = set(true)

    fun hearNothing() {
        set(false)
        listener.onNothingHeard()
    }

    fun fail() {
        set(false)
        listener.onError("busy")
    }
    override fun finishListening() = set(false)
    override fun cancelListening() = set(false)
    override fun stopSpeaking() = Unit
    override fun speak(text: String, onDone: (() -> Unit)?) {
        spoken.add(text)
        onDone?.invoke()
    }
}

private class FakePhone : ScreenDevice {
    val log = CopyOnWriteArrayList<String>()
    var locked = false
    var shortcutsWork = true
    var captureMs = 0L
    var onTouch: () -> Unit = {}
    private var nodes: List<UiNodeSnapshot> = listOf(node(1, "Home"))

    fun show(vararg shown: UiNodeSnapshot) {
        nodes = shown.toList()
    }

    override fun isLocked() = locked
    var playing = false
    override fun isPlayingAudio() = playing

    override suspend fun captureScreen(
        settings: AgentSettings, allowTextOnly: Boolean, setOverlayVisible: ((Boolean) -> Unit)?
    ): Result<ScreenSnapshot> = try {
        setOverlayVisible?.invoke(false)
        kotlinx.coroutines.delay(captureMs)
        Result.success(ScreenSnapshot(1000, 1000, "app", "aW1n", nodes))
    } finally {
        setOverlayVisible?.invoke(true)
    }

    override suspend fun awaitSettled(minMs: Long, maxMs: Long) = kotlinx.coroutines.delay(minMs)

    override suspend fun isStillOnScreen(node: UiNodeSnapshot) =
        nodes.any { it.top == node.top && it.displayLabel() == node.displayLabel() }

    private fun touch(entry: String): Boolean {
        log.add(entry)
        onTouch()
        return true
    }

    override suspend fun performTap(x: Float, y: Float, durationMs: Long) = touch("tap ${x.toInt()},${y.toInt()}")
    override suspend fun performDoubleTap(x: Float, y: Float) = touch("double")
    override suspend fun performLongPress(x: Float, y: Float, durationMs: Long) = touch("long")
    override suspend fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) = touch("swipe")
    override suspend fun performDirectionalScroll(direction: String) = touch("scroll $direction")
    override suspend fun performTypeText(text: String, targetX: Float?, targetY: Float?, submit: Boolean): TypeResult {
        touch("type $text")
        return TypeResult.TYPED
    }

    override fun performSystemAction(action: String) = touch(action)
    override fun launchApp(name: String) = Result.success("Opened $name").also { touch("open $name") }
    override fun runShortcut(action: AgentAction): Result<String> {
        touch("shortcut ${action.type}")
        return if (shortcutsWork) Result.success("ok") else Result.failure(IllegalStateException("No clock app"))
    }
}
