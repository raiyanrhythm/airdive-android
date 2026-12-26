package com.airdive.agent

import org.junit.Assert.assertFalse
import com.airdive.agent.voice.MicSoundMuter
import android.media.AudioManager
import android.app.Application
import android.content.Intent
import android.provider.AlarmClock
import androidx.test.core.app.ApplicationProvider
import com.airdive.agent.accessibility.PhoneShortcuts
import com.airdive.agent.data.SettingsRepository
import com.airdive.agent.model.AgentAction
import com.airdive.agent.model.ProviderType
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AndroidPiecesTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun quickEditsDoNotOverwriteEachOther() = runBlocking {
        val settings = SettingsRepository(context)
        repeat(20) { i ->
            launch { settings.update { it.copy(customInstructions = it.customInstructions + "x") } }
            launch { settings.update { it.copy(maxStepsPerTurn = 10 + i % 5) } }
        }
        coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.join() }
        assertEquals(20, settings.current().customInstructions.length)
    }

    @Test
    fun switchingProviderKeepsKeysApart() = runBlocking {
        val settings = SettingsRepository(context)
        settings.update { it.copy(provider = ProviderType.GEMINI, apiKey = "google", openAiApiKey = "") }
        settings.update { it.copy(provider = ProviderType.OPENAI_COMPATIBLE) }
        assertEquals("", settings.current().activeApiKey)
        settings.update { it.copy(openAiApiKey = "router") }
        settings.update { it.copy(provider = ProviderType.GEMINI) }
        assertEquals("google", settings.current().activeApiKey)
        assertEquals("router", settings.current().openAiApiKey)
    }

    @Test
    fun buildsShortcutIntents() {
        val (alarm, _) = PhoneShortcuts.intentFor(AgentAction(type = "set_alarm", hour = 6, minute = 30))
        assertEquals(AlarmClock.ACTION_SET_ALARM, alarm.action)
        assertEquals(6, alarm.getIntExtra(AlarmClock.EXTRA_HOUR, -1))

        val (dial, _) = PhoneShortcuts.intentFor(AgentAction(type = "dial", phone = "+880 1711-000000"))
        assertEquals(Intent.ACTION_DIAL, dial.action)
        assertEquals("+8801711000000", dial.data!!.schemeSpecificPart)

        val (web, _) = PhoneShortcuts.intentFor(AgentAction(type = "open_url", url = "example.com/a"))
        assertEquals("https://example.com/a", web.dataString)
    }

    @Test
    fun refusesBadShortcuts() {
        listOf(
            AgentAction(type = "open_url", url = "intent://evil"),
            AgentAction(type = "open_url", url = "file:///sdcard/x"),
            AgentAction(type = "set_alarm", hour = 25),
            AgentAction(type = "set_timer", seconds = 0)
        ).forEach { assertTrue(it.toString(), PhoneShortcuts.run(context, it)!!.isFailure) }
    }

    @Test
    fun mutesTheMicBeepWithoutTouchingTheUsersOwnMute() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val audio = context.getSystemService(AudioManager::class.java)
        val muter = MicSoundMuter(context)
        muter.mute()
        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))
        MicSoundMuter(context).restore() // as after a crash
        assertFalse(audio.isStreamMute(AudioManager.STREAM_MUSIC))

        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        muter.mute()
        muter.restore()
        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))
    }
}
