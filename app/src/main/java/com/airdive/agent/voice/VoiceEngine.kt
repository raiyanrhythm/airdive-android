package com.airdive.agent.voice

/** Speech in and out. Implemented by [VoiceController], faked in tests. */
interface VoiceEngine {
    val isListening: Boolean

    /**
     * [languages] are BCP-47 tags, the main one first. Empty means the phone's language.
     * [transcriber] is used when there are several, so they can be mixed within one sentence.
     * [micSound] is whether the phone may beep when the mic opens and closes.
     */
    fun configure(languages: List<String>, transcriber: Transcriber?, micSound: Boolean)
    /** [silently] skips the opening beep, for reopening the mic again and again while waiting for the user. */
    fun startListening(silently: Boolean = false)

    /** Stops recording but still delivers what was said so far. */
    fun finishListening()

    /** Stops recording and throws away what was said. */
    fun cancelListening()

    /** [onDone] runs on the main thread when speech ends by itself, not when it is interrupted. */
    fun speak(text: String, onDone: (() -> Unit)? = null)
    fun stopSpeaking()

    interface Listener {
        fun onPartialText(text: String)
        fun onFinalText(text: String)
        fun onListeningChanged(listening: Boolean)
        fun onNothingHeard()
        fun onError(message: String)
    }
}

/** Turns a WAV recording into text. Blank when nothing was said. */
fun interface Transcriber {
    suspend fun transcribe(wav: ByteArray, languages: List<String>): Result<String>
}
