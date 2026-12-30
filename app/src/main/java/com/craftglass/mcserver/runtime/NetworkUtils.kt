package com.craftglass.mcserver.runtime

import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket

/**
 * Network inspection helpers for LAN multiplayer IP discovery and local TCP port probing.
 */
object NetworkUtils {

    private val IGNORED_INTERFACE_PREFIXES = listOf(
        "lo", "tun", "tap", "ppp", "rmnet", "ccmni", "dummy", "ip6tnl", "sit", "v4-rmnet",
    )

    private val PREFERRED_INTERFACE_PREFIXES = listOf(
        "wlan", "ap", "swlan", "eth", "en", "rndis", "usb",
    )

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
            if (IGNORED_INTERFACE_PREFIXES.any { name.startsWith(it) }) continue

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

    fun isPrivateIpv4(ip: String): Boolean {
        return ip.startsWith("192.168.") ||
            ip.startsWith("10.") ||
            (ip.startsWith("172.") && ip.split('.').getOrNull(1)?.toIntOrNull() in 16..31)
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
        return "$host:$port"
    }
}
