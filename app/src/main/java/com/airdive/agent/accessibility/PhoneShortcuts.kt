package com.airdive.agent.accessibility

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.view.KeyEvent
import com.airdive.agent.model.AgentAction

/**
 * Everyday requests that Android can do in one step, without tapping through an app:
 * alarms, timers, web pages, directions, dialing, music and volume.
 */
object PhoneShortcuts {

    val types = setOf("open_url", "web_search", "dial", "navigate", "set_alarm", "set_timer", "media", "volume")

    fun run(context: Context, action: AgentAction): Result<String>? {
        val type = action.type.lowercase().trim()
        return when (type) {
            "media" -> runCatching { media(context, action.command) }
            "volume" -> runCatching { volume(context, action.command) }
            in types -> runCatching {
                val (intent, summary) = intentFor(action)
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                summary
            }.recoverCatching { err ->
                throw if (err is android.content.ActivityNotFoundException) {
                    IllegalStateException("No app on this phone can handle $type")
                } else {
                    err
                }
            }
            else -> null
        }
    }

    internal fun intentFor(action: AgentAction): Pair<Intent, String> {
        val query = action.query.orEmpty().ifBlank { action.text.orEmpty() }.trim()
        return when (action.type.lowercase().trim()) {
            "open_url" -> {
                val raw = action.url.orEmpty().trim()
                val uri = Uri.parse(if ("://" in raw) raw else "https://$raw")
                require(uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()) {
                    "Only web addresses can be opened"
                }
                Intent(Intent.ACTION_VIEW, uri) to "Opened ${uri.host}"
            }
            "web_search" -> {
                require(query.isNotEmpty()) { "Nothing to search for" }
                Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, query) to "Searched the web for \"$query\""
            }
            "dial" -> {
                val phone = action.phone.orEmpty().filter { it.isDigit() || it in "+*#" }
                require(phone.isNotEmpty()) { "No phone number given" }
                // ACTION_DIAL only fills in the number. The user presses call.
                Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", phone, null)) to "Opened the dialer with $phone"
            }
            "navigate" -> {
                require(query.isNotEmpty()) { "No destination given" }
                Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(query))) to "Opened maps for \"$query\""
            }
            "set_alarm" -> {
                val hour = action.hour
                val minute = action.minute ?: 0
                require(hour != null && hour in 0..23 && minute in 0..59) { "Alarm needs hour 0-23 and minute 0-59" }
                Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, action.label.orEmpty())
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true) to "Asked the clock app for a %02d:%02d alarm".format(hour, minute)
            }
            "set_timer" -> {
                val seconds = action.seconds
                require(seconds != null && seconds in 1..86_400) { "Timer needs 1 to 86400 seconds" }
                Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, action.label.orEmpty())
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true) to "Asked the clock app for a $seconds second timer"
            }
            else -> throw IllegalArgumentException("Unknown shortcut ${action.type}")
        }
    }

    private fun media(context: Context, command: String?): String {
        val key = when (command?.lowercase()?.trim()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause", "stop" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> throw IllegalArgumentException("Unknown media command $command")
        }
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        return "Sent media $command"
    }

    private fun volume(context: Context, command: String?): String {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val (direction, repeats) = when (command?.lowercase()?.trim()) {
            "up" -> AudioManager.ADJUST_RAISE to 2
            "down" -> AudioManager.ADJUST_LOWER to 2
            "mute" -> AudioManager.ADJUST_MUTE to 1
            "unmute" -> AudioManager.ADJUST_UNMUTE to 1
            else -> throw IllegalArgumentException("Unknown volume command $command")
        }
        repeat(repeats) {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        }
        return "Volume $command"
    }
}
