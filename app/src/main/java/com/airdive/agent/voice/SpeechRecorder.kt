package com.airdive.agent.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.sqrt

/** Records one spoken request, from the mic opening until the speaker falls silent. */
interface SpeechRecorder {
    /** A WAV file, or null when nobody spoke. */
    suspend fun record(): ByteArray?

    /** Ends the recording now and keeps what was said. */
    fun finish()
}

class MicSpeechRecorder : SpeechRecorder {

    @Volatile
    private var finishRequested = false

    @SuppressLint("MissingPermission") // VoiceController checks it before every recording
    override suspend fun record(): ByteArray? = withContext(Dispatchers.IO) {
        finishRequested = false
        val chunk = ShortArray(SAMPLE_RATE * SpeechEndDetector.CHUNK_MS / 1000)
        val format = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, format)
        val mic = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, format,
            max(minBuffer, chunk.size * 2 * 4)
        )
        try {
            check(mic.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone unavailable" }

            val detector = SpeechEndDetector()
            val pcm = ByteArrayOutputStream()
            while (!finishRequested) {
                ensureActive()
                val count = mic.read(chunk, 0, chunk.size)
                check(count > 0) { "Microphone stopped" }
                val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until count) bytes.putShort(chunk[i])
                pcm.write(bytes.array())
                if (detector.isOver(chunk, count)) break
            }
            // Someone who tapped "finish" did speak, even if too quietly for the detector.
            if (detector.heardSpeech || finishRequested) wavFile(pcm.toByteArray(), SAMPLE_RATE) else null
        } finally {
            runCatching { mic.stop() }
            mic.release()
        }
    }

    override fun finish() {
        finishRequested = true
    }

    companion object {
        const val SAMPLE_RATE = 16_000

        fun wavFile(pcm: ByteArray, sampleRate: Int): ByteArray =
            ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray())
                putInt(36 + pcm.size)
                put("WAVEfmt ".toByteArray())
                putInt(16)
                putShort(1) // PCM
                putShort(1) // mono
                putInt(sampleRate)
                putInt(sampleRate * 2)
                putShort(2)
                putShort(16)
                put("data".toByteArray())
                putInt(pcm.size)
                put(pcm)
            }.array()
    }
}

/** Tells when someone has finished speaking, by loudness compared with the room's own noise. */
class SpeechEndDetector {

    var heardSpeech = false
        private set

    private var noiseFloor = INITIAL_NOISE
    private var elapsedMs = 0
    private var loudMs = 0
    private var quietMs = 0

    /** Feed consecutive chunks of [CHUNK_MS]. Returns true once the recording should end. */
    fun isOver(samples: ShortArray, count: Int): Boolean {
        elapsedMs += CHUNK_MS
        var sum = 0.0
        for (i in 0 until count) sum += samples[i].toDouble() * samples[i]
        val loudness = sqrt(sum / count.coerceAtLeast(1))

        if (loudness > max(noiseFloor * 2.5, MIN_SPEECH_LOUDNESS)) {
            loudMs += CHUNK_MS
            quietMs = 0
            // One loud chunk can be a tap on the phone. Speech lasts longer.
            if (loudMs >= MIN_SPEECH_MS) heardSpeech = true
        } else {
            quietMs += CHUNK_MS
            if (!heardSpeech) loudMs = 0
        }
        // Drops quickly to the quietest level heard, and creeps up so steady noise stops counting as speech.
        noiseFloor = if (loudness < noiseFloor) loudness else noiseFloor * 1.01 + 0.5

        return elapsedMs >= MAX_MS ||
            (heardSpeech && quietMs >= END_SILENCE_MS) ||
            (!heardSpeech && elapsedMs >= NO_SPEECH_MS)
    }

    companion object {
        const val CHUNK_MS = 100
        const val END_SILENCE_MS = 1300
        const val NO_SPEECH_MS = 7000
        const val MAX_MS = 30_000
        private const val MIN_SPEECH_MS = 200
        private const val INITIAL_NOISE = 200.0
        private const val MIN_SPEECH_LOUDNESS = 250.0
    }
}
