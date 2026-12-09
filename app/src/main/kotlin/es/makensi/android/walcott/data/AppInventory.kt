package es.makensi.android.walcott.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable

data class InstalledApp(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
)

/** Reads device apps via PackageManager (requires QUERY_ALL_PACKAGES). */
class AppInventory(private val context: Context) {

    private val pm: PackageManager = context.packageManager
    private val ownPackage = context.packageName
    private val telecom = context.getSystemService(android.telecom.TelecomManager::class.java)

    @Volatile private var reachOut: Set<String> = emptySet()
    @Volatile private var reachOutReadAt = 0L

    /**
     * The apps that let the child reach a person: the phone, and contacts. Never limited by
     * anything Walcott does (see [WalcottRepository.essentials]) — not by a budget, not at
     * bedtime. Calling at three in the morning has to be possible, and so does looking up the
     * number to call, or the pair is worth nothing.
     *
     * Asked of the system rather than assumed. On most phones both ship bundled, so they were
     * already out of reach as system apps — but a device whose dialer or contacts app is an
     * ordinary installed one would have had it counted and capped like any other. This promise
     * cannot rest on how the manufacturer happened to package them.
     *
     * Cached with a TTL because the enforcement loop reads the essentials every tick, and
     * re-read now and then because a person can change their default dialer without
     * restarting the app.
     */
    fun alwaysReachablePackages(): Set<String> {
        val now = android.os.SystemClock.elapsedRealtime()
        // Keyed on when it was READ, not on what it found. An empty answer is an answer — a phone
        // whose dialer the platform will not name — and treating it as "not read yet" re-ran the
        // query on every call for ever. Both these lists are read once a second from the DNS
        // packet loop (see NetworkCurfew.cutOffNow), which is not the place to leave a
        // PackageManager round trip that only ever fires on the phones that can least spare it.
        if (reachOutReadAt == 0L || now - reachOutReadAt > REACH_OUT_TTL_MS) {
            reachOut = setOfNotNull(dialerPackage(), contactsPackage())
            // Read on the same terms, for the same reason: `reachOutPackages` is asked from the
            // top of every enforcement tick and from the DNS path.
            messaging = messagingPackage()
            reachOutReadAt = now
        }
        return reachOut
    }

    @Volatile private var messaging: String? = null

    private fun dialerPackage(): String? = runCatching { telecom?.defaultDialerPackage }.getOrNull()

    /**
     * Every app this phone lets a child reach a PERSON with: the phone and contacts, which
     * answer to no rule at all ([alwaysReachablePackages]), plus the messaging app, which
     * answers only to a rule written about it by name (see `FamilyConfig.reachOutPackages`).
     *
     * Messaging is the one that had to be named. It is a system app on nearly every phone, so
     * it was never managed and never limited by accident — until this app learnt to manage
     * preinstalled apps and to cap the whole day, at which point "every app gets an hour" and
     * "two hours of phone" both quietly included the way a child says they are running late.
     */
    fun reachOutPackages(): Set<String> = alwaysReachablePackages() + setOfNotNull(messaging)

    /**
     * Whoever answers "send a text". Resolved rather than read from
     * `Settings.Secure.sms_default_application`, which is null on a phone where nobody has
     * chosen one — including every emulator — while the intent still resolves perfectly well.
     */
    private fun messagingPackage(): String? = runCatching {
        val intent = Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("sms:"))
        pm.resolveActivity(intent, 0)?.activityInfo?.packageName?.takeIf { it != RESOLVER_PACKAGE }
    }.getOrNull()

    @Volatile private var browsers: Set<String> = emptySet()
    @Volatile private var browsersReadAt = 0L

    /**
     * Every app on this phone that is a BROWSER — not every app that can open a link.
     *
     * The difference is the whole reliability of this answer, and it is one line of it: the
     * intent carries a scheme and no host (`http:`), which is what the platform itself resolves
     * a default browser with. An app with a deep link declares `scheme="https" host="x.example"`
     * and does not match a host-less URI; a browser declares the scheme alone and does. Ask with
     * a real URL instead and half the phone answers — the video app, the shop, the bank — and
     * "the browser" stops meaning anything.
     *
     * All of them rather than only the default, because "the system browser" is not always one
     * app: OEMs ship their own beside Chrome, and the one the child opens at midnight is
     * whichever has an icon. Cached like [alwaysReachablePackages] and re-read on the same terms;
     * this is asked from the enforcement loop.
     */
    fun browserPackages(): Set<String> {
        val now = android.os.SystemClock.elapsedRealtime()
        if (browsersReadAt == 0L || now - browsersReadAt > REACH_OUT_TTL_MS) {
            val readAs = generation.get()
            val fresh = readBrowsers()
            if (generation.get() != readAs) return fresh
            browsers = fresh
            browsersReadAt = now
        }
        return browsers
    }

    @Volatile private var navigation: Set<String> = emptySet()
    @Volatile private var navigationReadAt = 0L

    /**
     * The apps that find a way somewhere: whoever opens a `geo:` place and Google's turn-by-turn
     * scheme. Spared by a spent day's total (see RuleEngine.unmanagedExemptions). Cached and
     * dropped like [browserPackages].
     */
    fun navigationPackages(): Set<String> {
        val now = android.os.SystemClock.elapsedRealtime()
        if (navigationReadAt == 0L || now - navigationReadAt > REACH_OUT_TTL_MS) {
            val readAs = generation.get()
            val fresh = runCatching {
                listOf("geo:0,0?q=home", "google.navigation:q=home").flatMap { uri ->
                    pm.queryIntentActivities(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri)), 0)
                        .mapNotNull { it.activityInfo?.packageName }
                }.filterTo(mutableSetOf()) { it != RESOLVER_PACKAGE && it != ownPackage }
            }.getOrDefault(emptySet())
            if (generation.get() != readAs) return fresh
            navigation = fresh
            navigationReadAt = now
        }
        return navigation
    }

    private fun readBrowsers(): Set<String> = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.fromParts("http", "", null))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        pm.queryIntentActivities(intent, 0)
            .mapNotNull { it.activityInfo?.packageName }
            .filterTo(mutableSetOf()) { it != RESOLVER_PACKAGE && it != ownPackage }
    }.getOrDefault(emptySet())

    /**
     * Whoever answers "open contacts". There is no contacts *role* to ask for the way there is
     * for the dialer, so this resolves the intent a launcher would fire. With several handlers
     * and no default the system answers with its own chooser, which is nobody's contacts app —
     * hence the guard.
     */
    private fun contactsPackage(): String? = runCatching {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CONTACTS)
        pm.resolveActivity(intent, 0)?.activityInfo?.packageName?.takeIf { it != RESOLVER_PACKAGE }
    }.getOrNull()

    @Volatile private var launchable: List<InstalledApp>? = null
    @Volatile private var launchableReadAt = 0L

    /**
     * Launchable apps, sorted by name. Excludes Walcott itself.
     *
     * Cached, because building this is not cheap and nothing about it changes between installs:
     * it queries every launcher activity on the device and then loads a LABEL for each one, which
     * means opening that app's resources. On a phone with eighty apps that is eighty resource
     * loads — and the child publishes a snapshot carrying this list every fifteen minutes, for
     * ever, to say the same thing every time.
     *
     * [invalidate] is called by the package receivers that already exist for exactly this event,
     * so the cache is normally exact rather than merely fresh; the TTL is only a backstop for a
     * process with no receiver registered.
     */
    fun launchableApps(): List<InstalledApp> {
        val now = android.os.SystemClock.elapsedRealtime()
        launchable?.let { if (now - launchableReadAt <= LAUNCHABLE_TTL_MS) return it }
        val readAs = generation.get()
        val fresh = readLaunchableApps()
        // Kept only if nothing was installed or removed while it was being read (see [generation]).
        if (generation.get() == readAs) {
            launchable = fresh
            launchableReadAt = now
        }
        return fresh
    }

    /**
     * Moves on every [invalidate], so a read that was in progress when a package came or went is
     * not cached. The enforcement loop reads these lists on its own thread while the package
     * receiver invalidates them on the main one: a list read just before an install and stored
     * just after its invalidation was the stale list for ten minutes, and the new app had no rule.
     */
    private val generation = java.util.concurrent.atomic.AtomicLong()

    /** Drops the cached app lists; call when a package is added or removed. */
    fun invalidate() {
        generation.incrementAndGet()
        launchable = null
        labels.clear()
        // The browsers too, and for the same event: installing one is exactly how a phone
        // acquires the app this list exists to name, and waiting out its TTL would leave a fresh
        // browser un-cut through tonight's window.
        browsers = emptySet()
        browsersReadAt = 0L
        navigation = emptySet()
        navigationReadAt = 0L
        // And whatever runs the phone: a keyboard or alarm clock just installed is one already.
        infrastructureReadAt = 0L
    }

    private fun readLaunchableApps(): List<InstalledApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .asSequence()
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != ownPackage }
            .map {
                InstalledApp(
                    packageName = it.packageName,
                    label = pm.getApplicationLabel(it).toString(),
                    isSystem = it.isSystemApp(),
                )
            }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    /**
     * Packages the enforcement manages: every user-installed (non-system) app, plus the
     * preinstalled ones the family named in [alsoManage], never Walcott itself. It used to also
     * include whatever the parent had classified; with limits set per app there is nothing to
     * classify, and an app that isn't installed can't be used anyway.
     *
     * The opt-in half is filtered through [criticalPackages] on the way in, and only that half:
     * a family that installed its own launcher or keyboard has always had it managed, and
     * quietly changing that is not what asking to limit the browser means. What the guard is
     * for is a parent tapping the switch on something the phone needs — the platform refuses
     * most of those itself (the default home, the dialer, Settings), but "most" is not a promise
     * that holds on every OEM, and the failure mode is a phone that cannot be typed on.
     */
    fun managedPackages(alsoManage: Set<String> = emptySet()): Set<String> {
        val launchable = launchableApps()
        val own = launchable.filterNot { it.isSystem }.map { it.packageName }
        val optedIn = if (alsoManage.isEmpty()) {
            emptyList()
        } else {
            val critical = criticalPackages()
            launchable.filter { it.isSystem && it.packageName in alsoManage && it.packageName !in critical }
                .map { it.packageName }
        }
        return (own + optedIn).toSet() - ownPackage
    }

    /**
     * Every app that CAME WITH THE PHONE and has an icon — the candidates for the opt-in above,
     * and the set the enforcement loop offers back to the system when the opt-in is withdrawn.
     */
    fun systemLaunchablePackages(): Set<String> =
        launchableApps().filter { it.isSystem }.map { it.packageName }.toSet()

    /**
     * Apps this phone cannot be asked to close whatever anybody sets: the home screen, the
     * dialer, contacts, and every keyboard the device has enabled.
     *
     * The keyboard is the one worth naming. Suspending it does not look dangerous — it has no
     * icon on most phones, so it never reaches a list a parent reads — but a phone with no
     * keyboard cannot type its own unlock PIN, and this AVD suspends the Gboard package quite
     * happily when asked. This list is the belt to the platform's braces, not a substitute for
     * them: what the OS refuses is reported as an enforcement gap either way.
     *
     * And what the phone's other apps run on: Play, which every approved install goes through —
     * managed, a bedtime or a spent day left an approval opening a suspended store — Play
     * services and its framework, without which notifications, location and sign-in stop for
     * every app at once, the WebView every in-app page is drawn with, and Settings, where the
     * permissions this app needs are given back.
     */
    internal fun criticalPackages(): Set<String> =
        alwaysReachablePackages() + infrastructurePackages() + PLATFORM_PACKAGES + setOfNotNull(webViewPackage())

    private fun webViewPackage(): String? =
        runCatching { android.webkit.WebView.getCurrentWebViewPackage()?.packageName }.getOrNull()

    @Volatile private var infrastructure: Set<String> = emptySet()
    @Volatile private var infrastructureReadAt = 0L

    /**
     * The apps the phone itself runs on: the home screen, every enabled keyboard, and the alarm
     * clocks. Never limited by anything Walcott does (see [WalcottRepository.essentials]).
     *
     * Once only a guard on what a parent may opt in to managing, because the preinstalled ones are
     * the usual case — and that left the installed ones managed like any other app, which is how a
     * keyboard from Play broke a phone. At bedtime, in a screen-free window, when the day's total
     * ran out or when the rules failed closed, the accessibility blocker took the keyboard's own
     * window for the keyboard app being opened and sent the phone home on every text field —
     * reproduced on API 35 with the blocker on: no typing anywhere, not a message to a parent, not
     * the rescue code. A Play alarm clock suspended overnight cannot ring (suspended apps "will not
     * be able to ring the device"), which is the morning the child was counting on it. None of the
     * three is a thing anybody limits on purpose.
     *
     * The alarm clocks are the apps that take `SET_ALARM` and are either preinstalled or ask
     * for exact alarms (see alarmClockPackages), plus whoever owns the next
     * alarm the system knows about — the second covers an installed alarm clock, and an app that
     * schedules alarms without advertising the intent, and it is read at the moment a bedtime
     * starts, with the screen on, which is when the suspension for the night is decided.
     *
     * Cached with a short TTL: read on every enforcement tick, and a keyboard enabled in Settings
     * sends no package broadcast to invalidate anything.
     */
    fun infrastructurePackages(): Set<String> {
        val now = android.os.SystemClock.elapsedRealtime()
        if (infrastructureReadAt == 0L || now - infrastructureReadAt > INFRASTRUCTURE_TTL_MS) {
            val readAs = generation.get()
            val fresh = (setOfNotNull(homePackage()) + enabledInputMethods() + alarmClockPackages()) - ownPackage
            if (generation.get() != readAs) return fresh
            infrastructure = fresh
            infrastructureReadAt = now
        }
        return infrastructure
    }

    private fun alarmClockPackages(): Set<String> = runCatching {
        // Not every app that says it handles SET_ALARM: any app may, and every one that did was
        // exempt from every rule here — a game with an alarm screen was a game nothing could
        // close. The phone's own clock apps, and an installed one that also asks for exact alarms,
        // which is what an alarm clock that has to ring on the minute needs (and since Android 12
        // has to ask for). Before 12 there was nothing to ask for, so every handler counts there,
        // as it always did. An alarm has to ring: the owner of the next alarm counts too, below,
        // and a parent can mark any other "always available".
        val handlers = pm.queryIntentActivities(Intent(android.provider.AlarmClock.ACTION_SET_ALARM), 0)
            .mapNotNull { it.activityInfo?.applicationInfo }
            .filter { it.isSystemApp() || Build.VERSION.SDK_INT < Build.VERSION_CODES.S || asksForExactAlarms(it.packageName) }
            .map { it.packageName }
        val nextAlarmOwner = context.getSystemService(android.app.AlarmManager::class.java)
            ?.nextAlarmClock?.showIntent?.creatorPackage
        (handlers + listOfNotNull(nextAlarmOwner)).filterTo(mutableSetOf()) { it != RESOLVER_PACKAGE }
    }.getOrDefault(emptySet())

    /** Whether [packageName] asks for exact alarms (SCHEDULE_EXACT_ALARM or USE_EXACT_ALARM). */
    private fun asksForExactAlarms(packageName: String): Boolean = runCatching {
        val asked = pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        "android.permission.SCHEDULE_EXACT_ALARM" in asked || "android.permission.USE_EXACT_ALARM" in asked
    }.getOrDefault(false)

    /** Every keyboard the system has enabled, by package. */
    private fun enabledInputMethods(): Set<String> = runCatching {
        context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            ?.enabledInputMethodList
            ?.map { it.packageName }
            ?.toSet()
            .orEmpty()
    }.getOrDefault(emptySet())

    /**
     * Every non-system package installed here, whether or not it has an icon — the baseline the
     * install guard judges new arrivals against (see [es.makensi.android.walcott.sync.InstallGuard]).
     *
     * Wider than [managedPackages] on purpose, and read straight from the system rather than
     * from the launchable cache: "what turned up on this phone" must not depend on the app
     * having a launcher activity, which is precisely what something arriving quietly would skip.
     *
     * Null means the question could not be answered, and is not the same as the empty set: a
     * child's phone with nothing installed but Walcott is a perfectly ordinary state — a fresh
     * one, in fact — and treating it as a failure would leave the guard unseeded until the first
     * app arrived, which is exactly the app it exists to catch.
     */
    fun userPackages(): Set<String>? = runCatching {
        installedApplications()
            .filterNot { it.isSystemApp() }
            .map { it.packageName }
            .toSet() - ownPackage
    }.getOrNull()

    /**
     * Every installed application, the archived ones included (Android 15).
     *
     * An archived app is one the phone still has — its data, its icon, a tap from coming back —
     * and Play archives apps on its own when storage runs low. Asked without the flag, the system
     * leaves them out (measured on API 35: `pm list packages` stops listing one the moment it is
     * archived), so it dropped out of the install guard's baseline the day it was archived and
     * came back as a stranger: judged unapproved, suspended, and removed with the very data the
     * archive existed to keep.
     */
    private fun installedApplications(): List<ApplicationInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_ARCHIVED_PACKAGES))
        } else {
            pm.getInstalledApplications(0)
        }

    /** The packages archived right now (Android 15 and later; nothing before). */
    fun archivedPackages(): Set<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            runCatching { installedApplications().filter { it.isArchived }.map { it.packageName }.toSet() }
                .getOrDefault(emptySet())
        } else {
            emptySet()
        }

    /**
     * Packages whose screen time is COUNTED — deliberately wider than [managedPackages], which is
     * about what may be blocked.
     *
     * A parent asked to see what the phone is being used for cannot be shown only the apps they
     * happen to limit, and least of all only the non-system ones: on most phones the browser, the
     * video app and the gallery ship as system apps, so the very apps a day disappears into were
     * the ones missing from the report. Knowing is what leads to setting a limit; requiring the
     * limit first to be allowed to know had it backwards.
     *
     * The launcher is excluded because "time on the home screen" is an artefact of walking
     * between apps, not something anyone did. Walcott excludes itself for the same reason.
     */
    fun trackedPackages(): Set<String> =
        launchableApps().map { it.packageName }.toSet() - ownPackage - setOfNotNull(homePackage())

    /** The current home app, asked of the system the way [dialerPackage] is. */
    private fun homePackage(): String? = runCatching {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        pm.resolveActivity(intent, 0)?.activityInfo?.packageName?.takeIf { it != RESOLVER_PACKAGE }
    }.getOrNull()

    fun icon(packageName: String): Drawable? =
        runCatching { pm.getApplicationIcon(packageName) }.getOrNull()

    /** Display label for one installed package, or null when it isn't installed. */
    fun label(packageName: String): String? = labels[packageName] ?: runCatching {
        pm.getApplicationInfo(packageName, 0).loadLabel(pm).toString()
    }.getOrNull()?.also { labels[packageName] = it }

    /**
     * Labels resolved so far. A label is a binder call plus a foreign resource load, and the
     * child's home asks for one per card on every counter change; it only changes when a
     * package does, which is when [invalidate] drops the lot.
     */
    private val labels = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Who installed [packageName], as the platform records it: "com.android.vending" for Play,
     * null for a sideload or when the platform will not say.
     *
     * Asked because Play installs things on its own account — a component a preinstalled app
     * turned out to need, a split it decided to fetch — and on the parent's screen that arrives
     * looking exactly like a child downloading a game. It is context, never a verdict: a child
     * installing from Play produces the same answer, which is why the parent is still asked.
     */
    fun installerOf(packageName: String): String? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pm.getInstallSourceInfo(packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(packageName)
        }
    }.getOrNull()

    /** Whether [packageName] has an icon in the launcher at all; true when the platform will not say. */
    fun hasLauncher(packageName: String): Boolean = runCatching {
        pm.getLaunchIntentForPackage(packageName) != null
    }.getOrDefault(true)

    private fun ApplicationInfo.isSystemApp(): Boolean =
        (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0

    companion object {
        /** How long the resolved apps are trusted; they change about as often as never. */
        private const val REACH_OUT_TTL_MS = 60 * 60 * 1000L

        /** How long [infrastructurePackages] is trusted; enabling a keyboard sends no broadcast. */
        private const val INFRASTRUCTURE_TTL_MS = 5 * 60 * 1000L

        /** Backstop only — the package receivers invalidate this the moment it goes stale. */
        private const val LAUNCHABLE_TTL_MS = 10 * 60 * 1000L

        /** The system's "which app should open this?" chooser, not an app in its own right. */
        private const val RESOLVER_PACKAGE = "android"

        /**
         * See [criticalPackages]: Play, Play services and its framework, and Settings. Public so
         * the parent does not offer to manage one of them (see ChildStats.unmanagedPreinstalled).
         */
        val PLATFORM_PACKAGES = setOf(
            "com.android.vending",
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.android.settings",
        )
    }
}
