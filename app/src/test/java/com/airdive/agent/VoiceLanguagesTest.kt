package com.airdive.agent

import com.airdive.agent.voice.MicSpeechRecorder
import com.airdive.agent.voice.SpeechEndDetector
import com.airdive.agent.voice.VoiceLanguages
import com.airdive.agent.voice.VoiceLanguages.speechLocale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

class VoiceLanguagesTest {

    private fun language(text: String, vararg tags: String) = speechLocale(text, tags.toList(), Locale.US).toLanguageTag()

    @Test
    fun readsEachScriptWithAMatchingVoice() {
        assertEquals("en-US", language("Done, playing music"))
        assertEquals("bn", language("ঠিক আছে"))
        assertEquals("hi-IN", language("YouTube खोल दिया", "bn-BD", "hi-IN"))
        assertEquals("ur-PK", language("ٹھیک ہے", "ur-PK"))
        assertEquals("bn-BD", language("Settings খুলে দিয়েছি", "en-US", "bn-BD"))
        assertEquals("en-IN", language("Opened settings", "bn-BD", "en-IN"))
    }

    @Test
    fun picksSeveralLanguages() {
        val two = VoiceLanguages.toggle(VoiceLanguages.toggle(emptyList(), "bn-BD"), "en-US")
        assertEquals(listOf("bn-BD", "en-US"), two)
        assertEquals(listOf("en-US"), VoiceLanguages.toggle(two, "bn-BD"))
        assertTrue(VoiceLanguages.toggle(two, "").isEmpty())
    }

    /** Plays loudness levels (one per 100 ms) and returns after how many the recording ended. */
    private fun play(detector: SpeechEndDetector, levels: Sequence<Int>): Int {
        levels.forEachIndexed { i, level ->
            val tone = ShortArray(1600) { (level * sin(2 * PI * 200 * it / 16_000)).toInt().toShort() }
            if (detector.isOver(tone, tone.size)) return i + 1
        }
        return -1
    }

    private fun levels(vararg spans: Pair<Int, Int>) = spans.asSequence().flatMap { (level, count) -> List(count) { level } }

    @Test
    fun stopsAfterTheSpeakerFallsSilent() {
        val detector = SpeechEndDetector()
        // Quiet, talk, a short breath, talk again, then silence.
        val end = play(detector, levels(50 to 10, 5000 to 15, 50 to 6, 4000 to 10, 50 to 100))
        assertEquals(10 + 15 + 6 + 10 + 13, end)
        assertTrue(detector.heardSpeech)
    }

    @Test
    fun ignoresSteadyNoiseAndASingleKnock() {
        val fan = SpeechEndDetector()
        assertEquals(70, play(fan, levels(220 to 300)))
        assertFalse(fan.heardSpeech)
        val knock = SpeechEndDetector()
        play(knock, levels(40 to 10, 9000 to 1, 40 to 200))
        assertFalse(knock.heardSpeech)
    }

    @Test
    fun hearsSpeechOverANoisyRoom() {
        val detector = SpeechEndDetector()
        assertEquals(20 + 20 + 13, play(detector, levels(600 to 20, 6000 to 20, 600 to 100)))
    }

    @Test
    fun writesAValidWavHeader() {
        val wav = MicSpeechRecorder.wavFile(ByteArray(320), 16_000)
        assertEquals(364, wav.size)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals("data", String(wav, 36, 4))
    }
}
