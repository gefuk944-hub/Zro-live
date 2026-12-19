package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.streaming.ZroStreamingEngine
import coil.compose.AsyncImage
import com.example.data.model.AudioSettings
import com.example.data.model.DeviceTelemetry
import com.example.data.model.LiveBroadcastMode
import com.example.data.model.PerformanceProfile
import com.example.data.model.RtmpTestResult
import com.example.data.model.SmartRecommendation
import com.example.data.model.StreamLifecycleState
import com.example.data.model.StreamPlatform
import com.example.data.model.VideoResolution
import com.example.data.model.StreamRuntimeTelemetry
import com.example.data.model.StreamSettings
import com.example.data.model.StreamVisibility
import com.example.data.model.YouTubeChannelProfile
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.streaming.RtmpPublisher
import com.example.streaming.StreamStateManager
import com.example.streaming.StreamingForegroundService
import com.example.streaming.ZroStreamCoordinator
import com.example.studio.DualLinkState
import com.example.studio.DualPhoneTelemetry
import com.example.studio.SceneSlot
import com.example.studio.StudioWorkspaceState
import com.example.telemetry.AppConnectivitySnapshot
import com.example.telemetry.DeviceTelemetryMonitor
import com.example.ui.components.BrandGradientButton
import com.example.ui.components.ConnectivityStatusBar
import com.example.ui.components.DeviceTempChip
import com.example.ui.components.GlassCard
import com.example.ui.components.LiveStatusBadge
import com.example.ui.components.ProSubpageTopBar
import com.example.ui.components.SectionHeader
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.ZroAmber
import com.example.ui.theme.ZroCobalt
import com.example.ui.theme.ZroEmerald
import com.example.ui.theme.ZroLiveRed

/**
 * Dedicated Live Setup page reached from Home's prominent LIVE SETUP button.
 * Consolidates stream platform, YouTube details, thumbnail, RTMP/key, video quality,
 * connected phone status, camera status, audio setup shortcut, and selected scene.
 */
@Composable
fun LiveSetupScreen(
    streamSettings: StreamSettings,
    audioSettings: AudioSettings,
    streamTelemetry: StreamRuntimeTelemetry,
    dualTelemetry: DualPhoneTelemetry,
    workspace: StudioWorkspaceState,
    onBack: () -> Unit,
    onUpdateStreamSettings: (StreamSettings) -> Unit,
    onUpdateAudioSettings: (AudioSettings) -> Unit = {},
    onPickThumbnail: () -> Unit,
    onClearThumbnail: () -> Unit,
    onSelectScene: (SceneSlot) -> Unit,
    onOpenAudioStudio: () -> Unit,
    onOpenDualPairing: () -> Unit,
    onOpenCameraSettings: () -> Unit,
    onOpenSceneStudio: () -> Unit,
    onStartLive: () -> Unit,
    onStopLive: () -> Unit,
    rtmpTestResult: RtmpTestResult? = null,
    isTestingRtmp: Boolean = false,
    onSaveConfiguration: () -> Unit = {},
    onTestConnection: () -> Unit = {},
    connectivitySnapshot: AppConnectivitySnapshot = AppConnectivitySnapshot(),
    onProbeStunServer: () -> Unit = {},
    onSwitchBroadcastMode: (LiveBroadcastMode) -> Unit = { mode ->
        onUpdateStreamSettings(streamSettings.switchBroadcastMode(mode))
    },
    hasRecoverableSession: Boolean = false,
    onReconnectLive: () -> Unit = onStartLive,
    deviceTelemetry: DeviceTelemetry = DeviceTelemetry(),
    smartRecommendation: SmartRecommendation? = null,
    onApplySmartRecommendation: () -> Unit = {},
    youTubeChannels: List<YouTubeChannelProfile> = emptyList(),
    activeYouTubeChannelId: String = "",
    isYouTubeConnecting: Boolean = false,
    isSettingUpYouTubeStream: Boolean = false,
    onConnectYouTubeChannel: () -> Unit = {},
    onAddAnotherYouTubeChannel: () -> Unit = {},
    onSwitchYouTubeChannel: (String) -> Unit = {},
    onDisconnectYouTubeChannel: (String) -> Unit = {},
    onAutoSetupYouTubeStream: () -> Unit = {},
    onSelectStreamPlatform: (StreamPlatform) -> Unit = { platform ->
        onUpdateStreamSettings(streamSettings.copy(platform = platform))
    }
) {
    val context = LocalContext.current
    val isLive = streamTelemetry.state == StreamLifecycleState.LIVE ||
        streamTelemetry.state == StreamLifecycleState.PAUSED ||
        streamTelemetry.state == StreamLifecycleState.CONNECTING ||
        streamTelemetry.state == StreamLifecycleState.CONNECTED ||
        streamTelemetry.state == StreamLifecycleState.SENDING_VIDEO ||
        streamTelemetry.state == StreamLifecycleState.RECONNECTING
    val isYouTubeMode = streamSettings.platform == StreamPlatform.YOUTUBE
    val activeYouTubeChannel = youTubeChannels.firstOrNull { it.channelId == activeYouTubeChannelId }

    var showStreamKey by remember { mutableStateOf(false) }
    var showShortsStreamKey by remember { mutableStateOf(false) }
    val (dualLiveSupported, dualLiveStatusNote) = remember(context) {
        StreamingForegroundService.checkDualLiveSupport(context)
    }

    val keyLooksLikeUrl = RtmpPublisher.looksLikeUrl(streamSettings.streamKey)
    val configValidation = RtmpPublisher.validateConfig(
        primaryUrl = streamSettings.effectivePrimaryServerUrl(),
        backupUrl = streamSettings.effectiveBackupServerUrl(),
        streamKey = streamSettings.streamKey
    )
    val configValidationError = if (configValidation.valid) null else configValidation.errorMessage
    // Honest status: NEVER show fake READY/LIVE while offline; show actual streamTelemetry.state!
    val effectiveBadgeState = streamTelemetry.state
    val showTimer = streamTelemetry.state == StreamLifecycleState.LIVE ||
        streamTelemetry.state == StreamLifecycleState.PAUSED

    val liveTimerState by StreamStateManager.state.collectAsStateWithLifecycle()
    val liveTimer = if (liveTimerState.isStreaming || isLive) {
        liveTimerState.formattedDuration
    } else {
        ZroStreamCoordinator.formatDuration(streamTelemetry.durationSec)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        ProSubpageTopBar(
            title = "Live Setup",
            subtitle = "Broadcast destination, quality & sources",
            onBack = onBack,
            backTestTag = "live_setup_back_button",
            trailing = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DeviceTempChip(
                        tempText = DeviceTelemetryMonitor.formatTemperature(deviceTelemetry),
                        isOverheating = deviceTelemetry.isOverheating || streamTelemetry.thermalThrottled
                    )
                    LiveStatusBadge(
                        isLive = streamTelemetry.state == StreamLifecycleState.LIVE,
                        isPaused = streamTelemetry.state == StreamLifecycleState.PAUSED,
                        isReconnecting = streamTelemetry.state == StreamLifecycleState.RECONNECTING,
                        brbActive = workspace.brbActive,
                        lifecycleState = effectiveBadgeState,
                        durationText = if (showTimer) liveTimer else ""
                    )
                }
            }
        )

        val setupListState = androidx.compose.foundation.lazy.rememberLazyListState()
        androidx.compose.runtime.LaunchedEffect(setupListState) {
            androidx.compose.runtime.snapshotFlow { setupListState.isScrollInProgress }
                .collect { scrolling ->
                    ZroStreamCoordinator.setUiScrollInProgress(scrolling)
                }
        }
        androidx.compose.runtime.DisposableEffect(Unit) {
            onDispose { ZroStreamCoordinator.setUiScrollInProgress(false) }
        }

        LazyColumn(
            state = setupListState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .testTag("live_setup_list"),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 0. Separate Network / Server / Streaming Connectivity Status
            item(key = "live_setup_connectivity") {
                ConnectivityStatusBar(
                    snapshot = connectivitySnapshot,
                    onCheckConnectivity = onProbeStunServer,
                    showStunDetail = true
                )
            }

            // 1. Live Broadcast Mode (16:9 Live / Shorts Live / Dual Live)
            item(key = "live_setup_broadcast_mode") {
                GlassCard {
                    SectionHeader(
                        title = "Live Broadcast Mode",
                        subtitle = "${streamSettings.broadcastMode.label} • ${streamSettings.effectiveResolutionDisplay()} • Saved per mode"
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        LiveBroadcastMode.entries.forEach { mode ->
                            val selected = streamSettings.broadcastMode == mode
                            FilterChip(
                                selected = selected,
                                onClick = { onSwitchBroadcastMode(mode) },
                                label = {
                                    Text(
                                        text = mode.shortLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = ZroCobalt.copy(alpha = 0.24f),
                                    selectedLabelColor = Color.White
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("live_mode_${mode.name.lowercase()}")
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = streamSettings.broadcastMode.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (streamSettings.broadcastMode == LiveBroadcastMode.DUAL_LIVE) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = (if (dualLiveSupported) ZroEmerald else ZroLiveRed).copy(alpha = 0.14f),
                            border = BorderStroke(
                                1.dp,
                                (if (dualLiveSupported) ZroEmerald else ZroLiveRed).copy(alpha = 0.5f)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("dual_live_support_banner")
                        ) {
                            Text(
                                text = if (dualLiveSupported) {
                                    "Dual Encoder Ready: $dualLiveStatusNote"
                                } else {
                                    "Dual Live Unavailable: $dualLiveStatusNote"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (dualLiveSupported) ZroEmerald else ZroLiveRed,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }

            // 1a. Mutually Exclusive Stream Destination Mode Toggle (YouTube Channel vs Custom RTMP)
            item(key = "live_setup_destination_mode_toggle") {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("live_setup_destination_tabs")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val tabs = listOf(
                            Triple(StreamPlatform.YOUTUBE, "YouTube Channel", "live_setup_tab_youtube"),
                            Triple(StreamPlatform.CUSTOM_RTMP, "Custom RTMP", "live_setup_tab_custom_rtmp")
                        )
                        tabs.forEach { (platformOption, title, tag) ->
                            val selected = streamSettings.platform == platformOption
                            Surface(
                                onClick = { onSelectStreamPlatform(platformOption) },
                                shape = RoundedCornerShape(9.dp),
                                color = if (selected) ZroCobalt else Color.Transparent,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag(tag)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = if (platformOption == StreamPlatform.YOUTUBE) Icons.Rounded.Tv else Icons.Rounded.Link,
                                        contentDescription = title,
                                        tint = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = title,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (isYouTubeMode) {
                // 1b. Direct Multi-Channel YouTube Connect & 1-Tap Auto Stream Setup (Privacy: NO channel email displayed)
                item(key = "live_setup_youtube_connect") {
                    GlassCard(
                        accentBorder = if (youTubeChannels.isNotEmpty()) ZroCobalt.copy(alpha = 0.65f) else null
                    ) {
                        SectionHeader(
                            title = "YouTube Channel Quick Connect",
                            subtitle = if (youTubeChannels.isEmpty()) {
                                "Connect your YouTube channel — press Start Live with zero manual keys"
                            } else {
                                "${youTubeChannels.size} channel(s) linked • Ultra-low latency auto-setup"
                            }
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        if (youTubeChannels.isEmpty()) {
                            Button(
                                onClick = onConnectYouTubeChannel,
                                enabled = !isYouTubeConnecting,
                                colors = ButtonDefaults.buttonColors(containerColor = ZroLiveRed, contentColor = Color.White),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("yt_connect_channel_btn")
                            ) {
                                if (isYouTubeConnecting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = Color.White
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Connecting YouTube...")
                                } else {
                                    Icon(Icons.Rounded.Tv, contentDescription = "Connect YouTube", modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Connect YouTube Channel", fontWeight = FontWeight.SemiBold)
                                }
                            }
                        } else {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                items(youTubeChannels, key = { it.channelId }) { ch ->
                                    val isActive = ch.channelId == activeYouTubeChannelId
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (isActive) ZroCobalt.copy(alpha = 0.18f) else MaterialTheme.colorScheme.surfaceContainerLow,
                                        border = BorderStroke(
                                            1.dp,
                                            if (isActive) ZroCobalt else MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)
                                        ),
                                        modifier = Modifier
                                            .clickable { onSwitchYouTubeChannel(ch.channelId) }
                                            .testTag("yt_channel_chip_${ch.channelId}")
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            if (ch.thumbnailUrl.isNotBlank()) {
                                                AsyncImage(
                                                    model = ch.thumbnailUrl,
                                                    contentDescription = ch.channelTitle,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier
                                                        .size(30.dp)
                                                        .clip(CircleShape)
                                                )
                                            } else {
                                                Icon(
                                                    imageVector = Icons.Rounded.Tv,
                                                    contentDescription = ch.channelTitle,
                                                    tint = ZroCobalt,
                                                    modifier = Modifier.size(22.dp)
                                                )
                                            }
                                            Column {
                                                Text(
                                                    text = ch.channelTitle,
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = Color.White,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                val subtitle = listOfNotNull(
                                                    ch.channelHandle.takeIf { it.isNotBlank() },
                                                    ch.subscriberCountText.takeIf { it.isNotBlank() }
                                                ).joinToString(" • ").ifBlank {
                                                    if (isActive) "Selected • Tap to deselect" else "Tap to select"
                                                }
                                                Text(
                                                    text = subtitle,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = if (isActive) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if (activeYouTubeChannel == null) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Select a YouTube channel above before starting live.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ZroAmber,
                                    modifier = Modifier.testTag("yt_select_channel_hint")
                                )
                            }

                            Spacer(modifier = Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = onAutoSetupYouTubeStream,
                                    enabled = !isSettingUpYouTubeStream && !isYouTubeConnecting && activeYouTubeChannel != null,
                                    colors = ButtonDefaults.buttonColors(containerColor = ZroCobalt, contentColor = Color.White),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .weight(1.3f)
                                        .heightIn(min = 48.dp)
                                        .testTag("yt_auto_setup_btn")
                                ) {
                                    if (isSettingUpYouTubeStream) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(15.dp),
                                            strokeWidth = 2.dp,
                                            color = Color.White
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Setting up...")
                                    } else {
                                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Auto-Setup Stream", maxLines = 1)
                                    }
                                }
                                OutlinedButton(
                                    onClick = onAddAnotherYouTubeChannel,
                                    enabled = !isYouTubeConnecting,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("yt_add_channel_btn")
                                ) {
                                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Add Channel", maxLines = 1)
                                }
                            }
                        }

                        // Compact YouTube readiness & runtime status (no manual RTMP URL/Key inputs)
                        Spacer(modifier = Modifier.height(10.dp))
                        val ytStatusAccent = when {
                            streamTelemetry.errorMessage != null -> ZroLiveRed
                            isLive -> ZroLiveRed
                            activeYouTubeChannel != null -> ZroEmerald
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, ytStatusAccent.copy(alpha = 0.45f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("live_setup_youtube_status_card")
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "YOUTUBE LIVE STATUS",
                                        fontSize = 10.sp,
                                        fontFamily = JetBrainsMonoFontFamily,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = when {
                                            isSettingUpYouTubeStream -> "PREPARING"
                                            isLive -> effectiveBadgeState.displayLabel
                                            activeYouTubeChannel != null -> "CHANNEL LINKED"
                                            else -> "NOT LINKED"
                                        },
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = JetBrainsMonoFontFamily,
                                        color = ytStatusAccent
                                    )
                                }
                                Text(
                                    text = streamTelemetry.errorMessage
                                        ?: when {
                                            isSettingUpYouTubeStream -> "Creating ultra-low latency YouTube broadcast & binding stream…"
                                            activeYouTubeChannel != null ->
                                                "Ready to stream on ${activeYouTubeChannel.channelTitle} — tap START LIVE to go live automatically."
                                            else -> "Connect a YouTube channel above, then tap START LIVE."
                                        },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (streamTelemetry.errorMessage != null) ZroLiveRed else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (!isLive && (streamTelemetry.errorMessage != null || hasRecoverableSession)) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Button(
                                        onClick = onReconnectLive,
                                        colors = ButtonDefaults.buttonColors(containerColor = ZroAmber, contentColor = Color.Black),
                                        shape = RoundedCornerShape(6.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("live_setup_reconnect_btn")
                                    ) {
                                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Reconnect Same Live Session", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                // 2. Manual Stream Destination (Custom RTMP URL + Stream Key)
                item(key = "live_setup_rtmp_destination") {
                    GlassCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            SectionHeader(
                                title = "Stream Connection (RTMP)",
                                subtitle = if (configValidationError == null) {
                                    "Configured • Key ${RtmpPublisher.maskStreamKey(streamSettings.streamKey)}"
                                } else {
                                    "Enter your manual RTMP URL and Stream Key"
                                }
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse("https://studio.youtube.com"))
                                    )
                                }
                            },
                            shape = RoundedCornerShape(6.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier
                                .height(28.dp)
                                .testTag("open_youtube_studio_btn")
                        ) {
                            Icon(
                                Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = "Open YouTube Studio",
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("YT Studio", fontSize = 10.sp)
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    val urlTypoSuggestion = remember(streamSettings.rtmpUrl) {
                        RtmpPublisher.suggestCorrectedRtmpUrl(streamSettings.rtmpUrl)
                    }
                    val urlValidationError = remember(streamSettings.rtmpUrl) {
                        if (streamSettings.rtmpUrl.isNotBlank()) {
                            RtmpPublisher.validateServerUrl(streamSettings.rtmpUrl, "Stream RTMP URL")
                        } else {
                            null
                        }
                    }
                    OutlinedTextField(
                        value = streamSettings.rtmpUrl,
                        onValueChange = { onUpdateStreamSettings(streamSettings.copy(rtmpUrl = it)) },
                        label = { Text("Stream RTMP URL") },
                        placeholder = { Text("rtmp:// or rtmps:// ingest server URL", fontSize = 12.sp) },
                        isError = urlValidationError != null,
                        supportingText = {
                            val effective = streamSettings.effectivePrimaryServerUrl()
                            when {
                                urlValidationError != null -> Text(
                                    text = urlValidationError,
                                    color = ZroLiveRed,
                                    fontSize = 11.sp
                                )
                                effective.isNotBlank() -> Text(
                                    text = "Server: $effective",
                                    fontSize = 10.sp,
                                    fontFamily = JetBrainsMonoFontFamily
                                )
                                else -> Text(
                                    text = "Paste your RTMP / RTMPS server URL (not auto-filled)",
                                    fontSize = 10.sp,
                                    fontFamily = JetBrainsMonoFontFamily
                                )
                            }
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("live_setup_primary_url_input")
                    )
                    if (urlTypoSuggestion != null) {
                        Spacer(modifier = Modifier.height(4.dp))
                        OutlinedButton(
                            onClick = { onUpdateStreamSettings(streamSettings.copy(rtmpUrl = urlTypoSuggestion)) },
                            shape = RoundedCornerShape(6.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("live_setup_fix_url_typo_btn")
                        ) {
                            Text(
                                text = "Fix typo → $urlTypoSuggestion",
                                fontSize = 11.sp,
                                fontFamily = JetBrainsMonoFontFamily,
                                color = ZroAmber
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = streamSettings.streamKey,
                        onValueChange = { onUpdateStreamSettings(streamSettings.copy(streamKey = it)) },
                        label = { Text("Stream Key") },
                        placeholder = { Text("Paste secret stream key", fontSize = 12.sp) },
                        isError = keyLooksLikeUrl,
                        supportingText = {
                            when {
                                keyLooksLikeUrl -> Text(
                                    text = "That looks like a Server URL, not a Stream Key.",
                                    color = ZroLiveRed,
                                    fontSize = 11.sp
                                )
                                streamSettings.streamKey.isNotBlank() -> Text(
                                    text = "Protected & masked (${RtmpPublisher.maskStreamKey(streamSettings.streamKey)})",
                                    fontSize = 10.sp,
                                    fontFamily = JetBrainsMonoFontFamily
                                )
                                else -> Text(
                                    text = "Enter only your secret Stream Key (kept masked).",
                                    fontSize = 10.sp
                                )
                            }
                        },
                        singleLine = true,
                        visualTransformation = if (showStreamKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(
                                onClick = { showStreamKey = !showStreamKey },
                                modifier = Modifier.testTag("live_setup_toggle_key_visibility")
                            ) {
                                Icon(
                                    imageVector = if (showStreamKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showStreamKey) "Hide stream key" else "Show stream key"
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("live_setup_stream_key_input")
                    )

                    // Secondary Shorts 9:16 RTMP destination when Dual Live is selected
                    if (streamSettings.broadcastMode == LiveBroadcastMode.DUAL_LIVE) {
                        Spacer(modifier = Modifier.height(10.dp))
                        val shortsUrlError = remember(streamSettings.shortsRtmpUrl) {
                            if (streamSettings.shortsRtmpUrl.isNotBlank()) {
                                RtmpPublisher.validateServerUrl(streamSettings.shortsRtmpUrl, "Shorts RTMP URL")
                            } else null
                        }
                        val shortsKeyLooksLikeUrl = RtmpPublisher.looksLikeUrl(streamSettings.shortsStreamKey)
                        OutlinedTextField(
                            value = streamSettings.shortsRtmpUrl,
                            onValueChange = { onUpdateStreamSettings(streamSettings.copy(shortsRtmpUrl = it)) },
                            label = { Text("Shorts 9:16 RTMP URL (Dual Live)") },
                            placeholder = { Text("rtmp://a.rtmp.youtube.com/live2 (leave blank to reuse primary)", fontSize = 11.sp) },
                            isError = shortsUrlError != null,
                            supportingText = {
                                Text(
                                    text = shortsUrlError ?: "Secondary vertical 9:16 RTMP ingest server",
                                    color = if (shortsUrlError != null) ZroLiveRed else MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 10.sp
                                )
                            },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("live_setup_shorts_url_input")
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedTextField(
                            value = streamSettings.shortsStreamKey,
                            onValueChange = { onUpdateStreamSettings(streamSettings.copy(shortsStreamKey = it)) },
                            label = { Text("Shorts 9:16 Stream Key (Dual Live)") },
                            placeholder = { Text("Paste separate YouTube Shorts Live stream key", fontSize = 11.sp) },
                            isError = shortsKeyLooksLikeUrl,
                            supportingText = {
                                Text(
                                    text = when {
                                        shortsKeyLooksLikeUrl -> "That looks like a URL, not a Stream Key."
                                        streamSettings.shortsStreamKey.isNotBlank() ->
                                            "Protected & masked (${RtmpPublisher.maskStreamKey(streamSettings.shortsStreamKey)})"
                                        else -> "Required for simultaneous 9:16 Shorts stream (kept masked)."
                                    },
                                    color = if (shortsKeyLooksLikeUrl) ZroLiveRed else MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 10.sp
                                )
                            },
                            singleLine = true,
                            visualTransformation = if (showShortsStreamKey) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(
                                    onClick = { showShortsStreamKey = !showShortsStreamKey },
                                    modifier = Modifier.testTag("live_setup_toggle_shorts_key_visibility")
                                ) {
                                    Icon(
                                        imageVector = if (showShortsStreamKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = if (showShortsStreamKey) "Hide shorts stream key" else "Show shorts stream key"
                                    )
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("live_setup_shorts_key_input")
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    // Save Configuration & Optional Test Connection actions
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onSaveConfiguration,
                            colors = ButtonDefaults.buttonColors(containerColor = ZroCobalt, contentColor = Color.White),
                            shape = RoundedCornerShape(6.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("live_setup_save_config_btn")
                        ) {
                            Icon(Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(modifier = Modifier.width(5.dp))
                            Text("Save Config", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        OutlinedButton(
                            onClick = onTestConnection,
                            enabled = !isTestingRtmp,
                            shape = RoundedCornerShape(6.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("live_setup_test_connection_btn")
                        ) {
                            if (isTestingRtmp) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Rounded.NetworkCheck, contentDescription = null, modifier = Modifier.size(15.dp))
                            }
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(if (isTestingRtmp) "Testing…" else "Test Connection", fontSize = 12.sp)
                        }
                    }
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "Test Connection is optional — you can press Start Live directly.",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    // Test Connection Result Banner
                    if (rtmpTestResult != null && !rtmpTestResult.inProgress) {
                        Spacer(modifier = Modifier.height(8.dp))
                        val passed = rtmpTestResult.success == true
                        val accent = if (passed) ZroEmerald else ZroLiveRed
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = accent.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, accent.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("live_setup_test_result_card")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = if (passed) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = accent,
                                    modifier = Modifier.size(16.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (passed) "Connection Test Passed" else "Connection Test Failed",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = accent,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = rtmpTestResult.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.White
                                    )
                                }
                            }
                        }
                    }

                    // Real Connection & Encoder Status Strip
                    Spacer(modifier = Modifier.height(8.dp))
                    val statusAccent = when (effectiveBadgeState) {
                        StreamLifecycleState.LIVE -> ZroLiveRed
                        StreamLifecycleState.CONNECTED, StreamLifecycleState.SENDING_VIDEO -> ZroCobalt
                        StreamLifecycleState.READY -> ZroEmerald
                        StreamLifecycleState.CONNECTING, StreamLifecycleState.RECONNECTING, StreamLifecycleState.PAUSED -> ZroAmber
                        StreamLifecycleState.ERROR -> ZroLiveRed
                        StreamLifecycleState.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, statusAccent.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("live_setup_connection_status_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "CONNECTION & ENCODER",
                                    fontSize = 10.sp,
                                    fontFamily = JetBrainsMonoFontFamily,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = effectiveBadgeState.displayLabel,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = JetBrainsMonoFontFamily,
                                    color = statusAccent
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = "Video: ${if (streamTelemetry.videoEncoderReady) "ACTIVE (${streamTelemetry.actualFps}fps)" else "STANDBY"}",
                                    fontSize = 10.sp,
                                    fontFamily = JetBrainsMonoFontFamily,
                                    color = if (streamTelemetry.videoEncoderReady) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "Audio: ${if (streamTelemetry.audioEncoderReady) "ACTIVE (AAC)" else "STANDBY"}",
                                    fontSize = 10.sp,
                                    fontFamily = JetBrainsMonoFontFamily,
                                    color = if (streamTelemetry.audioEncoderReady) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (streamTelemetry.totalFrames > 0L) {
                                    Text(
                                        text = "${streamTelemetry.actualBitrateKbps} kbps",
                                        fontSize = 10.sp,
                                        fontFamily = JetBrainsMonoFontFamily,
                                        color = Color.White
                                    )
                                }
                            }
                            val detailText = streamTelemetry.errorMessage
                                ?: streamTelemetry.statusDetail.ifBlank {
                                    if (configValidationError == null) {
                                        "Server: ${streamSettings.effectivePrimaryServerUrl()}"
                                    } else {
                                        configValidationError
                                    }
                                }
                            Text(
                                text = detailText,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (streamTelemetry.errorMessage != null) ZroLiveRed else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (!isLive && (streamTelemetry.errorMessage != null || hasRecoverableSession)) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Button(
                                    onClick = onReconnectLive,
                                    colors = ButtonDefaults.buttonColors(containerColor = ZroAmber, contentColor = Color.Black),
                                    shape = RoundedCornerShape(6.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("live_setup_reconnect_btn")
                                ) {
                                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Reconnect Same Live Session", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }
            }

            // 2. Title, Description, Visibility & Thumbnail
            item(key = "live_setup_stream_details") {
                GlassCard {
                    SectionHeader(title = "Stream Details")
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = streamSettings.streamTitle,
                        onValueChange = { onUpdateStreamSettings(streamSettings.copy(streamTitle = it)) },
                        label = { Text("Stream Title") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("live_setup_title_input")
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = streamSettings.streamDescription,
                        onValueChange = { onUpdateStreamSettings(streamSettings.copy(streamDescription = it)) },
                        label = { Text("Description") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        StreamVisibility.entries.forEach { vis ->
                            FilterChip(
                                selected = streamSettings.visibility == vis,
                                onClick = { onUpdateStreamSettings(streamSettings.copy(visibility = vis)) },
                                label = { Text(vis.label, style = MaterialTheme.typography.labelSmall) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = ZroCobalt.copy(alpha = 0.22f),
                                    selectedLabelColor = Color.White
                                ),
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 88.dp, height = 50.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                .clickable(onClick = onPickThumbnail),
                            contentAlignment = Alignment.Center
                        ) {
                            if (!streamSettings.thumbnailUri.isNullOrBlank()) {
                                AsyncImage(
                                    model = streamSettings.thumbnailUri,
                                    contentDescription = "Stream thumbnail",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Image,
                                    contentDescription = "Select thumbnail",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Stream Thumbnail", style = MaterialTheme.typography.labelLarge, color = Color.White)
                            Text(
                                text = if (streamSettings.thumbnailUri != null) "Custom image selected" else "Optional 16:9 cover image",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(
                            onClick = onPickThumbnail,
                            shape = RoundedCornerShape(6.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("live_setup_pick_thumbnail_btn")
                        ) {
                            Text(if (streamSettings.thumbnailUri != null) "Change" else "Choose")
                        }
                        if (streamSettings.thumbnailUri != null) {
                            OutlinedButton(
                                onClick = onClearThumbnail,
                                shape = RoundedCornerShape(6.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text("Clear")
                            }
                        }
                    }
                }
            }

            // 3. Video Quality (720p / 1080p / 1440p / 4K • 30 / 60 / 90 FPS • 1.0–20.0+ Mbps unlocked)
            item(key = "live_setup_video_encoder") {
                val maxSupportedBitrate = remember(deviceTelemetry, streamSettings.lowDataMode) {
                    DeviceTelemetryMonitor.maxAllowedBitrateKbps(
                        telemetry = deviceTelemetry,
                        profile = PerformanceProfile.PERFORMANCE,
                        lowRamMode = deviceTelemetry.isLowRamDevice,
                        lowDataMode = streamSettings.lowDataMode
                    ).coerceIn(DeviceTelemetryMonitor.UNLOCKED_MAX_BITRATE_KBPS, DeviceTelemetryMonitor.MAX_PLATFORM_BITRATE_KBPS)
                }
                GlassCard {
                    SectionHeader(
                        title = "Video Encoder (${streamSettings.broadcastMode.shortLabel})",
                        subtitle = "${streamSettings.effectiveResolutionDisplay()} • ${streamSettings.fps} FPS • ${"%.1f".format(streamSettings.bitrateKbps / 1000f)} Mbps"
                    )
                    if (smartRecommendation != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = ZroEmerald.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, ZroEmerald.copy(alpha = 0.45f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("live_setup_smart_recommend_card")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "AUTO-RECOMMENDED: ${smartRecommendation.resolution.shortLabel} • ${smartRecommendation.fps} FPS • ${"%.1f".format(smartRecommendation.bitrateKbps / 1000f)} Mbps",
                                        fontSize = 10.sp,
                                        fontFamily = JetBrainsMonoFontFamily,
                                        fontWeight = FontWeight.Bold,
                                        color = ZroEmerald
                                    )
                                    Text(
                                        text = smartRecommendation.rationale,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                OutlinedButton(
                                    onClick = onApplySmartRecommendation,
                                    shape = RoundedCornerShape(6.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("live_setup_apply_smart_btn")
                                ) {
                                    Text("Apply", fontSize = 11.sp, color = Color.White)
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    val mainResolutions = listOf(
                        VideoResolution.P720,
                        VideoResolution.P1080,
                        VideoResolution.P1440,
                        VideoResolution.P2160
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        mainResolutions.forEach { res ->
                            val hwOk = DeviceTelemetryMonitor.supportsResolutionAndFps(deviceTelemetry, res, 30)
                            FilterChip(
                                selected = streamSettings.resolution == res,
                                enabled = hwOk && !isLive,
                                onClick = {
                                    val safeFps = if (DeviceTelemetryMonitor.supportsResolutionAndFps(deviceTelemetry, res, streamSettings.fps)) {
                                        streamSettings.fps
                                    } else if (DeviceTelemetryMonitor.supportsResolutionAndFps(deviceTelemetry, res, 60)) {
                                        60
                                    } else {
                                        30
                                    }
                                    onUpdateStreamSettings(streamSettings.copy(resolution = res, fps = safeFps))
                                },
                                label = {
                                    Text(
                                        text = if (hwOk) res.shortLabel else "${res.shortLabel} N/A",
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = ZroCobalt.copy(alpha = 0.22f),
                                    selectedLabelColor = Color.White
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("live_setup_res_${res.name.lowercase()}")
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(30, 60, 90).forEach { fps ->
                            val fpsSupported = DeviceTelemetryMonitor.supportsResolutionAndFps(
                                deviceTelemetry,
                                streamSettings.resolution,
                                fps
                            )
                            FilterChip(
                                selected = streamSettings.fps == fps,
                                enabled = fpsSupported && !isLive,
                                onClick = { onUpdateStreamSettings(streamSettings.copy(fps = fps)) },
                                label = {
                                    Text(
                                        text = if (fpsSupported) "$fps FPS" else "$fps (4K Max 60)",
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = ZroCobalt.copy(alpha = 0.22f),
                                    selectedLabelColor = Color.White
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("live_setup_fps_$fps")
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    var customBitrateText by remember(streamSettings.bitrateKbps) {
                        mutableStateOf(String.format(java.util.Locale.US, "%.1f", streamSettings.bitrateKbps / 1000f))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Video Bitrate (1.0 – ${"%.1f".format(maxSupportedBitrate / 1000f)} Mbps)",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "${"%.1f".format(streamSettings.bitrateKbps / 1000f)} Mbps (${streamSettings.bitrateKbps} kbps)",
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = JetBrainsMonoFontFamily,
                            color = Color.White
                        )
                    }
                    Slider(
                        value = streamSettings.bitrateKbps.coerceIn(1000, maxSupportedBitrate).toFloat(),
                        onValueChange = { kbps ->
                            onUpdateStreamSettings(
                                streamSettings.copy(bitrateKbps = ((kbps / 500f).toInt() * 500).coerceIn(1000, maxSupportedBitrate))
                            )
                        },
                        valueRange = 1000f..maxSupportedBitrate.toFloat(),
                        enabled = !isLive,
                        colors = SliderDefaults.colors(thumbColor = ZroCobalt, activeTrackColor = ZroCobalt),
                        modifier = Modifier.testTag("setup_video_bitrate_slider")
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = customBitrateText,
                            onValueChange = { customBitrateText = it },
                            label = { Text("Custom Bitrate (Mbps or kbps)") },
                            placeholder = { Text("e.g. 8.5 or 16000") },
                            singleLine = true,
                            enabled = !isLive,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("setup_custom_bitrate_input")
                        )
                        OutlinedButton(
                            onClick = {
                                val parsed = ZroStreamingEngine.parseCustomBitrateInputKbps(customBitrateText)
                                if (parsed != null) {
                                    val clamped = parsed.coerceIn(1000, maxSupportedBitrate)
                                    onUpdateStreamSettings(streamSettings.copy(bitrateKbps = clamped))
                                    customBitrateText = String.format(java.util.Locale.US, "%.1f", clamped / 1000f)
                                }
                            },
                            enabled = !isLive,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                            modifier = Modifier.testTag("setup_custom_bitrate_apply_btn")
                        ) {
                            Text("Set", fontFamily = JetBrainsMonoFontFamily)
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Audio Bitrate (AAC-LC • 48 kHz Stereo)",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "${audioSettings.clampedAudioBitrateKbps()} kbps",
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = JetBrainsMonoFontFamily,
                            color = ZroCobalt
                        )
                    }
                    Slider(
                        value = audioSettings.clampedAudioBitrateKbps().toFloat(),
                        onValueChange = { raw ->
                            val stepped = ((raw / 8f).toInt() * 8).coerceIn(
                                AudioSettings.MIN_AUDIO_BITRATE_KBPS,
                                AudioSettings.MAX_AUDIO_BITRATE_KBPS
                            )
                            onUpdateAudioSettings(audioSettings.copy(audioBitrateKbps = stepped))
                        },
                        valueRange = AudioSettings.MIN_AUDIO_BITRATE_KBPS.toFloat()..AudioSettings.MAX_AUDIO_BITRATE_KBPS.toFloat(),
                        enabled = !isLive,
                        colors = SliderDefaults.colors(thumbColor = ZroCobalt, activeTrackColor = ZroCobalt),
                        modifier = Modifier.testTag("setup_audio_bitrate_slider")
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AudioSettings.AUDIO_BITRATE_PRESETS.forEach { presetKbps ->
                            FilterChip(
                                selected = audioSettings.clampedAudioBitrateKbps() == presetKbps,
                                onClick = {
                                    if (!isLive) {
                                        onUpdateAudioSettings(audioSettings.copy(audioBitrateKbps = presetKbps))
                                    }
                                },
                                enabled = !isLive,
                                label = {
                                    Text(
                                        text = "${presetKbps}k",
                                        fontFamily = JetBrainsMonoFontFamily,
                                        fontSize = 11.sp
                                    )
                                },
                                modifier = Modifier.testTag("setup_audio_bitrate_chip_$presetKbps")
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Hardware: ${deviceTelemetry.hardwareAvcEncoderName} • Temp: ${DeviceTelemetryMonitor.formatTemperature(deviceTelemetry)} • Auto thermal step-down active",
                        fontSize = 10.sp,
                        fontFamily = JetBrainsMonoFontFamily,
                        color = if (deviceTelemetry.isOverheating) ZroAmber else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // 4. Connected Sources & Subpage Shortcuts
            item(key = "live_setup_connected_sources") {
                GlassCard {
                    SectionHeader(title = "Connected Sources & Scene")
                    Spacer(modifier = Modifier.height(8.dp))

                    val phoneConnected = dualTelemetry.linkState == DualLinkState.CONNECTED
                    SetupStatusRow(
                        icon = Icons.Rounded.PhoneAndroid,
                        label = "Gameplay Phone Link",
                        value = if (phoneConnected) "${dualTelemetry.connectedDeviceName} (${dualTelemetry.latencyMs} ms)" else dualTelemetry.role.label,
                        accent = if (phoneConnected) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
                        onClick = onOpenDualPairing,
                        testTag = "live_setup_dual_row"
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    SetupStatusRow(
                        icon = Icons.Rounded.Videocam,
                        label = "Facecam / Camera",
                        value = if (workspace.cameraEnabled) "ON • ${workspace.cameraSourceMode.label}" else "OFF",
                        accent = if (workspace.cameraEnabled) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
                        onClick = onOpenCameraSettings,
                        testTag = "live_setup_camera_row"
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    SetupStatusRow(
                        icon = Icons.Rounded.GraphicEq,
                        label = "Audio Setup",
                        value = "${audioSettings.clampedAudioBitrateKbps()} kbps • Master ${(audioSettings.masterVolume * 100).toInt()}% • Team ${if (audioSettings.teamVoiceToLive) "LIVE" else "MUTED"}",
                        accent = if (audioSettings.micEnabled) ZroEmerald else ZroAmber,
                        onClick = onOpenAudioStudio,
                        testTag = "live_setup_audio_row"
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    SetupStatusRow(
                        icon = Icons.Rounded.Layers,
                        label = "Active Scene",
                        value = "${workspace.activeScene.name} (${workspace.activeScene.layers.size} sources)",
                        accent = ZroCobalt,
                        onClick = onOpenSceneStudio,
                        testTag = "live_setup_scene_row"
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SceneSlot.entries.forEach { slot ->
                            val selected = workspace.activeSceneSlot == slot
                            Surface(
                                onClick = { onSelectScene(slot) },
                                shape = RoundedCornerShape(6.dp),
                                color = if (selected) ZroCobalt.copy(alpha = 0.22f) else MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) ZroCobalt else MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = slot.shortLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Fixed bottom Start / Stop Live action dock
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                val canStartLive = isLive || !isYouTubeMode || activeYouTubeChannel != null
                BrandGradientButton(
                    text = when {
                        streamTelemetry.state == StreamLifecycleState.LIVE -> "STOP LIVE • $liveTimer"
                        streamTelemetry.state == StreamLifecycleState.PAUSED -> "STOP LIVE (PAUSED • $liveTimer)"
                        isLive -> "CONNECTING… • STOP"
                        isYouTubeMode && activeYouTubeChannel == null -> "SELECT CHANNEL TO START"
                        else -> "START LIVE"
                    },
                    icon = if (isLive) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                    enabled = canStartLive,
                    destructive = isLive,
                    onClick = if (isLive) onStopLive else onStartLive,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("live_setup_start_live_button")
                )
            }
        }
    }
}

@Composable
private fun SetupStatusRow(
    icon: ImageVector,
    label: String,
    value: String,
    accent: Color,
    onClick: () -> Unit,
    testTag: String
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = label, tint = accent, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelLarge, color = Color.White)
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = "Open $label",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
