package com.airdive.agent.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID

/**
 * Manages on-device Android SpeechRecognizer and TextToSpeech on the main looper,
 * supporting live partial transcripts and instant TTS barge-in cancellation.
 */
class VoiceController(
    private val context: Context,
    private val onPartialText: (String) -> Unit,
    private val onFinalText: (String) -> Unit,
    private val onListeningChanged: (Boolean) -> Unit,
    private val onError: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    @Volatile
    var isListening: Boolean = false
        private set

    init {
        mainHandler.post {
            tts = TextToSpeech(context.applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.language = Locale.getDefault()
                    tts?.setSpeechRate(1.08f)
                }
            }
        }
    }

    fun startListening() {
        mainHandler.post {
            stopSpeakingInternal()
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onError("Speech recognition service unavailable on this device")
                return@post
            }
            if (isListening) return@post

            val recognizer = ensureRecognizer()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            }
            isListening = true
            onListeningChanged(true)
            runCatching { recognizer.startListening(intent) }
                .onFailure { err ->
                    isListening = false
                    onListeningChanged(false)
                    onError(err.message ?: "Unable to start microphone")
                }
        }
    }

    fun stopListening() {
        mainHandler.post {
            if (!isListening) return@post
            isListening = false
            onListeningChanged(false)
            runCatching { speechRecognizer?.stopListening() }
        }
    }

    fun speak(text: String, onDone: (() -> Unit)? = null) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) {
            onDone?.invoke()
            return
        }
        mainHandler.post {
            if (!ttsReady || tts == null) {
                onDone?.invoke()
                return@post
            }
            val id = UUID.randomUUID().toString()
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == id) onDone?.invoke()
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == id) onDone?.invoke()
                }
            })
            tts?.speak(cleaned, TextToSpeech.QUEUE_FLUSH, null, id)
        }
    }

    fun stopSpeaking() {
        mainHandler.post { stopSpeakingInternal() }
    }

    private fun stopSpeakingInternal() {
        runCatching { tts?.stop() }
    }

    private fun ensureRecognizer(): SpeechRecognizer {
        speechRecognizer?.let { return it }
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() {
                isListening = false
                onListeningChanged(false)
            }

            override fun onError(error: Int) {
                isListening = false
                onListeningChanged(false)
                onPartialText("")
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    return
                }
                val msg = when (error) {
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required"
                    SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Voice network error"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer busy — try again"
                    else -> "Voice input error ($error)"
                }
                onError(msg)
            }

            override fun onResults(results: Bundle?) {
                isListening = false
                onListeningChanged(false)
                onPartialText("")
                val best = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (best.isNotEmpty()) {
                    onFinalText(best)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    onPartialText(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        speechRecognizer = recognizer
        return recognizer
    }

    fun release() {
        mainHandler.post {
            runCatching { speechRecognizer?.destroy() }
            runCatching {
                tts?.stop()
                tts?.shutdown()
            }
            speechRecognizer = null
            tts = null
            ttsReady = false
        }
    }
}
