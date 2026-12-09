package es.makensi.android.walcott.enforcement

import android.content.ComponentName
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import es.makensi.android.walcott.notifications.WalcottNotificationListener

/**
 * Stops the media an app that has just been closed was playing.
 *
 * Suspending an app shuts its screens and its notifications, and it is not promised to silence a
 * player it already had running — music, a video's sound — in a service of its own. So a bedtime
 * that suspended the music app on the minute could still leave it playing into the night.
 *
 * Two ways, the precise one first:
 *
 *  - **By name.** With notification access (Walcott's listener), the phone's media sessions can
 *    be read, and only a session that is playing AND belongs to an app just closed is paused.
 *    Nothing the rules still allow is touched.
 *  - **By the audio focus**, only when the sessions cannot be read, and only when nothing the
 *    rules allow could be the one playing ([mayTakeFocus]). Taking the focus and handing it
 *    straight back pauses every well-behaved player at once, allowed or not — so it is kept for a
 *    phone that has just been shut whole with nothing left open.
 *
 * A voice call (Discord, WhatsApp) runs in communication mode and answers to neither: that is the
 * platform's line, not ours.
 */
object PlaybackStop {

    /**
     * Pauses what [closed] was playing; true when something was paused.
     *
     * [phoneWide] is whether this closing is the whole phone shutting (bedtime, a screen-free
     * window, a pause, the day's total spent); [leftOpen] is what that closing still allows.
     */
    fun pauseClosed(context: Context, closed: Set<String>, phoneWide: Boolean, leftOpen: Set<String>): Boolean {
        val playing = playingPackages(context)
        if (playing != null) return pausePlaying(context, playing.filterTo(mutableSetOf()) { it in closed })
        return mayTakeFocus(phoneWide, leftOpen) && takeFocus(context)
    }

    /**
     * Whether the blunt way may be used: only when the whole phone has just shut and the closing
     * leaves nothing open that could be the one playing — no app a window allows, nothing marked
     * never-limit or always available.
     */
    fun mayTakeFocus(phoneWide: Boolean, leftOpen: Set<String>): Boolean = phoneWide && leftOpen.isEmpty()

    /** The packages whose media session is playing now, or null when the sessions cannot be read. */
    private fun playingPackages(context: Context): Set<String>? = runCatching {
        sessions(context).filter { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            .mapTo(mutableSetOf()) { it.packageName }
    }.getOrNull()

    private fun sessions(context: Context) =
        context.getSystemService(MediaSessionManager::class.java)!!
            .getActiveSessions(ComponentName(context, WalcottNotificationListener::class.java))

    private fun pausePlaying(context: Context, packages: Set<String>): Boolean {
        if (packages.isEmpty()) return false
        var paused = false
        runCatching {
            sessions(context).filter { it.packageName in packages && it.playbackState?.state == PlaybackState.STATE_PLAYING }
                .forEach { controller ->
                    runCatching { controller.transportControls.pause() }.onSuccess { paused = true }
                }
        }
        return paused
    }

    private fun takeFocus(context: Context): Boolean = runCatching {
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
