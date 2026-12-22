package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.dualphone.QrPairingHelper
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.ZroCobalt
import com.example.ui.theme.ZroEmerald
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun QrPairingDisplayCard(
    pairingUri: String,
    localIp: String,
    port: Int,
    token: String,
    ssid: String = "",
    networkModeLabel: String = "",
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val qrBitmap = remember(pairingUri) {
        QrPairingHelper.generateQrBitmap(pairingUri, sizePx = 420)
    }
    var copiedLabel by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(copiedLabel) {
        if (copiedLabel != null) {
            delay(1800L)
            copiedLabel = null
        }
    }

    fun copyValue(label: String, value: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, value))
        copiedLabel = label
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, ZroCobalt.copy(alpha = 0.45f))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Scan on Phone 1 (Gameplay Device)",
                style = MaterialTheme.typography.titleSmall,
                color = Color.White
            )
            if (networkModeLabel.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = networkModeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = ZroEmerald
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            if (qrBitmap != null) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color.White,
                    modifier = Modifier.size(196.dp)
                ) {
                    Image(
                        bitmap = qrBitmap.asImageBitmap(),
                        contentDescription = "Dual Phone Pairing QR Code",
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(8.dp)
                            .testTag("dual_pairing_qr_image")
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            if (ssid.isNotBlank()) {
                Text(
                    text = "Direct Wi-Fi: $ssid",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = JetBrainsMonoFontFamily,
                    color = Color.White
                )
                Spacer(modifier = Modifier.height(6.dp))
            }
            HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Manual Address (No Camera?)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "IP: $localIp • Port: $port",
                style = MaterialTheme.typography.labelMedium,
                fontFamily = JetBrainsMonoFontFamily,
                color = ZroCobalt,
                modifier = Modifier.testTag("qr_manual_ip_port_text")
            )
            Text(
                text = "Secure Token: $token",
                style = MaterialTheme.typography.titleSmall,
                fontFamily = JetBrainsMonoFontFamily,
                fontWeight = FontWeight.Bold,
                color = ZroEmerald,
                modifier = Modifier.testTag("qr_manual_token_text")
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
            ) {
                OutlinedButton(
                    onClick = { copyValue("IP", localIp) },
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("copy_host_ip_btn")
                ) {
                    Icon(
                        imageVector = if (copiedLabel == "IP") Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = "Copy host IP",
                        tint = if (copiedLabel == "IP") ZroEmerald else ZroCobalt,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = if (copiedLabel == "IP") "IP Copied" else "Copy IP",
                        fontSize = 11.sp,
                        maxLines = 1
                    )
                }
                OutlinedButton(
                    onClick = { copyValue("Token", token) },
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("copy_host_token_btn")
                ) {
                    Icon(
                        imageVector = if (copiedLabel == "Token") Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = "Copy secure token",
                        tint = if (copiedLabel == "Token") ZroEmerald else ZroEmerald,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = if (copiedLabel == "Token") "Token Copied" else "Copy Token",
                        fontSize = 11.sp,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/**
 * Real CameraX + ZXing QR Code Scanner dialog for Phone 1 to scan Phone 2's pairing QR code.
 */
@Composable
fun QrScannerDialog(
    onQrScanned: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val hasDelivered = remember { AtomicBoolean(false) }
    val cameraProviderHolder = remember { arrayOfNulls<ProcessCameraProvider>(1) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { cameraProviderHolder[0]?.unbindAll() }
            cameraProviderHolder[0] = null
            runCatching { cameraExecutor.shutdown() }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .height(480.dp),
            shape = RoundedCornerShape(22.dp),
            color = Color(0xFF0A0F1C),
            border = BorderStroke(1.dp, ZroCobalt.copy(alpha = 0.6f))
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, tint = ZroCobalt)
                        Text("Scan Phone 2 Studio QR", style = MaterialTheme.typography.titleMedium, color = Color.White)
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close scanner", tint = Color.White)
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            val previewView = PreviewView(ctx)
                            val providerFuture = ProcessCameraProvider.getInstance(ctx)
                            providerFuture.addListener({
                                runCatching {
                                    val cameraProvider = providerFuture.get()
                                    cameraProviderHolder[0] = cameraProvider
                                    val preview = Preview.Builder().build().also {
                                        it.surfaceProvider = previewView.surfaceProvider
                                    }
                                    val analysis = ImageAnalysis.Builder()
                                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                        .build()
                                    analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                                        try {
                                            if (!hasDelivered.get()) {
                                                val yPlane = imageProxy.planes[0]
                                                val packedY = QrPairingHelper.extractPackedYPlane(
                                                    buffer = yPlane.buffer,
                                                    width = imageProxy.width,
                                                    height = imageProxy.height,
                                                    rowStride = yPlane.rowStride,
                                                    pixelStride = yPlane.pixelStride
                                                )
                                                val decoded = QrPairingHelper.decodeQrFromYuv(
                                                    yPlaneBytes = packedY,
                                                    width = imageProxy.width,
                                                    height = imageProxy.height,
                                                    rowStride = imageProxy.width,
                                                    pixelStride = 1,
                                                    rotationDegrees = imageProxy.imageInfo.rotationDegrees
                                                )
                                                if (!decoded.isNullOrBlank() && hasDelivered.compareAndSet(false, true)) {
                                                    ContextCompat.getMainExecutor(ctx).execute {
                                                        onQrScanned(decoded)
                                                    }
                                                }
                                            }
                                        } finally {
                                            imageProxy.close()
                                        }
                                    }
                                    cameraProvider.unbindAll()
                                    cameraProvider.bindToLifecycle(
                                        lifecycleOwner,
                                        CameraSelector.DEFAULT_BACK_CAMERA,
                                        preview,
                                        analysis
                                    )
                                }
                            }, ContextCompat.getMainExecutor(ctx))
                            previewView
                        }
                    )

                    // Scanner targeting frame
                    Box(
                        modifier = Modifier
                            .size(210.dp)
                            .border(2.dp, ZroEmerald, RoundedCornerShape(18.dp))
                    )
                }

                Text(
                    text = "Point your camera at the QR code shown on Phone 2 (Streaming Studio).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp)
                )
            }
        }
    }
}
