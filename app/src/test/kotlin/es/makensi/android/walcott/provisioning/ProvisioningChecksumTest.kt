package es.makensi.android.walcott.provisioning

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The enrollment QR's certificate checksum.
 *
 * It broke once without anything noticing (see DeviceOwnerProvisioning.PUBLISHED_SIGNATURE_CHECKSUM).
 * This pins the value to the release certificate — the SHA-256 that
 * `keytool -list -v -keystore <release keystore>` prints, and the one registered with Google's
 * developer verification — and the encoding provisioning expects: base64url, no padding.
 */
class ProvisioningChecksumTest {

    private val releaseCertificateSha256 =
        "9247826f2f677355bcd1991eed1951307177a59593b8cdc5309e48377d387c21"

    @Test
    fun `the QR names the release certificate`() {
        val decoded = java.util.Base64.getUrlDecoder().decode(DeviceOwnerProvisioning.PUBLISHED_SIGNATURE_CHECKSUM)
        assertEquals(releaseCertificateSha256, decoded.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun `in the encoding provisioning reads`() {
        val value = DeviceOwnerProvisioning.PUBLISHED_SIGNATURE_CHECKSUM
        assertEquals(false, value.contains('='), "no padding")
        assertEquals(false, value.contains('+') || value.contains('/'), "url-safe alphabet")
        assertEquals(43, value.length, "a SHA-256 digest is 43 base64url characters")
    }
}
