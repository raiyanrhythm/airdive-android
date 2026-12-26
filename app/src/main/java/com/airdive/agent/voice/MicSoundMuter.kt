package com.airdive.agent.voice

import android.content.Context
import android.media.AudioManager

/**
 * Silences the beep that the phone's speech recognizer plays when it starts and stops. Android has
 * no setting for it, so the media volume, which the beep uses, is muted while the mic is open.
 */
class MicSoundMuter(context: Context) {

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** Remembered on disk, so a crash while muted cannot leave the phone without sound. */
    private val prefs = context.getSharedPreferences("mic_sound", Context.MODE_PRIVATE)

    fun mute() {
        // Leave it alone if the user muted it, or restore() would undo their choice.
        if (audio.isStreamMute(STREAM)) return
        prefs.edit().putBoolean(MUTED, true).apply()
        runCatching { audio.adjustStreamVolume(STREAM, AudioManager.ADJUST_MUTE, 0) }
    }

    fun restore() {
        if (!prefs.getBoolean(MUTED, false)) return
        runCatching { audio.adjustStreamVolume(STREAM, AudioManager.ADJUST_UNMUTE, 0) }
        prefs.edit().remove(MUTED).apply()
    }

    private companion object {
        const val STREAM = AudioManager.STREAM_MUSIC
        const val MUTED = "muted_by_airdive"
    }
}
