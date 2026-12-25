package com.airdive.agent.voice

import java.util.Locale

object VoiceLanguages {

    data class Option(val tag: String, val label: String)

    val options = listOf(
        Option("", "Phone language"),
        Option("en-US", "English (US)"),
        Option("en-IN", "English (India)"),
        Option("en-GB", "English (UK)"),
        Option("bn-BD", "বাংলা (বাংলাদেশ)"),
        Option("bn-IN", "বাংলা (ভারত)"),
        Option("hi-IN", "हिन्दी"),
        Option("ur-PK", "اردو"),
        Option("ar-SA", "العربية"),
        Option("es-ES", "Español"),
        Option("fr-FR", "Français"),
        Option("pt-BR", "Português"),
        Option("id-ID", "Bahasa Indonesia"),
        Option("ta-IN", "தமிழ்"),
        Option("te-IN", "తెలుగు")
    )

    fun localeFor(tag: String): Locale =
        if (tag.isBlank()) Locale.getDefault() else Locale.forLanguageTag(tag)

    /**
     * Picks the voice for a reply. An English voice cannot read Bengali or Hindi script,
     * so the reply's own script wins over the chosen language when the two do not match.
     */
    fun speechLocale(text: String, preferred: Locale): Locale {
        val candidates = text.firstNotNullOfOrNull { c -> scriptLanguages[Character.UnicodeScript.of(c.code)] }
            ?: return preferred
        return if (preferred.language in candidates) preferred else Locale.forLanguageTag(candidates.first())
    }

    private val scriptLanguages = mapOf(
        Character.UnicodeScript.BENGALI to listOf("bn"),
        Character.UnicodeScript.DEVANAGARI to listOf("hi", "mr", "ne"),
        Character.UnicodeScript.ARABIC to listOf("ar", "ur", "fa"),
        Character.UnicodeScript.TAMIL to listOf("ta"),
        Character.UnicodeScript.TELUGU to listOf("te"),
        Character.UnicodeScript.GUJARATI to listOf("gu"),
        Character.UnicodeScript.GURMUKHI to listOf("pa"),
        Character.UnicodeScript.KANNADA to listOf("kn"),
        Character.UnicodeScript.MALAYALAM to listOf("ml")
    )
}
