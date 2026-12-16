package com.anilili.data.extensions

import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class SourceNetworkGuardTest {
    @Test fun publicIpv4Ipv6AndStandardNat64RemainUsable() {
        for (literal in listOf("8.8.8.8", "1.1.1.1", "93.184.216.34", "2001:4860:4860::8888",
            "2606:4700:4700::1111", "64:ff9b::808:808", "::ffff:8.8.8.8")) {
            assertTrue(literal, isPublicSourceAddress(InetAddress.getByName(literal)))
        }
    }

    @Test fun privateReservedMappedAndTransitionAddressesAreDenied() {
        for (literal in listOf("0.1.2.3", "10.2.3.4", "100.64.0.1", "100.127.255.254", "127.0.0.1",
            "169.254.169.254", "172.16.0.1", "172.31.255.254", "192.0.0.1", "192.0.2.1", "192.88.99.1",
            "192.168.1.1", "198.18.0.1", "198.51.100.1", "203.0.113.1", "224.0.0.1", "255.255.255.255",
            "::", "::1", "fc00::1", "fe80::1", "ff02::1", "100::1", "2001::1", "2001:db8::1",
            "2002:7f00:1::", "3fff::1", "64:ff9b::7f00:1", "64:ff9b::c0a8:101", "::ffff:192.168.1.1")) {
            assertFalse(literal, isPublicSourceAddress(InetAddress.getByName(literal)))
        }
    }

    @Test fun theActualResolverAnswersAreCheckedWithoutASecondLookup() {
        val answers = listOf(InetAddress.getByName("8.8.8.8"))
        var calls = 0
        val guard = SourceNetworkGuard(Dns { name -> assertEquals("source.example", name); calls++; answers })
        assertSame(answers, guard.lookup("source.example"))
        assertEquals(1, calls)
        for (unsafe in listOf(emptyList(), answers + InetAddress.getByName("127.0.0.1"))) {
            try { SourceNetworkGuard(Dns { unsafe }).lookup("source.example"); fail("Unsafe DNS answer") }
            catch (_: UnknownHostException) { }
        }
    }

    @Test fun urlsCannotTargetPrivateNamesLiteralAddressesCredentialsOrOtherTransports() {
        for (url in listOf("http://source.example/", "https://source.example:444/", "https://u:p@source.example/",
            "https://source.example/#fragment", "https://localhost/", "https://source.local/", "https://source.internal/",
            "https://127.0.0.1/", "https://2130706433/", "https://[::1]/", "https://[::ffff:127.0.0.1]/")) {
            try { requireSourceUrl(url.toHttpUrl()); fail(url) } catch (_: IllegalArgumentException) { }
        }
        requireSourceUrl("https://source.example/api?q=1".toHttpUrl())
        requireSourceUrl("https://xn--r8jz45g.xn--zckzah/".toHttpUrl())
        var lookedUp = false
        try { SourceNetworkGuard(Dns { lookedUp = true; emptyList() }).lookup("host.local"); fail("Private name") }
        catch (_: UnknownHostException) { }
        assertFalse(lookedUp)
    }
}
