package com.example.dualphone

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Network
import android.util.Log
import android.view.Surface
import com.example.studio.DualConnectionMethod
import com.example.studio.DualLinkState
import com.example.studio.DualPhoneRole
import com.example.studio.DualPhoneTelemetry
import com.example.studio.SceneSlot
import com.example.studio.ScreenMirrorPermissionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Ultra-low-latency Dual-Phone Offline Mirroring Engine:
 * - Supports ONLY local/offline zero-router transports:
 *   1. **USB Cable (Zero Lag)** — auto-detects `rndis0`/`usb0`/`ncm0` tethering interfaces, 12–20 Mbps.
 *   2. **QR Code (No Wi-Fi)** — Wi-Fi Direct (`WifiP2pManager`) / LocalOnlyHotspot fallback, 8–15 Mbps.
 * - All OkHttp `wss://` relay code has been completely removed.
 * - Carries hardware-encoded **1080p 60fps H.264 video + 48 kHz AAC audio** over `tcpNoDelay = true`
 *   TCP sockets with 256 KB buffers and drop-oldest queue semantics.
 * - Decodes directly onto Phone 2's bound `Surface` (Studio Preview `TextureView` or
 *   `GlLiveStreamCompositor.virtualDisplaySurface`) with zero CPU `Bitmap` copies.
 */
class DualPhoneEngine {

    companion object {
        private const val TAG = "DualPhoneEngine"
        private const val MAX_MIRROR_FRAME_BYTES = DualMirrorCodecConfig.MAX_VIDEO_PACKET_BYTES
        val shared = DualPhoneEngine()

        fun discoverLocalIpv4Address(preferUsb: Boolean = false): String {
            return runCatching {
                var wifiFallback: String? = null
                var anyFallback: String? = null
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
                for (ni in interfaces) {
                    if (!ni.isUp || ni.isLoopback) continue
                    val name = ni.name.lowercase()
                    val isUsb = UsbTetherHelper.isUsbInterfaceName(name)
                    val isWifiDirect = name.startsWith("p2p") || name.startsWith("ap") || name.startsWith("swlan")
                    val isWifi = name.startsWith("wlan")
                    for (addr in ni.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            val host = addr.hostAddress ?: continue
                            if (preferUsb && isUsb) return host
                            if (!preferUsb && isWifiDirect) return host
                            if (isWifi && wifiFallback == null) wifiFallback = host
                            if (isUsb && anyFallback == null) anyFallback = host
                            if (anyFallback == null) anyFallback = host
                        }
                    }
                }
                wifiFallback ?: anyFallback ?: "127.0.0.1"
            }.getOrDefault("127.0.0.1")
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _telemetry = MutableStateFlow(DualPhoneTelemetry(localIp = "127.0.0.1"))
    val telemetry: StateFlow<DualPhoneTelemetry> = _telemetry.asStateFlow()

    init {
        scope.launch {
            val usb = UsbTetherHelper.scanUsbNetwork()
            val ip = if (usb.detected) usb.localIp else discoverLocalIpv4Address()
            _telemetry.update {
                it.copy(
                    localIp = if (it.localIp == "127.0.0.1" || it.localIp.isBlank()) ip else it.localIp,
                    usbDetected = usb.detected,
                    usbInterfaceName = usb.interfaceName
                )
            }
        }
    }

    // Legacy JPEG fallback bitmap flow (used only when hardware H.264 isn't active)
    private val _mirroredFrame = MutableStateFlow<Bitmap?>(null)
    val mirroredFrame: StateFlow<Bitmap?> = _mirroredFrame.asStateFlow()

    private val _incomingCommands = MutableSharedFlow<DualRemoteCommand>(extraBufferCapacity = 32)
    val incomingCommands: SharedFlow<DualRemoteCommand> = _incomingCommands.asSharedFlow()

    // Fired on Phone 1 whenever Phone 2 requests an instant IDR keyframe (e.g., new surface bound)
    private val _keyframeRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val keyframeRequests: SharedFlow<Unit> = _keyframeRequests.asSharedFlow()

    // Hardware H.264 + AAC decoders for Phone 2 (zero-copy Surface rendering!)
    private val h264Decoder = DualMirrorH264Decoder(
        onDecodedSizeChanged = { w, h, rot ->
            _telemetry.update {
                it.copy(
                    mirroredResolution = "${w}x${h}",
                    mirroredWidth = w,
                    mirroredHeight = h,
                    mirroredRotation = rot
                )
            }
        },
        onRequestKeyframe = { sendKeyframeRequest() }
    )
    private val aacDecoder = DualMirrorAacDecoder()

    fun setMirrorFillMode(fillCrop: Boolean) {
        _telemetry.update { it.copy(mirrorFillMode = fillCrop) }
    }

    @Volatile private var previewSurface: Surface? = null
    @Volatile private var compositorSurface: Surface? = null

    fun setPreviewDecoderSurface(surface: Surface?) {
        previewSurface = surface?.takeIf { it.isValid }
        syncActiveDecoderSurface()
    }

    fun setCompositorDecoderSurface(surface: Surface?) {
        compositorSurface = surface?.takeIf { it.isValid }
        syncActiveDecoderSurface()
    }

    private fun syncActiveDecoderSurface() {
        // When Phone 2 is actively streaming to YouTube, decode straight into the GL OES compositor surface!
        val chosen = compositorSurface?.takeIf { it.isValid } ?: previewSurface?.takeIf { it.isValid }
        h264Decoder.setOutputSurface(chosen)
    }

    private var controlServerSocket: ServerSocket? = null
    private var videoServerSocket: ServerSocket? = null
    private var activeControlSocket: Socket? = null
    private var activeVideoSocket: Socket? = null

    @Volatile private var controlWriter: BufferedWriter? = null
    @Volatile private var videoDataOut: DataOutputStream? = null

    // Decoupled high-priority mirror sender queues (audio always preempts video; video drops oldest on stall)
    private sealed class MirrorOutgoingPacket {
        class VideoConfig(val cfg: VideoConfigPacket) : MirrorOutgoingPacket()
        class AudioConfig(val cfg: AudioConfigPacket) : MirrorOutgoingPacket()
        class AudioFrame(val ptsUs: Long, val data: ByteArray, val length: Int) : MirrorOutgoingPacket()
        class VideoFrame(val ptsUs: Long, val isKey: Boolean, val data: ByteArray, val length: Int) : MirrorOutgoingPacket()
    }
    private val mirrorConfigQueue = java.util.concurrent.ConcurrentLinkedQueue<MirrorOutgoingPacket>()
    private val mirrorAudioQueue = java.util.concurrent.LinkedBlockingQueue<MirrorOutgoingPacket.AudioFrame>(48)
    private val mirrorVideoQueue = DropOldestFrameQueue<MirrorOutgoingPacket.VideoFrame>(maxQueuedFrames = 3)
    private val mirrorSenderSignal = java.util.concurrent.Semaphore(0)
    @Volatile private var mirrorSenderRunning = false
    private var mirrorSenderThread: Thread? = null

    // Cached H.264/AAC headers on Phone 1 so reconnects immediately push SPS/PPS/ASC!
    @Volatile private var cachedVideoConfig: VideoConfigPacket? = null
    @Volatile private var cachedAudioConfig: AudioConfigPacket? = null

    data class VideoConfigPacket(val width: Int, val height: Int, val fps: Int, val sps: ByteArray, val pps: ByteArray)
    data class AudioConfigPacket(val sampleRate: Int, val channels: Int, val asc: ByteArray)

    private var controlLoopJob: Job? = null
    private var videoLoopJob: Job? = null
    private var pingJob: Job? = null
    private var reconnectJob: Job? = null

    private val intentionalStop = AtomicBoolean(false)
    private val lastFrameSentMs = AtomicLong(0L)
    private val framesCounter = AtomicInteger(0)
    private val bytesCounter = AtomicLong(0L)
    private val droppedMirrorFrames = AtomicInteger(0)

    private val latestMirrorFrameChannel = Channel<ByteArray>(capacity = Channel.CONFLATED)
    private var jpegFallbackSenderJob: Job? = null

    @Volatile private var peerWifiNetwork: Network? = null
    private var lastConnectIp: String = ""
    private var lastConnectControlPort: Int = DualPhoneProtocol.DEFAULT_CONTROL_PORT
    private var lastConnectVideoPort: Int = DualPhoneProtocol.DEFAULT_VIDEO_PORT
    private var lastConnectToken: String = ""
    private var lastConnectDeviceName: String = "Phone 1 Gameplay"
    private var lastConnectMethod: DualConnectionMethod = DualConnectionMethod.QR_PAIRING
    private var lastManualUsbIp: String = ""

    fun setRole(role: DualPhoneRole) {
        if (_telemetry.value.role != role) {
            disconnect(clearRole = false)
        }
        val usb = UsbTetherHelper.scanUsbNetwork()
        val preferUsb = _telemetry.value.connectionMethod == DualConnectionMethod.USB_CABLE
        _telemetry.update {
            it.copy(
                role = role,
                localIp = if (preferUsb && usb.detected) usb.localIp else discoverLocalIpv4Address(preferUsb),
                usbDetected = usb.detected,
                usbInterfaceName = usb.interfaceName,
                lastError = null
            )
        }
    }

    fun setConnectionMethod(method: DualConnectionMethod) {
        val usb = UsbTetherHelper.scanUsbNetwork()
        val preferUsb = method == DualConnectionMethod.USB_CABLE
        _telemetry.update {
            it.copy(
                connectionMethod = method,
                localIp = if (preferUsb && usb.detected) usb.localIp else discoverLocalIpv4Address(preferUsb),
                usbDetected = usb.detected,
                usbInterfaceName = usb.interfaceName,
                transportModeLabel = if (preferUsb) "USB Cable (Zero Lag)" else "QR / Wi-Fi Direct"
            )
        }
    }

    fun setAutoReconnect(enabled: Boolean) {
        _telemetry.update { it.copy(autoReconnect = enabled) }
    }

    fun updateUsbStatus(info: UsbNetworkInfo) {
        _telemetry.update { prev ->
            val shouldSwapIp = prev.connectionMethod == DualConnectionMethod.USB_CABLE && info.detected
            prev.copy(
                usbDetected = info.detected,
                usbInterfaceName = info.interfaceName,
                localIp = if (shouldSwapIp) info.localIp else prev.localIp,
                signalQualityLabel = when {
                    prev.linkState == DualLinkState.CONNECTED -> prev.signalQualityLabel
                    prev.connectionMethod == DualConnectionMethod.USB_CABLE && info.detected -> "USB Ready (${info.interfaceName})"
                    prev.connectionMethod == DualConnectionMethod.USB_CABLE -> "Waiting for USB..."
                    else -> prev.signalQualityLabel
                }
            )
        }
    }

    fun updateWifiCredentials(ssid: String, password: String, ownerIp: String = "") {
        _telemetry.update { prev ->
            prev.copy(
                wifiSsid = ssid,
                wifiPassword = password,
                localIp = if (ownerIp.isNotBlank()) ownerIp else prev.localIp
            )
        }
    }

    fun refreshLocalIp(): String {
        val preferUsb = _telemetry.value.connectionMethod == DualConnectionMethod.USB_CABLE
        val ip = discoverLocalIpv4Address(preferUsb)
        _telemetry.update { it.copy(localIp = ip) }
        return ip
    }

    fun currentPairingUri(hostName: String = "Zro Studio"): String {
        val t = _telemetry.value
        val ip = t.localIp.ifBlank { discoverLocalIpv4Address(t.connectionMethod == DualConnectionMethod.USB_CABLE) }
        val token = t.pairingToken.ifBlank {
            if (t.connectionMethod == DualConnectionMethod.USB_CABLE) DualPhoneProtocol.DEFAULT_USB_TOKEN
            else DualPhoneProtocol.generateSecureToken()
        }
        val mode = when {
            t.connectionMethod == DualConnectionMethod.USB_CABLE -> DualPhoneProtocol.MODE_USB
            t.transportModeLabel.contains("Hotspot", ignoreCase = true) -> DualPhoneProtocol.MODE_HOTSPOT
            else -> DualPhoneProtocol.MODE_WIFI_DIRECT
        }
        return DualPhoneProtocol.buildPairingUri(
            DualPairingPayload(
                ip = ip,
                controlPort = t.hostPort,
                videoPort = t.videoPort,
                token = token,
                hostName = hostName,
                ssid = t.wifiSsid,
                password = t.wifiPassword,
                mode = mode
            )
        )
    }

    /**
     * Phone 2 (Studio Host) for **USB Cable (Zero Lag)** mirroring.
     * Binds local control + video/audio mirror servers and keeps Phone 2's own screen uncaptured.
     */
    fun startPhone2UsbHost(
        hostDeviceName: String = "Zro Studio (Phone 2)",
        usbInfo: UsbNetworkInfo = UsbTetherHelper.scanUsbNetwork(),
        presetToken: String = DualPhoneProtocol.DEFAULT_USB_TOKEN
    ) {
        updateUsbStatus(usbInfo)
        val ip = if (usbInfo.detected && usbInfo.localIp.isNotBlank()) {
            usbInfo.localIp
        } else {
            discoverLocalIpv4Address(preferUsb = true)
        }
        startPhone2Host(
            hostDeviceName = hostDeviceName,
            controlPort = DualPhoneProtocol.DEFAULT_CONTROL_PORT,
            videoPort = DualPhoneProtocol.DEFAULT_VIDEO_PORT,
            method = DualConnectionMethod.USB_CABLE,
            presetToken = presetToken,
            preferredIpOverride = ip
        )
        _telemetry.update {
            it.copy(
                usbDetected = usbInfo.detected,
                usbInterfaceName = usbInfo.interfaceName,
                transportModeLabel = "USB Cable (Zero Lag)",
                signalQualityLabel = if (usbInfo.detected) "USB Host Ready — Waiting for Phone 1" else "Waiting for USB..."
            )
        }
    }

    /**
     * Phone 2 (Streaming Studio Host): opens low-latency `tcpNoDelay` control + H.264/AAC mirror servers.
     */
    fun startPhone2Host(
        hostDeviceName: String = "Zro Studio (Phone 2)",
        controlPort: Int = DualPhoneProtocol.DEFAULT_CONTROL_PORT,
        videoPort: Int = DualPhoneProtocol.DEFAULT_VIDEO_PORT,
        method: DualConnectionMethod = _telemetry.value.connectionMethod,
        presetToken: String? = null,
        preferredIpOverride: String? = null,
        transportLabel: String? = null
    ) {
        disconnect(clearRole = false)
        intentionalStop.set(false)

        val token = presetToken?.takeIf { it.length >= 4 }
            ?: if (method == DualConnectionMethod.USB_CABLE) DualPhoneProtocol.DEFAULT_USB_TOKEN
            else DualPhoneProtocol.generateSecureToken()

        val preferUsb = method == DualConnectionMethod.USB_CABLE
        val ip = preferredIpOverride?.trim()?.takeIf { DualPhoneProtocol.isValidIpv4OrHost(it) }
            ?: discoverLocalIpv4Address(preferUsb = preferUsb)

        val label = transportLabel ?: if (preferUsb) "USB Cable (Zero Lag)" else "QR / Wi-Fi Direct"

        controlLoopJob = scope.launch {
            try {
                val cServer = openServerSocket(controlPort)
                val vServer = openServerSocket(videoPort)
                controlServerSocket = cServer
                videoServerSocket = vServer

                val boundControlPort = cServer.localPort
                val boundVideoPort = vServer.localPort

                _telemetry.update {
                    it.copy(
                        role = DualPhoneRole.PHONE2_STUDIO,
                        connectionMethod = method,
                        linkState = DualLinkState.HOSTING,
                        localIp = ip,
                        hostPort = boundControlPort,
                        videoPort = boundVideoPort,
                        pairingToken = token,
                        connectedDeviceName = "",
                        peerIp = "",
                        transportModeLabel = label,
                        signalQualityLabel = if (preferUsb) "Waiting for USB..." else "Waiting for Phone 1",
                        latencyMs = 0,
                        lastError = null
                    )
                }

                videoLoopJob = scope.launch { runPhone2MirrorAcceptLoop(vServer) }

                while (isActive && !intentionalStop.get() && !cServer.isClosed) {
                    val client = try {
                        cServer.accept()
                    } catch (_: Exception) {
                        break
                    }
                    handlePhone2ControlClient(client, token, hostDeviceName, boundVideoPort)
                }
            } catch (e: Exception) {
                if (!intentionalStop.get()) {
                    Log.e(TAG, "Phone 2 host failed: ${e.message}", e)
                    _telemetry.update {
                        it.copy(
                            linkState = DualLinkState.ERROR,
                            signalQualityLabel = "Offline",
                            lastError = e.localizedMessage ?: "Failed to start Studio host socket."
                        )
                    }
                }
            }
        }
    }

    private fun openServerSocket(preferredPort: Int): ServerSocket {
        return try {
            ServerSocket().apply {
                reuseAddress = true
                receiveBufferSize = DualMirrorCodecConfig.SOCKET_BUFFER_BYTES
                bind(InetSocketAddress("0.0.0.0", preferredPort))
            }
        } catch (_: Exception) {
            ServerSocket().apply {
                reuseAddress = true
                receiveBufferSize = DualMirrorCodecConfig.SOCKET_BUFFER_BYTES
                bind(InetSocketAddress("0.0.0.0", 0))
            }
        }
    }

    private suspend fun handlePhone2ControlClient(
        client: Socket,
        expectedToken: String,
        hostDeviceName: String,
        videoPort: Int
    ) {
        try {
            client.tcpNoDelay = true
            client.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8))

            val firstLine = reader.readLine()
            val authObj = firstLine?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (authObj == null || authObj.optString("type") != DualPhoneProtocol.MSG_AUTH) {
                writeLineSafe(writer, DualPhoneProtocol.encodeAuthFail("Authentication required."))
                runCatching { client.close() }
                return
            }
            val providedToken = authObj.optString("token", "")
            val tokenValid = MessageDigest.isEqual(
                providedToken.trim().uppercase().toByteArray(Charsets.UTF_8),
                expectedToken.trim().uppercase().toByteArray(Charsets.UTF_8)
            )
            if (!tokenValid) {
                writeLineSafe(writer, DualPhoneProtocol.encodeAuthFail("Invalid pairing token."))
                runCatching { client.close() }
                _telemetry.update { it.copy(lastError = "Rejected pairing attempt with invalid token.") }
                return
            }

            val peerName = authObj.optString("deviceName", "Phone 1 Gameplay")
            val peerAddress = client.inetAddress?.hostAddress ?: "Direct"

            runCatching { activeControlSocket?.close() }
            activeControlSocket = client
            controlWriter = writer
            client.soTimeout = 0

            writeLineSafe(writer, DualPhoneProtocol.encodeAuthOk(hostDeviceName, videoPort))

            val isUsb = _telemetry.value.connectionMethod == DualConnectionMethod.USB_CABLE
            _telemetry.update {
                it.copy(
                    linkState = DualLinkState.CONNECTED,
                    connectedDeviceName = peerName,
                    peerIp = peerAddress,
                    signalQualityLabel = if (isUsb) "USB Connected" else "Wi-Fi Direct Connected",
                    screenPermissionState = ScreenMirrorPermissionState.WAITING,
                    lastFrameEpochMs = 0L,
                    lastError = null
                )
            }

            pingJob?.cancel()
            pingJob = scope.launch {
                while (isActive && activeControlSocket == client && !client.isClosed) {
                    val sent = writeLineSafe(writer, DualPhoneProtocol.encodePing(System.currentTimeMillis()))
                    if (!sent) break
                    delay(1200L)
                }
            }

            while (!intentionalStop.get() && !client.isClosed) {
                val line = reader.readLine() ?: break
                val obj = runCatching { JSONObject(line) }.getOrNull() ?: continue
                when (obj.optString("type")) {
                    DualPhoneProtocol.MSG_PONG -> {
                        val sentTs = obj.optLong("ts", 0L)
                        if (sentTs > 0L) {
                            val rtt = (System.currentTimeMillis() - sentTs).toInt().coerceAtLeast(1)
                            val prefix = if (isUsb) "USB" else "Direct"
                            val quality = when {
                                rtt <= 12 -> "$prefix Ultra (${rtt}ms)"
                                rtt <= 35 -> "$prefix Excellent (${rtt}ms)"
                                rtt <= 80 -> "$prefix Good (${rtt}ms)"
                                else -> "$prefix Fair (${rtt}ms)"
                            }
                            _telemetry.update { it.copy(latencyMs = rtt, signalQualityLabel = quality) }
                        }
                    }
                    DualPhoneProtocol.MSG_PING -> {
                        writeLineSafe(writer, DualPhoneProtocol.encodePong(obj.optLong("ts", System.currentTimeMillis())))
                    }
                    DualPhoneProtocol.MSG_TELEMETRY -> {
                        _telemetry.update {
                            it.copy(
                                mirroredResolution = obj.optString("res", it.mirroredResolution),
                                mirroredFps = obj.optInt("fps", it.mirroredFps),
                                uploadKbps = obj.optInt("kbps", it.uploadKbps),
                                packetLossPercent = obj.optDouble("loss", it.packetLossPercent.toDouble()).toFloat()
                            )
                        }
                    }
                    DualPhoneProtocol.MSG_COMMAND -> {
                        _incomingCommands.tryEmit(DualPhoneProtocol.decodeCommand(obj))
                    }
                    DualPhoneProtocol.MSG_REQUEST_KEYFRAME -> {
                        _keyframeRequests.tryEmit(Unit)
                    }
                    DualPhoneProtocol.MSG_SCREEN_PERMISSION_GRANTED -> {
                        _telemetry.update {
                            it.copy(
                                screenPermissionState = ScreenMirrorPermissionState.GRANTED,
                                signalQualityLabel = "Screen Casting Allowed"
                            )
                        }
                    }
                    DualPhoneProtocol.MSG_SCREEN_PERMISSION_DENIED -> {
                        _telemetry.update {
                            it.copy(
                                screenPermissionState = ScreenMirrorPermissionState.DENIED,
                                signalQualityLabel = "Phone 1 declined screen casting"
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Phone 2 client loop ended: ${e.message}")
        } finally {
            pingJob?.cancel()
            if (activeControlSocket == client) {
                activeControlSocket = null
                controlWriter = null
            }
            runCatching { client.close() }
            if (!intentionalStop.get() && controlServerSocket?.isClosed == false) {
                _mirroredFrame.value = null
                val isUsb = _telemetry.value.connectionMethod == DualConnectionMethod.USB_CABLE
                _telemetry.update {
                    it.copy(
                        linkState = DualLinkState.HOSTING,
                        connectedDeviceName = "",
                        signalQualityLabel = if (isUsb) "Waiting for USB..." else "Waiting for Phone 1",
                        mirroredFps = 0,
                        uploadKbps = 0,
                        lastFrameEpochMs = 0L,
                        screenPermissionState = ScreenMirrorPermissionState.WAITING
                    )
                }
            }
        }
    }

    /**
     * Phone 2 high-speed mirror receiver loop:
     * Reads binary framed **H.264 video** (`PKT_VIDEO_CONFIG`/`PKT_VIDEO_FRAME`), **AAC audio**
     * (`PKT_AUDIO_CONFIG`/`PKT_AUDIO_FRAME`), and legacy JPEG fallback packets straight off a
     * `tcpNoDelay = true` socket and feeds them to zero-copy hardware decoders.
     */
    private suspend fun runPhone2MirrorAcceptLoop(vServer: ServerSocket) {
        while (!intentionalStop.get() && !vServer.isClosed) {
            val client = try {
                vServer.accept()
            } catch (_: Exception) {
                break
            }
            try {
                client.tcpNoDelay = true
                client.receiveBufferSize = DualMirrorCodecConfig.SOCKET_BUFFER_BYTES
                client.soTimeout = 4000
                val dataIn = DataInputStream(
                    BufferedInputStream(client.getInputStream(), DualMirrorCodecConfig.SOCKET_BUFFER_BYTES)
                )

                val presentedToken = runCatching { dataIn.readUTF().trim().uppercase() }.getOrNull().orEmpty()
                val expectedToken = _telemetry.value.pairingToken.trim().uppercase()
                val tokenValid = expectedToken.isNotBlank() && MessageDigest.isEqual(
                    presentedToken.toByteArray(Charsets.UTF_8),
                    expectedToken.toByteArray(Charsets.UTF_8)
                )
                if (!tokenValid) {
                    Log.w(TAG, "Rejected unauthenticated mirror connection")
                    runCatching { client.close() }
                    continue
                }
                client.soTimeout = 0
                activeVideoSocket = client
                syncActiveDecoderSurface()

                var lastStatMs = System.currentTimeMillis()
                var framesInSec = 0
                var bytesInSec = 0L

                while (!intentionalStop.get() && !client.isClosed) {
                    val pktType = dataIn.readByte()
                    when (pktType) {
                        DualPhoneProtocol.PKT_VIDEO_CONFIG -> {
                            val w = dataIn.readInt()
                            val h = dataIn.readInt()
                            val fps = dataIn.readInt()
                            val spsLen = dataIn.readInt()
                            if (spsLen <= 0 || spsLen > 65536) break
                            val sps = ByteArray(spsLen)
                            dataIn.readFully(sps)
                            val ppsLen = dataIn.readInt()
                            if (ppsLen <= 0 || ppsLen > 65536) break
                            val pps = ByteArray(ppsLen)
                            dataIn.readFully(pps)
                            h264Decoder.configure(w, h, sps, pps)
                            syncActiveDecoderSurface()
                            _telemetry.update {
                                it.copy(
                                    mirroredResolution = "${w}x${h}",
                                    mirroredWidth = w,
                                    mirroredHeight = h,
                                    mirrorCodecLabel = "H.264 HW @ ${fps}fps"
                                )
                            }
                        }

                        DualPhoneProtocol.PKT_VIDEO_FRAME -> {
                            val ptsUs = dataIn.readLong()
                            val isKey = dataIn.readByte().toInt() != 0
                            val len = dataIn.readInt()
                            if (len <= 0 || len > MAX_MIRROR_FRAME_BYTES) break
                            val payload = ByteArray(len)
                            dataIn.readFully(payload)
                            h264Decoder.enqueueFrame(ptsUs, isKey, payload)
                            framesInSec++
                            bytesInSec += len
                            val now = System.currentTimeMillis()
                            if (_telemetry.value.lastFrameEpochMs == 0L) {
                                _telemetry.update {
                                    it.copy(
                                        lastFrameEpochMs = now,
                                        screenPermissionState = ScreenMirrorPermissionState.GRANTED
                                    )
                                }
                            }
                            if (now - lastStatMs >= 1000L) {
                                val elapsed = (now - lastStatMs).coerceAtLeast(1L)
                                val kbps = ((bytesInSec * 8L) / elapsed).toInt()
                                _telemetry.update {
                                    it.copy(
                                        mirroredFps = framesInSec,
                                        uploadKbps = kbps,
                                        lastFrameEpochMs = now
                                    )
                                }
                                framesInSec = 0
                                bytesInSec = 0L
                                lastStatMs = now
                            }
                        }

                        DualPhoneProtocol.PKT_AUDIO_CONFIG -> {
                            val sr = dataIn.readInt()
                            val ch = dataIn.readInt()
                            val ascLen = dataIn.readInt()
                            if (ascLen <= 0 || ascLen > 1024) break
                            val asc = ByteArray(ascLen)
                            dataIn.readFully(asc)
                            aacDecoder.configure(sr, ch, asc)
                        }

                        DualPhoneProtocol.PKT_AUDIO_FRAME -> {
                            val ptsUs = dataIn.readLong()
                            val len = dataIn.readInt()
                            if (len <= 0 || len > DualMirrorCodecConfig.MAX_AUDIO_PACKET_BYTES) break
                            val payload = ByteArray(len)
                            dataIn.readFully(payload)
                            aacDecoder.enqueueAudio(ptsUs, payload)
                            bytesInSec += len
                        }

                        DualPhoneProtocol.PKT_JPEG_FALLBACK -> {
                            val len = dataIn.readInt()
                            if (len <= 0 || len > MAX_MIRROR_FRAME_BYTES) break
                            val frameBytes = ByteArray(len)
                            dataIn.readFully(frameBytes)
                            val bmp = BitmapFactory.decodeByteArray(frameBytes, 0, len)
                            if (bmp != null) {
                                _mirroredFrame.value = bmp
                                framesInSec++
                                bytesInSec += len
                                val now = System.currentTimeMillis()
                                if (now - lastStatMs >= 1000L) {
                                    val elapsed = (now - lastStatMs).coerceAtLeast(1L)
                                    val kbps = ((bytesInSec * 8L) / elapsed).toInt()
                                    _telemetry.update {
                                        it.copy(
                                            mirroredFps = framesInSec,
                                            mirroredResolution = "${bmp.width}x${bmp.height}",
                                            mirrorCodecLabel = "JPEG Fallback",
                                            uploadKbps = kbps,
                                            lastFrameEpochMs = now
                                        )
                                    }
                                    framesInSec = 0
                                    bytesInSec = 0L
                                    lastStatMs = now
                                }
                            }
                        }

                        else -> {
                            Log.w(TAG, "Unknown mirror packet type: $pktType")
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Mirror stream closed: ${e.message}")
            } finally {
                if (activeVideoSocket == client) {
                    activeVideoSocket = null
                    _mirroredFrame.value = null
                }
                runCatching { client.close() }
            }
        }
    }

    /**
     * Phone 1 (Gameplay Client) for **USB Cable (Zero Lag)** mirroring.
     * Automatically scans USB tethering interfaces (`rndis0`, `usb0`, `ncm0`) and tries each
     * candidate host IP (plus optional [manualFallbackIp]) with zero typing needed on most devices.
     */
    fun connectPhone1ViaUsb(
        usbInfo: UsbNetworkInfo = UsbTetherHelper.scanUsbNetwork(),
        manualFallbackIp: String = "",
        token: String = DualPhoneProtocol.DEFAULT_USB_TOKEN,
        deviceName: String = "Phone 1 Gameplay"
    ) {
        updateUsbStatus(usbInfo)
        lastManualUsbIp = manualFallbackIp.trim()
        val cleanToken = token.trim().uppercase().ifBlank { DualPhoneProtocol.DEFAULT_USB_TOKEN }

        val candidates = linkedSetOf<String>()
        if (lastManualUsbIp.isNotBlank() && DualPhoneProtocol.isValidIpv4OrHost(lastManualUsbIp)) {
            candidates.add(lastManualUsbIp)
        }
        candidates.addAll(usbInfo.candidatePeerIps)

        if (candidates.isEmpty()) {
            _telemetry.update {
                it.copy(
                    role = DualPhoneRole.PHONE1_GAMEPLAY,
                    connectionMethod = DualConnectionMethod.USB_CABLE,
                    linkState = DualLinkState.RECONNECTING,
                    usbDetected = false,
                    transportModeLabel = "USB Cable (Zero Lag)",
                    signalQualityLabel = "Waiting for USB...",
                    lastError = "Connect Type-C cable and turn ON USB Tethering on Phone 1."
                )
            }
            return
        }

        disconnect(clearRole = false)
        intentionalStop.set(false)
        peerWifiNetwork = null
        lastConnectControlPort = DualPhoneProtocol.DEFAULT_CONTROL_PORT
        lastConnectVideoPort = DualPhoneProtocol.DEFAULT_VIDEO_PORT
        lastConnectToken = cleanToken
        lastConnectDeviceName = deviceName
        lastConnectMethod = DualConnectionMethod.USB_CABLE
        lastConnectIp = candidates.first()

        startPhone1CandidateConnectionAttempt(candidates.toList(), attempt = 1)
    }

    /**
     * Phone 1 (Gameplay Client): connects to Phone 2 Studio Host via QR Code (Wi-Fi Direct / Hotspot)
     * or manual local IP address.
     */
    fun connectPhone1ToStudio(
        ip: String,
        controlPort: Int = DualPhoneProtocol.DEFAULT_CONTROL_PORT,
        videoPort: Int = DualPhoneProtocol.DEFAULT_VIDEO_PORT,
        token: String,
        deviceName: String = "Phone 1 Gameplay",
        method: DualConnectionMethod = _telemetry.value.connectionMethod,
        boundNetwork: Network? = null
    ) {
        val cleanIp = ip.trim()
        val cleanToken = token.trim().uppercase()

        if (!DualPhoneProtocol.isValidIpv4OrHost(cleanIp)) {
            _telemetry.update {
                it.copy(
                    linkState = DualLinkState.ERROR,
                    lastError = "Invalid host IP address. Scan Phone 2's QR code or switch to USB Cable (Zero Lag)."
                )
            }
            return
        }
        if (cleanToken.length < 4) {
            _telemetry.update {
                it.copy(
                    linkState = DualLinkState.ERROR,
                    lastError = "Enter the pairing token shown on Phone 2."
                )
            }
            return
        }

        disconnect(clearRole = false)
        intentionalStop.set(false)
        peerWifiNetwork = boundNetwork
        lastConnectIp = cleanIp
        lastConnectControlPort = controlPort
        lastConnectVideoPort = videoPort
        lastConnectToken = cleanToken
        lastConnectDeviceName = deviceName
        lastConnectMethod = method

        startPhone1CandidateConnectionAttempt(listOf(cleanIp), attempt = 1)
    }

    fun clearPeerWifiNetwork() {
        peerWifiNetwork = null
    }

    private fun openClientSocket(host: String, port: Int, timeoutMs: Int): Socket {
        val net = peerWifiNetwork
        val usePeerNetwork = net != null && lastConnectMethod != DualConnectionMethod.USB_CABLE
        val sock = if (usePeerNetwork) {
            val raw = Socket()
            val bound = runCatching {
                net!!.bindSocket(raw)
                true
            }.getOrDefault(false)
            if (bound) {
                raw
            } else {
                runCatching { raw.close() }
                runCatching { net!!.socketFactory.createSocket() }.getOrElse { Socket() }
            }
        } else {
            Socket()
        }
        sock.tcpNoDelay = true
        sock.sendBufferSize = DualMirrorCodecConfig.SOCKET_BUFFER_BYTES
        sock.receiveBufferSize = DualMirrorCodecConfig.SOCKET_BUFFER_BYTES
        sock.connect(InetSocketAddress(host, port), timeoutMs)
        return sock
    }

    private fun startPhone1CandidateConnectionAttempt(candidates: List<String>, attempt: Int) {
        controlLoopJob = scope.launch {
            val isUsb = lastConnectMethod == DualConnectionMethod.USB_CABLE
            _telemetry.update {
                it.copy(
                    role = DualPhoneRole.PHONE1_GAMEPLAY,
                    connectionMethod = lastConnectMethod,
                    linkState = if (attempt == 1) DualLinkState.CONNECTING else DualLinkState.RECONNECTING,
                    peerIp = candidates.firstOrNull().orEmpty(),
                    hostPort = lastConnectControlPort,
                    videoPort = lastConnectVideoPort,
                    pairingToken = lastConnectToken,
                    transportModeLabel = if (isUsb) "USB Cable (Zero Lag)" else "QR / Wi-Fi Direct",
                    signalQualityLabel = when {
                        isUsb && attempt == 1 -> "Connecting via USB…"
                        isUsb -> "Waiting for USB (#$attempt)…"
                        attempt == 1 -> "Connecting…"
                        else -> "Reconnecting (#$attempt)…"
                    },
                    lastError = null
                )
            }

            var socket: Socket? = null
            var connectedIp = ""
            var lastErr: Exception? = null
            try {
                for (hostIp in candidates) {
                    if (intentionalStop.get()) return@launch
                    val attemptSock = runCatching {
                        openClientSocket(hostIp, lastConnectControlPort, timeoutMs = if (isUsb) 2200 else 4500)
                    }.onFailure { err ->
                        lastErr = err as? Exception
                    }.getOrNull()
                    if (attemptSock != null) {
                        socket = attemptSock
                        connectedIp = hostIp
                        lastConnectIp = hostIp
                        break
                    }
                }
                val liveSock = socket ?: throw (lastErr ?: IllegalStateException("Host unreachable (${candidates.joinToString()})."))
                liveSock.soTimeout = 6000

                val reader = BufferedReader(InputStreamReader(liveSock.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(liveSock.getOutputStream(), Charsets.UTF_8))

                writeLineSafe(writer, DualPhoneProtocol.encodeAuth(lastConnectToken, lastConnectDeviceName))
                val respLine = reader.readLine()
                    ?: throw IllegalStateException("Phone 2 closed the connection during handshake.")
                val respObj = JSONObject(respLine)
                if (respObj.optString("type") != DualPhoneProtocol.MSG_AUTH_OK) {
                    val reason = respObj.optString("reason", "Authentication rejected by Phone 2.")
                    intentionalStop.set(true)
                    throw SecurityException(reason)
                }

                val studioName = respObj.optString("deviceName", "Zro Studio (Phone 2)")
                val negotiatedVideoPort = respObj.optInt("videoPort", lastConnectVideoPort)
                liveSock.soTimeout = 0
                activeControlSocket = liveSock
                controlWriter = writer

                connectPhone1MirrorChannel(connectedIp, negotiatedVideoPort, lastConnectToken)

                _telemetry.update {
                    it.copy(
                        linkState = DualLinkState.CONNECTED,
                        connectedDeviceName = studioName,
                        peerIp = connectedIp,
                        videoPort = negotiatedVideoPort,
                        signalQualityLabel = if (isUsb) "USB Connected" else "Connected to Studio",
                        screenPermissionState = ScreenMirrorPermissionState.WAITING,
                        lastError = null
                    )
                }

                // Request fresh IDR immediately when connected if mirror encoder is already running
                _keyframeRequests.tryEmit(Unit)

                while (isActive && !intentionalStop.get() && !liveSock.isClosed) {
                    val line = reader.readLine() ?: break
                    val obj = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    when (obj.optString("type")) {
                        DualPhoneProtocol.MSG_PING -> {
                            writeLineSafe(writer, DualPhoneProtocol.encodePong(obj.optLong("ts", System.currentTimeMillis())))
                        }
                        DualPhoneProtocol.MSG_PONG -> {
                            val sentTs = obj.optLong("ts", 0L)
                            if (sentTs > 0L) {
                                val rtt = (System.currentTimeMillis() - sentTs).toInt().coerceAtLeast(1)
                                val label = if (isUsb) "USB Connected (${rtt}ms)" else "Connected (${rtt}ms)"
                                _telemetry.update { it.copy(latencyMs = rtt, signalQualityLabel = label) }
                            }
                        }
                        DualPhoneProtocol.MSG_COMMAND -> {
                            _incomingCommands.tryEmit(DualPhoneProtocol.decodeCommand(obj))
                        }
                        DualPhoneProtocol.MSG_REQUEST_KEYFRAME -> {
                            _keyframeRequests.tryEmit(Unit)
                        }
                        DualPhoneProtocol.MSG_STATE_SYNC -> {
                            val slotName = DualPhoneProtocol.decodeStateSyncSceneSlotName(obj)
                            if (!slotName.isNullOrBlank()) {
                                val slot = SceneSlot.fromName(slotName)
                                _telemetry.update { it.copy(remoteActiveSceneSlot = slot) }
                            }
                        }
                    }
                }
            } catch (sec: SecurityException) {
                _telemetry.update {
                    it.copy(
                        linkState = DualLinkState.ERROR,
                        signalQualityLabel = "Auth Failed",
                        lastError = sec.message ?: "Invalid pairing token."
                    )
                }
            } catch (e: Exception) {
                if (!intentionalStop.get()) {
                    Log.w(TAG, "Phone 1 connection interrupted: ${e.message}")
                    _telemetry.update {
                        it.copy(
                            linkState = if (it.autoReconnect && attempt < 30) DualLinkState.RECONNECTING else DualLinkState.ERROR,
                            signalQualityLabel = if (isUsb) "Waiting for USB..." else "Disconnected",
                            lastError = e.localizedMessage ?: "Connection to Phone 2 lost."
                        )
                    }
                }
            } finally {
                if (activeControlSocket == socket) {
                    activeControlSocket = null
                    controlWriter = null
                }
                runCatching { socket?.close() }
                closeVideoChannel()

                if (!intentionalStop.get() && _telemetry.value.autoReconnect && attempt < 30) {
                    scheduleAutoReconnect(attempt + 1)
                }
            }
        }
    }

    private fun connectPhone1MirrorChannel(ip: String, videoPort: Int, token: String) {
        videoLoopJob?.cancel()
        jpegFallbackSenderJob?.cancel()
        videoLoopJob = scope.launch {
            var retryDelayMs = 600L
            while (isActive && !intentionalStop.get() && activeControlSocket?.isClosed == false) {
                var vs: Socket? = null
                try {
                    vs = openClientSocket(ip, videoPort, timeoutMs = 4000)
                    activeVideoSocket = vs
                    val out = DataOutputStream(
                        BufferedOutputStream(vs.getOutputStream(), DualMirrorCodecConfig.SOCKET_BUFFER_BYTES)
                    )
                    out.writeUTF(token)
                    out.flush()
                    videoDataOut = out
                    retryDelayMs = 600L

                    // Immediately send cached H.264 SPS/PPS & AAC ASC headers if available!
                    cachedVideoConfig?.let { vc ->
                        DualMirrorCodecConfig.writeVideoConfig(out, vc.width, vc.height, vc.fps, vc.sps, vc.pps)
                    }
                    cachedAudioConfig?.let { ac ->
                        DualMirrorCodecConfig.writeAudioConfig(out, ac.sampleRate, ac.channels, ac.asc)
                    }
                    startMirrorSenderThread(out, vs)
                    _keyframeRequests.tryEmit(Unit)

                    // Drain legacy JPEG fallback frames only when no H.264 config is active
                    for (jpegBytes in latestMirrorFrameChannel) {
                        if (intentionalStop.get() || vs.isClosed || activeControlSocket?.isClosed == true) break
                        if (cachedVideoConfig != null) continue
                        try {
                            synchronized(out) {
                                out.writeByte(DualPhoneProtocol.PKT_JPEG_FALLBACK.toInt())
                                out.writeInt(jpegBytes.size)
                                out.write(jpegBytes)
                                out.flush()
                            }
                            framesCounter.incrementAndGet()
                            bytesCounter.addAndGet(jpegBytes.size.toLong())
                        } catch (_: Exception) {
                            droppedMirrorFrames.incrementAndGet()
                            break
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Mirror socket warning: ${e.message}")
                } finally {
                    stopMirrorSenderThread()
                    videoDataOut = null
                    if (activeVideoSocket == vs) activeVideoSocket = null
                    runCatching { vs?.close() }
                }
                if (!intentionalStop.get() && activeControlSocket?.isClosed == false) {
                    delay(retryDelayMs)
                    retryDelayMs = (retryDelayMs * 2L).coerceAtMost(4000L)
                }
            }
        }
    }

    private fun scheduleAutoReconnect(nextAttempt: Int) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val isUsb = lastConnectMethod == DualConnectionMethod.USB_CABLE
            val baseDelay = if (isUsb) 1200L else (1000L shl (nextAttempt - 1).coerceAtMost(3)).coerceAtMost(6000L)
            val jitter = Random.nextLong(100L, 450L)
            delay(baseDelay + jitter)
            if (!intentionalStop.get() && _telemetry.value.role == DualPhoneRole.PHONE1_GAMEPLAY) {
                val targets = if (isUsb) {
                    val fresh = UsbTetherHelper.scanUsbNetwork()
                    updateUsbStatus(fresh)
                    buildList {
                        if (lastManualUsbIp.isNotBlank()) add(lastManualUsbIp)
                        addAll(fresh.candidatePeerIps)
                        if (isEmpty() && lastConnectIp.isNotBlank()) add(lastConnectIp)
                    }
                } else {
                    listOf(lastConnectIp)
                }
                if (targets.isNotEmpty()) {
                    startPhone1CandidateConnectionAttempt(targets, nextAttempt)
                } else if (nextAttempt < 30) {
                    scheduleAutoReconnect(nextAttempt + 1)
                }
            }
        }
    }

    // --- Phone 1 H.264 + AAC Mirror Push API ---

    private fun startMirrorSenderThread(out: DataOutputStream, socket: Socket) {
        stopMirrorSenderThread()
        mirrorSenderRunning = true
        mirrorSenderThread = Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
            while (mirrorSenderRunning && !intentionalStop.get() && !socket.isClosed) {
                try {
                    // Drain config headers FIRST
                    var cfg = mirrorConfigQueue.poll()
                    while (cfg != null) {
                        when (cfg) {
                            is MirrorOutgoingPacket.VideoConfig -> {
                                DualMirrorCodecConfig.writeVideoConfig(out, cfg.cfg.width, cfg.cfg.height, cfg.cfg.fps, cfg.cfg.sps, cfg.cfg.pps)
                            }
                            is MirrorOutgoingPacket.AudioConfig -> {
                                DualMirrorCodecConfig.writeAudioConfig(out, cfg.cfg.sampleRate, cfg.cfg.channels, cfg.cfg.asc)
                            }
                            else -> Unit
                        }
                        cfg = mirrorConfigQueue.poll()
                    }
                    // Drain ALL queued audio packets FIRST so audio never waits behind a video keyframe!
                    var sentAny = false
                    var audio = mirrorAudioQueue.poll()
                    while (audio != null) {
                        DualMirrorCodecConfig.writeAudioFrame(out, audio.ptsUs, audio.data, audio.length)
                        bytesCounter.addAndGet(audio.length.toLong())
                        sentAny = true
                        audio = mirrorAudioQueue.poll()
                    }
                    // Send at most 1 video frame per loop turn, then immediately re-check audio queue!
                    val videoPair = mirrorVideoQueue.poll(0L)
                    if (videoPair != null) {
                        val vf = videoPair.second
                        DualMirrorCodecConfig.writeVideoFrame(out, vf.ptsUs, vf.isKey, vf.data, vf.length)
                        framesCounter.incrementAndGet()
                        bytesCounter.addAndGet(vf.length.toLong())
                        sentAny = true
                    }
                    if (!sentAny) {
                        mirrorSenderSignal.tryAcquire(6L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Mirror priority sender stopped: ${e.message}")
                    droppedMirrorFrames.incrementAndGet()
                    break
                }
            }
        }, "ZroMirrorNetSender").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun stopMirrorSenderThread() {
        mirrorSenderRunning = false
        mirrorSenderSignal.release()
        runCatching { mirrorSenderThread?.interrupt() }
        mirrorSenderThread = null
        mirrorConfigQueue.clear()
        mirrorAudioQueue.clear()
        mirrorVideoQueue.clear()
    }

    fun pushMirroredVideoConfig(width: Int, height: Int, fps: Int, sps: ByteArray, pps: ByteArray) {
        val cfg = VideoConfigPacket(width, height, fps, sps.copyOf(), pps.copyOf())
        cachedVideoConfig = cfg
        _telemetry.update {
            it.copy(
                mirroredResolution = "${width}x${height}",
                mirrorCodecLabel = "H.264 HW @ ${fps}fps"
            )
        }
        if (videoDataOut == null) return
        mirrorConfigQueue.offer(MirrorOutgoingPacket.VideoConfig(cfg))
        mirrorSenderSignal.release()
    }

    fun pushMirroredVideoFrame(ptsUs: Long, isKeyFrame: Boolean, data: ByteArray, length: Int) {
        if (videoDataOut == null) return
        if (length <= 0 || length > MAX_MIRROR_FRAME_BYTES) return
        val copy = ByteArray(length)
        System.arraycopy(data, 0, copy, 0, length)
        mirrorVideoQueue.offer(isKeyFrame, MirrorOutgoingPacket.VideoFrame(ptsUs, isKeyFrame, copy, length))
        mirrorSenderSignal.release()
    }

    fun pushMirroredAudioConfig(sampleRate: Int, channels: Int, asc: ByteArray) {
        val cfg = AudioConfigPacket(sampleRate, channels, asc.copyOf())
        cachedAudioConfig = cfg
        if (videoDataOut == null) return
        mirrorConfigQueue.offer(MirrorOutgoingPacket.AudioConfig(cfg))
        mirrorSenderSignal.release()
    }

    fun pushMirroredAudioFrame(ptsUs: Long, data: ByteArray, length: Int) {
        if (videoDataOut == null) return
        if (length <= 0 || length > DualMirrorCodecConfig.MAX_AUDIO_PACKET_BYTES) return
        val copy = ByteArray(length)
        System.arraycopy(data, 0, copy, 0, length)
        while (mirrorAudioQueue.size >= 40) {
            mirrorAudioQueue.poll()
        }
        mirrorAudioQueue.offer(MirrorOutgoingPacket.AudioFrame(ptsUs, copy, length))
        mirrorSenderSignal.release()
    }

    /** Legacy fallback JPEG frame push (used only when hardware H.264 sender isn't active). */
    fun pushMirroredFrameJpeg(jpegBytes: ByteArray, width: Int, height: Int, minIntervalMs: Long = 33L) {
        if (cachedVideoConfig != null) return
        if (_telemetry.value.linkState != DualLinkState.CONNECTED) return
        if (videoDataOut == null) return
        val now = System.currentTimeMillis()
        if (now - lastFrameSentMs.get() < minIntervalMs) return
        lastFrameSentMs.set(now)
        if (jpegBytes.isEmpty() || jpegBytes.size > MAX_MIRROR_FRAME_BYTES) return
        latestMirrorFrameChannel.trySend(jpegBytes)
    }

    fun clearCachedMirrorCodecHeaders() {
        cachedVideoConfig = null
        cachedAudioConfig = null
    }

    fun sendKeyframeRequest() {
        val writer = controlWriter ?: return
        scope.launch { writeLineSafe(writer, DualPhoneProtocol.encodeRequestKeyframe()) }
    }

    fun sendScreenPermissionStatus(granted: Boolean) {
        val status = if (granted) ScreenMirrorPermissionState.GRANTED else ScreenMirrorPermissionState.DENIED
        _telemetry.update { it.copy(screenPermissionState = status) }
        val writer = controlWriter ?: return
        val encoded = DualPhoneProtocol.encodeScreenPermissionStatus(granted)
        scope.launch { writeLineSafe(writer, encoded) }
    }

    fun sendRemoteCommand(cmd: DualRemoteCommand): Boolean {
        val encoded = DualPhoneProtocol.encodeCommand(cmd)
        val writer = controlWriter ?: return false
        scope.launch { writeLineSafe(writer, encoded) }
        return true
    }

    fun sendStateSync(activeScene: SceneSlot): Boolean {
        val encoded = DualPhoneProtocol.encodeStateSync(
            activeSceneOrdinal = activeScene.ordinal,
            activeSceneName = activeScene.name
        )
        val writer = controlWriter ?: return false
        scope.launch { writeLineSafe(writer, encoded) }
        return true
    }

    fun sendTelemetrySnapshot(resolution: String, fps: Int, uploadKbps: Int, packetLossPercent: Float) {
        val encoded = DualPhoneProtocol.encodeTelemetry(resolution, fps, uploadKbps, packetLossPercent)
        val writer = controlWriter ?: return
        scope.launch { writeLineSafe(writer, encoded) }
    }

    fun reconnect() {
        val t = _telemetry.value
        when (t.role) {
            DualPhoneRole.PHONE2_STUDIO -> {
                if (t.connectionMethod == DualConnectionMethod.USB_CABLE) {
                    startPhone2UsbHost(presetToken = t.pairingToken.ifBlank { DualPhoneProtocol.DEFAULT_USB_TOKEN })
                } else {
                    startPhone2Host(
                        controlPort = t.hostPort,
                        videoPort = t.videoPort,
                        method = t.connectionMethod
                    )
                }
            }
            DualPhoneRole.PHONE1_GAMEPLAY -> {
                if (lastConnectMethod == DualConnectionMethod.USB_CABLE) {
                    connectPhone1ViaUsb(
                        manualFallbackIp = lastManualUsbIp,
                        token = lastConnectToken.ifBlank { DualPhoneProtocol.DEFAULT_USB_TOKEN },
                        deviceName = lastConnectDeviceName
                    )
                } else if (lastConnectIp.isNotBlank() && lastConnectToken.isNotBlank()) {
                    connectPhone1ToStudio(
                        ip = lastConnectIp,
                        controlPort = lastConnectControlPort,
                        videoPort = lastConnectVideoPort,
                        token = lastConnectToken,
                        deviceName = lastConnectDeviceName,
                        method = lastConnectMethod,
                        boundNetwork = peerWifiNetwork
                    )
                }
            }
            DualPhoneRole.SOLO_DEVICE -> Unit
        }
    }

    fun disconnect(clearRole: Boolean = false) {
        intentionalStop.set(true)
        reconnectJob?.cancel(); reconnectJob = null
        pingJob?.cancel(); pingJob = null
        controlLoopJob?.cancel(); controlLoopJob = null
        videoLoopJob?.cancel(); videoLoopJob = null

        runCatching { activeControlSocket?.close() }; activeControlSocket = null
        controlWriter = null
        closeVideoChannel()
        runCatching { controlServerSocket?.close() }; controlServerSocket = null
        runCatching { videoServerSocket?.close() }; videoServerSocket = null

        h264Decoder.release()
        aacDecoder.release()
        _mirroredFrame.value = null
        _telemetry.update { prev ->
            prev.copy(
                role = if (clearRole) DualPhoneRole.SOLO_DEVICE else prev.role,
                linkState = DualLinkState.DISCONNECTED,
                connectedDeviceName = "",
                signalQualityLabel = if (prev.connectionMethod == DualConnectionMethod.USB_CABLE) "Waiting for USB..." else "Offline",
                latencyMs = 0,
                mirroredFps = 0,
                mirroredWidth = 0,
                mirroredHeight = 0,
                mirroredRotation = 0,
                uploadKbps = 0,
                lastFrameEpochMs = 0L,
                screenPermissionState = ScreenMirrorPermissionState.WAITING,
                remoteActiveSceneSlot = null,
                lastError = null
            )
        }
    }

    private fun closeVideoChannel() {
        jpegFallbackSenderJob?.cancel(); jpegFallbackSenderJob = null
        stopMirrorSenderThread()
        runCatching { videoDataOut?.close() }; videoDataOut = null
        runCatching { activeVideoSocket?.close() }; activeVideoSocket = null
    }

    private fun writeLineSafe(writer: BufferedWriter, line: String): Boolean {
        return runCatching {
            synchronized(writer) {
                writer.write(line)
                writer.newLine()
                writer.flush()
            }
            true
        }.getOrDefault(false)
    }
}
