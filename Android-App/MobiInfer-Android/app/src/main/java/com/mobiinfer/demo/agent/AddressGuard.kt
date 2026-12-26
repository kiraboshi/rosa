package com.mobiinfer.demo.agent

import okhttp3.Dns
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.UnknownHostException

/**
 * Decides which network addresses a URL may point at.
 *
 * Tools that fetch what a web page or the model says are open to request
 * forgery: a page could get the agent to call `http://127.0.0.1:port/` or a
 * name that resolves there, reaching services that listen on this phone. Only
 * ordinary public addresses pass; everything else is refused.
 */
internal class AddressGuard(
    /** Resolves a host name; tests inject fixed answers. */
    private val resolve: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() },
    /** Addresses of this device's own network interfaces. */
    private val ownAddresses: () -> List<InetAddress> = { interfaceAddresses() },
) {
    class Refused(message: String) : IllegalArgumentException(message)

    /**
     * OkHttp hook: a connection uses exactly these checked addresses, so a
     * name cannot answer differently at connect time. A refusal is raised as
     * [UnknownHostException], the only failure OkHttp expects from a lookup;
     * anything else thrown here would kill its thread and with it the app.
     */
    val dns: Dns = Dns { host ->
        try {
            resolveAllowed(host)
        } catch (e: RuntimeException) {
            throw UnknownHostException(e.message ?: "Looking up $host was refused").initCause(e)
        }
    }

    /**
     * Resolves [host] and returns its addresses, or throws [Refused] when any
     * of them is not public. A name with both public and private addresses is
     * refused as a whole.
     */
    fun resolveAllowed(host: String): List<InetAddress> {
        val addresses = resolve(host)
        if (addresses.isEmpty()) throw UnknownHostException(host)
        checkAll(host, addresses)
        return addresses
    }

    /** Checks a host as OkHttp canonicalises it (`HttpUrl.host`), literal or not. */
    fun checkHost(host: String) {
        if (looksLiteral(host)) {
            val literal = try {
                InetAddress.getByName(host)
            } catch (_: UnknownHostException) {
                throw Refused("'$host' is not a valid address")
            }
            checkAll(host, listOf(literal))
        } else {
            resolveAllowed(host)
        }
    }

    private fun checkAll(host: String, addresses: List<InetAddress>) {
        val own = ownAddresses()
        val refused = addresses.firstOrNull { address ->
            !PublicAddresses.isAllowed(address) || own.any { it.address.contentEquals(address.address) }
        }
        if (refused != null) {
            val shown = if (host == refused.hostAddress) host else "$host (${refused.hostAddress})"
            throw Refused("Refused: $shown is not a public internet address")
        }
    }

    /** True for forms `InetAddress.getByName` parses without a network lookup. */
    private fun looksLiteral(host: String): Boolean {
        if (':' in host) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part ->
            (part.length == 1 || part.isNotEmpty() && !part.startsWith('0')) &&
                part.length <= 3 && part.all { it.isDigit() } && part.toInt() <= 255
        }
    }

    companion object {
        private fun interfaceAddresses(): List<InetAddress> = try {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .flatMap { it.inetAddresses.asSequence() }
                .toList()
        } catch (_: Exception) {
            // Without the list the special ranges above still apply.
            emptyList()
        }
    }
}

/**
 * The non-public ranges from IANA's IPv4 and IPv6 special-purpose address
 * registries. Anything outside them is ordinary internet space.
 */
internal object PublicAddresses {
    private class Range(val network: ByteArray, val prefixBits: Int) {
        fun contains(address: ByteArray): Boolean {
            if (address.size != network.size) return false
            val wholeBytes = prefixBits / 8
            for (i in 0 until wholeBytes) if (address[i] != network[i]) return false
            val rest = prefixBits % 8
            if (rest == 0) return true
            val mask = (0xFF shl (8 - rest)) and 0xFF
            return (address[wholeBytes].toInt() and mask) == (network[wholeBytes].toInt() and mask)
        }
    }

    private fun ranges(vararg spec: Pair<String, Int>): List<Range> =
        spec.map { (network, bits) -> Range(InetAddress.getByName(network).address, bits) }

    private val v4 = ranges(
        "0.0.0.0" to 8, // "This network"
        "10.0.0.0" to 8, // Private
        "100.64.0.0" to 10, // Shared address space (carrier NAT)
        "127.0.0.0" to 8, // Loopback
        "169.254.0.0" to 16, // Link-local
        "172.16.0.0" to 12, // Private
        "192.0.0.0" to 24, // IETF protocol assignments
        "192.0.2.0" to 24, // Documentation
        "192.88.99.0" to 24, // 6to4 relay anycast
        "192.168.0.0" to 16, // Private
        "198.18.0.0" to 15, // Benchmarking
        "198.51.100.0" to 24, // Documentation
        "203.0.113.0" to 24, // Documentation
        "224.0.0.0" to 4, // Multicast
        "240.0.0.0" to 4, // Reserved, including broadcast
    )

    private val v6 = ranges(
        "::" to 96, // Unspecified and the deprecated IPv4-compatible form
        "::1" to 128, // Loopback
        "64:ff9b:1::" to 48, // Local-use NAT64
        "100::" to 64, // Discard only
        "2001::" to 23, // IETF protocol assignments (Teredo, benchmarking, ORCHID)
        "2001:db8::" to 32, // Documentation
        "fc00::" to 7, // Unique local
        "fe80::" to 10, // Link-local
        "ff00::" to 8, // Multicast
    )

    // The well-known NAT64 prefix and the IPv4-mapped form each carry an IPv4
    // address in their last 4 bytes.
    private val nat64 = Range(InetAddress.getByName("64:ff9b::").address, 96)
    private val mapped = Range(
        byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte()),
        96,
    )

    fun isAllowed(address: InetAddress): Boolean {
        val bytes = address.address
        if (address is Inet4Address) return v4.none { it.contains(bytes) }
        if (v6.any { it.contains(bytes) }) return false
        if (nat64.contains(bytes) || mapped.contains(bytes)) {
            val embedded = bytes.copyOfRange(12, 16)
            if (v4.any { it.contains(embedded) }) return false
        }
        return true
    }
}
