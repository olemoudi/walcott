package es.makensi.android.walcott.setup

import android.app.ActivityManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import es.makensi.android.walcott.WalcottApplication
import es.makensi.android.walcott.debug.DebugLog

/**
 * Measures, once per process start on an enforcing phone, how long the phone was in use while
 * this app was not running (see [Downtime]), tells the parent, and puts the maker's background
 * step back on this phone's setup list when it has one.
 */
object DowntimeCheck {

    private const val TAG = "WalcottDowntime"

    suspend fun atProcessStart(app: WalcottApplication) {
        val now = System.currentTimeMillis()
        val installedAt = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime }
            .getOrDefault(now)
        // Safe mode stops enforcement on purpose, and the parent already hears about it.
        if (es.makensi.android.walcott.debug.CrashBreaker.active) return
        val from = Downtime.windowStart(
            bootWallMs = now - SystemClock.elapsedRealtime(),
            lastAliveMs = AliveMark.atStartMs,
            lastExitMs = lastExitMs(app),
            installedAtMs = installedAt,
        ) ?: return
        if (from >= now) return
        val minutes = Downtime.reportableMinutes(Downtime.interactiveMs(screenEvents(app, from, now), from, now)) ?: return
        DebugLog.w(TAG, "the phone was in use for $minutes min while Walcott was not running")
        app.syncManager.recordDowntime(minutes, now)
        // The visit that satisfied the maker's step proved nothing about the switch (see
        // OemPowerSettings); this is the evidence that it is off, so the step comes back.
        if (OemPowerSettings.thisPhone() != null) DeviceSetupStore(app).markOemBackgroundVisited(0)
    }

    /** When this app's main process last ended, or 0 when the platform keeps no record (Android 10). Used only when newer than the alive mark. */
    private fun lastExitMs(context: Context): Long {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0
        return runCatching {
            context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 5)
                .filter { it.processName == context.packageName }
                .maxOfOrNull { it.timestamp } ?: 0L
        }.getOrDefault(0L)
    }

    /** Screen on/off transitions in the window; empty without usage access. */
    private fun screenEvents(context: Context, fromMs: Long, toMs: Long): List<ScreenEvent> = runCatching {
        val events = context.getSystemService(UsageStatsManager::class.java).queryEvents(fromMs, toMs)
        val out = mutableListOf<ScreenEvent>()
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            when (event.eventType) {
                UsageEvents.Event.SCREEN_INTERACTIVE -> out += ScreenEvent(event.timeStamp, interactive = true)
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> out += ScreenEvent(event.timeStamp, interactive = false)
            }
        }
        out
    }.getOrDefault(emptyList())
}
