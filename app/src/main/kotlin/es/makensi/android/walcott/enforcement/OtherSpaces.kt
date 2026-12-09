package es.makensi.android.walcott.enforcement

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.LauncherApps
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import es.makensi.android.walcott.WalcottAdminReceiver
import es.makensi.android.walcott.debug.DebugLog
import es.makensi.android.walcott.sync.OtherSpace
import es.makensi.android.walcott.sync.RemoteAction

/**
 * The phone's other users and profiles, which none of Walcott's rules reach (see
 * [es.makensi.android.walcott.sync.ChildSnapshot.otherSpaces]), and the device owner's way to remove one.
 *
 * Suspension, counting and the blocker all work in the user Walcott runs in. A manufacturer's
 * "dual apps" (Xiaomi's user 999, Samsung's Dual Messenger, OPPO's App Cloner), Android 14's clone
 * profile, a Secure Folder or a second user are other users: a copy of a game in one is a game
 * with no rule on it. Creating them is restricted where the platform lets a device owner say so
 * (see [DeviceRestrictions]); this is how the ones that slipped through — or existed before
 * enrolment — are seen and taken away.
 */
object OtherSpaces {

    private const val TAG = "WalcottSpaces"

    /** Every user and profile on this phone but this one, with the apps each can open where they can be listed. */
    fun read(context: Context): List<OtherSpace> {
        val users = context.getSystemService(UserManager::class.java) ?: return emptyList()
        val me = Process.myUserHandle()
        val profiles = runCatching { users.userProfiles }.getOrDefault(emptyList()).filter { it != me }
        val secondary = runCatching {
            val dpm = context.getSystemService(DevicePolicyManager::class.java)
            if (dpm != null && dpm.isDeviceOwnerApp(context.packageName)) {
                dpm.getSecondaryUsers(WalcottAdminReceiver.componentName(context))
            } else {
                emptyList()
            }
        }.getOrDefault(emptyList()).filter { it != me && it !in profiles }
        val launcher = context.getSystemService(LauncherApps::class.java)
        return (profiles.map { it to OtherSpace.KIND_PROFILE } + secondary.map { it to OtherSpace.KIND_USER })
            .map { (handle, kind) ->
                OtherSpace(
                    serial = runCatching { users.getSerialNumberForUser(handle) }.getOrDefault(-1L),
                    kind = kind,
                    apps = appsIn(launcher, handle),
                )
            }
            .sortedBy { it.serial }
    }

    /**
     * The labels of what [handle] can open. Only a profile of this user can be listed (another
     * user's apps are out of reach), so a second user reports none.
     */
    private fun appsIn(launcher: LauncherApps?, handle: UserHandle): List<String> = runCatching {
        launcher?.getActivityList(null, handle).orEmpty()
            .map { it.label.toString() }
            .distinct()
            .sorted()
            .take(OtherSpace.MAX_APPS)
    }.getOrDefault(emptyList())

    /**
     * Removes the user or profile with [serial] and everything in it; answers with the
     * [RemoteAction] detail the parent is shown. Never this phone's own user.
     */
    fun remove(context: Context, serial: Long): String {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return RemoteAction.DETAIL_SPACE_REFUSED
        if (!dpm.isDeviceOwnerApp(context.packageName)) return RemoteAction.DETAIL_SPACE_REFUSED
        val users = context.getSystemService(UserManager::class.java) ?: return RemoteAction.DETAIL_SPACE_REFUSED
        val handle = runCatching { users.getUserForSerialNumber(serial) }.getOrNull()
            ?: return RemoteAction.DETAIL_SPACE_NOT_FOUND
        if (handle == Process.myUserHandle()) return RemoteAction.DETAIL_SPACE_REFUSED
        val removed = runCatching { dpm.removeUser(WalcottAdminReceiver.componentName(context), handle) }
            .onFailure { DebugLog.w(TAG, "removing user $serial was refused", it) }
            .getOrDefault(false)
        DebugLog.i(TAG, "removing user $serial: ${if (removed) "done" else "refused"}")
        return if (removed) RemoteAction.DETAIL_SPACE_REMOVED else RemoteAction.DETAIL_SPACE_REFUSED
    }
}
