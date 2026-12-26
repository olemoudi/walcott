package es.makensi.android.walcott.update

import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.app.PendingIntentCompat
import es.makensi.android.walcott.Distribution
import es.makensi.android.walcott.WalcottApplication
import es.makensi.android.walcott.debug.DebugLog
import es.makensi.android.walcott.enforcement.DeviceRestrictions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/** Outcome of one update check, so callers can decide whether a retry makes sense. */
enum class UpdateCheckOutcome {
    UP_TO_DATE,
    /** An install session was committed (silent on owners; confirmation elsewhere). */
    INSTALL_STARTED,
    /** Transient problem (the download) — worth retrying with backoff. */
    TRANSIENT_FAILURE,
    /**
     * version.json could not be fetched at all: no network, or none that reaches GitHub. Its own
     * outcome because "could not download the update" sent a parent looking at a download that
     * never started. Retried like [TRANSIENT_FAILURE].
     */
    UNREACHABLE,
    /**
     * The newer build was tried recently and did not install, so this check left it alone (see
     * [retryDelayAfter]). Nothing failed THIS time; reporting it as a download failure did.
     */
    BACKING_OFF,
    /** The install session itself failed — retrying immediately won't help. */
    INSTALL_FAILURE,
    /** Canary gate: a newer build exists but the parent isn't running it yet (see [waitsForParent]). */
    WAITING_FOR_PARENT,
    /**
     * Wi-Fi-only policy and a metered connection: the release is known and named, the download
     * is what waits. Its own outcome because the honest answer to "is this device up to date?"
     * is no, and reporting UP_TO_DATE here is how a child sat months behind looking healthy.
     */
    WAITING_FOR_WIFI,
    /** Downloaded and ready, but the app is on screen: installed once it is left (see [waitsForScreen]). */
    WAITING_FOR_SCREEN,
    /** Another check already holds the lock; this caller stood aside instead of fighting it. */
    BUSY,
    /**
     * Not enough free storage to download it. Its own outcome so the parent reads "the phone is
     * full" — which they can do something about — rather than "could not download", which reads
     * like a network problem and sent people to the router.
     */
    NO_SPACE,
}

/**
 * Self-updates from GitHub Releases. On a Device Owner device the install is silent (no
 * dialog, can't be skipped). Elsewhere it is silent too on Android 12+, where an app updating
 * itself may skip the question if it declares `UPDATE_PACKAGES_WITHOUT_USER_ACTION`, is allowed to
 * install apps, and targets a recent enough API (the floor rises with every Android version). The
 * system can still ask — older Android, a manufacturer's own rules — and [InstallReceiver]
 * surfaces that confirmation as a notification.
 *
 * The downloaded APK in the cache is deliberately the ONLY record that an update is pending.
 * Nothing else is persisted, and nothing needs to be: the file answers "is there one?", "which
 * build?" and "can it be installed right now?" by itself (see [stagedUpdate]), it survives the
 * process dying between download and install, and a phone that has just been updated proves it
 * by no longer accepting it.
 */
class Updater(private val context: Context) {

    // Derived from the shared client (pools reused); long timeouts for the APK download.
    private val client = es.makensi.android.walcott.net.Http.client.newBuilder()
        .callTimeout(5, TimeUnit.MINUTES)
        .readTimeout(60, TimeUnit.SECONDS)
        // GitHub redirects the stable asset urls to its CDN, which is both fine and necessary —
        // but never to plaintext. Left at the default, a single redirect is all it would take
        // for the APK to arrive over a connection anyone on the same Wi-Fi can rewrite.
        .followSslRedirects(false)
        .build()

    /**
     * Single-flight wrapper: update checks fire from several places (the enforcement
     * service's 6h loop, the periodic worker, launch/focus triggers, a remote command) and
     * two overlapping runs are actively harmful — install() abandons stale sessions, so a
     * concurrent run would abort the other's half-written session, and both would download
     * the full APK. A second caller reports [UpdateCheckOutcome.BUSY] and lets the first finish.
     */
    suspend fun checkAndUpdate(force: Boolean = false, rescue: Boolean = false): UpdateCheckOutcome {
        if (!updateMutex.tryLock()) {
            DebugLog.i(TAG, "update check already in flight; skipping")
            return UpdateCheckOutcome.BUSY
        }
        try {
            // Any check in a process whose start-ups keep dying is a rescue, whoever asked for it.
            return doCheckAndUpdate(force, rescue || es.makensi.android.walcott.debug.CrashBreaker.startsUnsafely)
        } finally {
            updateMutex.unlock()
        }
    }

    /**
     * Installs an update that is already on disk, touching no network at all.
     *
     * This is the way back for somebody who dismissed the system's install prompt — by accident
     * at least as often as on purpose — or who swiped the notification away. The bytes are
     * already here and already checked, so the button that offers this works on a train with no
     * signal and costs nothing to press twice.
     */
    suspend fun installStaged(): UpdateCheckOutcome {
        val staged = stagedUpdate() ?: return UpdateCheckOutcome.UP_TO_DATE
        if (!updateMutex.tryLock()) {
            DebugLog.i(TAG, "install already in flight; skipping")
            return UpdateCheckOutcome.BUSY
        }
        try {
            return withContext(Dispatchers.IO) { commit(apkFile(), staged) }
        } finally {
            updateMutex.unlock()
        }
    }

    /**
     * The update already downloaded and waiting in the cache, if it is one this device could
     * install right now — otherwise null.
     *
     * Null covers every way the file can be useless, and they are not exotic: there is no file;
     * it does not parse as an APK at all (a captive portal's login page served with a 200, a
     * body cut short when the connection dropped); it is not this package; or it is not newer
     * than the build already running (the leftovers of the update that just succeeded).
     *
     * Doubles as the check on a fresh download, which is the same question asked a moment
     * earlier: is what arrived a Walcott build worth installing?
     */
    fun stagedUpdate(): UpdateInfo? {
        val apk = apkIdentity(apkFile()) ?: return null
        if (!apkIsInstallable(apk.packageName, apk.versionCode, context.packageName, currentVersionCode())) {
            return null
        }
        return UpdateInfo(versionCode = apk.versionCode, versionName = apk.versionName)
    }

    /**
     * What a file on disk says it is, or null if it is not an APK at all. Split out from
     * [stagedUpdate] because it is the one step here that only a real device can answer — the
     * platform parses the archive — and so the one step that deserves an instrumented test
     * rather than an assumption (see `UpdaterDeviceTest`).
     */
    internal fun apkIdentity(file: File): ApkIdentity? {
        if (!file.isFile || file.length() == 0L) return null
        val archive = runCatching {
            context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        }.getOrNull() ?: return null
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archive.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION") archive.versionCode
        }
        return ApkIdentity(archive.packageName, code, archive.versionName.orEmpty())
    }

    /**
     * True when this device is an enrolled child and the parent isn't on [info]'s build yet —
     * unless the parent has not been heard for two days (see [PARENT_UNHEARD_MAX_MS]).
     */
    private suspend fun childWaitsForParent(info: UpdateInfo): Boolean {
        val app = context.applicationContext as? WalcottApplication ?: return false
        // Guarded: the family's stores are what a start-up that crashed may not have brought up,
        // and a check that throws here is an update that never happens. No answer, no canary.
        return runCatching {
            if (app.identityStore.current().role != es.makensi.android.walcott.sync.Role.CHILD) return@runCatching false
            waitsForParent(info.versionCode, app.syncManager.parentAppVersionCode(), app.syncManager.parentUnheardMs())
        }.getOrDefault(false)
    }

    /** True when the policy restricts updates to Wi-Fi and the active connection is metered. */
    private suspend fun wifiOnlyBlocks(): Boolean {
        val app = context.applicationContext as? WalcottApplication ?: return false
        // The switch says "child devices", and the parent is the family's update canary: children
        // only ever follow up to the parent's own build, so a parent held back by Wi-Fi holds the
        // whole family back with it.
        val parent = runCatching { app.identityStore.current().effectiveMode == es.makensi.android.walcott.sync.DeviceMode.PARENT }
            .getOrDefault(false)
        if (parent) return false
        val wifiOnly = runCatching { app.repository.settingsFlow.first().updateWifiOnly }.getOrDefault(false)
        if (!wifiOnly) return false
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        // isActiveNetworkMetered covers cellular and metered Wi-Fi hotspots.
        return runCatching { cm.isActiveNetworkMetered }.getOrDefault(false)
    }

    /**
     * [rescue]: start-ups keep dying (see CrashBreaker.startsUnsafely), so this build may be what
     * is broken. The canary and Wi-Fi-only gates are skipped — both are policy, both read the
     * family's stores, and a crash-looping child waiting for Wi-Fi or for its parent is a child
     * that stays broken — while every gate that is a fact still holds.
     */
    private suspend fun doCheckAndUpdate(force: Boolean, rescue: Boolean = false): UpdateCheckOutcome = withContext(Dispatchers.IO) {
        DebugLog.i(TAG, if (rescue) "checking for update (rescue: start-ups keep failing)" else "checking for update")
        UpdateCenter.report(UpdateUiState.Checking)
        val info = runCatching { fetchInfo() }.onFailure { DebugLog.w(TAG, "fetch failed", it) }.getOrNull()
        if (info == null) {
            DebugLog.w(TAG, "no version info")
            UpdateCenter.report(UpdateUiState.Failed("fetch"))
            return@withContext UpdateCheckOutcome.UNREACHABLE
        }
        val current = currentVersionCode()
        DebugLog.i(TAG, "installed=$current latest=${info.versionCode}")
        // Everything the decision needs, gathered before any of it is acted on, so the ORDER of
        // those decisions is one readable table (see [nextUpdateStep]) instead of a ladder of
        // early returns whose sequence nothing can check. The Wi-Fi question in particular is
        // asked here, AFTER the fetch, rather than before it: version.json is a hundred bytes,
        // and paying them buys the difference between a phone that says nothing and one that
        // can say which version it is holding back and why.
        val staged = stagedUpdate()
        val step = nextUpdateStep(
            isNewer = info.isNewerThan(current),
            parentIsBehind = !rescue && childWaitsForParent(info),
            hasStagedApk = staged != null,
            trustedUrl = trustedApkUrl(info.apk),
            metered = !rescue && wifiOnlyBlocks(),
            enoughSpace = context.cacheDir.usableSpace >= REQUIRED_FREE_BYTES,
            force = force,
            backingOff = attempts().backingOff(info.versionCode, System.currentTimeMillis()),
        )
        DebugLog.i(TAG, "next step: $step")
        when (step) {
            UpdateStep.NOTHING_TO_DO -> {
                // Anything still in the cache is for a build this device has already passed —
                // usually the APK it just installed, whose success broadcast never reached the
                // process that was replaced. Fifty megabytes on the phone least able to spare
                // them, kept for an install that can never happen again.
                discardStagedApk()
                discardPartials()
                UpdateCenter.report(UpdateUiState.UpToDate(current))
                return@withContext UpdateCheckOutcome.UP_TO_DATE
            }
            UpdateStep.WAIT_FOR_PARENT -> {
                DebugLog.i(TAG, "update gated: waiting for the parent to run ${info.versionCode} first")
                UpdateCenter.report(UpdateUiState.WaitingForParent(info))
                return@withContext UpdateCheckOutcome.WAITING_FOR_PARENT
            }
            UpdateStep.INSTALL_STAGED -> {
                // Committed again on every check, deliberately, even when the last one is still
                // waiting to be confirmed. It costs a re-staged session and buys a prompt that
                // comes back: on Android 14 an ongoing notification can still be swiped away,
                // and a person who ignores this one twice a day is exactly who it is for.
                val ready = staged!!
                DebugLog.i(TAG, "installing the ${ready.versionName} APK already in the cache")
                return@withContext commitUnlessInUse(ready, force, rescue)
            }
            UpdateStep.BACK_OFF -> {
                val tried = attempts()
                DebugLog.w(TAG, "leaving ${info.versionName} alone: tried ${tried.attempts} time(s) without installing")
                UpdateCenter.report(UpdateUiState.Failed("did not install; trying again later"))
                return@withContext UpdateCheckOutcome.BACKING_OFF
            }
            UpdateStep.UNTRUSTED_URL -> {
                DebugLog.e(TAG, "refusing an APK url outside the release host: ${info.apk}")
                UpdateCenter.report(UpdateUiState.Failed("untrusted url"))
                return@withContext UpdateCheckOutcome.INSTALL_FAILURE
            }
            UpdateStep.WAIT_FOR_WIFI -> {
                DebugLog.i(TAG, "update ${info.versionName} held: Wi-Fi-only and this connection is metered")
                UpdateCenter.report(UpdateUiState.WaitingForWifi(info))
                return@withContext UpdateCheckOutcome.WAITING_FOR_WIFI
            }
            UpdateStep.NEED_SPACE -> {
                DebugLog.w(TAG, "not enough free space for the update (${context.cacheDir.usableSpace} bytes)")
                UpdateCenter.report(UpdateUiState.Failed("no space"))
                return@withContext UpdateCheckOutcome.NO_SPACE
            }
            UpdateStep.DOWNLOAD -> Unit
        }
        UpdateCenter.report(UpdateUiState.Downloading(info))
        val downloaded = runCatching { download(info.apk, info.sha256) }
            .onFailure { DebugLog.w(TAG, "download failed", it) }
            .isSuccess
        if (!downloaded) {
            UpdateCenter.report(UpdateUiState.Failed("download"))
            return@withContext UpdateCheckOutcome.TRANSIENT_FAILURE
        }
        val arrived = stagedUpdate()
        if (arrived == null) {
            // What came down is not a Walcott build newer than this one. A captive portal's
            // login page served with a 200, a body cut short by a dropped connection, or a
            // release whose assets don't match the version.json that announced them — handing
            // any of those to the installer only fails later, and less legibly.
            DebugLog.e(TAG, "the downloaded file is not an installable Walcott APK; discarding it")
            discardStagedApk()
            // A whole download that came to nothing counts as a try: a release whose asset is
            // wrong would otherwise be fetched in full on every check.
            recordAttempt(info.versionCode)
            UpdateCenter.report(UpdateUiState.Failed("bad download"))
            return@withContext UpdateCheckOutcome.TRANSIENT_FAILURE
        }
        commitUnlessInUse(arrived, force, rescue)
    }

    /** [commit], unless the app is being used right now (see [waitsForScreen]). */
    private suspend fun commitUnlessInUse(target: UpdateInfo, force: Boolean, rescue: Boolean): UpdateCheckOutcome {
        val silent = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        heldForScreen = waitsForScreen(silent, onScreen, isDeviceOwner(), force, rescue)
        if (!heldForScreen) return commit(apkFile(), target)
        DebugLog.i(TAG, "${target.versionName} is ready; waiting for the app to be left")
        // Idle, with the APK on disk, is what the settings card shows as "ready to install".
        UpdateCenter.report(UpdateUiState.Idle)
        return UpdateCheckOutcome.WAITING_FOR_SCREEN
    }

    /**
     * Commits the install session for an APK that is on disk and has been checked. The final
     * status (success / pending confirmation / failure) lands in [InstallReceiver].
     */
    private suspend fun commit(apk: File, target: UpdateInfo): UpdateCheckOutcome {
        DebugLog.i(TAG, "installing ${apk.length()} bytes (${target.versionName})")
        // Counted before the outcome is known, on purpose: a success replaces this process and
        // the count with it (the new build is no longer "newer"), while every way of failing —
        // a refusal now, a status later, a process that dies mid-install — leaves it standing.
        recordAttempt(target.versionCode)
        UpdateCenter.report(UpdateUiState.Installing(target))
        // Any prompt still in the shade belongs to a session install() is about to abandon, so
        // it is already a dead end — a notification that looks like the way forward and does
        // nothing. Clear it here; the new session posts its own, or the failure posts its own.
        UpdateNotifications.cancel(context)
        // As a Device Owner child, Walcott blocks app installs on itself (DISALLOW_INSTALL_APPS);
        // lift that around our own install, or commit() throws SecurityException synchronously.
        val lifted = liftInstallBlockIfNeeded()
        val installError = runCatching { install(apk) }
            .onFailure { DebugLog.e(TAG, "install failed", it) }
            .exceptionOrNull()
        // Whatever happened, close the window now rather than letting it time out.
        when (lifted) {
            Lift.POLICY -> reArmInstallBlock()
            Lift.RAW -> putRawInstallBlockBack()
            Lift.NONE -> Unit
        }
        if (installError != null) {
            UpdateCenter.report(UpdateUiState.Failed("install: ${installError.javaClass.simpleName}"))
            return UpdateCheckOutcome.INSTALL_FAILURE
        }
        return UpdateCheckOutcome.INSTALL_STARTED
    }

    /**
     * If we're a Device Owner enforcing DISALLOW_INSTALL_APPS, lift it just long enough for our
     * own session to commit, and put it straight back ([reArmInstallBlock]).
     *
     * This used to open the shared 15-minute "Allow installs" exemption — a quarter of an hour,
     * unannounced, during which the child could sideload anything. The lift here is local: it
     * only passes a near-future timestamp to [DeviceRestrictions.apply] and never touches the
     * stored exemption, so it can't be observed as an open window and can't cut short a
     * legitimate one the parent or child opened.
     */
    private suspend fun liftInstallBlockIfNeeded(): Lift {
        if (!isDeviceOwner()) return Lift.NONE
        val app = context.applicationContext as? WalcottApplication ?: return Lift.NONE
        val read = runCatching { app.repository.settingsFlow.first().restrictionKeysToApply() }
        // The family's rules could not be read at all — a start-up that crashed before bringing
        // them up (see CrashBreaker.startsUnsafely). The block is still in force, so it is lifted
        // as itself, by what the system says rather than by the rules.
        if (read.isFailure) return liftRawInstallBlock()
        val keys = read.getOrNull() ?: return Lift.NONE
        if (DeviceRestrictions.KEY_INSTALLS !in keys) return Lift.NONE
        DebugLog.i(TAG, "install blocked by DISALLOW_INSTALL_APPS; lifting it for this commit")
        val until = System.currentTimeMillis() + COMMIT_WINDOW_MS
        return runCatching {
            DeviceRestrictions.apply(context, keys, until)
            // The alarm is the backstop for this lift, like for every other window: the
            // re-arm below runs in this coroutine, and a coroutine can be cancelled — the
            // worker stopped, the service torn down — between the lift and the commit.
            // Without it the block stayed off until the next watchdog pass, a quarter of an
            // hour of open sideloading on a phone whose parent believes installs are blocked.
            es.makensi.android.walcott.enforcement.InstallBlockAlarm.arm(context, until)
        }.onFailure { DebugLog.e(TAG, "failed to lift install block", it) }
            .fold(onSuccess = { Lift.POLICY }, onFailure = { Lift.NONE })
    }

    /** How the install block was lifted around a commit, which decides how it goes back. */
    private enum class Lift { NONE, POLICY, RAW }

    /** Lifts DISALLOW_INSTALL_APPS directly, when it is in force; see [liftInstallBlockIfNeeded]. */
    private fun liftRawInstallBlock(): Lift = runCatching {
        val dpm = context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
        val admin = es.makensi.android.walcott.WalcottAdminReceiver.componentName(context)
        if (!dpm.getUserRestrictions(admin).getBoolean(android.os.UserManager.DISALLOW_INSTALL_APPS)) return Lift.NONE
        DebugLog.w(TAG, "the rules are unreadable; lifting the install block itself for this commit")
        // Written first: nothing re-applies the rules on a phone that cannot read them, so a
        // process that dies between here and the put-back leaves the next one to do it (see
        // [restoreRawInstallBlock], which the crash breaker runs first thing in every process).
        File(context.filesDir, RAW_LIFT_MARKER).writeText("1")
        dpm.clearUserRestriction(admin, android.os.UserManager.DISALLOW_INSTALL_APPS)
        Lift.RAW
    }.getOrDefault(Lift.NONE)

    private fun putRawInstallBlockBack() {
        restoreRawInstallBlock(context, force = true)
    }

    /**
     * Puts DISALLOW_INSTALL_APPS back the moment the session is committed, honouring any
     * exemption the family actually asked for (the PIN-gated button, an approved app request).
     */
    private suspend fun reArmInstallBlock() {
        val app = context.applicationContext as? WalcottApplication ?: return
        // Not cancellable: this is the half that puts the block back, and the first thing it
        // does suspends on a DataStore read. Cancelled there, the block stayed off.
        withContext(kotlinx.coroutines.NonCancellable) {
            runCatching {
                val keys = app.repository.settingsFlow.first().restrictionKeysToApply() ?: return@runCatching
                DeviceRestrictions.apply(context, keys, app.syncManager.installExemption.value)
            }.onFailure { DebugLog.e(TAG, "failed to re-arm the install block", it) }
        }
    }

    private fun currentVersionCode(): Int {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode.toInt()
        else @Suppress("DEPRECATION") info.versionCode
    }

    private fun apkFile(): File = File(context.cacheDir, APK_FILE)

    /** The builds tried and not got past (see [InstallAttempts]); a plain file, read synchronously. */
    private fun attempts(): InstallAttempts =
        runCatching { InstallAttempts.parse(es.makensi.android.walcott.data.AtomicText.read(attemptsFile())) }
            .getOrDefault(InstallAttempts.NONE)

    private fun recordAttempt(versionCode: Int) {
        runCatching {
            es.makensi.android.walcott.data.AtomicText.write(
                attemptsFile(),
                InstallAttempts.format(attempts().plusAttempt(versionCode, System.currentTimeMillis())),
            )
        }
    }

    private fun attemptsFile(): File = File(context.filesDir, ATTEMPTS_FILE)

    private fun discardStagedApk() {
        runCatching { apkFile().delete() }
    }

    private fun fetchInfo(): UpdateInfo? {
        client.newCall(Request.Builder().url(Distribution.VERSION_JSON_URL).build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            // Bounded: version.json is a hundred bytes. Whatever else ends up behind that url —
            // a mis-published release, a proxy's error page — must not be read into memory whole.
            return UpdateInfo.parse(resp.peekBody(MAX_INFO_BYTES).string())
        }
    }

    /**
     * Downloads the APK into the cache, bounded and checked: never more than [MAX_APK_BYTES] —
     * a body that does not end must not fill the phone least able to spare the space — and,
     * when version.json announced a digest, only bytes that match it. Anything else is deleted
     * before this throws, so a bad download can never be found "staged" by the next check.
     *
     * Resumed when it was cut off. The download used to start from zero every time, inside a
     * five-minute ceiling: on a weak mobile signal — the child at the edge of coverage, the plan
     * throttled after its data ran out — nine megabytes never arrived, and the same first few
     * were fetched again on every check, all day. Now the bytes that did arrive are kept in a
     * file named after the digest the release announced, and the next try asks for the rest.
     * The APK only appears under its real name once all of it is there and the digest matches,
     * so a piece of one can never be taken for a staged update.
     */
    private fun download(url: String, expectedSha256: String) {
        val target = apkFile()
        // Resumable only when the release names its digest: that is what proves the pieces kept
        // from an earlier try belong to the same file as the ones still to come.
        val part = expectedSha256.takeIf { it.isNotBlank() }?.let { partFile(it) }
        discardPartials(keep = part)
        val have = part?.takeIf { it.isFile }?.length() ?: 0L
        val into = part ?: target
        try {
            val request = Request.Builder().url(url)
                .apply { if (have > 0) header("Range", "bytes=$have-") }
                .build()
            client.newCall(request).execute().use { resp ->
                val start = resumeOffset(resp.code, resp.header("Content-Range"), have)
                if (start == null) {
                    // What is kept is not a beginning the server will extend (all of it already,
                    // or a file that changed underneath it): it is no use for the next try either.
                    if (resp.code == 416) part?.delete()
                    throw java.io.IOException("download failed: ${resp.code}")
                }
                if (start > 0) DebugLog.i(TAG, "resuming the download at $start bytes")
                val body = resp.body!!
                require(start + body.contentLength() <= MAX_APK_BYTES) { "download too large: ${body.contentLength()} bytes" }
                var total: Long = start
                val buffer = ByteArray(64 * 1024)
                body.byteStream().use { input ->
                    java.io.FileOutputStream(into, start > 0).use { out ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            require(total <= MAX_APK_BYTES) { "download too large: over $MAX_APK_BYTES bytes" }
                            out.write(buffer, 0, n)
                        }
                    }
                }
            }
            // Over the whole file, now that it may have arrived in pieces.
            val actual = sha256Of(into)
            if (!apkDigestAccepted(expectedSha256, actual)) {
                into.delete()
                error("downloaded APK does not match the published sha256")
            }
            if (into != target) {
                target.delete()
                if (!into.renameTo(target)) throw java.io.IOException("could not move the download into place")
            }
        } catch (t: Throwable) {
            // An interrupted transfer keeps what arrived, to resume from; anything wrong with the
            // bytes themselves (too many, the wrong ones) throws them all away.
            if (part == null || t !is java.io.IOException) {
                part?.delete()
                discardStagedApk()
            }
            throw t
        }
        DebugLog.i(TAG, "downloaded ${target.length()} bytes")
    }

    private fun sha256Of(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Where the bytes of the download announced with [sha256] collect until they are all there. */
    private fun partFile(sha256: String): File =
        File(context.cacheDir, "$PART_PREFIX${sha256.take(16).lowercase()}$PART_SUFFIX")

    /** Pieces of downloads other than [keep]: a release that was superseded before it finished. */
    private fun discardPartials(keep: File? = null) {
        context.cacheDir.listFiles { f -> f.name.startsWith(PART_PREFIX) && f.name.endsWith(PART_SUFFIX) && f != keep }
            ?.forEach { runCatching { it.delete() } }
    }

    private fun install(apk: File) {
        val installer = context.packageManager.packageInstaller
        // Abandon sessions leaked by earlier failed attempts (e.g. a commit blocked by policy),
        // so createSession can't eventually hit "Too many active sessions". One at a time: a
        // session that refuses to be abandoned must not stop the rest from being cleared.
        runCatching { installer.mySessions }.getOrDefault(emptyList()).forEach {
            runCatching { installer.abandonSession(it.sessionId) }
        }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Silent on Device Owner devices, and elsewhere thanks to
            // UPDATE_PACKAGES_WITHOUT_USER_ACTION. If the system decides to ask all the same, it
            // lands in InstallReceiver as pending-user-action.
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        DebugLog.i(TAG, "session $sessionId created")
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("walcott", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                DebugLog.i(TAG, "wrote ${apk.length()} bytes; committing")
                val statusIntent = Intent(context, InstallReceiver::class.java).setAction(InstallReceiver.ACTION)
                val pending = PendingIntentCompat.getBroadcast(
                    context, sessionId, statusIntent, PendingIntent.FLAG_UPDATE_CURRENT, true,
                )!!
                session.commit(pending.intentSender)
                DebugLog.i(TAG, "session committed (deviceOwner=${isDeviceOwner()})")
            }
        } catch (t: Throwable) {
            // Don't leave the half-written session behind for the next attempt to trip over.
            runCatching { installer.abandonSession(sessionId) }
            throw t
        }
    }

    private fun isDeviceOwner(): Boolean = runCatching {
        context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
            .isDeviceOwnerApp(context.packageName)
    }.getOrDefault(false)

    companion object {
        private const val TAG = "WalcottUpdater"
        /** Process-wide: Updater is instantiated per check, so the lock must be shared. */
        private val updateMutex = kotlinx.coroutines.sync.Mutex()

        /** Whether one of the app's screens is showing; kept by WalcottApplication.observeForeground. */
        @Volatile
        var onScreen = false

        /** An update is ready and waiting for the app to be left (see [commitUnlessInUse]). */
        @Volatile
        var heldForScreen = false
            private set

        /**
         * How long the install block is lifted around our own commit. Only a ceiling: the
         * block goes back on as soon as the session is committed (see [reArmInstallBlock]).
         */
        private const val COMMIT_WINDOW_MS = 60_000L

        /** Downloaded APK, deleted once the install reaches a terminal state (see InstallReceiver). */
        const val APK_FILE = "update.apk"

        /** A download still arriving: `update-<digest prefix>.part` (see [download]). */
        private const val PART_PREFIX = "update-"
        private const val PART_SUFFIX = ".part"

        /** Present while the install block is lifted without the rules (see [liftRawInstallBlock]). */
        private const val RAW_LIFT_MARKER = "install-block-lifted"

        /**
         * Puts DISALLOW_INSTALL_APPS back after a raw lift, when [force] or when a marker says a
         * process died holding one. Device Owner only; never throws.
         */
        fun restoreRawInstallBlock(context: Context, force: Boolean = false) {
            runCatching {
                val marker = File(context.filesDir, RAW_LIFT_MARKER)
                if (!force && !marker.exists()) return
                val dpm = context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
                if (dpm.isDeviceOwnerApp(context.packageName)) {
                    dpm.addUserRestriction(
                        es.makensi.android.walcott.WalcottAdminReceiver.componentName(context),
                        android.os.UserManager.DISALLOW_INSTALL_APPS,
                    )
                    if (!force) DebugLog.w(TAG, "put back an install block a dead process had lifted")
                }
                marker.delete()
            }.onFailure { DebugLog.e(TAG, "failed to put the install block back", it) }
        }

        /** The install attempts record (see [InstallAttempts]). */
        private const val ATTEMPTS_FILE = "update-attempts.txt"

        /** Free space required before downloading, so a full phone fails fast instead of mid-write. */
        private const val REQUIRED_FREE_BYTES = 200L * 1024 * 1024

        /** The most an update download may weigh; a release is about fifty megabytes. */
        private const val MAX_APK_BYTES = 150L * 1024 * 1024

        /** Ceiling on the version.json body we will read (see [fetchInfo]). */
        private const val MAX_INFO_BYTES = 64L * 1024

        /** Where the APK must come from. See [trustedApkUrl]. */
        private const val APK_HOST = "github.com"
        private const val APK_PATH_PREFIX = "/olemoudi/walcott/"

        /**
         * Whether an APK url from version.json may be downloaded. The OS already refuses to
         * install anything not signed with our key, so this is belt-and-braces — but pointing
         * a child's downloader at an arbitrary host is not something version.json should be
         * able to do.
         *
         * Parsed rather than string-matched, because the request is made from the PARSED url and
         * the two do not agree: OkHttp normalises
         * `https://github.com/olemoudi/walcott/../../someone/evil.apk` down to a different
         * repository entirely, and a `startsWith` over the raw text waves that straight through.
         */
        fun trustedApkUrl(url: String): Boolean {
            val parsed = url.toHttpUrlOrNull() ?: return false
            return parsed.scheme == "https" &&
                parsed.host == APK_HOST &&
                parsed.encodedPath.startsWith(APK_PATH_PREFIX)
        }
    }
}
