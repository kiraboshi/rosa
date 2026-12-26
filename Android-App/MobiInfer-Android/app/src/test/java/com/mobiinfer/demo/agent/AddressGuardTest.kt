package com.mobiinfer.demo.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class AddressGuardTest {

    private fun ip(text: String): InetAddress = InetAddress.getByName(text)

    /** Resolves from a script and fails anything else, so no test reaches a DNS server. */
    private class Scripted(private val answers: Map<String, List<InetAddress>>) : (String) -> List<InetAddress> {
        val asked = ArrayList<String>()
        override fun invoke(host: String): List<InetAddress> {
            asked += host
            return answers[host] ?: throw UnknownHostException(host)
        }
    }

    private fun guard(script: Scripted, own: List<InetAddress> = emptyList()) = AddressGuard(script) { own }

    private val allowed = listOf(
        "8.8.8.8", "1.1.1.1", "9.9.9.9", "11.0.0.1", "172.15.255.255", "172.32.0.1",
        "100.63.255.255", "100.128.0.1", "192.169.0.1", "198.17.255.255", "198.20.0.1", "203.0.114.1",
        "2606:4700:4700::1111", "2001:4860:4860::8888", "2001:200::1", "2a00:1450:4001:81b::200e",
        "64:ff9b::808:808",
    )

    private val notAllowed = listOf(
        "0.0.0.0", "0.1.2.3", "10.1.2.3", "100.64.0.1", "100.127.255.254", "127.0.0.1", "127.8.8.8",
        "169.254.169.254", "172.16.0.1", "172.31.255.254", "192.0.0.1", "192.0.2.1", "192.88.99.1",
        "192.168.1.1", "198.18.0.1", "198.19.255.254", "198.51.100.1", "203.0.113.1", "224.0.0.1",
        "239.255.255.255", "240.0.0.1", "255.255.255.255",
        "::", "::1", "::ffff:127.0.0.1", "::ffff:10.0.0.1", "64:ff9b::7f00:1", "64:ff9b::c0a8:101",
        "64:ff9b:1::1", "100::1", "2001::1", "2001:2::1", "2001:1ff::1", "2001:db8::1", "fc00::1",
        "fd12:3456:789a::1", "fe80::1", "febf::1", "ff02::1",
    )

    @Test
    fun onlyOrdinaryInternetAddressesAreAllowed() {
        allowed.forEach { assertTrue(it, PublicAddresses.isAllowed(ip(it))) }
    }

    @Test
    fun loopbackPrivateAndSpecialAddressesAreRefused() {
        notAllowed.forEach { assertFalse(it, PublicAddresses.isAllowed(ip(it))) }
        // An IPv4 address that arrives spelled as IPv6 instead of as Inet4Address.
        val mappedLoopback = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1)
        assertFalse(PublicAddresses.isAllowed(InetAddress.getByAddress(mappedLoopback)))
        val mappedPublic = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 8, 8, 8, 8)
        assertTrue(PublicAddresses.isAllowed(InetAddress.getByAddress(mappedPublic)))
    }

    @Test
    fun aNameIsRefusedWhenAnyOfItsAddressesIsNotPublic() {
        val script = Scripted(mapOf("example.com" to listOf(ip("93.184.216.34"), ip("10.0.0.5"))))

        val error = assertThrows(AddressGuard.Refused::class.java) { guard(script).checkHost("example.com") }

        assertEquals("Refused: example.com (10.0.0.5) is not a public internet address", error.message)
    }

    @Test
    fun aNameThatResolvesPublicPassesWithAllItsAddresses() {
        val addresses = listOf(ip("93.184.216.34"), ip("2606:2800:220:1:248:1893:25c8:1946"))
        val script = Scripted(mapOf("example.com" to addresses))

        assertEquals(addresses, guard(script).resolveAllowed("example.com"))
        assertEquals(listOf("example.com"), script.asked)
    }

    @Test
    fun anUnresolvableNameStaysAnUnknownHost() {
        assertThrows(UnknownHostException::class.java) { guard(Scripted(emptyMap())).checkHost("no-such-host.invalid") }
    }

    @Test
    fun literalHostsAreCheckedWithoutALookup() {
        val script = Scripted(emptyMap())
        val guard = guard(script)

        guard.checkHost("8.8.8.8")
        guard.checkHost("2606:4700:4700::1111")
        assertThrows(AddressGuard.Refused::class.java) { guard.checkHost("127.0.0.1") }
        assertThrows(AddressGuard.Refused::class.java) { guard.checkHost("::1") }
        assertThrows(AddressGuard.Refused::class.java) { guard.checkHost("192.168.1.10") }

        // Not a valid address, so it is treated as a name.
        assertThrows(UnknownHostException::class.java) { guard.checkHost("999.1.1.1") }
        assertThrows(UnknownHostException::class.java) { guard.checkHost("localhost") }
        assertEquals(listOf("999.1.1.1", "localhost"), script.asked)
    }

    @Test
    fun theDevicesOwnAddressesAreRefused() {
        val own = ip("203.0.115.9")
        assertTrue(PublicAddresses.isAllowed(own))
        val script = Scripted(mapOf("example.com" to listOf(own)))

        val error = assertThrows(AddressGuard.Refused::class.java) { guard(script, listOf(own)).checkHost("example.com") }

        assertEquals("Refused: example.com (203.0.115.9) is not a public internet address", error.message)
    }

    @Test
    fun theDnsHookReportsRefusalsTheWayOkHttpExpects() {
        val guard = guard(Scripted(mapOf("example.com" to listOf(ip("10.0.0.5")), "127.0.0.1" to listOf(ip("127.0.0.1")))))

        val error = assertThrows(UnknownHostException::class.java) { guard.dns.lookup("example.com") }
        assertEquals("Refused: example.com (10.0.0.5) is not a public internet address", error.message)
        assertThrows(UnknownHostException::class.java) { guard.dns.lookup("127.0.0.1") }
        assertThrows(UnknownHostException::class.java) { guard.dns.lookup("unrelated.example") }
    }
}
