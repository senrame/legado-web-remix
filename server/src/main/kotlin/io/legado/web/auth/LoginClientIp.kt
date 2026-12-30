package io.legado.web.auth

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.netty.util.NetUtil
import java.net.InetAddress

/** Resolves the client address for auth rate limiting from the socket and configured proxy hops. */
class LoginClientIp(configuredProxies: String) {
    private val trustedProxies = configuredProxies.split(',').map(String::trim).filter(String::isNotEmpty)
        .map { requireNotNull(normalize(it)) { "Invalid IP address in legado.auth.trustedProxies: $it" } }.toSet()

    fun resolve(call: ApplicationCall): String {
        val socketAddress = call.request.local.remoteAddress
        val peer = normalize(socketAddress) ?: return socketAddress
        if (peer !in trustedProxies) return peer

        // A trusted hop appends its immediate peer. Stop when that peer is outside the trust boundary.
        val headers = call.request.headers.getAll(HttpHeaders.XForwardedFor).orEmpty()
        for (header in headers.asReversed()) {
            for (token in header.split(',').asReversed()) {
                val address = normalize(token.trim()) ?: return peer
                if (address !in trustedProxies) return address
            }
        }
        return peer
    }

    private fun normalize(address: String): String? {
        // Accept bare IP literals only. NetUtil parses these without performing DNS lookups.
        if (address.any { it == '%' || it == '[' || it == ']' }) return null
        val bytes = NetUtil.createByteArrayFromIpAddressString(address) ?: return null
        return InetAddress.getByAddress(bytes).hostAddress
    }
}
