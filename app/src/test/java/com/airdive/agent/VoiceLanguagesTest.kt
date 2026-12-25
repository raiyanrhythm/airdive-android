package com.airdive.agent

import com.airdive.agent.voice.VoiceLanguages.speechLocale
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class VoiceLanguagesTest {
    @Test
    fun readsEachScriptWithAMatchingVoice() {
        val us = Locale.US
        val urdu = Locale.forLanguageTag("ur-PK")
        assertEquals(us, speechLocale("Done, playing music", us))
        assertEquals("bn", speechLocale("ঠিক আছে", us).language)
        assertEquals("hi", speechLocale("YouTube खोल दिया", us).language)
        assertEquals(urdu, speechLocale("ٹھیک ہے", urdu))
    }
}
