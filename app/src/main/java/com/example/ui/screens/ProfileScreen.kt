package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Login
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.data.model.ProfileUiState
import com.example.data.model.YouTubeChannelProfile
import com.example.ui.components.GlassCard
import com.example.ui.components.ProSubpageTopBar
import com.example.ui.components.SectionHeader
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.ZroCobalt
import com.example.ui.theme.ZroEmerald
import com.example.ui.theme.ZroLiveRed
import java.text.DateFormat
import java.util.Date

/**
 * Dedicated Profile & Cloud Backup Screen.
 * - Guests enter & stream immediately without forced login; login lives cleanly here.
 * - Privacy rule: Displays ONLY the Backup Gmail used for profile backup; NEVER displays YouTube channel emails.
 * - Permanent Secret Profile ID is masked by default with tap-to-reveal + copy controls and device session lock.
 */
@Composable
fun ProfileScreen(
    profileState: ProfileUiState,
    connectedChannels: List<YouTubeChannelProfile>,
    activeChannelId: String,
    onSignInWithGoogle: () -> Unit,
    onSignOut: () -> Unit,
    onBackupNow: () -> Unit,
    onRestoreBackup: () -> Unit,
    onNotifyCopied: (String) -> Unit,
    onOpenLiveSetup: () -> Unit,
    onDisconnectYouTubeChannel: (String) -> Unit = {},
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var revealSecretId by remember { mutableStateOf(false) }
    var channelPendingRemoval by remember { mutableStateOf<YouTubeChannelProfile?>(null) }

    val formattedLastBackup = remember(profileState.lastCloudBackupEpochMs) {
        if (profileState.lastCloudBackupEpochMs > 0L) {
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                .format(Date(profileState.lastCloudBackupEpochMs))
        } else {
            "Not synced yet"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        ProSubpageTopBar(
            title = "Profile & Backup",
            subtitle = if (profileState.isSignedIn) "Cloud Backup & Secret Profile" else "Guest Mode (Optional Backup)",
            onBack = onBack,
            backTestTag = "profile_back_button"
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("profile_screen_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Account / Backup Gmail Card (ONLY Backup Gmail is ever shown here)
            item(key = "profile_account_card") {
                GlassCard(
                    accentBorder = if (profileState.isSignedIn) ZroEmerald.copy(alpha = 0.65f) else ZroCobalt.copy(alpha = 0.55f)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (!profileState.avatarUrl.isNullOrBlank()) {
                            AsyncImage(
                                model = profileState.avatarUrl,
                                contentDescription = "Backup Profile Avatar",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(52.dp)
                                    .clip(CircleShape)
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(52.dp)
                                    .clip(CircleShape)
                                    .background(ZroCobalt.copy(alpha = 0.2f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AccountCircle,
                                    contentDescription = "Profile",
                                    tint = Color.White,
                                    modifier = Modifier.size(34.dp)
                                )
                            }
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = profileState.displayName.ifBlank { "Guest Streamer" },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (profileState.isSignedIn) {
                                Text(
                                    text = if (profileState.backupEmail.isNotBlank()) {
                                        "Backup Gmail: ${profileState.backupEmail}"
                                    } else {
                                        "Backup Account Active"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ZroEmerald,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.testTag("profile_backup_email_text")
                                )
                            } else {
                                Text(
                                    text = "Guest Mode • All features unlocked locally. Sign in anytime to back up settings & overlays.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    if (!profileState.isSignedIn) {
                        Button(
                            onClick = onSignInWithGoogle,
                            enabled = !profileState.isAuthLoading,
                            colors = ButtonDefaults.buttonColors(containerColor = ZroCobalt, contentColor = Color.White),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("profile_google_signin_btn")
                        ) {
                            if (profileState.isAuthLoading) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = Color.White
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Signing in...")
                            } else {
                                Icon(Icons.Rounded.Login, contentDescription = "Sign in with Google", modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Sign in with Google for Cloud Backup", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    } else {
                        OutlinedButton(
                            onClick = onSignOut,
                            enabled = !profileState.isAuthLoading,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, ZroLiveRed.copy(alpha = 0.55f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("profile_signout_btn")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Logout,
                                contentDescription = "Sign out",
                                tint = ZroLiveRed,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Sign Out (Return to Guest Mode)", color = ZroLiveRed)
                        }
                    }
                }
            }

            // 2. Permanent Secret Profile ID (Single 7-character alphanumeric code, masked by default)
            item(key = "profile_secret_id_card") {
                GlassCard(
                    accentBorder = ZroCobalt.copy(alpha = 0.55f)
                ) {
                    SectionHeader(
                        title = "Permanent Secret Profile ID",
                        subtitle = "Masked by default • Tap eye to reveal or copy"
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = "Secret ID",
                                tint = ZroCobalt,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = if (revealSecretId) {
                                    profileState.secretProfileId.ifBlank { "Generating..." }
                                } else {
                                    profileState.maskedProfileId
                                },
                                fontFamily = JetBrainsMonoFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                                letterSpacing = 1.5.sp,
                                color = Color.White,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("profile_secret_id_value")
                            )
                            IconButton(
                                onClick = { revealSecretId = !revealSecretId },
                                modifier = Modifier.testTag("profile_secret_id_toggle_btn")
                            ) {
                                Icon(
                                    imageVector = if (revealSecretId) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (revealSecretId) "Mask Profile ID" else "Reveal Profile ID",
                                    tint = Color.White
                                )
                            }
                            IconButton(
                                onClick = {
                                    val id = profileState.secretProfileId
                                    if (id.isNotBlank()) {
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        clipboard?.setPrimaryClip(ClipData.newPlainText("Zro Secret Profile ID", id))
                                        onNotifyCopied("Secret Profile ID copied")
                                    }
                                },
                                modifier = Modifier.testTag("profile_secret_id_copy_btn")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "Copy Secret Profile ID",
                                    tint = ZroCobalt
                                )
                            }
                        }
                    }
                }
            }

            // 3. Auto Cloud Backup & Restore
            item(key = "profile_cloud_backup_card") {
                GlassCard {
                    SectionHeader(
                        title = "Automatic Cloud Backup",
                        subtitle = "Settings, scenes, overlays, and saved channel configs"
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (profileState.lastCloudBackupEpochMs > 0L) Icons.Rounded.CloudDone else Icons.Rounded.Devices,
                            contentDescription = "Cloud sync status",
                            tint = if (profileState.isSignedIn) ZroEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = if (profileState.isSignedIn) "Last sync: $formattedLastBackup" else "Sign in with Google to enable cloud sync",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onBackupNow,
                            enabled = profileState.isSignedIn && !profileState.isSyncingBackup,
                            colors = ButtonDefaults.buttonColors(containerColor = ZroCobalt, contentColor = Color.White),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("profile_backup_now_btn")
                        ) {
                            if (profileState.isSyncingBackup) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                            } else {
                                Icon(Icons.Rounded.CloudUpload, contentDescription = "Backup Now", modifier = Modifier.size(16.dp))
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Backup Now", maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = onRestoreBackup,
                            enabled = profileState.isSignedIn && !profileState.isSyncingBackup,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("profile_restore_backup_btn")
                        ) {
                            Icon(Icons.Rounded.CloudDownload, contentDescription = "Restore Backup", modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Restore", maxLines = 1)
                        }
                    }
                }
            }

            // 4. Connected YouTube Channels Summary (Privacy Rule: NO Channel Gmail shown)
            item(key = "profile_youtube_summary_card") {
                GlassCard {
                    SectionHeader(
                        title = "Connected YouTube Channels (${connectedChannels.size})",
                        subtitle = "Channel account emails are strictly hidden for privacy"
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    if (connectedChannels.isEmpty()) {
                        Text(
                            text = "No YouTube channel connected yet. Connect one or more channels directly in Live Setup with zero manual RTMP copying.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            connectedChannels.forEach { ch ->
                                val isActive = ch.channelId == activeChannelId
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (isActive) ZroCobalt.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceContainerLow,
                                    border = BorderStroke(
                                        1.dp,
                                        if (isActive) ZroCobalt else MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        if (ch.thumbnailUrl.isNotBlank()) {
                                            AsyncImage(
                                                model = ch.thumbnailUrl,
                                                contentDescription = ch.channelTitle,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier
                                                    .size(32.dp)
                                                    .clip(CircleShape)
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Rounded.Tv,
                                                contentDescription = ch.channelTitle,
                                                tint = ZroCobalt,
                                                modifier = Modifier.size(24.dp)
                                            )
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = ch.channelTitle,
                                                style = MaterialTheme.typography.labelLarge,
                                                color = Color.White,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = listOfNotNull(
                                                    ch.channelHandle.takeIf { it.isNotBlank() },
                                                    ch.subscriberCountText.takeIf { it.isNotBlank() }
                                                ).joinToString(" • ").ifBlank { "Channel ID: ${ch.channelId.take(10)}..." },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        if (isActive) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = ZroEmerald.copy(alpha = 0.18f)
                                            ) {
                                                Text(
                                                    text = "ACTIVE",
                                                    fontSize = 10.sp,
                                                    fontFamily = JetBrainsMonoFontFamily,
                                                    fontWeight = FontWeight.Bold,
                                                    color = ZroEmerald,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                                                )
                                            }
                                        }
                                        IconButton(
                                            onClick = { channelPendingRemoval = ch },
                                            modifier = Modifier.testTag("profile_remove_channel_${ch.channelId}")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.DeleteOutline,
                                                contentDescription = "Remove ${ch.channelTitle}",
                                                tint = ZroLiveRed,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = onOpenLiveSetup,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.Security, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Manage Channels in Live Setup")
                    }
                }
            }
        }
    }

    val pending = channelPendingRemoval
    if (pending != null) {
        AlertDialog(
            onDismissRequest = { channelPendingRemoval = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = {
                Text(
                    text = "Remove Channel?",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White
                )
            },
            text = {
                Text(
                    text = "Kya aap sach mein is YouTube channel ko Zro live se hatana chahte hain?",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            dismissButton = {
                TextButton(
                    onClick = { channelPendingRemoval = null },
                    modifier = Modifier.testTag("profile_remove_channel_cancel")
                ) {
                    Text("Cancel (Nahi)")
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val id = pending.channelId
                        channelPendingRemoval = null
                        onDisconnectYouTubeChannel(id)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ZroLiveRed,
                        contentColor = Color.White
                    ),
                    modifier = Modifier.testTag("profile_remove_channel_confirm")
                ) {
                    Text("Yes, Remove (Haan, Hatao)")
                }
            }
        )
    }
}
