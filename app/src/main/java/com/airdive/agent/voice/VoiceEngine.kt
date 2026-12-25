package com.airdive.agent.voice

/** Speech in and out. Implemented by [VoiceController], faked in tests. */
interface VoiceEngine {
    val isListening: Boolean

    /** BCP-47 tag, or blank for the phone's language. */
    fun setLanguage(tag: String)
    fun startListening()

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
