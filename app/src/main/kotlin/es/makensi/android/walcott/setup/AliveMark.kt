package es.makensi.android.walcott.setup

import android.content.Context
import es.makensi.android.walcott.data.AtomicText
import java.io.File

/**
 * When Walcott was last seen running on this phone: a wall-clock time the enforcement loop writes
 * as it passes, at most once a minute (see [Downtime.windowStart]).
 *
 * It is what opens the window of "not running" on every Android version. The record of how the
 * previous process ended exists only from Android 11; without this, an Android 10 phone whose
 * process restarted days after boot measured from the boot and reported hundreds of minutes.
 * Read once, at process start, before the loop's first pass can overwrite it.
 */
object AliveMark {

    private const val FILE_NAME = "alive-mark.txt"
    private const val WRITE_EVERY_MS = 60_000L

    @Volatile private var file: File? = null
    @Volatile private var lastWrittenMs = 0L

    /** The mark as this process found it when it started; 0 when there was none. */
    @Volatile var atStartMs: Long = 0
        private set

    /** First thing in Application.onCreate; never throws. */
    fun init(context: Context) {
        runCatching {
            val f = File(context.filesDir, FILE_NAME)
            file = f
            atStartMs = AtomicText.read(f)?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: 0L
        }
    }

    /** The loop passed at [nowMs]; written when the last write is a minute old. Never throws. */
    fun touch(nowMs: Long = System.currentTimeMillis()) {
        if (nowMs - lastWrittenMs < WRITE_EVERY_MS) return
        val f = file ?: return
        lastWrittenMs = nowMs
        runCatching { AtomicText.write(f, nowMs.toString()) }
    }
}
