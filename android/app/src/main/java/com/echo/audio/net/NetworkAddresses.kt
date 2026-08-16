package com.echo.audio.net

import com.echo.audio.core.EchoLog
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Resolves the address a browser on the same Wi-Fi network should connect to.
 *
 * This walks [NetworkInterface] rather than reading `WifiManager.connectionInfo`
 * because the latter is deprecated, requires a location permission on modern
 * Android just to return an IP, and reports nothing when the phone is sharing
 * its connection as a hotspot. Enumerating interfaces needs no permission and
 * covers Wi-Fi, hotspot and USB tethering identically.
 */
object NetworkAddresses {

    private const val TAG = "Net"

    /**
     * Interface name prefixes ranked by how likely they are to be the LAN the
     * Mac is on. Wi-Fi first, then tethering/hotspot, then USB and Ethernet.
     * Cellular (`rmnet`) is never a candidate: it is not a local network and a
     * browser cannot reach it.
     */
    private val PREFERRED_PREFIXES = listOf("wlan", "ap", "swlan", "eth", "rndis", "usb")

    /**
     * Returns the best local IPv4 address, or `null` when the phone is not on
     * any usable local network.
     *
     * IPv6 is excluded on purpose: link-local v6 addresses require a zone index
     * that cannot be typed into a browser or encoded in a QR code usefully, and
     * every home router hands out v4.
     */
    fun findLocalIPv4(): String? {
        val candidates = collectCandidates()
        if (candidates.isEmpty()) {
            EchoLog.w(TAG, "No local IPv4 address found on any interface")
            return null
        }

        val best = candidates.minByOrNull { candidate ->
            val rank = PREFERRED_PREFIXES.indexOfFirst { candidate.interfaceName.startsWith(it) }
            if (rank >= 0) rank else PREFERRED_PREFIXES.size
        }

        EchoLog.d(TAG) { "Local address candidates=$candidates chose=$best" }
        return best?.address
    }

    private fun collectCandidates(): List<Candidate> = runCatching {
        NetworkInterface.getNetworkInterfaces()
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { networkInterface ->
                networkInterface.inetAddresses.asSequence()
                    .filterIsInstance<Inet4Address>()
                    .filterNot { it.isLoopbackAddress || it.isLinkLocalAddress }
                    .map { Candidate(networkInterface.name, it.hostAddress.orEmpty()) }
            }
            .filter { it.address.isNotBlank() }
            .toList()
    }.onFailure {
        EchoLog.w(TAG, "Failed to enumerate network interfaces", it)
    }.getOrDefault(emptyList())

    private data class Candidate(val interfaceName: String, val address: String)
}
