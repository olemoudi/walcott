package es.makensi.android.walcott.update

/**
 * What a child tells its parent about its last update, as the code in the snapshot's
 * `updateError` that the parent's app turns into words (see `remoteResultLabel`).
 *
 * Empty means nothing to say: up to date, or a check that learned nothing new.
 */
object UpdateErrors {
    const val INSTALLING = "installing"
    /** A non-owner child: the system's install dialog is waiting for whoever holds the phone. */
    const val PENDING_CONFIRMATION = "pending_confirmation"
    /** The build was tried and did not install; it is left alone for a while (see [retryDelayAfter]). */
    const val BACKING_OFF = "backing_off"
    /** version.json could not be fetched: no network that reaches GitHub. */
    const val UNREACHABLE = "unreachable"
    const val DOWNLOAD_FAILED = "download_failed"
    const val INSTALL_FAILED = "install_failed"
    const val NO_SPACE = "no_space"
    const val WAITING_PARENT = "waiting_parent"
    const val WAITING_WIFI = "waiting_wifi"

    /** `install_refused:<status>[:<message>]` — the platform's verdict on a committed session. */
    private const val INSTALL_REFUSED = "install_refused"
    private const val MAX_MESSAGE = 160

    fun installRefused(status: Int, message: String?): String {
        val detail = message?.trim()?.replace('\n', ' ')?.take(MAX_MESSAGE).orEmpty()
        return if (detail.isEmpty()) "$INSTALL_REFUSED:$status" else "$INSTALL_REFUSED:$status:$detail"
    }

    /**
     * [code] as a parent running [parentVersionCode] can read it. Parents before
     * [es.makensi.android.walcott.sync.RemoteAction.UPDATE_CODES_MIN_PARENT_VERSION] painted "installing" as a
     * failure and the rest as "the child was notified", so they get what they always got: nothing
     * while an install is on its way or waiting for a tap, "download_failed" for the waits and a
     * server out of reach, "install_failed" for a refusal. 0 (never heard) counts as old.
     */
    fun forParent(code: String, parentVersionCode: Int): String {
        if (parentVersionCode >= es.makensi.android.walcott.sync.RemoteAction.UPDATE_CODES_MIN_PARENT_VERSION) return code
        return when {
            code == INSTALLING || code == PENDING_CONFIRMATION -> ""
            code == BACKING_OFF || code == UNREACHABLE -> DOWNLOAD_FAILED
            isInstallRefused(code) -> INSTALL_FAILED
            else -> code
        }
    }

    fun isInstallRefused(code: String): Boolean = code == INSTALL_REFUSED || code.startsWith("$INSTALL_REFUSED:")

    /** What to show for a refusal: the platform's message when it gave one, else its status number. */
    fun refusalDetail(code: String): String {
        val rest = code.removePrefix("$INSTALL_REFUSED:").removePrefix(INSTALL_REFUSED)
        val status = rest.substringBefore(':')
        val message = rest.substringAfter(':', "")
        return message.ifBlank { status }
    }
}

/**
 * The `updateError` a child reports after a check that ended in [outcome], given what it reported
 * before ([previous]).
 *
 * A refusal the installer reported ([UpdateErrors.installRefused]) is the most useful thing a
 * parent can be told, and the checks that follow it say less: the wait after a failed install,
 * a check that stood aside for another, the next attempt being committed, or a network that
 * failed on the way. Those keep it until
 * something conclusive replaces it — a success (the new build reports up to date) or another
 * verdict. A pending confirmation is kept by a fresh commit the same way: the receiver and the
 * check that committed the session report in no fixed order.
 */
fun reportedUpdateError(outcome: UpdateCheckOutcome, previous: String): String {
    val refused = UpdateErrors.isInstallRefused(previous)
    return when (outcome) {
        UpdateCheckOutcome.UP_TO_DATE -> ""
        UpdateCheckOutcome.INSTALL_STARTED ->
            if (refused || previous == UpdateErrors.PENDING_CONFIRMATION) previous else UpdateErrors.INSTALLING
        UpdateCheckOutcome.BACKING_OFF -> if (refused) previous else UpdateErrors.BACKING_OFF
        // A flaky network says less than a refusal the installer reported, so it does not replace one.
        UpdateCheckOutcome.UNREACHABLE -> if (refused) previous else UpdateErrors.UNREACHABLE
        UpdateCheckOutcome.TRANSIENT_FAILURE -> if (refused) previous else UpdateErrors.DOWNLOAD_FAILED
        UpdateCheckOutcome.INSTALL_FAILURE -> UpdateErrors.INSTALL_FAILED
        UpdateCheckOutcome.NO_SPACE -> UpdateErrors.NO_SPACE
        UpdateCheckOutcome.WAITING_FOR_PARENT -> UpdateErrors.WAITING_PARENT
        UpdateCheckOutcome.WAITING_FOR_WIFI -> UpdateErrors.WAITING_WIFI
        UpdateCheckOutcome.WAITING_FOR_SCREEN, UpdateCheckOutcome.BUSY -> previous
    }
}
