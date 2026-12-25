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

    fun toggle(selected: List<String>, tag: String): List<String> = when {
        tag.isEmpty() -> emptyList()
        tag in selected -> selected - tag
        else -> selected + tag
    }

    fun englishNames(tags: List<String>): String =
        tags.joinToString(", ") { Locale.forLanguageTag(it).getDisplayName(Locale.ENGLISH) }

    /**
     * Picks the voice for a reply. An English voice cannot read Bengali or Hindi script, so the
     * reply's own script decides, and the chosen languages settle which accent or variant to use.
     */
    fun speechLocale(text: String, languages: List<String>, phone: Locale = Locale.getDefault()): Locale {
        val chosen = languages.map(Locale::forLanguageTag).ifEmpty { listOf(phone) }
        val byScript = text.firstNotNullOfOrNull { c -> scriptLanguages[Character.UnicodeScript.of(c.code)] }
        if (byScript != null) {
            return chosen.firstOrNull { it.language in byScript } ?: Locale.forLanguageTag(byScript.first())
        }
        // Latin letters: prefer a chosen language that is written in them.
        val nonLatin = scriptLanguages.values.flatten()
        return chosen.firstOrNull { it.language !in nonLatin } ?: chosen.first()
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
