package io.legado.web.security

import io.legado.app.help.http.okHttpClient
import io.legado.web.service.SourceCheckErrors
import okhttp3.Request
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserRequestGuardTest {
    @Test
    fun requiresUsableDnsAnswersForBrowserRequestsAndPreservesJvmDnsError() {
        val url = "https://lookup.test/"
        val public = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
        val local = InetAddress.getLoopbackAddress()
        NetworkGuard.configure { "" }
        try {
            assertFalse(NetworkGuard.browserRequestAllowed(url) { throw UnknownHostException(it) })
            assertFalse(NetworkGuard.browserRequestAllowed(url) { emptyArray() })
            assertFalse(NetworkGuard.browserRequestAllowed(url) { arrayOf(public, local) })
            assertTrue(NetworkGuard.browserRequestAllowed(url) { arrayOf(public) })
            NetworkGuard.configure { "lookup.test" }
            assertTrue(NetworkGuard.browserRequestAllowed(url) { arrayOf(local) })
            assertFalse(NetworkGuard.browserRequestAllowed(url) { throw UnknownHostException(it) })
            val client = okHttpClient.newBuilder().proxy(java.net.Proxy.NO_PROXY)
                .dns { throw UnknownHostException(it) }.build()
            val error = assertFailsWith<UnknownHostException> {
                client.newCall(Request.Builder().url(url).build()).execute().close()
            }
            assertEquals("dns", SourceCheckErrors.classify(error))
        } finally {
            NetworkGuard.resetForTests()
        }
    }
    @Test
    fun appliesBrowserProtocolPolicyWithoutChangingHostAllowlist() {
        NetworkGuard.configure { "127.0.0.1" }
        try {
            assertTrue(NetworkGuard.browserRequestAllowed("http://127.0.0.1/page"))
            assertTrue(NetworkGuard.browserRequestAllowed("wss://127.0.0.1/socket"))
            assertTrue(NetworkGuard.browserRequestAllowed("about:blank"))
            assertTrue(NetworkGuard.browserRequestAllowed("data:text/plain,example"))
            assertFalse(NetworkGuard.browserRequestAllowed("http://127.0.0.2/page"))
            assertFalse(NetworkGuard.browserRequestAllowed("https:/missing-host"))
            assertFalse(NetworkGuard.browserRequestAllowed("file:///example.txt"))
            assertFalse(NetworkGuard.browserRequestAllowed("ftp://127.0.0.1/example.txt"))
        } finally {
            NetworkGuard.resetForTests()
        }
    }
}
