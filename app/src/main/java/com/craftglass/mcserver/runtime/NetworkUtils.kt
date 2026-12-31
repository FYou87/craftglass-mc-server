package com.craftglass.mcserver.runtime

import com.craftglass.mcserver.modpack.ResilientDns
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket

/**
 * Network inspection helpers for LAN IPv4 discovery, global public IPv6 discovery,
 * hostname-to-IPv4 pre-resolution, and local TCP port probing.
 */
object NetworkUtils {

    private val IGNORED_LAN_IPV4_PREFIXES = listOf(
        "lo", "tun", "tap", "ppp", "rmnet", "ccmni", "dummy", "ip6tnl", "sit", "v4-rmnet",
    )

    private val IGNORED_IPV6_PREFIXES = listOf(
        "lo", "tun", "tap", "dummy", "ip6tnl", "sit",
    )

    private val PREFERRED_INTERFACE_PREFIXES = listOf(
        "wlan", "ap", "swlan", "eth", "en", "rndis", "usb",
    )

    private val CELLULAR_INTERFACE_PREFIXES = listOf(
        "rmnet", "ccmni", "pdp", "wwan",
    )

    private val IPV4_LITERAL_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    private val resilientDns by lazy { ResilientDns() }

    /**
     * Returns the best active non-loopback LAN IPv4 address (Wi-Fi / hotspot / Ethernet),
     * or `null` when the device is offline.
     */
    fun getActiveLanIpv4Address(): String? = getAllLanIpv4Addresses().firstOrNull()

    /**
     * Returns all active non-loopback LAN IPv4 addresses sorted by LAN priority
     * (Wi-Fi / hotspot / Ethernet + RFC1918 private ranges first).
     */
    fun getAllLanIpv4Addresses(): List<String> {
        val candidates = mutableListOf<Pair<Int, String>>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return emptyList()

        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            val isUp = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!isUp) continue

            val name = iface.name.orEmpty().lowercase()
            if (IGNORED_LAN_IPV4_PREFIXES.any { name.startsWith(it) }) continue

            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) {
                    continue
                }
                val ip = addr.hostAddress ?: continue
                var score = 0
                if (PREFERRED_INTERFACE_PREFIXES.any { name.startsWith(it) }) score += 100
                if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")) {
                    score += 50
                }
                if (isPrivateIpv4(ip)) score += 30
                if (addr.isSiteLocalAddress) score += 10
                candidates.add(score to ip)
            }
        }

        return candidates
            .sortedByDescending { it.first }
            .map { it.second }
            .distinct()
    }

    /**
     * Returns the best active global unicast public IPv6 address (preferring Wi-Fi/Ethernet,
     * then cellular data), or `null` if no global IPv6 address is assigned.
     */
    fun getActivePublicIpv6Address(): String? = getAllPublicIpv6Addresses().firstOrNull()

    /**
     * Returns all active global unicast IPv6 addresses across UP non-loopback interfaces,
     * excluding link-local (`fe80::`), ULA (`fc00::/7`), loopback (`::1`), multicast, and
     * IPv4-mapped addresses, with `%iface` scope suffixes stripped.
     */
    fun getAllPublicIpv6Addresses(): List<String> {
        val candidates = mutableListOf<Pair<Int, String>>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return emptyList()

        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            val isUp = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!isUp) continue

            val name = iface.name.orEmpty().lowercase()
            if (IGNORED_IPV6_PREFIXES.any { name.startsWith(it) }) continue

            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr !is Inet6Address) continue
                if (!isGlobalUnicastIpv6(addr)) continue
                val cleanIp = stripIpv6Scope(addr.hostAddress ?: continue)
                if (cleanIp.isBlank()) continue

                var score = 10
                if (PREFERRED_INTERFACE_PREFIXES.any { name.startsWith(it) }) score += 100
                if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en")) {
                    score += 40
                } else if (CELLULAR_INTERFACE_PREFIXES.any { name.startsWith(it) }) {
                    score += 50
                }
                candidates.add(score to cleanIp)
            }
        }

        return candidates
            .sortedByDescending { it.first }
            .map { it.second }
            .distinct()
    }

    /**
     * Pure classifier returning `true` iff [address] is a globally routable unicast IPv6 address
     * (excluding loopback, link-local `fe80::`, site-local, multicast, ULA `fc00::/7`,
     * IPv4-mapped `::ffff:0:0/96`, and documentation `2001:db8::/32`).
     */
    fun isGlobalUnicastIpv6(address: Inet6Address): Boolean {
        if (address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress ||
            address.isAnyLocalAddress
        ) {
            return false
        }
        val bytes = address.address
        if (bytes.size != 16) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF

        // Exclude ULA fc00::/7 (fc00::..fdff::)
        if ((b0 and 0xFE) == 0xFC) return false
        // Exclude link-local fe80::/10 explicitly
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false
        // Exclude multicast ff00::/8
        if (b0 == 0xFF) return false
        // Exclude IPv4-mapped (::ffff:a.b.c.d) & IPv4-compatible (::a.b.c.d)
        val first10Zero = (0..9).all { bytes[it].toInt() == 0 }
        if (first10Zero) return false
        // Exclude RFC 3849 documentation prefix 2001:db8::/32
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return false
        // Must fall within IANA Global Unicast range 2000::/3 (first 3 bits == 001)
        return (b0 and 0xE0) == 0x20
    }

    /**
     * Convenience string overload for classifying IPv6 literals (with optional `%iface` suffix).
     */
    fun isGlobalUnicastIpv6(rawIp: String): Boolean {
        val cleaned = stripIpv6Scope(rawIp.trim().removePrefix("[").removeSuffix("]"))
        if (!cleaned.contains(':')) return false
        val parsed = runCatching { InetAddress.getByName(cleaned) }.getOrNull()
        return parsed is Inet6Address && isGlobalUnicastIpv6(parsed)
    }

    fun stripIpv6Scope(hostAddress: String): String = hostAddress.substringBefore('%').trim()

    fun isPrivateIpv4(ip: String): Boolean {
        return ip.startsWith("192.168.") ||
            ip.startsWith("10.") ||
            (ip.startsWith("172.") && ip.split('.').getOrNull(1)?.toIntOrNull() in 16..31)
    }

    fun isIpv4Literal(host: String): Boolean = IPV4_LITERAL_REGEX.matches(host.trim())

    /**
     * Pre-resolves a hostname to an IPv4 address using system DNS with automatic China DoH
     * fallback ([ResilientDns]), so static Go tunnel binaries running on Android without
     * `/etc/resolv.conf` never fail with `lookup ... on [::1]:53: connection refused`.
     */
    fun resolveHostnameToIpv4(host: String): String? {
        val trimmed = host.trim().removePrefix("[").removeSuffix("]")
        if (trimmed.isEmpty()) return null
        if (isIpv4Literal(trimmed)) return trimmed
        if (trimmed.contains(':')) return null // IPv6 literal — do not rewrite to IPv4

        val systemHit = runCatching {
            InetAddress.getAllByName(trimmed)
                .firstOrNull { it is Inet4Address }
                ?.hostAddress
        }.getOrNull()
        if (!systemHit.isNullOrBlank()) return systemHit

        return runCatching {
            resilientDns.lookup(trimmed)
                .firstOrNull { it is Inet4Address }
                ?.hostAddress
        }.getOrNull()
    }

    /**
     * Formats [host] and [port] into a Minecraft-ready server address, automatically wrapping
     * IPv6 literals in brackets (`"[240e:...]:25565"`) while leaving IPv4/hostnames plain.
     */
    fun formatHostPort(host: String, port: Int): String {
        val clean = stripIpv6Scope(host.trim().removePrefix("[").removeSuffix("]"))
        if (clean.isEmpty()) return "127.0.0.1:$port"
        return if (clean.contains(':')) "[$clean]:$port" else "$clean:$port"
    }

    /**
     * Checks whether the local TCP [port] is currently available for binding.
     */
    fun isPortAvailable(port: Int): Boolean {
        if (port !in 1..65535) return false
        return try {
            ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress("0.0.0.0", port))
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Finds the first available local TCP port starting at [preferredPort].
     */
    fun findAvailablePort(preferredPort: Int = 25565, maxOffset: Int = 50): Int {
        val base = preferredPort.coerceIn(1024, 65535)
        for (offset in 0..maxOffset) {
            val candidate = base + offset
            if (candidate > 65535) break
            if (isPortAvailable(candidate)) return candidate
        }
        return base
    }

    fun formatLanEndpoint(lanAddress: String?, port: Int): String {
        val host = lanAddress?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
        return formatHostPort(host, port)
    }
}
