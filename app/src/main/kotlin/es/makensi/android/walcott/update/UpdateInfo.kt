package es.makensi.android.walcott.update

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The latest release, as described by the CI-published version.json. */
@Serializable
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String = "",
    val apk: String = "",
    /**
     * SHA-256 of the APK at [apk], lower-case hex, as CI computed it from the bytes it published.
     * Empty from a release older than 0.107, which is accepted: the signature check the platform
     * performs at install is the real gate, and this is the earlier, cheaper one — a download
     * that does not match what was announced is thrown away before it is staged.
     */
    val sha256: String = "",
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(text: String): UpdateInfo? =
            runCatching { json.decodeFromString(serializer(), text) }.getOrNull()
    }
}

/** Pure update decision: newer version code than what's installed, and it has an APK url. */
fun UpdateInfo.isNewerThan(installedVersionCode: Int): Boolean =
    versionCode > installedVersionCode && apk.isNotBlank()

/**
 * The canary gate, pure: a child holds off installing [targetVersionCode] until the parent
 * is already running it, so one bad build can't take down the whole fleet silently. A parent
 * that doesn't report its build (0 = legacy) gates nothing, and a forced update ("Update
 * now" from the parent) bypasses this at the call site.
 */
fun waitsForParent(targetVersionCode: Int, parentVersionCode: Int, parentUnheardMs: Long = 0): Boolean =
    parentVersionCode > 0 && targetVersionCode > parentVersionCode && parentUnheardMs <= PARENT_UNHEARD_MAX_MS

/**
 * How long a child goes on waiting for a parent it cannot hear before it stops waiting.
 *
 * The canary is only a canary while the parent can be heard: it is how a child learns the parent
 * has moved on. A family whose relay has died hears nothing, and freezing the child's updates then
 * freezes the one channel that does not depend on the relay at all — the release that would fix
 * the relay problem itself arrives over GitHub, not over ntfy. Two days is far past a parent's
 * phone being off for a weekend, and far short of a family stranded for good.
 */
const val PARENT_UNHEARD_MAX_MS = 48 * 60 * 60 * 1000L

/** What an APK file on disk says it is. See [es.makensi.android.walcott.update.Updater.apkIdentity]. */
data class ApkIdentity(val packageName: String, val versionCode: Int, val versionName: String)

/**
 * Whether an APK file on disk may be handed to the installer.
 *
 * Three questions, and every one of them has bitten: did it parse as an APK at all ([pkg] is
 * null when it did not — a captive portal's login page served with a 200, or a body cut short
 * when the connection dropped); is it THIS app (nothing else may be installed under our name);
 * and is it newer than the build already running (the installer refuses a downgrade anyway, so
 * retrying one forever is just how a device gets stuck re-downloading fifty megabytes).
 *
 * Deliberately "newer than installed" rather than "exactly what version.json promised": if the
 * release moved on mid-download, the newer APK that arrived is still progress, and refusing it
 * would strand the device on the older build for no reason.
 */
fun apkIsInstallable(
    pkg: String?,
    apkVersionCode: Int,
    ourPackage: String,
    installedVersionCode: Int,
): Boolean = pkg == ourPackage && apkVersionCode > installedVersionCode

/**
 * Whether the downloaded APK survives an install that did not succeed.
 *
 * ABORTED is somebody tapping "Cancel" — by reflex at least as often as on purpose — and
 * BLOCKED is a policy or another installer standing in the way. In both, the bytes are perfectly
 * good and the retry should cost nothing, which is the whole point: throwing the APK away turned
 * one mis-tap into another full download, and that download only happens on the next scheduled
 * check. Anything else means the file, the storage or the device is the problem, and keeping
 * fifty megabytes of it helps nobody.
 */
fun keepsApkAfterFailure(status: Int, deviceOwner: Boolean = false): Boolean =
    // Not on a Device Owner: there is no dialog to cancel there, and a kept APK is installed
    // again by every check (a staged APK outranks the wait after a failed install, see
    // [nextUpdateStep]) — a blocked install re-committed every half hour, forever. Thrown away,
    // the build goes through the [retryDelayAfter] wait like any other failure.
    !deviceOwner && (
        status == android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED ||
            status == android.content.pm.PackageInstaller.STATUS_FAILURE_BLOCKED
        )

/**
 * The builds this phone has tried to install and not yet got past: which one, how many times, and
 * when the last try was. One line on disk (see [UpdateAttempts]).
 */
data class InstallAttempts(val versionCode: Int, val attempts: Int, val lastAtMs: Long) {
    companion object {
        val NONE = InstallAttempts(0, 0, 0)

        fun format(value: InstallAttempts): String = "${value.versionCode} ${value.attempts} ${value.lastAtMs}"

        /** Anything unreadable reads as [NONE]: losing the count costs one extra download. */
        fun parse(text: String?): InstallAttempts {
            val parts = text?.trim()?.split(' ') ?: return NONE
            if (parts.size != 3) return NONE
            val version = parts[0].toIntOrNull() ?: return NONE
            val attempts = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return NONE
            val last = parts[2].toLongOrNull()?.takeIf { it >= 0 } ?: return NONE
            return InstallAttempts(version, attempts, last)
        }
    }
}

/** [previous] after one more try at installing [versionCode] at [nowMs]; a different build starts over. */
fun InstallAttempts.plusAttempt(versionCode: Int, nowMs: Long): InstallAttempts =
    InstallAttempts(versionCode, if (this.versionCode == versionCode) attempts + 1 else 1, nowMs)

/**
 * How long to leave a build that has been tried [attempts] times before downloading it again:
 * an hour, then four, then a day.
 *
 * A build that will not install — a full phone, an install the system refuses — used to be
 * downloaded again on every check, roughly every half hour from the heartbeat: fifty megabytes,
 * then nine once the release shrank, forty-odd times a day, on a child's data plan for families
 * that never set Wi-Fi-only. Nothing about the next attempt was going to be different.
 */
fun retryDelayAfter(attempts: Int): Long = when {
    attempts <= 0 -> 0L
    attempts == 1 -> 60 * 60 * 1000L
    attempts == 2 -> 4 * 60 * 60 * 1000L
    else -> 24 * 60 * 60 * 1000L
}

/** Whether [target] is a build already tried recently enough that this check should leave it. */
fun InstallAttempts.backingOff(target: Int, nowMs: Long): Boolean =
    versionCode == target && attempts > 0 && nowMs - lastAtMs < retryDelayAfter(attempts)

/** What a check does next, once it knows everything it can learn without acting. */
enum class UpdateStep {
    NOTHING_TO_DO,
    WAIT_FOR_PARENT,
    /** An APK for this update is already on disk and checked: install it, download nothing. */
    INSTALL_STAGED,
    /** This build was tried and did not install; it is left alone for a while (see [retryDelayAfter]). */
    BACK_OFF,
    UNTRUSTED_URL,
    WAIT_FOR_WIFI,
    NEED_SPACE,
    DOWNLOAD,
}

/**
 * The order in which one update check makes its decisions, as a table rather than as the shape
 * of some function — because the order IS the behaviour, and every line of it was earned:
 *
 *  - the canary gate outranks everything below it, so a child never runs ahead of the parent
 *    even with an APK sitting ready;
 *  - but a staged APK outranks every network consideration under it, because bytes already on
 *    disk cost no data, need no Wi-Fi and need no url to be trusted — they were checked when
 *    they arrived. This is what makes "I cancelled the prompt by mistake" a one-tap fix
 *    instead of another fifty-megabyte download on the next scheduled check;
 *  - [force] — a parent's explicit "Update now", or the button somebody is standing in front
 *    of — overrides the gates that are policy (the canary, Wi-Fi-only, the wait after a failed
 *    install) and none of the three that are facts (an untrusted url, a full disk, a build that
 *    isn't newer).
 */
fun nextUpdateStep(
    isNewer: Boolean,
    parentIsBehind: Boolean,
    hasStagedApk: Boolean,
    trustedUrl: Boolean,
    metered: Boolean,
    enoughSpace: Boolean,
    force: Boolean,
    backingOff: Boolean = false,
): UpdateStep = when {
    !isNewer -> UpdateStep.NOTHING_TO_DO
    !force && parentIsBehind -> UpdateStep.WAIT_FOR_PARENT
    hasStagedApk -> UpdateStep.INSTALL_STAGED
    // Below the staged APK, which costs no download; above everything that would download.
    !force && backingOff -> UpdateStep.BACK_OFF
    !trustedUrl -> UpdateStep.UNTRUSTED_URL
    !force && metered -> UpdateStep.WAIT_FOR_WIFI
    !enoughSpace -> UpdateStep.NEED_SPACE
    else -> UpdateStep.DOWNLOAD
}

/**
 * Whether a checked APK waits for the person to leave the app before it is installed.
 *
 * An install replaces the running process, so one that asks nothing closes Walcott under the
 * finger of whoever is using it — and opening the app is itself what triggers a check. A Device
 * Owner child never waits (its updates are not negotiable), nor does an update somebody asked for
 * ([force]) or needs to get out of a crash loop ([rescue]). Where the system is going to ask
 * anyway ([silent] is false) there is nothing to protect: the dialog is best shown right now.
 */
fun waitsForScreen(silent: Boolean, onScreen: Boolean, deviceOwner: Boolean, force: Boolean, rescue: Boolean): Boolean =
    silent && onScreen && !deviceOwner && !force && !rescue

/**
 * Whether a downloaded APK's digest is the one version.json announced. A blank [expectedHex]
 * is a release published before the digest existed, and is accepted (see [UpdateInfo.sha256]).
 */
fun apkDigestAccepted(expectedHex: String, actualHex: String): Boolean =
    expectedHex.isBlank() || expectedHex.equals(actualHex, ignoreCase = true)

/**
 * Where the body of a download response starts, given [have] bytes of it already on disk; null
 * when the response cannot be used at all.
 *
 * A 200 is the whole file whatever was asked for — a server that ignores ranges, or a request
 * that asked for none — so it starts over at 0. A 206 continues only from exactly where the file
 * on disk ends: a range starting anywhere else would leave a hole or a seam in the APK, which the
 * digest would reject only after the whole thing had been fetched.
 */
fun resumeOffset(code: Int, contentRange: String?, have: Long): Long? = when (code) {
    200 -> 0L
    206 -> contentRange
        ?.removePrefix("bytes ")
        ?.substringBefore('-')
        ?.trim()
        ?.toLongOrNull()
        ?.takeIf { it == have }
    else -> null
}
