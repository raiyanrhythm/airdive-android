package com.airdive.agent.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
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
 * Android SpeechRecognizer and TextToSpeech on the main looper, with live partial transcripts
 * and instant TTS barge-in. All state is only touched on the main thread.
 */
class VoiceController(
    context: Context,
    private val listener: VoiceEngine.Listener
) : VoiceEngine {

    private val context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null

    private var tts: TextToSpeech? = null
    private var ttsState = TtsState.STARTING
    private var speechWaitingForTts: Pair<String, (() -> Unit)?>? = null
    private var utterance: Pair<String, (() -> Unit)?>? = null

    private var languageTag = ""

    private enum class TtsState { STARTING, READY, UNAVAILABLE }

    /** True from the mic opening until the transcript (or an error) has arrived. */
    @Volatile
    override var isListening: Boolean = false
        private set

    private var finishing = false

    private val finishTimeout = Runnable {
        if (isListening) {
            dropRecognizer()
            endListening()
            listener.onNothingHeard()
        }
    }

    init {
        mainHandler.post {
            tts = TextToSpeech(this.context) { status ->
                mainHandler.post { onTtsStarted(status == TextToSpeech.SUCCESS) }
            }
        }
    }

    override fun setLanguage(tag: String) {
        mainHandler.post { languageTag = tag }
    }

    override fun startListening() {
        mainHandler.post {
            stopSpeakingInternal()
            if (isListening) return@post
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                listener.onError("Allow the microphone in AirDive's setup checklist")
                return@post
            }
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                listener.onError("No speech recognition on this phone. Install or enable the Google app")
                return@post
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                if (languageTag.isNotBlank()) {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                }
            }
            isListening = true
            finishing = false
            listener.onListeningChanged(true)
            runCatching { ensureRecognizer().startListening(intent) }.onFailure {
                dropRecognizer()
                endListening()
                listener.onError("Could not start the microphone")
            }
        }
    }

    override fun finishListening() {
        mainHandler.post {
            if (!isListening) return@post
            if (finishing) {
                // Second tap while the transcript is still pending: give up on it.
                cancelInternal()
                return@post
            }
            finishing = true
            runCatching { speechRecognizer?.stopListening() }
            mainHandler.postDelayed(finishTimeout, FINISH_TIMEOUT_MS)
        }
    }

    override fun cancelListening() {
        mainHandler.post { cancelInternal() }
    }

    private fun cancelInternal() {
        if (!isListening) return
        runCatching { speechRecognizer?.cancel() }
        endListening()
    }

    private fun endListening() {
        mainHandler.removeCallbacks(finishTimeout)
        isListening = false
        finishing = false
        listener.onPartialText("")
        listener.onListeningChanged(false)
    }

    override fun speak(text: String, onDone: (() -> Unit)?) {
        val cleaned = text.trim()
        mainHandler.post {
            when {
                cleaned.isEmpty() || ttsState == TtsState.UNAVAILABLE -> onDone?.invoke()
                ttsState == TtsState.STARTING -> speechWaitingForTts = cleaned to onDone
                else -> speakNow(cleaned, onDone)
            }
        }
    }

    private fun onTtsStarted(success: Boolean) {
        ttsState = if (success) TtsState.READY else TtsState.UNAVAILABLE
        if (success) {
            tts?.setSpeechRate(1.08f)
            tts?.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) = finished(utteranceId)

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = finished(utteranceId)
            })
        }
        val waiting = speechWaitingForTts ?: return
        speechWaitingForTts = null
        speak(waiting.first, waiting.second)
    }

    private fun speakNow(text: String, onDone: (() -> Unit)?) {
        val engine = tts ?: return
        val locale = VoiceLanguages.speechLocale(text, VoiceLanguages.localeFor(languageTag))
        if (engine.setLanguage(locale) < TextToSpeech.LANG_AVAILABLE) {
            engine.setLanguage(Locale.getDefault())
        }
        val id = UUID.randomUUID().toString()
        utterance = id to onDone
        if (engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) finished(id)
    }

    private fun finished(utteranceId: String?) {
        mainHandler.post {
            val current = utterance ?: return@post
            if (current.first != utteranceId) return@post
            utterance = null
            current.second?.invoke()
        }
    }

    override fun stopSpeaking() {
        mainHandler.post { stopSpeakingInternal() }
    }

    private fun stopSpeakingInternal() {
        speechWaitingForTts = null
        utterance = null
        runCatching { tts?.stop() }
    }

    private fun dropRecognizer() {
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
    }

    private fun ensureRecognizer(): SpeechRecognizer {
        speechRecognizer?.let { return it }
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit // the transcript is still on its way
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            override fun onError(error: Int) {
                if (!isListening) return
                // Some recognizers stay stuck after an error, so start from a fresh one next time.
                dropRecognizer()
                endListening()
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> listener.onNothingHeard()
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        listener.onError("Allow the microphone for AirDive and for the Google app")
                    SpeechRecognizer.ERROR_AUDIO -> listener.onError("Another app is using the microphone")
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
                        listener.onError("Voice needs an internet connection. You can type instead")
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                        listener.onError("This phone can't recognize the chosen voice language")
                    else -> listener.onError("The microphone was busy. Tap it again")
                }
            }

            override fun onResults(results: Bundle?) {
                if (!isListening) return // cancelled
                val best = best(results)
                endListening()
                if (best.isNotEmpty()) listener.onFinalText(best) else listener.onNothingHeard()
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = best(partialResults)
                if (isListening && partial.isNotEmpty()) listener.onPartialText(partial)
            }

            private fun best(bundle: Bundle?): String = bundle
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
        })
        speechRecognizer = recognizer
        return recognizer
    }

    private companion object {
        const val FINISH_TIMEOUT_MS = 6000L
    }
}
