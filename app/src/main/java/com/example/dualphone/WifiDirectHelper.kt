package com.example.dualphone

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.NetworkInterface

data class WifiDirectState(
    val supported: Boolean = false,
    val groupActive: Boolean = false,
    val groupOwnerAddress: String = "",
    val networkName: String = "",
    val passphrase: String = "",
    val mode: String = DualPhoneProtocol.MODE_WIFI_DIRECT,
    val isHotspotFallback: Boolean = false,
    val isClientConnecting: Boolean = false,
    val isClientConnected: Boolean = false,
    val statusText: String = "Wi-Fi Direct idle",
    val needsPermission: Boolean = false
)

/**
 * Zero-router offline peer-to-peer helper for One-Tap QR Code mirroring:
 * - Phone 2 (Host): creates a Wi-Fi Direct group via [WifiP2pManager.createGroup] (192.168.49.1),
 *   automatically falling back to [WifiManager.startLocalOnlyHotspot] if P2P is unavailable/busy.
 *   Exposes SSID, password, and host IP for encoding into a single QR code.
 * - Phone 1 (Client): connects directly to Phone 2's SSID/password via [WifiNetworkSpecifier]
 *   (Android 10+) or [WifiP2pManager.connect] fallback, delivering the bound [Network] so mirror
 *   sockets travel exclusively over the direct high-speed Wi-Fi link while Phone 2 keeps its own
 *   4G/5G mobile data active for YouTube Live.
 */
class WifiDirectHelper(private val appContext: Context) {

    private val p2pManager: WifiP2pManager? =
        runCatching { appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager }.getOrNull()
    private val wifiManager: WifiManager? =
        runCatching { appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager }.getOrNull()
    private val connectivityManager: ConnectivityManager? =
        runCatching { appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager }.getOrNull()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var channel: WifiP2pManager.Channel? = null
    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var peerNetworkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile var boundPeerNetwork: Network? = null
        private set

    private val _state = MutableStateFlow(
        WifiDirectState(
            supported = p2pManager != null || wifiManager != null,
            statusText = if (p2pManager != null) "Wi-Fi Direct ready (no router needed)" else "Local Hotspot fallback ready",
            needsPermission = !hasWifiDirectPermission(appContext)
        )
    )
    val state: StateFlow<WifiDirectState> = _state.asStateFlow()

    private fun ensureChannel(): WifiP2pManager.Channel? {
        val mgr = p2pManager ?: return null
        if (channel == null) {
            channel = runCatching { mgr.initialize(appContext, Looper.getMainLooper(), null) }.getOrNull()
        }
        return channel
    }

    /**
     * Phone 2: starts Wi-Fi Direct group (preferred) and automatically falls back to
     * LocalOnlyHotspot if Wi-Fi Direct fails or is unsupported on the ROM.
     */
    @SuppressLint("MissingPermission")
    fun startDirectGroup(
        onGroupReady: (ip: String, ssid: String, password: String, mode: String) -> Unit = { _, _, _, _ -> }
    ) {
        if (!hasWifiDirectPermission(appContext)) {
            val neededLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                "Nearby Wi-Fi Devices"
            } else {
                "Location"
            }
            _state.update {
                it.copy(
                    needsPermission = true,
                    statusText = "Grant $neededLabel permission to start offline QR Mirror."
                )
            }
            return
        }
        val mgr = p2pManager
        val ch = ensureChannel()
        if (mgr == null || ch == null) {
            startLocalOnlyHotspotFallback(onGroupReady)
            return
        }

        _state.update { it.copy(needsPermission = false, statusText = "Starting Wi-Fi Direct (No Router)…") }
        runCatching {
            mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    queryGroupAndConnectionInfo(mgr, ch, onGroupReady, allowHotspotFallback = true)
                }

                override fun onFailure(reason: Int) {
                    queryGroupAndConnectionInfo(
                        mgr,
                        ch,
                        onGroupReady,
                        fallbackReason = reason,
                        allowHotspotFallback = true
                    )
                }
            })
        }.onFailure {
            startLocalOnlyHotspotFallback(onGroupReady)
        }
    }

    @SuppressLint("MissingPermission")
    private fun queryGroupAndConnectionInfo(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        onGroupReady: (ip: String, ssid: String, password: String, mode: String) -> Unit,
        fallbackReason: Int? = null,
        allowHotspotFallback: Boolean = true
    ) {
        var resolvedIp = "192.168.49.1"
        var delivered = false

        fun tryDeliver(ip: String, ssid: String, pwd: String) {
            if (delivered) return
            if (ip.isBlank()) return
            delivered = true
            _state.update {
                it.copy(
                    groupActive = true,
                    groupOwnerAddress = ip,
                    networkName = ssid,
                    passphrase = pwd,
                    mode = DualPhoneProtocol.MODE_WIFI_DIRECT,
                    isHotspotFallback = false,
                    statusText = if (ssid.isNotBlank()) "Wi-Fi Direct ready: $ssid ($ip)" else "Wi-Fi Direct ready ($ip)"
                )
            }
            onGroupReady(ip, ssid, pwd, DualPhoneProtocol.MODE_WIFI_DIRECT)
        }

        runCatching {
            mgr.requestConnectionInfo(ch) { info ->
                val ownerIp = info?.groupOwnerAddress?.hostAddress.orEmpty()
                if (ownerIp.isNotBlank()) {
                    resolvedIp = ownerIp
                }
                mgr.requestGroupInfo(ch) { group ->
                    if (group != null) {
                        val ssid = group.networkName.orEmpty()
                        val pwd = group.passphrase.orEmpty()
                        tryDeliver(resolvedIp, ssid, pwd)
                    } else if (fallbackReason == null) {
                        // Some OEM ROMs populate group info slightly after createGroup.onSuccess()
                        mainHandler.postDelayed({
                            runCatching {
                                mgr.requestConnectionInfo(ch) { retryInfo ->
                                    val retryOwnerIp = retryInfo?.groupOwnerAddress?.hostAddress.orEmpty()
                                    if (retryOwnerIp.isNotBlank()) {
                                        resolvedIp = retryOwnerIp
                                    }
                                    mgr.requestGroupInfo(ch) { retryGroup ->
                                        val rSsid = retryGroup?.networkName.orEmpty()
                                        val rPwd = retryGroup?.passphrase.orEmpty()
                                        tryDeliver(resolvedIp, rSsid, rPwd)
                                    }
                                }
                            }.onFailure {
                                tryDeliver(resolvedIp, "", "")
                            }
                        }, 400L)
                    } else if (allowHotspotFallback) {
                        // P2P group failed -> fall back cleanly to LocalOnlyHotspot!
                        startLocalOnlyHotspotFallback(onGroupReady)
                    } else {
                        val msg = when (fallbackReason) {
                            WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct unsupported on this device."
                            WifiP2pManager.BUSY -> "Wi-Fi Direct busy — ensure Wi-Fi is ON and retry."
                            else -> "Turn Wi-Fi ON to start QR Mirror (code $fallbackReason)."
                        }
                        _state.update { it.copy(groupActive = false, statusText = msg) }
                    }
                }
            }
        }.onFailure {
            if (allowHotspotFallback) startLocalOnlyHotspotFallback(onGroupReady)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocalOnlyHotspotFallback(
        onGroupReady: (ip: String, ssid: String, password: String, mode: String) -> Unit
    ) {
        val wm = wifiManager
        if (wm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            _state.update {
                it.copy(
                    groupActive = false,
                    statusText = "Turn Wi-Fi ON to start offline QR Mirror."
                )
            }
            return
        }
        stopLocalHotspotOnly()
        _state.update { it.copy(statusText = "Starting Local Wi-Fi Hotspot fallback…") }
        runCatching {
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation?) {
                    hotspotReservation = reservation
                    val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        reservation?.softApConfiguration?.ssid.orEmpty()
                    } else {
                        @Suppress("DEPRECATION")
                        reservation?.wifiConfiguration?.SSID.orEmpty().trim('"')
                    }
                    val pwd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        reservation?.softApConfiguration?.passphrase.orEmpty()
                    } else {
                        @Suppress("DEPRECATION")
                        reservation?.wifiConfiguration?.preSharedKey.orEmpty().trim('"')
                    }
                    fun deliverHotspotReady(attempt: Int) {
                        val discovered = discoverHotspotIp()
                        if (discovered.isNotBlank() || attempt >= 3) {
                            val ip = discovered.ifBlank { "192.168.43.1" }
                            _state.update {
                                it.copy(
                                    groupActive = true,
                                    groupOwnerAddress = ip,
                                    networkName = ssid,
                                    passphrase = pwd,
                                    mode = DualPhoneProtocol.MODE_HOTSPOT,
                                    isHotspotFallback = true,
                                    statusText = if (ssid.isNotBlank()) "Hotspot ready: $ssid ($ip)" else "Local Hotspot ready ($ip)"
                                )
                            }
                            onGroupReady(ip, ssid, pwd, DualPhoneProtocol.MODE_HOTSPOT)
                        } else {
                            mainHandler.postDelayed({ deliverHotspotReady(attempt + 1) }, 250L)
                        }
                    }
                    deliverHotspotReady(0)
                }

                override fun onFailed(reason: Int) {
                    _state.update {
                        it.copy(
                            groupActive = false,
                            statusText = "Turn Wi-Fi ON (Hotspot fallback code $reason)."
                        )
                    }
                }

                override fun onStopped() {
                    hotspotReservation = null
                    _state.update { it.copy(groupActive = false, isHotspotFallback = false, statusText = "Hotspot stopped") }
                }
            }, mainHandler)
        }.onFailure { err ->
            _state.update { it.copy(groupActive = false, statusText = err.localizedMessage ?: "Hotspot unavailable.") }
        }
    }

    /**
     * Phone 1: auto-connects to Phone 2's offline Wi-Fi Direct / LocalOnlyHotspot network
     * using [WifiNetworkSpecifier] (Android 10+) so no manual Wi-Fi switching is needed.
     */
    @SuppressLint("MissingPermission")
    fun connectToPeerWifiNetwork(
        ssid: String,
        password: String,
        onConnected: (Network?) -> Unit,
        onFailed: (String) -> Unit
    ) {
        if (ssid.isBlank()) {
            onConnected(null)
            return
        }
        val cm = connectivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && cm != null && password.isNotBlank()) {
            disconnectPeerWifiNetwork()
            _state.update {
                it.copy(
                    isClientConnecting = true,
                    isClientConnected = false,
                    networkName = ssid,
                    statusText = "Joining $ssid…"
                )
            }
            val specifier = WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setWpa2Passphrase(password)
                .build()
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()

            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    boundPeerNetwork = network
                    _state.update {
                        it.copy(
                            isClientConnecting = false,
                            isClientConnected = true,
                            statusText = "Connected to $ssid"
                        )
                    }
                    onConnected(network)
                }

                override fun onUnavailable() {
                    boundPeerNetwork = null
                    _state.update {
                        it.copy(
                            isClientConnecting = false,
                            isClientConnected = false,
                            statusText = "Could not join $ssid — keep Phone 2 QR Mirror active."
                        )
                    }
                    onFailed("Could not join $ssid — retrying over current Wi-Fi link.")
                }

                override fun onLost(network: Network) {
                    if (boundPeerNetwork == network) {
                        boundPeerNetwork = null
                        DualPhoneEngine.shared.clearPeerWifiNetwork()
                        _state.update {
                            it.copy(
                                isClientConnected = false,
                                statusText = "Direct Wi-Fi link lost"
                            )
                        }
                    }
                }
            }
            peerNetworkCallback = cb
            runCatching {
                cm.requestNetwork(req, cb, 18_000)
            }.onFailure { err ->
                peerNetworkCallback = null
                _state.update { it.copy(isClientConnecting = false, statusText = err.localizedMessage ?: "Wi-Fi join failed") }
                onFailed(err.localizedMessage ?: "Wi-Fi join failed")
            }
            return
        }

        // Legacy fallback (< Android 10): attempt WifiP2pManager.connect() when no passphrase specifier available
        val mgr = p2pManager
        val ch = ensureChannel()
        if (mgr != null && ch != null && hasWifiDirectPermission(appContext)) {
            val cfg = WifiP2pConfig().apply {
                deviceAddress = ""
            }
            runCatching {
                mgr.connect(ch, cfg, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = onConnected(null)
                    override fun onFailure(reason: Int) = onConnected(null)
                })
            }.onFailure { onConnected(null) }
        } else {
            onConnected(null)
        }
    }

    fun disconnectPeerWifiNetwork() {
        val cb = peerNetworkCallback
        peerNetworkCallback = null
        boundPeerNetwork = null
        if (cb != null) {
            runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        }
        _state.update { it.copy(isClientConnecting = false, isClientConnected = false) }
    }

    @SuppressLint("MissingPermission")
    fun stopDirectGroup() {
        stopLocalHotspotOnly()
        val mgr = p2pManager
        val ch = channel
        if (mgr != null && ch != null) {
            runCatching {
                mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        _state.update {
                            it.copy(
                                groupActive = false,
                                groupOwnerAddress = "",
                                networkName = "",
                                passphrase = "",
                                isHotspotFallback = false,
                                statusText = "Wi-Fi Direct stopped"
                            )
                        }
                    }

                    override fun onFailure(reason: Int) {
                        _state.update {
                            it.copy(
                                groupActive = false,
                                networkName = "",
                                passphrase = "",
                                statusText = "Wi-Fi Direct idle"
                            )
                        }
                    }
                })
            }
        } else {
            _state.update {
                it.copy(groupActive = false, networkName = "", passphrase = "", statusText = "Wi-Fi Direct idle")
            }
        }
    }

    private fun stopLocalHotspotOnly() {
        runCatching { hotspotReservation?.close() }
        hotspotReservation = null
    }

    private fun discoverHotspotIp(): String {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return ""
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                if (n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("wlan") || n.startsWith("softap")) {
                    for (addr in ni.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val host = addr.hostAddress.orEmpty()
                            if (host.startsWith("192.168.")) return host
                        }
                    }
                }
            }
            ""
        }.getOrDefault("")
    }

    companion object {
        @SuppressLint("InlinedApi")
        fun requiredPermissionForSdk(sdkInt: Int = Build.VERSION.SDK_INT): String {
            return if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.NEARBY_WIFI_DEVICES
            } else {
                Manifest.permission.ACCESS_FINE_LOCATION
            }
        }

        fun hasWifiDirectPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.NEARBY_WIFI_DEVICES
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
            }
        }

        /**
         * Returns true if this phone already holds an active IPv4 address sharing the exact same
         * /24 subnet prefix as [targetIp] (e.g., both on 192.168.1.x or 192.168.43.x), allowing
         * immediate direct LAN TCP/UDP pairing without forcing WifiNetworkSpecifier.
         */
        fun isSameLocalSubnet(targetIp: String): Boolean {
            val clean = targetIp.trim()
            val parts = clean.split('.')
            if (parts.size != 4 || parts.any { it.toIntOrNull() !in 0..255 }) return false
            val targetPrefix = "${parts[0]}.${parts[1]}.${parts[2]}."
            // Never bypass WifiNetworkSpecifier for Wi-Fi Direct group owner subnet unless already assigned locally
            return runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
                for (ni in interfaces) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (addr in ni.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val localIp = addr.hostAddress.orEmpty()
                            if (localIp.startsWith(targetPrefix) && localIp != clean) {
                                return true
                            }
                        }
                    }
                }
                false
            }.getOrDefault(false)
        }
    }
}
