package com.anilili.data.extensions

import com.anilili.data.remote.AutoDns
import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.HttpUrl

/** Public source requests must use this DNS guard on the actual direct connection. */
internal class SourceNetworkGuard(private val delegate: Dns) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        try { requireSourceHost(hostname) } catch (_: IllegalArgumentException) {
            throw UnknownHostException("Source requires a public hostname")
        }
        return delegate.lookup(hostname).also { addresses ->
            if (addresses.isEmpty() || addresses.any { !isPublicSourceAddress(it) })
                throw UnknownHostException("Source target is not public")
        }
    }
}

internal fun requireSourceUrl(url: HttpUrl) {
    require(url.scheme == "https" && url.port == 443 && url.username.isEmpty() && url.password.isEmpty()
        && url.fragment == null && url.toString().length <= 8192) { "Unsupported source URL" }
    requireSourceHost(url.host)
}

private fun requireSourceHost(host: String) {
    require(!AutoDns.isPrivateName(host) && Regex("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+(?:[a-z]{2,63}|xn--[a-z0-9-]{1,59})").matches(host)) {
        "Source requires a public hostname"
    }
}

internal fun isPublicSourceAddress(address: InetAddress): Boolean {
    val bytes = address.address.map { it.toInt() and 255 }
    if (bytes.size == 4) {
        val (a, b, c) = bytes
        return !(a == 0 || a == 10 || a == 127 || a >= 224 || (a == 100 && b in 64..127)
            || (a == 169 && b == 254) || (a == 172 && b in 16..31)
            || (a == 192 && (b == 0 && c in setOf(0, 2) || b == 88 && c == 99 || b == 168))
            || (a == 198 && (b in 18..19 || b == 51 && c == 100)) || (a == 203 && b == 0 && c == 113))
    }
    if (bytes.size != 16) return false
    // The standard NAT64 prefix is public only when its embedded IPv4 target is public.
    if (bytes.take(12) == listOf(0, 100, 255, 155, 0, 0, 0, 0, 0, 0, 0, 0))
        return isPublicSourceAddress(InetAddress.getByAddress(address.address.copyOfRange(12, 16)))
    if ((bytes[0] and 0xe0) != 0x20) return false
    return !(bytes[0] == 0x20 && (bytes[1] == 2 || bytes[1] == 1 &&
        (bytes[2] < 2 || bytes[2] == 0x0d && bytes[3] == 0xb8))
        || bytes[0] == 0x3f && bytes[1] == 0xff && (bytes[2] and 0xf0) == 0)
}
