package com.example.ui.screens

import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.MusicOff
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PrivacyTip
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.VoiceOverOff
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.AudioMeterState
import com.example.data.model.AudioSettings
import com.example.data.model.LiveVideoSource
import com.example.data.model.StreamLifecycleState
import com.example.data.model.StreamRuntimeTelemetry
import com.example.data.model.YouTubeChatMessage
import com.example.dualphone.DualPhoneEngine
import com.example.dualphone.DualPhoneProtocol
import com.example.dualphone.DualRemoteCommand
import com.example.dualphone.UsbNetworkInfo
import com.example.dualphone.WifiDirectState
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.streaming.StreamStateManager
import com.example.streaming.ZroStreamCoordinator
import com.example.studio.CropEdge
import com.example.studio.DualConnectionMethod
import com.example.studio.DualLinkState
import com.example.studio.DualPhoneRole
import com.example.studio.DualPhoneTelemetry
import com.example.studio.RemoteControlTileId
import com.example.studio.ResizeCorner
import com.example.studio.SceneLayer
import com.example.studio.SceneSlot
import com.example.studio.ScreenMirrorPermissionState
import com.example.studio.StudioWorkspaceState
import com.example.telemetry.AppConnectivitySnapshot
import com.example.ui.components.AudioLevelMeter
import com.example.ui.components.BrandGradientButton
import com.example.ui.components.ConnectivityStatusBar
import com.example.ui.components.GlassCard
import com.example.ui.components.LiveStatusBadge
import com.example.ui.components.ProSubpageTopBar
import com.example.ui.components.QrPairingDisplayCard
import com.example.ui.components.RenameLayerDialog
import com.example.ui.components.RenameScreenCaptureDialog
import com.example.ui.components.SectionHeader
import com.example.ui.components.StudioCanvasPreview
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.ZroAmber
import com.example.ui.theme.ZroCobalt
import com.example.ui.theme.ZroEmerald
import com.example.ui.theme.ZroLiveRed

enum class DualStudioSection(val label: String) {
    REMOTE_DECK("Remote Deck"),
    PAIRING("2-Phone Pairing")
}

/**
 * Broadcast Remote Control Deck & Dual-Phone Pairing Studio.
 * - Clean 3-column hardware-switcher style Remote Deck (customizable order + add/remove + reset default)
 * - Stop Live confirmation dialog
 * - One-Touch BRB / Privacy toggle + RESUME GAME SCENE banner
 * - Simplified Audio Mixer: single Master Volume slider + ONE separate TEAM VOICE MUTE button
 * - Phone 2 QR + Manual Address pairing & Phone 1 QR scanner + Manual Address entry
 */
@Composable
fun DualPhoneStudioScreen(
    initialSection: DualStudioSection = DualStudioSection.REMOTE_DECK,
    dualTelemetry: DualPhoneTelemetry,
    pairingUri: String,
    mirroredFrame: Bitmap?,
    workspace: StudioWorkspaceState,
    streamTelemetry: StreamRuntimeTelemetry,
    audioSettings: AudioSettings,
    audioMeters: AudioMeterState,
    screenshotCount: Int,
    reducedMotion: Boolean,
    onBack: (() -> Unit)? = null,
    onSelectRole: (DualPhoneRole) -> Unit,
    onSelectMethod: (DualConnectionMethod) -> Unit,
    onToggleAutoReconnect: (Boolean) -> Unit,
    onStartPhone2Host: () -> Unit,
    onOpenQrScanner: () -> Unit,
    onConnectManual: (String, String, String) -> Unit,
    onDisconnect: () -> Unit,
    onReconnect: () -> Unit,
    onDispatchRemote: (DualRemoteCommand) -> Unit,
    onStartLiveFlow: () -> Unit,
    onEndLiveConfirmed: () -> Unit,
    onToggleCamera: (Boolean) -> Unit,
    onTriggerBrb: () -> Unit,
    onResumeFromBrb: () -> Unit,
    onToggleTeamVoiceToLive: () -> Unit,
    onUpdateAudioSettings: (AudioSettings) -> Unit,
    onOpenChatPage: () -> Unit,
    onOpenAudioStudio: () -> Unit,
    onOpenCameraSettings: () -> Unit,
    onOpenSceneEditor: () -> Unit,
    onMoveRemoteTile: (RemoteControlTileId, Boolean) -> Unit,
    onAddRemoteTile: (RemoteControlTileId) -> Unit,
    onRemoveRemoteTile: (RemoteControlTileId) -> Unit,
    onResetRemoteDeck: () -> Unit,
    chatMessages: List<YouTubeChatMessage> = emptyList(),
    cameraPermissionGranted: Boolean = false,
    screenCaptureName: String = "Gameplay Capture",
    onSelectLayer: (String?) -> Unit = {},
    onMoveLayerBy: (String, Float, Float) -> Unit = { _, _, _ -> },
    onResizeLayerCorner: (String, ResizeCorner, Float, Float, Boolean) -> Unit = { _, _, _, _, _ -> },
    onCropLayerEdge: (String, CropEdge, Float) -> Unit = { _, _, _ -> },
    onDragFinished: () -> Unit = {},
    onRenameLayer: (String, String) -> Unit = { _, _ -> },
    onRenameScreenCapture: (String) -> Unit = {},
    onToggleLayerLock: (String) -> Unit = {},
    onToggleLayerVisibility: (String) -> Unit = {},
    onSwitchScene: (SceneSlot) -> Unit = {},
    onOpenFullScreenPreview: () -> Unit = {},
    wifiDirectState: WifiDirectState = WifiDirectState(),
    usbState: UsbNetworkInfo = UsbNetworkInfo(),
    connectivitySnapshot: AppConnectivitySnapshot = AppConnectivitySnapshot(),
    onStartWifiDirectHost: () -> Unit = {},
    onStopWifiDirectHost: () -> Unit = {},
    onStartPhone2UsbHost: () -> Unit = {},
    onConnectPhone1ViaUsb: (String, String) -> Unit = { _, _ -> },
    onRefreshUsbStatus: () -> Unit = {},
    onProbeStunServer: () -> Unit = {},
    onSharePhone1Screen: () -> Unit = {},
    localCapturedFrame: Bitmap? = null
) {
    var activeSection by remember(initialSection) { mutableStateOf(initialSection) }
    var showStopConfirm by remember { mutableStateOf(false) }
    var editDeckMode by remember { mutableStateOf(false) }
    var showSetupGuide by remember { mutableStateOf(false) }
    var editLayersInRemote by remember { mutableStateOf(false) }
    var cropModeInRemote by remember { mutableStateOf(false) }
    var renameTargetLayer by remember { mutableStateOf<SceneLayer?>(null) }
    var showRenameCaptureDialog by remember { mutableStateOf(false) }

    var showManualUsbFallback by remember { mutableStateOf(false) }
    var manualUsbIp by remember(usbState.candidatePeerIps) {
        mutableStateOf(usbState.candidatePeerIps.firstOrNull().orEmpty())
    }
    var manualUsbToken by remember { mutableStateOf(DualPhoneProtocol.DEFAULT_USB_TOKEN) }

    var manualHostIp by remember {
        mutableStateOf(
            dualTelemetry.peerIp.ifBlank {
                wifiDirectState.groupOwnerAddress.ifBlank { "" }
            }
        )
    }
    var manualHostPort by remember {
        mutableStateOf(DualPhoneProtocol.DEFAULT_CONTROL_PORT.toString())
    }
    var manualPairingToken by remember {
        mutableStateOf(dualTelemetry.pairingToken.takeIf { it.isNotBlank() && it != DualPhoneProtocol.DEFAULT_USB_TOKEN }.orEmpty())
    }

    val isLive = streamTelemetry.state == StreamLifecycleState.LIVE
    val isPaused = streamTelemetry.state == StreamLifecycleState.PAUSED
    val isActiveStream = isLive || isPaused ||
        streamTelemetry.state == StreamLifecycleState.CONNECTING ||
        streamTelemetry.state == StreamLifecycleState.CONNECTED ||
        streamTelemetry.state == StreamLifecycleState.SENDING_VIDEO ||
        streamTelemetry.state == StreamLifecycleState.RECONNECTING

    if (showStopConfirm) {
        AlertDialog(
            onDismissRequest = { showStopConfirm = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text("Stop Live Stream?", color = Color.White) },
            text = {
                Text(
                    "Your live broadcast will end immediately and all encoder/capture resources will be released cleanly.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showStopConfirm = false
                        onEndLiveConfirmed()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ZroLiveRed, contentColor = Color.White),
                    modifier = Modifier.testTag("confirm_stop_live_btn")
                ) {
                    Text("Stop Live")
                }
            },
            dismissButton = {
                TextButton(onClick = { showStopConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    renameTargetLayer?.let { target ->
        RenameLayerDialog(
            initialName = target.name,
            layerTypeLabel = target.type.label,
            onConfirm = { newName ->
                renameTargetLayer = null
                onRenameLayer(target.id, newName)
            },
            onDismiss = { renameTargetLayer = null }
        )
    }

    if (showRenameCaptureDialog) {
        RenameScreenCaptureDialog(
            currentName = screenCaptureName,
            onConfirm = { newName ->
                showRenameCaptureDialog = false
                onRenameScreenCapture(newName)
            },
            onDismiss = { showRenameCaptureDialog = false }
        )
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        val isCompactHeight = maxHeight < 460.dp
        val remotePreviewMaxHeight = if (isCompactHeight) 52.dp else (maxHeight * 0.24f).coerceIn(110.dp, 158.dp)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
    ) {
        if (onBack != null) {
            ProSubpageTopBar(
                title = if (activeSection == DualStudioSection.PAIRING) "2-Phone Pairing" else "Remote Control",
                subtitle = dualTelemetry.role.label,
                onBack = onBack,
                backTestTag = "dual_back_button",
                trailing = {
                    LiveStatusBadge(
                        isLive = isLive,
                        isPaused = isPaused,
                        brbActive = workspace.brbActive,
                        reducedMotion = reducedMotion,
                        lifecycleState = streamTelemetry.state
                    )
                }
            )
        } else {
            // Compact broadcast header bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(horizontal = 14.dp, vertical = if (isCompactHeight) 3.dp else 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Remote Control",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!isCompactHeight) {
                        Text(
                            text = when (dualTelemetry.linkState) {
                                DualLinkState.CONNECTED -> "${dualTelemetry.connectedDeviceName} • ${dualTelemetry.latencyMs} ms • ${dualTelemetry.mirroredResolution}"
                                DualLinkState.HOSTING -> "Hosting on ${dualTelemetry.localIp}:${dualTelemetry.hostPort}"
                                else -> dualTelemetry.role.label
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFontFamily,
                            color = if (dualTelemetry.linkState == DualLinkState.CONNECTED) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                LiveStatusBadge(
                    isLive = isLive,
                    isPaused = isPaused,
                    brbActive = workspace.brbActive,
                    reducedMotion = reducedMotion,
                    lifecycleState = streamTelemetry.state
                )
            }
        }

        // Top 2-tab switcher (Remote Deck / 2-Phone Pairing)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = if (isCompactHeight) 2.dp else 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DualStudioSection.entries.forEach { sec ->
                val selected = activeSection == sec
                RemoteTactileSurface(
                    onClick = { activeSection = sec },
                    shape = RoundedCornerShape(6.dp),
                    color = if (selected) ZroCobalt.copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceContainer,
                    borderColor = if (selected) ZroCobalt else MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
                    highlightBorderColor = ZroCobalt,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("dual_tab_${sec.name.lowercase()}")
                ) {
                    Text(
                        text = sec.label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(vertical = if (isCompactHeight) 3.dp else 5.dp)
                    )
                }
            }
        }

        val dualListState = androidx.compose.foundation.lazy.rememberLazyListState()
        androidx.compose.runtime.LaunchedEffect(dualListState) {
            androidx.compose.runtime.snapshotFlow { dualListState.isScrollInProgress }
                .collect { scrolling ->
                    com.example.streaming.ZroStreamCoordinator.setUiScrollInProgress(scrolling)
                }
        }
        androidx.compose.runtime.DisposableEffect(Unit) {
            onDispose {
                com.example.streaming.ZroStreamCoordinator.setUiScrollInProgress(false)
            }
        }

        LazyColumn(
            state = dualListState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .testTag("dual_studio_list"),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (activeSection == DualStudioSection.REMOTE_DECK) {
                // Full Live Interactive Studio Preview (mirrors Studio canvas & supports Scene 1-4 switching + live layer editing)
                item(key = "remote_live_preview_card") {
                    val activeScene = workspace.activeScene
                    val selectedLayer = activeScene.layers.firstOrNull { it.id == workspace.selectedLayerId }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(
                            1.dp,
                            if (dualTelemetry.role == DualPhoneRole.PHONE2_STUDIO && dualTelemetry.linkState != DualLinkState.CONNECTED) {
                                ZroAmber.copy(alpha = 0.7f)
                            } else {
                                MaterialTheme.colorScheme.outline.copy(alpha = 0.65f)
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("remote_live_studio_preview")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            // Compact OBS-style Preview Header with Prominent Layers & 16:9 Preview Controls
                            val usingSecondPhoneSource = streamTelemetry.activeVideoSource == LiveVideoSource.REMOTE_SECOND_PHONE ||
                                (dualTelemetry.linkState == DualLinkState.CONNECTED && dualTelemetry.role == DualPhoneRole.PHONE2_STUDIO)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Live Studio Preview — ${activeScene.name}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = if (usingSecondPhoneSource) {
                                            "Source: 2nd Phone Screen (Phone 1 capture paused)"
                                        } else {
                                            "Source: This Phone Full Screen"
                                        },
                                        fontSize = 9.sp,
                                        lineHeight = 12.sp,
                                        fontFamily = JetBrainsMonoFontFamily,
                                        color = if (usingSecondPhoneSource) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.testTag("remote_active_source_badge")
                                    )
                                }
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RemoteTactileSurface(
                                        onClick = onOpenSceneEditor,
                                        shape = RoundedCornerShape(6.dp),
                                        color = ZroCobalt.copy(alpha = 0.24f),
                                        borderColor = ZroCobalt,
                                        highlightBorderColor = Color.White,
                                        modifier = Modifier.testTag("remote_layers_btn")
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Layers,
                                                contentDescription = "Open Layers Panel",
                                                tint = Color.White,
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Text(
                                                text = "Layers",
                                                fontSize = 10.sp,
                                                lineHeight = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = Color.White
                                            )
                                        }
                                    }
                                    RemoteTactileSurface(
                                        onClick = onOpenFullScreenPreview,
                                        shape = RoundedCornerShape(6.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainer,
                                        borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.65f),
                                        highlightBorderColor = ZroCobalt,
                                        modifier = Modifier.testTag("remote_fullscreen_preview_btn")
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Fullscreen,
                                                contentDescription = "16:9 Live Preview",
                                                tint = Color.White,
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Text("16:9", fontSize = 9.sp, lineHeight = 12.sp, color = Color.White)
                                        }
                                    }
                                    RemoteTactileSurface(
                                        onClick = onOpenCameraSettings,
                                        shape = RoundedCornerShape(6.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainer,
                                        borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.65f),
                                        highlightBorderColor = ZroCobalt
                                    ) {
                                        Text(
                                            text = "Cam",
                                            fontSize = 9.sp,
                                            lineHeight = 12.sp,
                                            color = Color.White,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }

                            // 4-Scene Instant Live Switcher (Screen 1 / Screen 2 / Screen 3 / Screen 4)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                SceneSlot.entries.forEach { slot ->
                                    val selected = workspace.activeSceneSlot == slot
                                    val sceneName = workspace.scenes[slot]?.name ?: slot.defaultName
                                    RemoteTactileSurface(
                                        onClick = {
                                            onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_SWITCH_SCENE, stringArg = slot.name))
                                        },
                                        shape = RoundedCornerShape(5.dp),
                                        color = if (selected) ZroCobalt.copy(alpha = 0.24f) else MaterialTheme.colorScheme.surfaceContainer,
                                        borderColor = if (selected) ZroCobalt else MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
                                        highlightBorderColor = Color.White,
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("remote_preview_scene_${slot.name.lowercase()}")
                                    ) {
                                        Text(
                                            text = "${slot.shortLabel} • $sceneName",
                                            fontSize = 9.sp,
                                            lineHeight = 12.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }

                            // Full OBS-style Live Canvas Preview (same live engine as Studio, interactive!)
                            StudioCanvasPreview(
                                workspace = workspace,
                                mirroredFrame = mirroredFrame,
                                localCapturedFrame = localCapturedFrame,
                                audioMeters = audioMeters,
                                chatMessages = chatMessages,
                                reducedMotion = reducedMotion,
                                dualTelemetry = dualTelemetry,
                                cameraPermissionGranted = cameraPermissionGranted,
                                enableLiveCameraPreview = workspace.cameraEnabled && cameraPermissionGranted,
                                interactive = editLayersInRemote,
                                cropModeActive = cropModeInRemote && editLayersInRemote,
                                onSelectLayer = onSelectLayer,
                                onMoveLayerBy = onMoveLayerBy,
                                onResizeLayerCorner = onResizeLayerCorner,
                                onCropLayerEdge = onCropLayerEdge,
                                onDragFinished = onDragFinished,
                                onReconnectPeer = onReconnect,
                                modifier = Modifier.heightIn(max = remotePreviewMaxHeight)
                            )

                            // Live Layer Edit + Crop + Rename Capture Bar
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RemoteTactileSurface(
                                    onClick = { editLayersInRemote = !editLayersInRemote },
                                    shape = RoundedCornerShape(5.dp),
                                    color = if (editLayersInRemote) ZroCobalt.copy(alpha = 0.24f) else MaterialTheme.colorScheme.surfaceContainer,
                                    borderColor = if (editLayersInRemote) ZroCobalt.copy(alpha = 0.7f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                                    highlightBorderColor = ZroCobalt,
                                    modifier = Modifier.testTag("remote_edit_layers_toggle")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Icon(Icons.Rounded.Layers, contentDescription = null, tint = Color.White, modifier = Modifier.size(12.dp))
                                        Text(if (editLayersInRemote) "Edit: ON" else "Edit: OFF", fontSize = 9.sp, lineHeight = 12.sp, color = Color.White)
                                    }
                                }
                                RemoteTactileSurface(
                                    onClick = { if (editLayersInRemote) cropModeInRemote = !cropModeInRemote },
                                    shape = RoundedCornerShape(5.dp),
                                    color = if (cropModeInRemote && editLayersInRemote) ZroAmber.copy(alpha = 0.24f) else MaterialTheme.colorScheme.surfaceContainer,
                                    borderColor = if (cropModeInRemote && editLayersInRemote) ZroAmber.copy(alpha = 0.7f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                                    highlightBorderColor = ZroAmber,
                                    modifier = Modifier.testTag("remote_crop_mode_toggle")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Icon(Icons.Rounded.Crop, contentDescription = null, tint = Color.White, modifier = Modifier.size(12.dp))
                                        Text(if (cropModeInRemote) "Crop ON" else "Crop", fontSize = 9.sp, lineHeight = 12.sp, color = Color.White)
                                    }
                                }
                                RemoteTactileSurface(
                                    onClick = { showRenameCaptureDialog = true },
                                    shape = RoundedCornerShape(5.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                                    highlightBorderColor = ZroCobalt,
                                    modifier = Modifier
                                        .testTag("remote_rename_capture_btn")
                                        .widthIn(max = 126.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Icon(Icons.Rounded.Edit, contentDescription = "Rename screen capture", tint = Color.White, modifier = Modifier.size(12.dp))
                                        Text("Capture: $screenCaptureName", fontSize = 9.sp, lineHeight = 12.sp, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }

                            // Selected Layer Quick Actions (Rename / Lock / Hide)
                            if (selectedLayer != null && !isCompactHeight) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    border = BorderStroke(1.dp, ZroCobalt.copy(alpha = 0.45f)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("remote_selected_layer_bar")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = "${selectedLayer.name} • ${selectedLayer.type.label}",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color.White,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            RemoteTactileSurface(
                                                onClick = { renameTargetLayer = selectedLayer },
                                                shape = RoundedCornerShape(4.dp),
                                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                                borderColor = Color.Transparent,
                                                highlightBorderColor = ZroCobalt,
                                                modifier = Modifier
                                                    .size(24.dp)
                                                    .testTag("remote_rename_selected_layer_btn")
                                            ) {
                                                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                                                    Icon(Icons.Rounded.Edit, contentDescription = "Rename selected layer", tint = Color.White, modifier = Modifier.size(13.dp))
                                                }
                                            }
                                            RemoteTactileSurface(
                                                onClick = { onToggleLayerVisibility(selectedLayer.id) },
                                                shape = RoundedCornerShape(4.dp),
                                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                                borderColor = Color.Transparent,
                                                highlightBorderColor = ZroEmerald,
                                                modifier = Modifier
                                                    .size(24.dp)
                                                    .testTag("remote_vis_selected_layer_btn")
                                            ) {
                                                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                                                    Icon(
                                                        if (selectedLayer.visible) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                                                        contentDescription = "Toggle visibility",
                                                        tint = if (selectedLayer.visible) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.size(13.dp)
                                                    )
                                                }
                                            }
                                            RemoteTactileSurface(
                                                onClick = { onToggleLayerLock(selectedLayer.id) },
                                                shape = RoundedCornerShape(4.dp),
                                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                                borderColor = Color.Transparent,
                                                highlightBorderColor = ZroAmber,
                                                modifier = Modifier
                                                    .size(24.dp)
                                                    .testTag("remote_lock_selected_layer_btn")
                                            ) {
                                                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                                                    Icon(
                                                        if (selectedLayer.locked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                                                        contentDescription = "Toggle lock",
                                                        tint = if (selectedLayer.locked) ZroAmber else MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.size(13.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 3-Column Broadcast Control Deck
                item(key = "remote_broadcast_deck_grid") {
                    SectionHeader(
                        title = "Broadcast Deck (3-Column)",
                        trailing = {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (editDeckMode) {
                                    RemoteTactileSurface(
                                        onClick = onResetRemoteDeck,
                                        shape = RoundedCornerShape(6.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainer,
                                        borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
                                        highlightBorderColor = ZroCobalt,
                                        modifier = Modifier.testTag("remote_deck_reset_btn")
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(Icons.Rounded.RestartAlt, contentDescription = null, tint = Color.White, modifier = Modifier.size(13.dp))
                                            Spacer(modifier = Modifier.width(3.dp))
                                            Text("Default", fontSize = 10.sp, color = Color.White)
                                        }
                                    }
                                }
                                RemoteTactileSurface(
                                    onClick = { editDeckMode = !editDeckMode },
                                    shape = RoundedCornerShape(6.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
                                    highlightBorderColor = ZroCobalt,
                                    modifier = Modifier.testTag("remote_deck_customize_btn")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Rounded.Tune, contentDescription = null, tint = Color.White, modifier = Modifier.size(13.dp))
                                        Spacer(modifier = Modifier.width(3.dp))
                                        Text(if (editDeckMode) "Done" else "Customize", fontSize = 10.sp, color = Color.White)
                                    }
                                }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(5.dp))

                    val tiles = workspace.remoteTileOrder.ifEmpty { RemoteControlTileId.DEFAULT_ORDER }
                    val rows = tiles.chunked(3)
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("remote_deck_grid")
                    ) {
                        rows.forEach { rowTiles ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                rowTiles.forEach { tileId ->
                                    RemoteDeckButton(
                                        tileId = tileId,
                                        isLive = isLive,
                                        isPaused = isPaused,
                                        isActiveStream = isActiveStream,
                                        liveDurationSec = streamTelemetry.durationSec,
                                        workspace = workspace,
                                        audioSettings = audioSettings,
                                        editMode = editDeckMode,
                                        onClick = {
                                            when (tileId) {
                                                RemoteControlTileId.START_LIVE -> {
                                                    if (!isActiveStream) onStartLiveFlow()
                                                }
                                                RemoteControlTileId.MUSIC_TOGGLE -> {
                                                    onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_TOGGLE_MUSIC))
                                                }
                                                RemoteControlTileId.PAUSE_RESUME -> {
                                                    onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_PAUSE_RESUME))
                                                }
                                                RemoteControlTileId.STOP_LIVE -> {
                                                    if (isActiveStream) showStopConfirm = true
                                                    else onEndLiveConfirmed()
                                                }
                                                RemoteControlTileId.MUTE_MIC -> {
                                                    onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_MUTE_MIC))
                                                }
                                                RemoteControlTileId.TEAM_VOICE_LIVE -> {
                                                    onToggleTeamVoiceToLive()
                                                }
                                                RemoteControlTileId.CAM_TOGGLE -> {
                                                    onToggleCamera(!workspace.cameraEnabled)
                                                }
                                                RemoteControlTileId.SCENE_1 -> {
                                                    onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_SWITCH_SCENE, stringArg = SceneSlot.GAMEPLAY_LIVE.name))
                                                }
                                                RemoteControlTileId.SCENE_2 -> {
                                                    onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_SWITCH_SCENE, stringArg = SceneSlot.SHORTS_VERTICAL.name))
                                                }
                                                RemoteControlTileId.SCENE_3 -> {
                                                    onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_SWITCH_SCENE, stringArg = SceneSlot.BRB_BREAK.name))
                                                }
                                                RemoteControlTileId.SCENE_4 -> {
                                                    onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_SWITCH_SCENE, stringArg = SceneSlot.ENDING_THANKS.name))
                                                }
                                                RemoteControlTileId.OPEN_CHAT -> onOpenChatPage()
                                                RemoteControlTileId.BRB_PRIVACY -> {
                                                    if (workspace.brbActive) onResumeFromBrb() else onTriggerBrb()
                                                }
                                                RemoteControlTileId.VOL_DOWN -> {
                                                    val next = (audioSettings.masterVolume - 0.1f).coerceIn(0f, 1.5f)
                                                    onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_SET_MASTER_VOL, floatArg = next))
                                                }
                                                RemoteControlTileId.VOL_UP -> {
                                                    val next = (audioSettings.masterVolume + 0.1f).coerceIn(0f, 1.5f)
                                                    onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_SET_MASTER_VOL, floatArg = next))
                                                }
                                                RemoteControlTileId.SCREENSHOT -> {
                                                    onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_SCREENSHOT))
                                                }
                                                RemoteControlTileId.TOGGLE_OVERLAYS -> {
                                                    onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_TOGGLE_OVERLAYS))
                                                }
                                                RemoteControlTileId.SWITCH_CAMERA -> {
                                                    onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_SWITCH_CAMERA))
                                                }
                                                RemoteControlTileId.OPEN_STUDIO -> onOpenSceneEditor()
                                            }
                                        },
                                        onMoveUp = { onMoveRemoteTile(tileId, true) },
                                        onMoveDown = { onMoveRemoteTile(tileId, false) },
                                        onRemove = { onRemoveRemoteTile(tileId) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                repeat(3 - rowTiles.size) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }

                    // Add extra actions when in Customize mode
                    if (editDeckMode) {
                        val missing = RemoteControlTileId.entries.filter { it !in tiles }
                        if (missing.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            GlassCard {
                                Text("Add Button to Deck", style = MaterialTheme.typography.labelMedium, color = Color.White)
                                Spacer(modifier = Modifier.height(6.dp))
                                missing.chunked(2).forEach { pair ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        pair.forEach { avail ->
                                            OutlinedButton(
                                                onClick = { onAddRemoteTile(avail) },
                                                shape = RoundedCornerShape(6.dp),
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .testTag("add_remote_tile_${avail.name.lowercase()}")
                                            ) {
                                                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(14.dp))
                                                Spacer(modifier = Modifier.width(4.dp))
                                                Text(avail.shortLabel, fontSize = 11.sp, maxLines = 1)
                                            }
                                        }
                                        if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }

                // Simplified Broadcast Audio Mixer (Single Combined Master Volume + ONE Team Voice Mute Button)
                item(key = "remote_quick_audio_mixer") {
                    GlassCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            SectionHeader(
                                title = "Quick Audio Mixer",
                                subtitle = "Combined stream volume + team voice privacy mute",
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedButton(
                                onClick = onOpenAudioStudio,
                                shape = RoundedCornerShape(6.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Icon(Icons.Rounded.GraphicEq, contentDescription = null, modifier = Modifier.size(13.dp))
                                Spacer(modifier = Modifier.width(3.dp))
                                Text("Audio Studio", fontSize = 10.sp)
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        RemoteLiveAudioMeterLeaf(
                            fallbackMeters = audioMeters,
                            muted = !audioSettings.micEnabled
                        )

                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Master Volume",
                                style = MaterialTheme.typography.labelMedium,
                                color = Color.White
                            )
                            Text(
                                text = "${(audioSettings.masterVolume * 100).toInt()}%",
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = JetBrainsMonoFontFamily,
                                color = ZroCobalt
                            )
                        }
                        Slider(
                            value = audioSettings.masterVolume.coerceIn(0f, 1.5f),
                            onValueChange = { vol ->
                                onUpdateAudioSettings(audioSettings.copy(masterVolume = vol))
                                onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_SET_MASTER_VOL, floatArg = vol))
                            },
                            valueRange = 0f..1.5f,
                            colors = SliderDefaults.colors(thumbColor = ZroCobalt, activeTrackColor = ZroCobalt),
                            modifier = Modifier.testTag("remote_master_volume_slider")
                        )

                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = if (audioSettings.musicEnabled) Icons.Rounded.MusicNote else Icons.Rounded.MusicOff,
                                    contentDescription = "Music Volume",
                                    tint = if (audioSettings.musicEnabled) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "Music Volume",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Color.White
                                )
                            }
                            Text(
                                text = "${(audioSettings.musicVolume.coerceIn(0f, 1f) * 100).toInt()}%",
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = JetBrainsMonoFontFamily,
                                color = ZroEmerald,
                                modifier = Modifier.testTag("remote_music_volume_label")
                            )
                        }
                        Slider(
                            value = audioSettings.musicVolume.coerceIn(0f, 1f),
                            onValueChange = { vol ->
                                val clamped = vol.coerceIn(0f, 1f)
                                onUpdateAudioSettings(audioSettings.copy(musicVolume = clamped))
                                onDispatchRemote(DualRemoteCommand(DualPhoneProtocol.CMD_SET_MUSIC_VOL, floatArg = clamped))
                            },
                            valueRange = 0f..1f,
                            colors = SliderDefaults.colors(thumbColor = ZroEmerald, activeTrackColor = ZroEmerald),
                            modifier = Modifier.testTag("remote_music_volume_slider")
                        )

                        Spacer(modifier = Modifier.height(4.dp))
                        val teamLive = audioSettings.teamVoiceToLive
                        RemoteTactileSurface(
                            onClick = onToggleTeamVoiceToLive,
                            shape = RoundedCornerShape(6.dp),
                            color = if (teamLive) ZroEmerald.copy(alpha = 0.16f) else ZroAmber.copy(alpha = 0.14f),
                            borderColor = if (teamLive) ZroEmerald else ZroAmber,
                            highlightBorderColor = Color.White,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("remote_team_voice_mute_btn")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = if (teamLive) Icons.Rounded.RecordVoiceOver else Icons.Rounded.VoiceOverOff,
                                        contentDescription = "Team Voice Mute",
                                        tint = if (teamLive) ZroEmerald else ZroAmber,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Column {
                                        Text(
                                            text = if (teamLive) "TEAM VOICE: LIVE" else "TEAM VOICE: MUTED",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontFamily = JetBrainsMonoFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White
                                        )
                                        Text(
                                            text = if (teamLive) {
                                                "Consented squad audio goes to live stream"
                                            } else {
                                                "Squad voice muted from stream • Your mic stays live"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                Text(
                                    text = if (teamLive) "MUTE" else "UNMUTE",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = if (teamLive) ZroEmerald else ZroAmber
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Note: Zro Voice Room team audio is separated cleanly. Third-party in-game VoIP apps may mix into game audio on Android where OS audio isolation is restricted.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                // 2-PHONE PAIRING SECTION
                item(key = "pairing_device_role") {
                    GlassCard {
                        SectionHeader(
                            title = "Device Role",
                            subtitle = "Phone 1 streams authorized gameplay to Phone 2 Studio"
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            DualPhoneRole.entries.forEach { role ->
                                val selected = dualTelemetry.role == role
                                Surface(
                                    onClick = { onSelectRole(role) },
                                    shape = RoundedCornerShape(6.dp),
                                    color = if (selected) ZroCobalt.copy(alpha = 0.18f) else MaterialTheme.colorScheme.surfaceContainerLow,
                                    border = BorderStroke(
                                        1.dp,
                                        if (selected) ZroCobalt else MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("dual_role_${role.name.lowercase()}")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            Icons.Rounded.PhoneAndroid,
                                            contentDescription = null,
                                            tint = if (selected) ZroCobalt else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(role.label, style = MaterialTheme.typography.labelLarge, color = Color.White)
                                            Text(role.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Connection Status & Controls
                item(key = "pairing_connection_telemetry") {
                    val connected = dualTelemetry.linkState == DualLinkState.CONNECTED
                    GlassCard(
                        accentBorder = when (dualTelemetry.linkState) {
                            DualLinkState.CONNECTED -> ZroEmerald
                            DualLinkState.HOSTING, DualLinkState.RECONNECTING -> ZroAmber
                            DualLinkState.ERROR -> ZroLiveRed
                            else -> null
                        }
                    ) {
                        SectionHeader(
                            title = "Connection Telemetry",
                            subtitle = dualTelemetry.linkState.label
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Device: ${dualTelemetry.connectedDeviceName.ifBlank { "None" }}",
                                style = MaterialTheme.typography.labelMedium,
                                color = Color.White
                            )
                            Text(
                                text = "${dualTelemetry.signalQualityLabel} • ${dualTelemetry.latencyMs} ms",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFontFamily,
                                color = if (connected) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Transport: ${dualTelemetry.transportModeLabel} • ${dualTelemetry.mirrorCodecLabel} • Feed: ${dualTelemetry.mirroredResolution} @ ${dualTelemetry.mirroredFps} FPS • IP: ${dualTelemetry.localIp.ifBlank { "Detecting…" }}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFontFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = ZroCobalt.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, ZroCobalt.copy(alpha = 0.4f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("auto_solo_mode_info_card")
                        ) {
                            Text(
                                text = "Auto Solo Mode ON: If the gameplay phone disconnects or goes out of range, the live stream automatically switches to this phone's screen and restores the gameplay phone when it reconnects.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                            )
                        }
                        if (!dualTelemetry.lastError.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = dualTelemetry.lastError,
                                style = MaterialTheme.typography.bodySmall,
                                color = ZroAmber
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Auto-Reconnect on Drop", style = MaterialTheme.typography.labelLarge, color = Color.White)
                            Switch(
                                checked = dualTelemetry.autoReconnect,
                                onCheckedChange = onToggleAutoReconnect
                            )
                        }

                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onReconnect,
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Reconnect")
                            }
                            OutlinedButton(
                                onClick = onDisconnect,
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Disconnect")
                            }
                        }
                        if (connected && dualTelemetry.role == DualPhoneRole.PHONE1_GAMEPLAY) {
                            Spacer(modifier = Modifier.height(8.dp))
                            if (streamTelemetry.captureActive) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = ZroEmerald.copy(alpha = 0.16f),
                                    border = BorderStroke(1.dp, ZroEmerald.copy(alpha = 0.7f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "SCREEN SHARING ACTIVE — Streaming this phone's display to Studio Phone 2",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = JetBrainsMonoFontFamily,
                                        color = ZroEmerald,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                                    )
                                }
                            } else {
                                BrandGradientButton(
                                    text = "Allow Screen Capture",
                                    onClick = onSharePhone1Screen,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("phone1_share_screen_btn")
                                )
                            }
                        }
                    }
                }

                // Separate Network, Server & Streaming Connectivity Status + ICE/STUN Check
                item(key = "pairing_connectivity_status") {
                    ConnectivityStatusBar(
                        snapshot = connectivitySnapshot,
                        onCheckConnectivity = onProbeStunServer,
                        showStunDetail = true
                    )
                }

                // Role-specific Offline Pairing (ONLY QR Code (No Wi-Fi) & USB Cable (Zero Lag))
                if (dualTelemetry.role == DualPhoneRole.PHONE2_STUDIO) {
                    item(key = "pairing_phone2_host_card") {
                        val connected = dualTelemetry.linkState == DualLinkState.CONNECTED
                        val activeMethod = if (dualTelemetry.connectionMethod in DualConnectionMethod.VISIBLE_OPTIONS) {
                            dualTelemetry.connectionMethod
                        } else {
                            DualConnectionMethod.QR_PAIRING
                        }
                        GlassCard {
                            SectionHeader(
                                title = "Phone 2 Studio Host",
                                subtitle = "Zero-router offline mirroring. Phone 2 NEVER captures its own screen."
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                DualConnectionMethod.VISIBLE_OPTIONS.forEach { method ->
                                    val selected = activeMethod == method
                                    FilterChip(
                                        selected = selected,
                                        onClick = { onSelectMethod(method) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = if (method == DualConnectionMethod.USB_CABLE) {
                                                    Icons.Rounded.Usb
                                                } else {
                                                    Icons.Rounded.WifiTethering
                                                },
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        },
                                        label = { Text(method.label, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = if (method == DualConnectionMethod.USB_CABLE) {
                                                ZroEmerald.copy(alpha = 0.22f)
                                            } else {
                                                ZroCobalt.copy(alpha = 0.22f)
                                            },
                                            selectedLabelColor = Color.White
                                        ),
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("pairing_method_${method.name.lowercase()}")
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(10.dp))
                            if (activeMethod == DualConnectionMethod.USB_CABLE) {
                                UsbCableStepGuideCard(
                                    usbState = usbState,
                                    isConnected = connected,
                                    onRefreshUsb = onRefreshUsbStatus
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                BrandGradientButton(
                                    text = if (dualTelemetry.linkState == DualLinkState.HOSTING) "RESTART USB HOST" else "START USB HOST",
                                    icon = Icons.Rounded.Usb,
                                    onClick = onStartPhone2UsbHost,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("start_usb_host_btn")
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = if (connected) {
                                        "USB Connected • ${dualTelemetry.mirrorCodecLabel} • ${dualTelemetry.mirroredResolution}"
                                    } else if (dualTelemetry.linkState == DualLinkState.HOSTING) {
                                        "Waiting for USB... • Token: ${dualTelemetry.pairingToken.ifBlank { DualPhoneProtocol.DEFAULT_USB_TOKEN }}"
                                    } else {
                                        usbState.statusText
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFontFamily,
                                    color = if (connected || usbState.detected) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                // One-Tap QR Code Offline Mirroring (Wi-Fi Direct / LocalOnlyHotspot fallback)
                                BrandGradientButton(
                                    text = if (wifiDirectState.groupActive) "REFRESH QR MIRROR (NO WI-FI)" else "START QR MIRROR (NO WI-FI)",
                                    icon = Icons.Rounded.WifiTethering,
                                    onClick = onStartWifiDirectHost,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("start_qr_mirror_btn")
                                )
                                if (wifiDirectState.groupActive) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    OutlinedButton(
                                        onClick = onStopWifiDirectHost,
                                        shape = RoundedCornerShape(6.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("stop_wifi_direct_btn")
                                    ) {
                                        Text(
                                            text = "Stop Offline Mirror Network (${wifiDirectState.groupOwnerAddress})",
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = wifiDirectState.statusText,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFontFamily,
                                    color = if (wifiDirectState.groupActive) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (pairingUri.isNotBlank() && dualTelemetry.pairingToken.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(10.dp))
                                    QrPairingDisplayCard(
                                        pairingUri = pairingUri,
                                        localIp = dualTelemetry.localIp.ifBlank { "192.168.49.1" },
                                        port = dualTelemetry.hostPort,
                                        token = dualTelemetry.pairingToken,
                                        ssid = wifiDirectState.networkName.ifBlank { dualTelemetry.wifiSsid },
                                        networkModeLabel = if (wifiDirectState.isHotspotFallback) {
                                            "Local Wi-Fi Hotspot • No Router Needed"
                                        } else {
                                            "Wi-Fi Direct P2P • No Router Needed"
                                        }
                                    )
                                }
                            }

                            // Zero-copy live hardware Surface preview when Phone 1 is connected & idle (not yet composited on stream)
                            if (connected && !isActiveStream) {
                                Spacer(modifier = Modifier.height(12.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(modifier = Modifier.weight(1f)) {
                                        SectionHeader(
                                            title = "Zero-Copy H.264 Mirror Preview",
                                            subtitle = "${dualTelemetry.mirroredResolution} • ${dualTelemetry.mirroredFps} FPS • ${dualTelemetry.latencyMs} ms"
                                        )
                                    }
                                    FilterChip(
                                        selected = dualTelemetry.mirrorFillMode,
                                        onClick = { DualPhoneEngine.shared.setMirrorFillMode(!dualTelemetry.mirrorFillMode) },
                                        label = {
                                            Text(
                                                text = if (dualTelemetry.mirrorFillMode) "Fill" else "Fit",
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 1
                                            )
                                        },
                                        modifier = Modifier.testTag("mirror_scale_mode_chip")
                                    )
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(16f / 9f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(0xFF0A0E17))
                                        .border(1.dp, ZroEmerald.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                                ) {
                                    ZeroCopyMirrorSurfacePreview(
                                        videoWidth = dualTelemetry.mirroredWidth,
                                        videoHeight = dualTelemetry.mirroredHeight,
                                        rotationDeg = dualTelemetry.mirroredRotation,
                                        fillCrop = dualTelemetry.mirrorFillMode,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                    if (dualTelemetry.lastFrameEpochMs == 0L) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .background(Color(0xCC0A0E17)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = if (dualTelemetry.screenPermissionState == ScreenMirrorPermissionState.DENIED) {
                                                    "Phone 1 declined screen casting."
                                                } else {
                                                    "Waiting for Phone 1 screen permission..."
                                                },
                                                style = MaterialTheme.typography.labelMedium,
                                                fontFamily = JetBrainsMonoFontFamily,
                                                color = if (dualTelemetry.screenPermissionState == ScreenMirrorPermissionState.DENIED) {
                                                    ZroLiveRed
                                                } else {
                                                    ZroAmber
                                                },
                                                textAlign = TextAlign.Center,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.padding(horizontal = 16.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    item(key = "pairing_phone1_connect_card") {
                        val connected = dualTelemetry.linkState == DualLinkState.CONNECTED
                        val activeMethod = if (dualTelemetry.connectionMethod in DualConnectionMethod.VISIBLE_OPTIONS) {
                            dualTelemetry.connectionMethod
                        } else {
                            DualConnectionMethod.QR_PAIRING
                        }
                        GlassCard {
                            SectionHeader(
                                title = "Connect Phone 1 to Phone 2 Studio",
                                subtitle = "Stream crisp 1080p 60fps H.264 + AAC gameplay offline with zero router lag"
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                DualConnectionMethod.VISIBLE_OPTIONS.forEach { method ->
                                    val selected = activeMethod == method
                                    FilterChip(
                                        selected = selected,
                                        onClick = { onSelectMethod(method) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = if (method == DualConnectionMethod.USB_CABLE) {
                                                    Icons.Rounded.Usb
                                                } else {
                                                    Icons.Rounded.QrCodeScanner
                                                },
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        },
                                        label = { Text(method.label, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = if (method == DualConnectionMethod.USB_CABLE) {
                                                ZroEmerald.copy(alpha = 0.22f)
                                            } else {
                                                ZroCobalt.copy(alpha = 0.22f)
                                            },
                                            selectedLabelColor = Color.White
                                        ),
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("phone1_method_${method.name.lowercase()}")
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(10.dp))
                            if (activeMethod == DualConnectionMethod.USB_CABLE) {
                                UsbCableStepGuideCard(
                                    usbState = usbState,
                                    isConnected = connected,
                                    onRefreshUsb = onRefreshUsbStatus
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                BrandGradientButton(
                                    text = if (connected) "USB CONNECTED — RECONNECT" else "CONNECT VIA USB",
                                    icon = Icons.Rounded.Usb,
                                    onClick = {
                                        onConnectPhone1ViaUsb(
                                            if (showManualUsbFallback) manualUsbIp else "",
                                            manualUsbToken
                                        )
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("connect_via_usb_btn")
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                TextButton(
                                    onClick = { showManualUsbFallback = !showManualUsbFallback },
                                    modifier = Modifier.testTag("toggle_manual_usb_ip_btn")
                                ) {
                                    Text(
                                        text = if (showManualUsbFallback) "Hide Manual Fallback USB IP" else "Auto-detect failed? Enter Manual USB IP",
                                        fontSize = 11.sp,
                                        color = ZroCobalt
                                    )
                                }
                                if (showManualUsbFallback) {
                                    OutlinedTextField(
                                        value = manualUsbIp,
                                        onValueChange = { manualUsbIp = it },
                                        label = { Text("Manual Fallback USB IP (Phone 2)") },
                                        placeholder = { Text("192.168.42.129", fontSize = 11.sp) },
                                        singleLine = true,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("manual_usb_ip_input")
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    OutlinedTextField(
                                        value = manualUsbToken,
                                        onValueChange = { manualUsbToken = it.uppercase() },
                                        label = { Text("USB Pairing Token (Optional)") },
                                        singleLine = true,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("manual_usb_token_input")
                                    )
                                }
                            } else {
                                BrandGradientButton(
                                    text = "SCAN PHONE 2 QR CODE",
                                    icon = Icons.Rounded.QrCodeScanner,
                                    onClick = onOpenQrScanner,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("scan_qr_button")
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = wifiDirectState.statusText,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFontFamily,
                                    color = if (wifiDirectState.isClientConnected) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = "Manual Address (No Camera Fallback)",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = Color.White
                                )
                                Text(
                                    text = "Enter the IP, Port, and Secure Token shown under Phone 2's QR Code",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = manualHostIp,
                                        onValueChange = { manualHostIp = it.trim() },
                                        label = { Text("Phone 2 IP", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        placeholder = { Text("192.168.49.1", fontSize = 11.sp, maxLines = 1) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                        modifier = Modifier
                                            .weight(1.6f)
                                            .testTag("manual_host_ip_input")
                                    )
                                    OutlinedTextField(
                                        value = manualHostPort,
                                        onValueChange = { input ->
                                            manualHostPort = input.filter { it.isDigit() }.take(5)
                                        },
                                        label = { Text("Port", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        placeholder = { Text("47920", fontSize = 11.sp, maxLines = 1) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("manual_host_port_input")
                                    )
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                OutlinedTextField(
                                    value = manualPairingToken,
                                    onValueChange = { manualPairingToken = it.trim().uppercase() },
                                    label = { Text("Secure Pairing Token", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    placeholder = { Text("e.g. AB12CD34", fontSize = 11.sp, maxLines = 1) },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("manual_pairing_token_input")
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = {
                                        onConnectManual(
                                            manualHostIp.trim(),
                                            manualHostPort.trim().ifBlank { DualPhoneProtocol.DEFAULT_CONTROL_PORT.toString() },
                                            manualPairingToken.trim().uppercase()
                                        )
                                    },
                                    enabled = manualHostIp.isNotBlank() && manualPairingToken.trim().length >= 4,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(
                                        1.dp,
                                        if (manualHostIp.isNotBlank() && manualPairingToken.trim().length >= 4) {
                                            ZroCobalt
                                        } else {
                                            MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                                        }
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("connect_via_manual_address_btn")
                                ) {
                                    Text(
                                        text = "Connect via Manual Address",
                                        style = MaterialTheme.typography.labelLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        color = if (manualHostIp.isNotBlank() && manualPairingToken.trim().length >= 4) {
                                            Color.White
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                // Concise Dual-Phone Setup Guide
                item(key = "pairing_setup_guide") {
                    GlassCard(onClick = { showSetupGuide = !showSetupGuide }) {
                        SectionHeader(
                            title = "Dual-Phone Offline Setup Guide",
                            subtitle = if (showSetupGuide) "Tap to collapse" else "Zero-lag USB & No-Router QR guide"
                        )
                        if (showSetupGuide) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "USB Cable (Zero Lag — 12–20 Mbps 1080p 60fps):\n" +
                                    "1. Connect both phones using a Type-C to Type-C (or OTG) cable.\n" +
                                    "2. Turn ON USB Tethering on Phone 1 (Gameplay).\n" +
                                    "3. Tap 'Start USB Host' on Phone 2 and 'Connect via USB' on Phone 1.\n\n" +
                                    "QR Code (No Wi-Fi Router Needed — 8–15 Mbps 1080p 60fps):\n" +
                                    "1. Keep Wi-Fi toggled ON (no router or internet needed on Wi-Fi).\n" +
                                    "2. On Phone 2, tap 'Start QR Mirror (No Wi-Fi)' to generate the pairing QR.\n" +
                                    "3. On Phone 1, tap 'Scan Phone 2 QR Code' — Phone 1 joins automatically and mirrors gameplay straight into Phone 2's Studio Preview.\n" +
                                    "4. Phone 2 pushes the final composited broadcast to YouTube Live using its own 4G/5G data or Wi-Fi.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
    }
}

/**
 * Dedicated tiny leaf composable collecting 12Hz audio meter ticks so parent cards and the
 * 3-column Broadcast Deck NEVER recompose while scrolling or tapping buttons.
 */
@Composable
private fun RemoteLiveAudioMeterLeaf(
    fallbackMeters: AudioMeterState,
    muted: Boolean
) {
    val liveMeters by com.example.audio.ZroAudioEngine.meterState.collectAsStateWithLifecycle()
    val effective = if (fallbackMeters.micLevel > 0f || fallbackMeters.micPeak > 0f) fallbackMeters else liveMeters
    AudioLevelMeter(
        level = effective.micLevel,
        peak = effective.micPeak,
        label = "Master Output Meter",
        dbText = "${"%.0f".format(effective.micDb)} dB",
        muted = muted
    )
}

@Composable
private fun RemoteDeckButton(
    tileId: RemoteControlTileId,
    isLive: Boolean,
    isPaused: Boolean,
    isActiveStream: Boolean,
    liveDurationSec: Long = 0L,
    workspace: StudioWorkspaceState,
    audioSettings: AudioSettings,
    editMode: Boolean,
    onClick: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isActiveState = when (tileId) {
        RemoteControlTileId.START_LIVE -> isLive
        RemoteControlTileId.MUSIC_TOGGLE -> audioSettings.musicEnabled
        RemoteControlTileId.PAUSE_RESUME -> isPaused
        RemoteControlTileId.STOP_LIVE -> isActiveStream
        RemoteControlTileId.MUTE_MIC -> !audioSettings.micEnabled
        RemoteControlTileId.TEAM_VOICE_LIVE -> audioSettings.teamVoiceToLive
        RemoteControlTileId.CAM_TOGGLE -> workspace.cameraEnabled
        RemoteControlTileId.SCENE_1 -> !workspace.brbActive && workspace.activeSceneSlot == SceneSlot.GAMEPLAY_LIVE
        RemoteControlTileId.SCENE_2 -> !workspace.brbActive && workspace.activeSceneSlot == SceneSlot.SHORTS_VERTICAL
        RemoteControlTileId.SCENE_3 -> workspace.activeSceneSlot == SceneSlot.BRB_BREAK
        RemoteControlTileId.SCENE_4 -> workspace.activeSceneSlot == SceneSlot.ENDING_THANKS
        RemoteControlTileId.BRB_PRIVACY -> workspace.brbActive
        RemoteControlTileId.TOGGLE_OVERLAYS -> workspace.overlaysGlobalVisible
        else -> false
    }

    val semanticColor = when (tileId) {
        RemoteControlTileId.START_LIVE -> if (isLive) ZroLiveRed else ZroEmerald
        RemoteControlTileId.STOP_LIVE -> if (isActiveStream) ZroLiveRed else MaterialTheme.colorScheme.onSurfaceVariant
        RemoteControlTileId.MUSIC_TOGGLE -> if (audioSettings.musicEnabled) ZroEmerald else MaterialTheme.colorScheme.onSurface
        RemoteControlTileId.PAUSE_RESUME -> if (isPaused) ZroAmber else MaterialTheme.colorScheme.onSurface
        RemoteControlTileId.MUTE_MIC -> if (!audioSettings.micEnabled) ZroLiveRed else ZroEmerald
        RemoteControlTileId.TEAM_VOICE_LIVE -> if (audioSettings.teamVoiceToLive) ZroEmerald else ZroAmber
        RemoteControlTileId.CAM_TOGGLE -> if (workspace.cameraEnabled) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant
        RemoteControlTileId.BRB_PRIVACY -> if (workspace.brbActive) ZroAmber else MaterialTheme.colorScheme.onSurface
        RemoteControlTileId.SCENE_1, RemoteControlTileId.SCENE_2, RemoteControlTileId.SCENE_3, RemoteControlTileId.SCENE_4 ->
            if (isActiveState) ZroCobalt else MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurface
    }

    val bgColor = when {
        tileId == RemoteControlTileId.START_LIVE && isLive -> ZroLiveRed.copy(alpha = 0.22f)
        tileId == RemoteControlTileId.STOP_LIVE && isActiveStream -> ZroLiveRed.copy(alpha = 0.16f)
        tileId == RemoteControlTileId.MUSIC_TOGGLE && audioSettings.musicEnabled -> ZroEmerald.copy(alpha = 0.20f)
        tileId == RemoteControlTileId.BRB_PRIVACY && workspace.brbActive -> ZroAmber.copy(alpha = 0.2f)
        tileId == RemoteControlTileId.MUTE_MIC && !audioSettings.micEnabled -> ZroLiveRed.copy(alpha = 0.18f)
        isActiveState -> semanticColor.copy(alpha = 0.16f)
        else -> MaterialTheme.colorScheme.surfaceContainer
    }

    val borderColor = if (isActiveState) {
        semanticColor.copy(alpha = 0.85f)
    } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)
    }

    val icon: ImageVector = when (tileId) {
        RemoteControlTileId.START_LIVE -> Icons.Rounded.PlayArrow
        RemoteControlTileId.MUSIC_TOGGLE -> if (audioSettings.musicEnabled) Icons.Rounded.MusicNote else Icons.Rounded.MusicOff
        RemoteControlTileId.PAUSE_RESUME -> Icons.Rounded.Pause
        RemoteControlTileId.STOP_LIVE -> Icons.Rounded.Stop
        RemoteControlTileId.MUTE_MIC -> if (audioSettings.micEnabled) Icons.Rounded.Mic else Icons.Rounded.MicOff
        RemoteControlTileId.TEAM_VOICE_LIVE -> if (audioSettings.teamVoiceToLive) Icons.Rounded.RecordVoiceOver else Icons.Rounded.VoiceOverOff
        RemoteControlTileId.CAM_TOGGLE -> if (workspace.cameraEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff
        RemoteControlTileId.SCENE_1, RemoteControlTileId.SCENE_2, RemoteControlTileId.SCENE_3, RemoteControlTileId.SCENE_4 -> Icons.Rounded.Layers
        RemoteControlTileId.OPEN_CHAT -> Icons.AutoMirrored.Rounded.Chat
        RemoteControlTileId.BRB_PRIVACY -> Icons.Rounded.PrivacyTip
        RemoteControlTileId.VOL_DOWN -> Icons.AutoMirrored.Rounded.VolumeDown
        RemoteControlTileId.VOL_UP -> Icons.AutoMirrored.Rounded.VolumeUp
        RemoteControlTileId.SCREENSHOT -> Icons.Rounded.CameraAlt
        RemoteControlTileId.TOGGLE_OVERLAYS -> Icons.Rounded.Visibility
        RemoteControlTileId.SWITCH_CAMERA -> Icons.Rounded.Cameraswitch
        RemoteControlTileId.OPEN_STUDIO -> Icons.Rounded.Tune
    }

    val liveTimerState by StreamStateManager.state.collectAsStateWithLifecycle()
    val timerText = if (liveTimerState.isStreaming || isActiveStream) {
        liveTimerState.formattedDuration
    } else {
        ZroStreamCoordinator.formatDuration(liveDurationSec)
    }
    val displayLabel = when (tileId) {
        RemoteControlTileId.START_LIVE -> if (isLive) "LIVE $timerText" else "START LIVE"
        RemoteControlTileId.STOP_LIVE -> if (isActiveStream) "STOP $timerText" else "STOP LIVE"
        RemoteControlTileId.MUSIC_TOGGLE -> if (audioSettings.musicEnabled) "MUSIC ON" else "MUSIC OFF"
        RemoteControlTileId.PAUSE_RESUME -> if (isPaused) "RESUME" else "PAUSE"
        RemoteControlTileId.MUTE_MIC -> if (audioSettings.micEnabled) "MIC ON" else "MIC MUTED"
        RemoteControlTileId.TEAM_VOICE_LIVE -> if (audioSettings.teamVoiceToLive) "TEAM UNMUTE" else "TEAM MUTE"
        RemoteControlTileId.CAM_TOGGLE -> if (workspace.cameraEnabled) "CAM ON" else "CAM OFF"
        RemoteControlTileId.BRB_PRIVACY -> if (workspace.brbActive) "BRB ON" else "BRB"
        else -> tileId.shortLabel
    }

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed && !editMode) 0.96f else 1f,
        animationSpec = tween(durationMillis = 75),
        label = "remote_deck_press_scale"
    )
    val effectiveBgColor = if (isPressed && !editMode) {
        Color.White.copy(alpha = 0.16f).compositeOver(bgColor)
    } else {
        bgColor
    }
    val effectiveBorderColor = if (isPressed && !editMode) {
        if (semanticColor == MaterialTheme.colorScheme.onSurface || semanticColor == MaterialTheme.colorScheme.onSurfaceVariant) {
            ZroCobalt
        } else {
            Color.White.copy(alpha = 0.92f)
        }
    } else {
        borderColor
    }

    Surface(
        onClick = { if (!editMode) onClick() },
        interactionSource = interactionSource,
        shape = RoundedCornerShape(8.dp),
        color = effectiveBgColor,
        border = BorderStroke(1.dp, effectiveBorderColor),
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .heightIn(min = if (editMode) 86.dp else 64.dp)
            .testTag("remote_tile_${tileId.name.lowercase()}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = tileId.label,
                tint = semanticColor,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = displayLabel,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                fontFamily = JetBrainsMonoFontFamily,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
            if (editMode) {
                Spacer(modifier = Modifier.height(2.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onMoveUp, modifier = Modifier.size(22.dp)) {
                        Icon(Icons.Rounded.ArrowUpward, contentDescription = "Move earlier", tint = Color.White, modifier = Modifier.size(13.dp))
                    }
                    IconButton(onClick = onMoveDown, modifier = Modifier.size(22.dp)) {
                        Icon(Icons.Rounded.ArrowDownward, contentDescription = "Move later", tint = Color.White, modifier = Modifier.size(13.dp))
                    }
                    IconButton(onClick = onRemove, modifier = Modifier.size(22.dp)) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove button", tint = ZroLiveRed, modifier = Modifier.size(13.dp))
                    }
                }
            }
        }
    }
}

/**
 * Tactile studio button wrapper preserving exact layout/dimensions while adding:
 * - 0.96f smooth press-down scale animation
 * - 1dp bright active border flash + brief surface brighten on touch down
 * - Clean Material ripple effect via Surface interactionSource
 */
@Composable
private fun RemoteTactileSurface(
    onClick: () -> Unit,
    shape: Shape,
    color: Color,
    borderColor: Color,
    highlightBorderColor: Color = ZroCobalt,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.96f else 1f,
        animationSpec = tween(durationMillis = 75),
        label = "remote_tactile_scale"
    )
    val effectiveColor = if (isPressed) {
        Color.White.copy(alpha = 0.14f).compositeOver(color)
    } else {
        color
    }
    val effectiveBorder = if (isPressed) highlightBorderColor else borderColor

    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = shape,
        color = effectiveColor,
        border = BorderStroke(1.dp, effectiveBorder),
        modifier = modifier.graphicsLayer {
            scaleX = pressScale
            scaleY = pressScale
        },
        content = content
    )
}

@Composable
private fun UsbCableStepGuideCard(
    usbState: UsbNetworkInfo,
    isConnected: Boolean,
    onRefreshUsb: () -> Unit
) {
    val badgeColor = when {
        isConnected -> ZroEmerald
        usbState.detected -> ZroEmerald
        else -> ZroAmber
    }
    val badgeText = when {
        isConnected -> "USB Connected"
        usbState.detected -> "USB Ready (${usbState.interfaceName} • ${usbState.localIp})"
        else -> "Waiting for USB..."
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.55f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("usb_cable_step_guide_card")
    ) {
        Column(modifier = Modifier.padding(start = 12.dp, top = 6.dp, end = 4.dp, bottom = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Usb,
                        contentDescription = null,
                        tint = badgeColor,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelLarge,
                        fontFamily = JetBrainsMonoFontFamily,
                        color = badgeColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("usb_status_badge")
                    )
                }
                IconButton(
                    onClick = onRefreshUsb,
                    modifier = Modifier.testTag("usb_refresh_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Refresh USB connection",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Column(
                modifier = Modifier.padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "1. Connect both phones using a Type-C to Type-C (or OTG) cable.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "2. Turn ON USB Tethering on Phone 1 (Gameplay).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "3. Tap 'Start USB Host' on Phone 2 and 'Connect via USB' on Phone 1.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ZeroCopyMirrorSurfacePreview(
    videoWidth: Int = 0,
    videoHeight: Int = 0,
    rotationDeg: Int = 0,
    fillCrop: Boolean = false,
    modifier: Modifier = Modifier
) {
    var activeSurface by remember { mutableStateOf<Surface?>(null) }
    val latestVideoW by rememberUpdatedState(videoWidth)
    val latestVideoH by rememberUpdatedState(videoHeight)
    val latestRot by rememberUpdatedState(rotationDeg)
    val latestFill by rememberUpdatedState(fillCrop)

    fun applyTransform(tv: TextureView) {
        val vw = tv.width
        val vh = tv.height
        val mw = latestVideoW
        val mh = latestVideoH
        if (vw <= 0 || vh <= 0) return
        if (mw <= 0 || mh <= 0) {
            runCatching { tv.setTransform(android.graphics.Matrix()) }
            return
        }
        val matrix = com.example.dualphone.DualMirrorCodecConfig.computeTextureViewTransformMatrix(
            viewW = vw,
            viewH = vh,
            videoW = mw,
            videoH = mh,
            rotationDeg = latestRot,
            fillCrop = latestFill
        )
        runCatching { tv.setTransform(matrix) }
    }

    DisposableEffect(Unit) {
        onDispose {
            DualPhoneEngine.shared.setPreviewDecoderSurface(null)
            runCatching { activeSurface?.release() }
            activeSurface = null
        }
    }

    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                isOpaque = true
                contentDescription = "Live mirrored gameplay preview"
                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    (v as? TextureView)?.let { applyTransform(it) }
                }
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surfaceTexture: SurfaceTexture,
                        width: Int,
                        height: Int
                    ) {
                        runCatching { activeSurface?.release() }
                        val surface = runCatching { Surface(surfaceTexture) }.getOrNull()?.takeIf { it.isValid }
                        activeSurface = surface
                        DualPhoneEngine.shared.setPreviewDecoderSurface(surface)
                        post { applyTransform(this@apply) }
                    }

                    override fun onSurfaceTextureSizeChanged(
                        surfaceTexture: SurfaceTexture,
                        width: Int,
                        height: Int
                    ) {
                        post { applyTransform(this@apply) }
                    }

                    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                        DualPhoneEngine.shared.setPreviewDecoderSurface(null)
                        runCatching { activeSurface?.release() }
                        activeSurface = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
                }
            }
        },
        update = { tv ->
            applyTransform(tv)
            tv.post { applyTransform(tv) }
        },
        modifier = modifier.testTag("zero_copy_mirror_surface_preview")
    )
}

