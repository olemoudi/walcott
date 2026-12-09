package es.makensi.android.walcott.rules

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The names a browser resolves around the filter by are refused, with or without any list. */
class EncryptedDnsTest {

    private fun blocked(host: String, allowed: Set<String> = emptySet()) = DomainFilter.isBlocked(
        host, "org.mozilla.firefox", DomainMatcher.EMPTY, DomainMatcher.EMPTY, emptyList(),
        allowedDomains = DomainMatcher.of(allowed),
    )

    @Test
    fun `firefox's canary never resolves while the filter is up`() {
        assertTrue(blocked("use-application-dns.net"))
    }

    @Test
    fun `the well-known encrypted DNS doors are refused without the bypass list`() {
        listOf(
            "dns.google", "chrome.cloudflare-dns.com", "mozilla.cloudflare-dns.com", "dns.quad9.net",
            "abc123.dns.nextdns.io", "doh.opendns.com", "one.one.one.one",
        ).forEach { assertTrue(blocked(it), it) }
    }

    @Test
    fun `allowing one back from the lists does not open it`() {
        assertTrue(blocked("dns.google", allowed = setOf("dns.google")))
    }

    @Test
    fun `what the phone and its apps need still resolves`() {
        listOf(
            "google.com", "www.google.com", "connectivitycheck.gstatic.com", "android.clients.google.com",
            "time.android.com", "cloudflare.com", "www.cloudflare.com", "ntfy.sh", "github.com",
            "quad9.net", "nextdns.io",
        ).forEach { assertFalse(blocked(it), it) }
    }
}
