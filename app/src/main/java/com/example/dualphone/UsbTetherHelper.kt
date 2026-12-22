package com.example.dualphone

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

data class UsbNetworkInfo(
    val detected: Boolean = false,
    val interfaceName: String = "",
    val localIp: String = "",
    val candidatePeerIps: List<String> = emptyList(),
    val statusText: String = "Waiting for USB..."
)

/**
 * Automatic USB Tethering (RNDIS / NCM / usb0) network detector & plug/unplug watcher.
 * Eliminates manual IP entry on both Phone 1 (Gameplay) and Phone 2 (Studio Host):
 * - Scans active NetworkInterface entries for `rndis*`, `usb*`, `ncm*`, and tethered `eth*`.
 * - Resolves the opposite phone's IP via ConnectivityManager routes, `/proc/net/arp`, and subnet gateway fallback.
 */
object UsbTetherHelper {

    fun isUsbInterfaceName(rawName: String): Boolean {
        val n = rawName.trim().lowercase()
        return n.startsWith("rndis") ||
            n.startsWith("usb") ||
            n.startsWith("ncm") ||
            n.startsWith("eth")
    }

    /**
     * Derives likely peer host IPs on the same /24 USB subnet without needing manual typing.
     */
    fun deriveCandidatePeerIps(
        localIp: String,
        arpPeerIps: List<String> = emptyList(),
        routeGateways: List<String> = emptyList()
    ): List<String> {
        val results = linkedSetOf<String>()
        arpPeerIps.filter { it.isNotBlank() && it != localIp && DualPhoneProtocol.isValidIpv4OrHost(it) }
            .forEach { results.add(it) }
        routeGateways.filter {
            it.isNotBlank() && it != localIp && it != "0.0.0.0" && DualPhoneProtocol.isValidIpv4OrHost(it)
        }.forEach { results.add(it) }

        val parts = localIp.trim().split(".")
        if (parts.size == 4) {
            val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
            val lastOctet = parts[3].toIntOrNull()
            // Android USB tethering commonly uses .129 (host) <-> .x (client) or .1 <-> .x
            if (lastOctet != 129) results.add("$prefix.129")
            if (lastOctet != 1) results.add("$prefix.1")
            if (lastOctet != 2) results.add("$prefix.2")
        }
        return results.toList()
    }

    fun scanUsbNetwork(context: Context? = null): UsbNetworkInfo {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
                ?: return UsbNetworkInfo(statusText = "Waiting for USB...")

            var foundName = ""
            var foundIp = ""
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                if (!isUsbInterfaceName(ni.name)) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        foundName = ni.name
                        foundIp = host
                        break
                    }
                }
                if (foundIp.isNotBlank()) break
            }

            if (foundIp.isBlank()) {
                return UsbNetworkInfo(
                    detected = false,
                    statusText = "Waiting for USB..."
                )
            }

            val gateways = mutableListOf<String>()
            if (context != null) {
                runCatching {
                    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    val nets = cm?.allNetworks.orEmpty()
                    for (net in nets) {
                        val lp = cm?.getLinkProperties(net) ?: continue
                        val iface = lp.interfaceName.orEmpty()
                        if (isUsbInterfaceName(iface) || iface == foundName) {
                            lp.routes.forEach { r ->
                                val gw = r.gateway
                                if (gw is Inet4Address && !gw.isAnyLocalAddress && !gw.isLoopbackAddress) {
                                    gw.hostAddress?.let { gateways.add(it) }
                                }
                            }
                        }
                    }
                }
            }

            val arpPeers = readArpPeersForInterface(foundName, foundIp)
            val candidates = deriveCandidatePeerIps(
                localIp = foundIp,
                arpPeerIps = arpPeers,
                routeGateways = gateways
            )
            UsbNetworkInfo(
                detected = true,
                interfaceName = foundName,
                localIp = foundIp,
                candidatePeerIps = candidates,
                statusText = "USB ready ($foundName • $foundIp)"
            )
        }.getOrDefault(UsbNetworkInfo(statusText = "Waiting for USB..."))
    }

    private fun readArpPeersForInterface(targetInterface: String, localIp: String): List<String> {
        return runCatching {
            val arpFile = File("/proc/net/arp")
            if (!arpFile.exists() || !arpFile.canRead()) return emptyList()
            val prefix = localIp.substringBeforeLast(".", "")
            arpFile.readLines()
                .drop(1)
                .mapNotNull { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size < 6) return@mapNotNull null
                    val ip = cols[0]
                    val flags = cols[2]
                    val mac = cols[3]
                    val dev = cols[5]
                    val sameNet = dev.equals(targetInterface, ignoreCase = true) ||
                        (prefix.isNotEmpty() && ip.startsWith("$prefix."))
                    if (sameNet &&
                        ip != localIp &&
                        flags != "0x0" &&
                        mac != "00:00:00:00:00:00"
                    ) {
                        ip
                    } else {
                        null
                    }
                }
        }.getOrDefault(emptyList())
    }

    /**
     * Lightweight ConnectivityManager callback helper notifying when USB/Ethernet links appear or vanish.
     */
    class Watcher(
        private val context: Context,
        private val onUsbStateChanged: (UsbNetworkInfo) -> Unit
    ) {
        private val _usbState = MutableStateFlow(scanUsbNetwork(context))
        val usbState: StateFlow<UsbNetworkInfo> = _usbState.asStateFlow()

        private val cm: ConnectivityManager? =
            runCatching { context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager }.getOrNull()
        private var callback: ConnectivityManager.NetworkCallback? = null

        fun start() {
            refresh()
            val manager = cm ?: return
            if (callback != null) return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    refresh()
                }

                override fun onLost(network: Network) {
                    refresh()
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    refresh()
                }
            }
            val reqBuilder = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                reqBuilder.addTransportType(NetworkCapabilities.TRANSPORT_USB)
            }
            val req = reqBuilder.build()
            runCatching {
                manager.registerNetworkCallback(req, cb)
                callback = cb
            }.onFailure {
                // Fallback for devices rejecting TRANSPORT_USB on older API levels
                runCatching {
                    val generic = NetworkRequest.Builder()
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build()
                    manager.registerNetworkCallback(generic, cb)
                    callback = cb
                }
            }
        }

        fun refresh(): UsbNetworkInfo {
            val info = scanUsbNetwork(context)
            _usbState.update { info }
            onUsbStateChanged(info)
            return info
        }

        fun stop() {
            val cb = callback ?: return
            callback = null
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
    }
}
