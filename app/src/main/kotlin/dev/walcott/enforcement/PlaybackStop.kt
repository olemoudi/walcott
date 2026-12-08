package dev.walcott.enforcement

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager

/**
 * Stops the media playing on the phone, the one way an app that is not the player can: by taking
 * the audio focus for a moment.
 *
 * Suspending an app shuts its screens and its notifications, and it is not promised to silence a
 * player it already had running — music, a video's sound — in a service of its own. So a bedtime
 * that suspended the music app on the minute could still leave it playing into the night. Every
 * well-behaved player pauses when it loses the focus for good; taking it and handing it straight
 * back is that loss, with nothing of ours left playing. A voice call (Discord, WhatsApp) runs in
 * communication mode and does not answer to this — that is the platform's line, not ours.
 */
object PlaybackStop {

    /** Pauses whatever is playing media; true when something was playing and the focus was taken. */
    fun pauseMedia(context: Context): Boolean = runCatching {
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        if (!audio.isMusicActive) return false
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener { }
            .build()
        val granted = audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        audio.abandonAudioFocusRequest(request)
        granted
    }.getOrDefault(false)
}
