package es.makensi.android.walcott.enrollment

/**
 * What enrolling this phone over its own wireless debugging runs as `shell`: the same steps as
 * scripts/enroll-adb.sh, minus the install (Walcott is already here — it is the one asking).
 */
internal object SelfEnrollment {

    /**
     * Packages that register account authenticators. Android refuses a Device Owner while any is
     * enabled, even with no account on the phone, so they are switched off for the one command and
     * back on straight after (see parent-sim/README.md).
     */
    private val AUTHENTICATORS = listOf("com.google.android.gms", "com.google.android.gsf", "com.google.android.gm")

    /**
     * One shell line, on purpose: it runs inside adbd's shell, so the authenticators come back on
     * even if this app's process dies half-way — a phone left without Google Play services because
     * an enrollment was interrupted would be a worse phone than the one we started with.
     */
    fun enrollCommand(packageName: String): String {
        val admin = "$packageName/$packageName.WalcottAdminReceiver"
        val packages = AUTHENTICATORS.joinToString(" ")
        return "D=; for p in $packages; do " +
            "if pm list packages -e \$p | grep -qx package:\$p; then pm disable-user --user 0 \$p >/dev/null && D=\"\$D \$p\"; fi; " +
            "done; " +
            // Android forgets the disabled packages' account providers a few seconds later, and
            // refuses until it has: retried for up to ten seconds while the refusal is about accounts.
            "for i in 1 2 3 4 5 6 7 8 9 10; do R=\$(dpm set-device-owner $admin 2>&1); " +
            "case \"\$R\" in *accounts*) sleep 1;; *) break;; esac; done; echo \"\$R\"; " +
            "for p in \$D; do pm enable \$p >/dev/null; done; " +
            "appops set $packageName GET_USAGE_STATS allow"
    }

    /** What `dpm set-device-owner` answered, read from [output]. */
    fun outcome(output: String): Outcome = when {
        "Success" in output -> Outcome.OWNER
        "accounts" in output -> Outcome.ACCOUNTS
        "already" in output && ("owner" in output || "provisioned" in output || "set up" in output) -> Outcome.ALREADY_MANAGED
        else -> Outcome.REFUSED
    }

    enum class Outcome { OWNER, ACCOUNTS, ALREADY_MANAGED, REFUSED }

    /** Last, and on its own: it ends the very connection it travels on. */
    const val DISABLE_WIRELESS_DEBUGGING = "settings put global adb_wifi_enabled 0"
}
