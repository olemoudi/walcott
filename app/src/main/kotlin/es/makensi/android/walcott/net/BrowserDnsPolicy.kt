package es.makensi.android.walcott.net

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import es.makensi.android.walcott.debug.DebugLog

/**
 * Tells Chrome, as its device owner, not to resolve over HTTPS while the filter is up.
 *
 * A browser with secure DNS on asks its own resolver over HTTPS, which the filter cannot see.
 * The well-known providers' names are refused anyway (see `DomainFilter.ENCRYPTED_DNS`), but a
 * custom provider typed into Chrome's settings is not on any list. Chrome reads the same policy
 * an organisation sets on its managed browsers — `DnsOverHttpsMode`, supported on Android since
 * Chrome 85 — from its managed configuration, and with it set the setting is greyed out.
 *
 * Every Chrome channel, because they are separate apps that each read their own configuration.
 * Not Edge: Edge on Android does not document this policy among the ones it takes from a managed
 * configuration, and a key it ignores would only make this look covered.
 *
 * Only our key is written or removed; anything else in a browser's configuration is left as it
 * is. Written only when it differs, since this runs whenever the filter's state is re-asserted.
 */
object BrowserDnsPolicy {

    private const val TAG = "WalcottVpn"
    private const val KEY = "DnsOverHttpsMode"
    private const val OFF = "off"

    val CHROME_PACKAGES = listOf("com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.chrome.canary")

    fun apply(dpm: DevicePolicyManager, admin: ComponentName, filterOn: Boolean) {
        for (pkg in CHROME_PACKAGES) {
            runCatching {
                val current = dpm.getApplicationRestrictions(admin, pkg)
                val set = current.getString(KEY) == OFF
                if (set == filterOn) return@runCatching
                val next = android.os.Bundle(current)
                if (filterOn) next.putString(KEY, OFF) else next.remove(KEY)
                dpm.setApplicationRestrictions(admin, pkg, next)
                DebugLog.i(TAG, "secure DNS in $pkg ${if (filterOn) "switched off" else "given back"}")
            }.onFailure { DebugLog.w(TAG, "could not set the secure DNS policy of $pkg", it) }
        }
    }
}
