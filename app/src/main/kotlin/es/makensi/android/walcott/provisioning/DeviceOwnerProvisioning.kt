package es.makensi.android.walcott.provisioning

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Base64
import es.makensi.android.walcott.Distribution
import es.makensi.android.walcott.WalcottAdminReceiver
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Builds the Android "QR code enrollment" payload that provisions Walcott as **Device Owner** on
 * a factory-reset device (scanned during the setup wizard after tapping the welcome screen 6
 * times). The setup wizard downloads the APK from [Distribution.CHILD_APK_URL] and verifies its
 * signing certificate against the checksum below, so this only matches in release builds signed
 * with the committed release key (the debug cert won't match the published APK).
 */
object DeviceOwnerProvisioning {

    fun qrPayload(context: Context): String {
        val admin = ComponentName(context, WalcottAdminReceiver::class.java).flattenToString()
        return JSONObject().apply {
            put("android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME", admin)
            put("android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION", Distribution.CHILD_APK_URL)
            put("android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM", signingChecksum(context))
            put("android.app.extra.PROVISIONING_SKIP_ENCRYPTION", true)
            put("android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED", true)
            // Lets the setup wizard download the APK over mobile data (Android 11+; an unknown key
            // is ignored before that). Without it a phone with a SIM and no Wi-Fi in reach was
            // sent to a Wi-Fi picker it could not get past.
            put("android.app.extra.PROVISIONING_USE_MOBILE_DATA", true)
        }.toString()
    }

    /**
     * The certificate checksum Android's provisioning checks the APK at [Distribution.CHILD_APK_URL]
     * against: base64url, no padding, of the SHA-256 of the release certificate.
     *
     * ManagedProvisioning reads the downloaded APK with `GET_SIGNATURES` and hashes
     * `PackageInfo.signatures` (VerifyAdminPackageTask, ChecksumUtils). The release APK has one
     * signer and no rotation lineage, so that is the release key's certificate. (Under the old
     * `dev.walcott` package the APK carried a v3 lineage, for which the platform reports the OLDEST
     * certificate; 0.107 to 0.111 read the current one instead, and no factory-reset phone could
     * enroll from the QR. No test enrolls a phone from the QR; the harness makes Device Owner
     * with adb.)
     *
     * A constant rather than read from this install: the QR sends the phone to the PUBLISHED APK,
     * so the checksum has to be the published one. A parent running a build signed any other way
     * used to produce a QR no phone could use.
     *
     * It changes only with the release key, which means a factory reset for every child anyway
     * (see docs/signing.md). Pinned by ProvisioningChecksumTest, and scripts/verify-apk.sh refuses
     * an APK signed by any other certificate.
     */
    const val PUBLISHED_SIGNATURE_CHECKSUM = "kkeCby9nc1W80Zke7RlRMHF3pZWTuM3FMJ5IN304fCE"

    private fun signingChecksum(@Suppress("UNUSED_PARAMETER") context: Context): String =
        PUBLISHED_SIGNATURE_CHECKSUM

    /**
     * What `GET_SIGNATURES` reports for THIS install, hashed the way provisioning hashes it. For the
     * debug hook that proves on a device that the constant above is what the platform compares.
     */
    fun installedSignatureChecksum(context: Context): String {
        @Suppress("DEPRECATION")
        val signatures = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
        val cert = signatures?.firstOrNull()?.toByteArray() ?: ByteArray(0)
        val digest = MessageDigest.getInstance("SHA-256").digest(cert)
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }
}
