package com.example.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.res.painterResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.model.AudioMeterState
import com.example.data.model.LiveVideoSource
import com.example.data.model.YouTubeChatMessage
import com.example.streaming.ZroStreamCoordinator
import com.example.studio.CameraSourceMode
import com.example.studio.CanvasGridMode
import com.example.studio.ChromaKeyProcessor
import com.example.studio.CropEdge
import com.example.studio.DualLinkState
import com.example.studio.DualPhoneRole
import com.example.studio.DualPhoneTelemetry
import com.example.studio.FacecamShape
import com.example.studio.LayerAnimationType
import com.example.studio.LayerScaleMode
import com.example.studio.LayerSourceType
import com.example.studio.ResizeCorner
import com.example.studio.SceneLayer
import com.example.studio.SceneTransitionType
import com.example.studio.StudioScene
import com.example.studio.StudioWorkspaceReducer
import com.example.studio.StudioWorkspaceState
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.SpaceGroteskFontFamily
import com.example.ui.theme.ZroAmber
import com.example.ui.theme.ZroCobalt
import com.example.ui.theme.ZroEmerald
import com.example.ui.theme.ZroLiveRed
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * OBS-style interactive visual canvas editor:
 * - Real 4 draggable corner resize handles (Top-Left, Top-Right, Bottom-Left, Bottom-Right)
 * - Drag to move unlocked sources
 * - Selectable 2x6 (default), 4x4, or Grid Off overlay + center alignment guides + safe area
 * - Strict Phone 2 privacy guard: displays SOURCE DISCONNECTED when Phone 1 is offline
 * - Facecam shapes (Circle / Square / Rounded) with optional live CameraX preview when ON
 * - Fullscreen BRB & Ending broadcast motion graphics + Gallery media backgrounds
 */
@Composable
fun StudioCanvasPreview(
    workspace: StudioWorkspaceState,
    mirroredFrame: Bitmap?,
    audioMeters: AudioMeterState,
    chatMessages: List<YouTubeChatMessage>,
    reducedMotion: Boolean,
    dualTelemetry: DualPhoneTelemetry = DualPhoneTelemetry(),
    cameraPermissionGranted: Boolean = false,
    enableLiveCameraPreview: Boolean = false,
    interactive: Boolean = true,
    cropModeActive: Boolean = false,
    onSelectLayer: (String?) -> Unit = {},
    onMoveLayerBy: (String, Float, Float) -> Unit = { _, _, _ -> },
    onMoveLayerTo: ((String, Float, Float) -> Unit)? = null,
    onResizeLayerCorner: (String, ResizeCorner, Float, Float, Boolean) -> Unit = { _, _, _, _, _ -> },
    onCropLayerEdge: (String, CropEdge, Float) -> Unit = { _, _, _ -> },
    onDragFinished: () -> Unit = {},
    onReconnectPeer: (() -> Unit)? = null,
    beforePreviewLayerId: String? = null,
    webInteractLayerId: String? = null,
    onUpdateWebScroll: ((String, Int, Int) -> Unit)? = null,
    localCapturedFrame: Bitmap? = null,
    modifier: Modifier = Modifier
) {
    val liveLocalFrame by ZroStreamCoordinator.localCapturedFrame.collectAsStateWithLifecycle()
    val liveStreamTelemetry by ZroStreamCoordinator.telemetry.collectAsStateWithLifecycle()
    val resolvedLocalFrame = localCapturedFrame ?: liveLocalFrame
    val activeScene = workspace.activeScene
    val aspect = if (activeScene.isVertical) 9f / 16f else 16f / 9f
    var activeDraggingLayerId by remember { mutableStateOf<String?>(null) }
    val borderColor = when {
        workspace.brbActive -> ZroAmber.copy(alpha = 0.85f)
        activeScene.sceneLocked -> ZroAmber.copy(alpha = 0.7f)
        else -> MaterialTheme.colorScheme.outline
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF07090D))
            .border(1.dp, borderColor, RoundedCornerShape(8.dp))
            .padding(4.dp),
        contentAlignment = Alignment.Center
    ) {
        val outerMaxW = maxWidth.coerceAtLeast(120.dp)
        val outerMaxH = maxHeight
        AnimatedContent(
            targetState = activeScene,
            contentKey = { it.slot },
            transitionSpec = {
                val dur = if (reducedMotion) 0 else targetState.transitionDurationMs.coerceIn(100, 700)
                when (targetState.transitionType) {
                    SceneTransitionType.CUT -> fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                    SceneTransitionType.FADE -> fadeIn(tween(dur)) togetherWith fadeOut(tween(dur))
                    SceneTransitionType.SLIDE ->
                        slideInHorizontally(tween(dur)) { it / 3 } + fadeIn(tween(dur)) togetherWith
                            slideOutHorizontally(tween(dur)) { -it / 3 } + fadeOut(tween(dur))
                    SceneTransitionType.ZOOM ->
                        scaleIn(tween(dur), initialScale = 0.94f) + fadeIn(tween(dur)) togetherWith
                            scaleOut(tween(dur), targetScale = 1.04f) + fadeOut(tween(dur))
                }
            },
            label = "studio_scene_transition"
        ) { scene ->
            val sceneAspect = if (scene.isVertical) 9f / 16f else 16f / 9f
            val preferredW = if (scene.isVertical) outerMaxW * 0.56f else outerMaxW
            val fittedW = if (outerMaxH.value.isFinite() && outerMaxH < 1000.dp) {
                minOf(preferredW, outerMaxH * sceneAspect)
            } else {
                preferredW
            }
            val latestScene by rememberUpdatedState(scene)
            val latestWorkspace by rememberUpdatedState(workspace)
            val latestInteractive by rememberUpdatedState(interactive)
            val latestWebInteractLayerId by rememberUpdatedState(webInteractLayerId)
            val latestCropModeActive by rememberUpdatedState(cropModeActive)
            val latestOnSelectLayer by rememberUpdatedState(onSelectLayer)
            val latestOnMoveLayerTo by rememberUpdatedState(onMoveLayerTo)
            val latestOnMoveLayerBy by rememberUpdatedState(onMoveLayerBy)
            val latestOnDragFinished by rememberUpdatedState(onDragFinished)
            val latestActiveDraggingLayerId by rememberUpdatedState(activeDraggingLayerId)

            DisposableEffect(scene.slot) {
                onDispose {
                    activeDraggingLayerId = null
                }
            }

            BoxWithConstraints(
                modifier = Modifier
                    .width(fittedW)
                    .aspectRatio(sceneAspect)
                    .scale(workspace.canvasZoom.coerceIn(0.65f, 2.0f))
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color(0xFF0B0E14))
                    .clipToBounds()
                    .pointerInput(scene.slot) {
                        awaitEachGesture {
                            if (!latestInteractive) return@awaitEachGesture
                            val down = awaitFirstDown(
                                requireUnconsumed = false,
                                pass = PointerEventPass.Initial
                            )
                            // If a gesture is actively dragging right now, ignore extra pointers
                            if (latestActiveDraggingLayerId != null) return@awaitEachGesture

                            val ws = latestWorkspace
                            val activeSc = latestScene
                            // Use exact PointerInputScope layout size to prevent stale 1f hit-test races
                            val cw = size.width.toFloat().coerceAtLeast(1f)
                            val ch = size.height.toFloat().coerceAtLeast(1f)
                            val webId = latestWebInteractLayerId
                            val isCropActive = latestCropModeActive

                            // If user tapped inside an active Interact-Web layer, let WebView own the gesture
                            if (webId != null) {
                                val webLayer = activeSc.layers.firstOrNull { it.id == webId && it.visible }
                                if (webLayer != null && CanvasGestureMath.hitTestRotatedLayer(down.position.x, down.position.y, webLayer, cw, ch)) {
                                    return@awaitEachGesture
                                }
                            }

                            // Keep resize / crop handles on the currently selected layer responsive
                            val latestSelectedId = ws.selectedLayerId
                            val selectedForHandles = if (latestSelectedId != null && !activeSc.sceneLocked && webId != latestSelectedId) {
                                activeSc.layers.firstOrNull { it.id == latestSelectedId && CanvasGestureMath.isLayerInteractive(it, ws) }
                            } else null
                            if (selectedForHandles != null) {
                                if (isCropActive) {
                                    if (CanvasGestureMath.isOnCropEdgeHandle(
                                            px = down.position.x,
                                            py = down.position.y,
                                            layer = selectedForHandles,
                                            canvasWidthPx = cw,
                                            canvasHeightPx = ch,
                                            handleThicknessPx = 18f * density
                                        )
                                    ) {
                                        return@awaitEachGesture
                                    }
                                } else {
                                    val handleRadius = CanvasGestureMath.effectiveHandleRadiusPx(
                                        layer = selectedForHandles,
                                        canvasWidthPx = cw,
                                        canvasHeightPx = ch,
                                        baseRadiusPx = 10f * density
                                    )
                                    val isCompact = minOf(
                                        selectedForHandles.width * cw,
                                        selectedForHandles.height * ch
                                    ) < 100f * density
                                    if (CanvasGestureMath.isOnLayerHandle(
                                            px = down.position.x,
                                            py = down.position.y,
                                            layer = selectedForHandles,
                                            canvasWidthPx = cw,
                                            canvasHeightPx = ch,
                                            handleRadiusPx = handleRadius,
                                            cornersOnly = isCompact
                                        )
                                    ) {
                                        return@awaitEachGesture
                                    }
                                }
                            }

                            // Strict top-to-bottom z-order hit-testing:
                            // Facecam -> Live Chat -> Sponsor/Overlays -> Banners -> Gameplay Capture LAST
                            val hitLayer = if (activeSc.sceneLocked) {
                                null
                            } else {
                                CanvasGestureMath.resolveHitLayer(
                                    px = down.position.x,
                                    py = down.position.y,
                                    layers = activeSc.layers,
                                    selectedLayerId = latestSelectedId,
                                    canvasWidthPx = cw,
                                    canvasHeightPx = ch,
                                    isInteractive = { l -> CanvasGestureMath.isLayerInteractive(l, ws) }
                                )
                            }

                            val pointerId = down.id
                            val startPos = down.position
                            val touchSlopPx = viewConfiguration.touchSlop

                            if (hitLayer == null) {
                                // Empty space: deselect ONLY on a clean short tap outside all layers
                                var moved = false
                                var hadActiveDrag = false
                                while (true) {
                                    val event = awaitPointerEvent(pass = PointerEventPass.Main)
                                    if (latestActiveDraggingLayerId != null) {
                                        hadActiveDrag = true
                                    }
                                    val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                    if ((change.position - startPos).getDistance() > touchSlopPx) {
                                        moved = true
                                    }
                                    if (!change.pressed) {
                                        if (!moved && !hadActiveDrag && latestActiveDraggingLayerId == null && webId == null) {
                                            latestOnSelectLayer(null)
                                        }
                                        break
                                    }
                                }
                                return@awaitEachGesture
                            }

                            // Pointer-lock this gesture strictly to hitLayer until finger-up / cancel.
                            // Consuming down + move on Initial pass guarantees parent LazyColumn / ScrollView
                            // and background Gameplay Capture never steal the touch.
                            down.consume()
                            val activeLayerId = hitLayer.id
                            activeDraggingLayerId = activeLayerId
                            if (ws.selectedLayerId != activeLayerId) {
                                latestOnSelectLayer(activeLayerId)
                            }
                            val startLayerX = hitLayer.x
                            val startLayerY = hitLayer.y
                            var lastPos = startPos
                            var dragging = false
                            val dragSlopPx = touchSlopPx * 0.15f
                            try {
                                while (true) {
                                    val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                                    val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                    if (!change.pressed) {
                                        change.consume()
                                        break
                                    }
                                    // Consume every move event while locked so parents/scroll containers cannot steal it
                                    change.consume()
                                    val delta = change.position - lastPos
                                    if (!dragging && (change.position - startPos).getDistance() >= dragSlopPx) {
                                        dragging = true
                                    }
                                    if (dragging && (delta.x != 0f || delta.y != 0f)) {
                                        lastPos = change.position
                                        val moveTo = latestOnMoveLayerTo
                                        if (moveTo != null) {
                                            moveTo(
                                                activeLayerId,
                                                startLayerX + (change.position.x - startPos.x) / cw,
                                                startLayerY + (change.position.y - startPos.y) / ch
                                            )
                                        } else {
                                            latestOnMoveLayerBy(activeLayerId, delta.x / cw, delta.y / ch)
                                        }
                                    }
                                }
                            } finally {
                                if (activeDraggingLayerId == activeLayerId) {
                                    activeDraggingLayerId = null
                                }
                                if (dragging) {
                                    latestOnDragFinished()
                                }
                            }
                        }
                    }
                    .testTag("studio_canvas_surface")
            ) {
                val canvasWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                val canvasHeightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)

                val isPhone2Preview = dualTelemetry.role == DualPhoneRole.PHONE2_STUDIO
                val isDualConnected = dualTelemetry.linkState == DualLinkState.CONNECTED
                val isCaptureOrLive = liveStreamTelemetry.state.isActive ||
                    (liveStreamTelemetry.captureActive && ZroStreamCoordinator.isCaptureActive())
                val isAutoSoloLocal = liveStreamTelemetry.activeVideoSource == LiveVideoSource.LOCAL_FULL_SCREEN && isCaptureOrLive
                val showUnifiedGlCompositedPreview = !interactive &&
                    isCaptureOrLive &&
                    (!isPhone2Preview || (!isDualConnected && isAutoSoloLocal)) &&
                    mirroredFrame == null &&
                    !workspace.brbActive &&
                    !scene.layers.any { it.visible && it.type == LayerSourceType.GAMEPLAY_SCREEN && it.graphicAdjustment.chromaKey.enabled }

                val sortedLayers = scene.layers.sortedWith(
                    compareBy<SceneLayer> { it.zIndex }
                        .thenBy { CanvasGestureMath.layerHitPriority(it) }
                )
                val keepPersistentPhone2Mirror = isPhone2Preview && isDualConnected && mirroredFrame == null && !isCaptureOrLive
                val activeGameplayLayer = sortedLayers.firstOrNull {
                    it.visible && it.type == LayerSourceType.GAMEPLAY_SCREEN
                }
                val sceneShowsGameplay = !workspace.brbActive && activeGameplayLayer != null
                val backgroundLayers = if (keepPersistentPhone2Mirror) {
                    sortedLayers.filter { it.type == LayerSourceType.BACKGROUND }
                } else {
                    emptyList()
                }
                val foregroundLayers = if (keepPersistentPhone2Mirror) {
                    sortedLayers.filter { it.type != LayerSourceType.BACKGROUND }
                } else {
                    sortedLayers
                }
                if (!showUnifiedGlCompositedPreview && backgroundLayers.isNotEmpty()) {
                    backgroundLayers.forEach { layer ->
                        key(layer.id) {
                        if (layer.visible) {
                            StudioLayerNode(
                                layer = layer,
                                selected = interactive && workspace.selectedLayerId == layer.id,
                                sceneLocked = scene.sceneLocked,
                                interactive = interactive,
                                canvasWidthPx = canvasWidthPx,
                                canvasHeightPx = canvasHeightPx,
                                mirroredFrame = mirroredFrame,
                                localCapturedFrame = resolvedLocalFrame,
                                isAutoSoloFallback = liveStreamTelemetry.activeVideoSource == LiveVideoSource.LOCAL_FULL_SCREEN && liveStreamTelemetry.state.isActive,
                                dualTelemetry = dualTelemetry,
                                cameraSourceMode = workspace.cameraSourceMode,
                                useFrontCamera = workspace.useFrontCamera,
                                cameraPermissionGranted = cameraPermissionGranted,
                                enableLiveCameraPreview = enableLiveCameraPreview,
                                audioMeters = audioMeters,
                                chatMessages = chatMessages,
                                pinnedChatAuthor = workspace.pinnedChatAuthor,
                                pinnedChatText = workspace.pinnedChatText,
                                chatTextSizeSp = workspace.chatTextSizeSp,
                                reducedMotion = reducedMotion,
                                onSelect = { onSelectLayer(layer.id) },
                                onMoveBy = { dx, dy ->
                                    activeDraggingLayerId = layer.id
                                    onMoveLayerBy(layer.id, dx, dy)
                                },
                                onMoveTo = onMoveLayerTo?.let { cb ->
                                    { rx, ry ->
                                        activeDraggingLayerId = layer.id
                                        cb(layer.id, rx, ry)
                                    }
                                },
                                onResizeCorner = { corner, dx, dy ->
                                    val isCorner = corner == ResizeCorner.TOP_LEFT ||
                                        corner == ResizeCorner.TOP_RIGHT ||
                                        corner == ResizeCorner.BOTTOM_LEFT ||
                                        corner == ResizeCorner.BOTTOM_RIGHT
                                    onResizeLayerCorner(layer.id, corner, dx, dy, if (isCorner) layer.lockAspectRatio else false)
                                },
                                onDragFinished = {
                                    if (activeDraggingLayerId == layer.id) activeDraggingLayerId = null
                                    onDragFinished()
                                },
                                onReconnectPeer = onReconnectPeer,
                                bypassGraphicAdjustment = beforePreviewLayerId == layer.id,
                                cropModeActive = cropModeActive && workspace.selectedLayerId == layer.id,
                                allowWebPageInteraction = webInteractLayerId == layer.id && layer.type == LayerSourceType.BROWSER_WEB,
                                onWebScrollChanged = onUpdateWebScroll?.let { cb ->
                                    { sx, sy -> cb(layer.id, sx, sy) }
                                }
                            )
                        }
                        }
                    }
                }
                if (keepPersistentPhone2Mirror) {
                    // Keep the H.264 decoder Surface permanently alive across Scene 1/2/3/4 switches
                    // AND bind its exact position/size/rotation/opacity directly to the Capture: Gameplay layer!
                    var keepAliveSurface by remember { mutableStateOf<Surface?>(null) }
                    val density = LocalDensity.current
                    val gpX = activeGameplayLayer?.x ?: 0f
                    val gpY = activeGameplayLayer?.y ?: 0f
                    val gpW = (activeGameplayLayer?.width ?: 1f).coerceIn(0.05f, 2f)
                    val gpH = (activeGameplayLayer?.height ?: 1f).coerceIn(0.05f, 2f)
                    val gpRot = activeGameplayLayer?.rotationDeg ?: 0f
                    val gpAlpha = if (sceneShowsGameplay) {
                        (activeGameplayLayer?.opacity ?: 1f).coerceIn(0.05f, 1f)
                    } else {
                        0f
                    }
                    val gpWDp = with(density) { (gpW * canvasWidthPx).toDp() }
                    val gpHDp = with(density) { (gpH * canvasHeightPx).toDp() }
                    val latestMirrorW by rememberUpdatedState(dualTelemetry.mirroredWidth)
                    val latestMirrorH by rememberUpdatedState(dualTelemetry.mirroredHeight)
                    val latestMirrorRot by rememberUpdatedState(dualTelemetry.mirroredRotation)
                    val latestMirrorFill by rememberUpdatedState(dualTelemetry.mirrorFillMode)

                    DisposableEffect(Unit) {
                        onDispose {
                            com.example.dualphone.DualPhoneEngine.shared.setPreviewDecoderSurface(null)
                            runCatching { keepAliveSurface?.release() }
                            keepAliveSurface = null
                        }
                    }
                    fun applyMirrorTransform(tv: TextureView) {
                        val vw = tv.width
                        val vh = tv.height
                        if (vw <= 0 || vh <= 0) return
                        val mw = latestMirrorW
                        val mh = latestMirrorH
                        if (mw <= 0 || mh <= 0) {
                            runCatching { tv.setTransform(android.graphics.Matrix()) }
                            return
                        }
                        val m = com.example.dualphone.DualMirrorCodecConfig.computeTextureViewTransformMatrix(
                            viewW = vw,
                            viewH = vh,
                            videoW = mw,
                            videoH = mh,
                            rotationDeg = latestMirrorRot,
                            fillCrop = latestMirrorFill
                        )
                        runCatching { tv.setTransform(m) }
                    }
                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                isOpaque = true
                                isClickable = false
                                isFocusable = false
                                isFocusableInTouchMode = false
                                setOnTouchListener { _, _ -> false }
                                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                                    (v as? TextureView)?.let { applyMirrorTransform(it) }
                                }
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                        runCatching { keepAliveSurface?.release() }
                                        val surf = runCatching { Surface(st) }.getOrNull()?.takeIf { it.isValid }
                                        keepAliveSurface = surf
                                        com.example.dualphone.DualPhoneEngine.shared.setPreviewDecoderSurface(surf)
                                        post { applyMirrorTransform(this@apply) }
                                    }
                                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                                        post { applyMirrorTransform(this@apply) }
                                    }
                                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                        com.example.dualphone.DualPhoneEngine.shared.setPreviewDecoderSurface(null)
                                        runCatching { keepAliveSurface?.release() }
                                        keepAliveSurface = null
                                        return true
                                    }
                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                                }
                            }
                        },
                        update = { tv ->
                            applyMirrorTransform(tv)
                            tv.post { applyMirrorTransform(tv) }
                        },
                        modifier = Modifier
                            .graphicsLayer {
                                translationX = gpX * canvasWidthPx
                                translationY = gpY * canvasHeightPx
                                rotationZ = gpRot
                                alpha = gpAlpha
                            }
                            .size(width = gpWDp, height = gpHDp)
                            .clipToBounds()
                            .testTag("persistent_phone2_mirror_surface")
                    )
                }
                if (showUnifiedGlCompositedPreview) {
                    // Exact same composited frame (Gameplay Capture first + all GPU/widget overlays) as YouTube Live & Floating Preview
                    LiveGlCapturePreviewSurface(
                        includeOverlays = true,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("live_gl_capture_preview_surface")
                    )
                } else foregroundLayers.forEach { layer ->
                    key(layer.id) {
                    val isGameplayOrBg = layer.type == LayerSourceType.GAMEPLAY_SCREEN ||
                        layer.type == LayerSourceType.BACKGROUND ||
                        layer.type == LayerSourceType.BRB_BANNER ||
                        layer.type == LayerSourceType.ENDING_BANNER

                    // Privacy / Camera / BRB rules:
                    // 1. Facecam is hidden whenever cameraEnabled == false or BRB is active.
                    // 2. Gameplay capture is hidden whenever BRB is active.
                    val hiddenByBrb = workspace.brbActive &&
                        (layer.type == LayerSourceType.GAMEPLAY_SCREEN || layer.type == LayerSourceType.WEBCAM)
                    val hiddenByCameraOff = layer.type == LayerSourceType.WEBCAM && !workspace.cameraEnabled
                    val isVisible = layer.visible &&
                        !hiddenByBrb &&
                        !hiddenByCameraOff &&
                        (isGameplayOrBg || workspace.overlaysGlobalVisible) &&
                        (layer.type != LayerSourceType.CHAT_OVERLAY || workspace.chatOverlayEnabled)

                    if (isVisible) {
                        StudioLayerNode(
                            layer = layer,
                            selected = interactive && workspace.selectedLayerId == layer.id,
                            sceneLocked = scene.sceneLocked,
                            interactive = interactive,
                            canvasWidthPx = canvasWidthPx,
                            canvasHeightPx = canvasHeightPx,
                            mirroredFrame = mirroredFrame,
                            localCapturedFrame = resolvedLocalFrame,
                            isAutoSoloFallback = liveStreamTelemetry.activeVideoSource == LiveVideoSource.LOCAL_FULL_SCREEN && liveStreamTelemetry.state.isActive,
                            dualTelemetry = dualTelemetry,
                            cameraSourceMode = workspace.cameraSourceMode,
                            useFrontCamera = workspace.useFrontCamera,
                            cameraPermissionGranted = cameraPermissionGranted,
                            enableLiveCameraPreview = enableLiveCameraPreview,
                            audioMeters = audioMeters,
                            chatMessages = chatMessages,
                            pinnedChatAuthor = workspace.pinnedChatAuthor,
                            pinnedChatText = workspace.pinnedChatText,
                            chatTextSizeSp = workspace.chatTextSizeSp,
                            reducedMotion = reducedMotion,
                            onSelect = { onSelectLayer(layer.id) },
                            onMoveBy = { dx, dy ->
                                activeDraggingLayerId = layer.id
                                onMoveLayerBy(layer.id, dx, dy)
                            },
                            onMoveTo = onMoveLayerTo?.let { cb ->
                                { rx, ry ->
                                    activeDraggingLayerId = layer.id
                                    cb(layer.id, rx, ry)
                                }
                            },
                            onResizeCorner = { corner, dx, dy ->
                                val isCorner = corner == ResizeCorner.TOP_LEFT ||
                                    corner == ResizeCorner.TOP_RIGHT ||
                                    corner == ResizeCorner.BOTTOM_LEFT ||
                                    corner == ResizeCorner.BOTTOM_RIGHT
                                onResizeLayerCorner(layer.id, corner, dx, dy, if (isCorner) layer.lockAspectRatio else false)
                            },
                            onDragFinished = {
                                if (activeDraggingLayerId == layer.id) activeDraggingLayerId = null
                                onDragFinished()
                            },
                            onReconnectPeer = onReconnectPeer,
                            bypassGraphicAdjustment = beforePreviewLayerId == layer.id,
                            cropModeActive = cropModeActive && workspace.selectedLayerId == layer.id,
                            allowWebPageInteraction = webInteractLayerId == layer.id && layer.type == LayerSourceType.BROWSER_WEB,
                            onWebScrollChanged = onUpdateWebScroll?.let { cb ->
                                { sx, sy -> cb(layer.id, sx, sy) }
                            }
                        )
                    }
                    }
                }

                // Keep preview clean (no inner grid or blue cross lines); only show active selection/crop handles when dragging/resizing
                val selectedLayer = sortedLayers.firstOrNull { it.id == workspace.selectedLayerId && it.visible }

                // Top-most OBS Selection Box & 8 Draggable Transform Handles OR 4-Edge Crop Handles
                // Completely hidden when deselected (selectedLayerId == null) or when interacting directly inside a WebView
                val webInteractingSelected = selectedLayer != null &&
                    selectedLayer.type == LayerSourceType.BROWSER_WEB &&
                    webInteractLayerId == selectedLayer.id
                if (interactive && selectedLayer != null && !scene.sceneLocked && !selectedLayer.locked && !webInteractingSelected) {
                    if (cropModeActive) {
                        SelectedLayerCropOverlay(
                            layer = selectedLayer,
                            canvasWidthPx = canvasWidthPx,
                            canvasHeightPx = canvasHeightPx,
                            onCropStart = { activeDraggingLayerId = selectedLayer.id },
                            onCropEdge = { edge, delta ->
                                onCropLayerEdge(selectedLayer.id, edge, delta)
                            },
                            onDragFinished = {
                                if (activeDraggingLayerId == selectedLayer.id) activeDraggingLayerId = null
                                onDragFinished()
                            }
                        )
                    } else {
                        SelectedLayerHandlesOverlay(
                            layer = selectedLayer,
                            canvasWidthPx = canvasWidthPx,
                            canvasHeightPx = canvasHeightPx,
                            onDragStart = { activeDraggingLayerId = selectedLayer.id },
                            onResizeCorner = { corner, dx, dy ->
                                val isCorner = corner == ResizeCorner.TOP_LEFT ||
                                    corner == ResizeCorner.TOP_RIGHT ||
                                    corner == ResizeCorner.BOTTOM_LEFT ||
                                    corner == ResizeCorner.BOTTOM_RIGHT
                                onResizeLayerCorner(
                                    selectedLayer.id,
                                    corner,
                                    dx,
                                    dy,
                                    if (isCorner) selectedLayer.lockAspectRatio else false
                                )
                            },
                            onDragFinished = {
                                if (activeDraggingLayerId == selectedLayer.id) activeDraggingLayerId = null
                                onDragFinished()
                            }
                        )
                    }
                } else if (interactive && selectedLayer != null && (scene.sceneLocked || selectedLayer.locked)) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .testTag("layer_locked_canvas_badge"),
                        shape = RoundedCornerShape(4.dp),
                        color = ZroAmber
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(Icons.Rounded.Lock, contentDescription = null, tint = Color.Black, modifier = Modifier.size(10.dp))
                            Text(
                                text = if (scene.sceneLocked) "SCENE LOCKED" else "${selectedLayer.name.uppercase()} LOCKED",
                                fontSize = 8.sp,
                                fontFamily = JetBrainsMonoFontFamily,
                                fontWeight = FontWeight.Bold,
                                color = Color.Black
                            )
                        }
                    }
                }

                if (beforePreviewLayerId != null) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .testTag("layer_before_preview_badge"),
                        shape = RoundedCornerShape(4.dp),
                        color = ZroAmber
                    ) {
                        Text(
                            text = "BEFORE (ORIGINAL)",
                            fontSize = 9.sp,
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.Bold,
                            color = Color.Black,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StudioLayerNode(
    layer: SceneLayer,
    selected: Boolean,
    sceneLocked: Boolean,
    interactive: Boolean,
    canvasWidthPx: Float,
    canvasHeightPx: Float,
    mirroredFrame: Bitmap?,
    localCapturedFrame: Bitmap? = null,
    isAutoSoloFallback: Boolean = false,
    dualTelemetry: DualPhoneTelemetry,
    cameraSourceMode: CameraSourceMode,
    useFrontCamera: Boolean,
    cameraPermissionGranted: Boolean,
    enableLiveCameraPreview: Boolean,
    audioMeters: AudioMeterState,
    chatMessages: List<YouTubeChatMessage>,
    pinnedChatAuthor: String?,
    pinnedChatText: String?,
    chatTextSizeSp: Float,
    reducedMotion: Boolean,
    onSelect: () -> Unit,
    onMoveBy: (Float, Float) -> Unit,
    onMoveTo: ((Float, Float) -> Unit)? = null,
    onResizeCorner: (ResizeCorner, Float, Float) -> Unit,
    onDragFinished: () -> Unit,
    onReconnectPeer: (() -> Unit)?,
    bypassGraphicAdjustment: Boolean = false,
    cropModeActive: Boolean = false,
    allowWebPageInteraction: Boolean = false,
    onWebScrollChanged: ((Int, Int) -> Unit)? = null
) {
    val density = LocalDensity.current
    val wDp = with(density) { (layer.width * canvasWidthPx).toDp() }
    val hDp = with(density) { (layer.height * canvasHeightPx).toDp() }

    val canEdit = interactive && !sceneLocked && !layer.locked && !allowWebPageInteraction
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestOnMoveBy by rememberUpdatedState(onMoveBy)
    val latestOnMoveTo by rememberUpdatedState(onMoveTo)
    val latestLayerX by rememberUpdatedState(layer.x)
    val latestLayerY by rememberUpdatedState(layer.y)
    val latestOnResizeCorner by rememberUpdatedState(onResizeCorner)
    val latestOnDragFinished by rememberUpdatedState(onDragFinished)
    val latestCanvasWidthPx by rememberUpdatedState(canvasWidthPx)
    val latestCanvasHeightPx by rememberUpdatedState(canvasHeightPx)
    var dragRawX by remember(layer.id) { mutableFloatStateOf(layer.x) }
    var dragRawY by remember(layer.id) { mutableFloatStateOf(layer.y) }

    val animProgress = if (!reducedMotion && layer.animationEnabled && layer.animationType != LayerAnimationType.NONE) {
        val dur = (2200f / layer.animationSpeed.coerceIn(0.4f, 3f)).toInt().coerceIn(600, 5000)
        val transition = rememberInfiniteTransition(label = "layer_anim_${layer.id}")
        val v by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(dur, easing = LinearEasing), RepeatMode.Reverse),
            label = "layer_anim_val_${layer.id}"
        )
        v
    } else {
        0f
    }

    val animScale = if (layer.animationType == LayerAnimationType.PULSE) 1f + animProgress * 0.025f else 1f
    val animOffsetY = if (layer.animationType == LayerAnimationType.FLOAT) (animProgress - 0.5f) * 4f else 0f

    val layerShape = when {
        layer.type == LayerSourceType.WEBCAM -> when (layer.facecamShape) {
            FacecamShape.CIRCLE -> CircleShape
            FacecamShape.SQUARE -> RectangleShape
            FacecamShape.ROUNDED_RECT -> RoundedCornerShape(8.dp)
        }
        layer.type == LayerSourceType.GAMEPLAY_SCREEN ||
            layer.type == LayerSourceType.BACKGROUND ||
            layer.type == LayerSourceType.BRB_BANNER ||
            layer.type == LayerSourceType.ENDING_BANNER -> RectangleShape
        else -> RoundedCornerShape(4.dp)
    }

    val selectionBorder = when {
        allowWebPageInteraction -> BorderStroke(1.5.dp, ZroEmerald)
        selected && (layer.locked || sceneLocked) -> BorderStroke(1.5.dp, ZroAmber)
        selected -> BorderStroke(1.5.dp, ZroCobalt)
        layer.borderWidthDp > 0f -> BorderStroke(layer.borderWidthDp.dp, Color(layer.borderColorHex))
        else -> null
    }

    val latestRotationDeg by rememberUpdatedState(layer.rotationDeg)
    val effectiveOpacity = if (bypassGraphicAdjustment) 1.0f else layer.opacity.coerceIn(0.05f, 1f)

    Box(
        modifier = Modifier
            .graphicsLayer {
                translationX = layer.x * canvasWidthPx
                translationY = layer.y * canvasHeightPx + animOffsetY
                rotationZ = layer.rotationDeg
                scaleX = animScale
                scaleY = animScale
                alpha = effectiveOpacity
            }
            .size(width = wDp, height = hDp)
            .applyLayerOuterEffects(
                adjustment = layer.graphicAdjustment,
                shape = layerShape,
                legacyShadowEnabled = layer.shadowEnabled,
                bypassForBeforePreview = bypassGraphicAdjustment
            )
            .testTag("canvas_layer_${layer.id}")
    ) {
        // Inner clipped layer visual surface
        // STRICT LOCK PASS-THROUGH: Locked layers attach NO clickable or drag pointerInput modifiers
        // so touches pass straight through to unlocked layers underneath until unlocked in Sources.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(layerShape)
                .applyLayerInnerGraphicAdjustment(
                    adjustment = layer.graphicAdjustment,
                    shape = layerShape,
                    bypassForBeforePreview = bypassGraphicAdjustment
                )
                .then(if (selectionBorder != null) Modifier.border(selectionBorder, layerShape) else Modifier)
        ) {
            val hasCrop = layer.cropLeft > 0.001f || layer.cropTop > 0.001f ||
                layer.cropRight > 0.001f || layer.cropBottom > 0.001f
            // BROWSER_WEB handles fixed-viewport GPU UV clipping directly inside StudioWebSourceView
            // so the WebView internal layout is NEVER resized during crop drags (zero vertical reflow!).
            val useLayoutProjection = hasCrop && layer.type != LayerSourceType.BROWSER_WEB

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds()
            ) {
                Box(
                    modifier = if (useLayoutProjection) {
                        Modifier.croppedContentProjection(
                            cropLeft = layer.cropLeft,
                            cropTop = layer.cropTop,
                            cropRight = layer.cropRight,
                            cropBottom = layer.cropBottom
                        )
                    } else {
                        Modifier.fillMaxSize()
                    }
                ) {
                    LayerContentVisual(
                        layer = layer,
                        mirroredFrame = mirroredFrame,
                        localCapturedFrame = localCapturedFrame,
                        isAutoSoloFallback = isAutoSoloFallback,
                        dualTelemetry = dualTelemetry,
                        cameraSourceMode = cameraSourceMode,
                        useFrontCamera = useFrontCamera,
                        cameraPermissionGranted = cameraPermissionGranted,
                        enableLiveCameraPreview = enableLiveCameraPreview,
                        audioMeters = audioMeters,
                        chatMessages = chatMessages,
                        pinnedChatAuthor = pinnedChatAuthor,
                        pinnedChatText = pinnedChatText,
                        chatTextSizeSp = chatTextSizeSp,
                        animProgress = animProgress,
                        reducedMotion = reducedMotion,
                        bypassGraphicAdjustment = bypassGraphicAdjustment,
                        interactiveEditing = interactive,
                        allowWebPageInteraction = allowWebPageInteraction,
                        onWebScrollChanged = onWebScrollChanged,
                        onReconnectPeer = onReconnectPeer
                    )
                }
            }

            // Layer dragging & selection are owned by the single un-translated canvas-level pointer-locked
            // handler on studio_canvas_surface so dragging a Facecam or layer never drifts or deselects
            // when the finger moves fast outside the layer's box.

            // Crisp amber indicator along exact visible cropped border when in Crop Mode
            if (selected && cropModeActive) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawRect(
                        color = ZroAmber,
                        topLeft = Offset.Zero,
                        size = size,
                        style = Stroke(width = 2.dp.toPx())
                    )
                }
            }

            if (layer.locked && selected) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp),
                    shape = RoundedCornerShape(3.dp),
                    color = ZroAmber
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = "Locked layer",
                        tint = Color.Black,
                        modifier = Modifier
                            .padding(2.dp)
                            .size(10.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectedLayerHandlesOverlay(
    layer: SceneLayer,
    canvasWidthPx: Float,
    canvasHeightPx: Float,
    onDragStart: () -> Unit = {},
    onResizeCorner: (ResizeCorner, Float, Float) -> Unit,
    onDragFinished: () -> Unit
) {
    val density = LocalDensity.current
    val effectiveRadiusPx = CanvasGestureMath.effectiveHandleRadiusPx(
        layer = layer,
        canvasWidthPx = canvasWidthPx,
        canvasHeightPx = canvasHeightPx,
        baseRadiusPx = 10f * density.density
    )
    val handlePx = (effectiveRadiusPx * 2f).coerceAtLeast(16f)
    val handleTouchDp = with(density) { handlePx.toDp() }
    val halfHandlePx = handlePx / 2f
    val leftPx = layer.x * canvasWidthPx
    val topPx = layer.y * canvasHeightPx
    val widthPx = (layer.width * canvasWidthPx).coerceAtLeast(1f)
    val heightPx = (layer.height * canvasHeightPx).coerceAtLeast(1f)
    val isCompactLayer = minOf(widthPx, heightPx) < 100f * density.density
    val cx = leftPx + widthPx / 2f
    val cy = topPx + heightPx / 2f
    val rad = Math.toRadians(layer.rotationDeg.toDouble())
    val cosA = cos(rad).toFloat()
    val sinA = sin(rad).toFloat()

    val maxOffsetX = (canvasWidthPx - handlePx).coerceAtLeast(0f)
    val maxOffsetY = (canvasHeightPx - handlePx).coerceAtLeast(0f)

    fun rotatedHandleOffset(localX: Float, localY: Float): IntOffset {
        val rx = cx + localX * cosA - localY * sinA
        val ry = cy + localX * sinA + localY * cosA
        return IntOffset(
            x = (rx - halfHandlePx).coerceIn(0f, maxOffsetX).roundToInt(),
            y = (ry - halfHandlePx).coerceIn(0f, maxOffsetY).roundToInt()
        )
    }

    val halfW = widthPx / 2f
    val halfH = heightPx / 2f
    val latestOnDragStart by rememberUpdatedState(onDragStart)
    val latestOnResizeCorner by rememberUpdatedState(onResizeCorner)
    val latestOnDragFinished by rememberUpdatedState(onDragFinished)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag("selected_layer_transform_box")
    ) {
        // Exact source bounding box outline following layer rotation
        Canvas(modifier = Modifier.fillMaxSize()) {
            rotate(degrees = layer.rotationDeg, pivot = Offset(cx, cy)) {
                drawRect(
                    color = ZroCobalt,
                    topLeft = Offset(leftPx, topPx),
                    size = Size(widthPx, heightPx),
                    style = Stroke(width = 1.5.dp.toPx())
                )
            }
        }

        val handles = if (isCompactLayer) {
            listOf(
                Triple(ResizeCorner.TOP_LEFT, "handle_tl", rotatedHandleOffset(-halfW, -halfH)),
                Triple(ResizeCorner.TOP_RIGHT, "handle_tr", rotatedHandleOffset(halfW, -halfH)),
                Triple(ResizeCorner.BOTTOM_LEFT, "handle_bl", rotatedHandleOffset(-halfW, halfH)),
                Triple(ResizeCorner.BOTTOM_RIGHT, "handle_br", rotatedHandleOffset(halfW, halfH))
            )
        } else {
            listOf(
                Triple(ResizeCorner.TOP_LEFT, "handle_tl", rotatedHandleOffset(-halfW, -halfH)),
                Triple(ResizeCorner.TOP_RIGHT, "handle_tr", rotatedHandleOffset(halfW, -halfH)),
                Triple(ResizeCorner.BOTTOM_LEFT, "handle_bl", rotatedHandleOffset(-halfW, halfH)),
                Triple(ResizeCorner.BOTTOM_RIGHT, "handle_br", rotatedHandleOffset(halfW, halfH)),
                Triple(ResizeCorner.TOP_CENTER, "handle_tc", rotatedHandleOffset(0f, -halfH)),
                Triple(ResizeCorner.BOTTOM_CENTER, "handle_bc", rotatedHandleOffset(0f, halfH)),
                Triple(ResizeCorner.CENTER_LEFT, "handle_cl", rotatedHandleOffset(-halfW, 0f)),
                Triple(ResizeCorner.CENTER_RIGHT, "handle_cr", rotatedHandleOffset(halfW, 0f))
            )
        }

        handles.forEach { (corner, tag, offset) ->
            TransformBoundaryHandle(
                corner = corner,
                tag = tag,
                handleSizeDp = handleTouchDp,
                modifier = Modifier.offset { offset },
                canvasWidthPx = canvasWidthPx,
                canvasHeightPx = canvasHeightPx,
                rotationDeg = layer.rotationDeg,
                onStart = { latestOnDragStart() },
                onResize = { dx, dy -> latestOnResizeCorner(corner, dx, dy) },
                onEnd = { latestOnDragFinished() }
            )
        }
    }
}

@Composable
private fun TransformBoundaryHandle(
    corner: ResizeCorner,
    tag: String,
    handleSizeDp: androidx.compose.ui.unit.Dp,
    modifier: Modifier,
    canvasWidthPx: Float,
    canvasHeightPx: Float,
    rotationDeg: Float = 0f,
    onStart: () -> Unit = {},
    onResize: (Float, Float) -> Unit,
    onEnd: () -> Unit
) {
    val latestStart by rememberUpdatedState(onStart)
    val latestResize by rememberUpdatedState(onResize)
    val latestEnd by rememberUpdatedState(onEnd)
    val latestRotation by rememberUpdatedState(rotationDeg)

    val isHorizontalEdge = corner == ResizeCorner.TOP_CENTER || corner == ResizeCorner.BOTTOM_CENTER
    val isVerticalEdge = corner == ResizeCorner.CENTER_LEFT || corner == ResizeCorner.CENTER_RIGHT

    // Touch target centered directly on the transform boundary (clamped cleanly at canvas edges)
    Box(
        modifier = modifier
            .size(handleSizeDp)
            .pointerInput(corner, canvasWidthPx, canvasHeightPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val pointerId = down.id
                    var lastPos = down.position
                    latestStart()
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            change.consume()
                            val dragAmount = change.position - lastPos
                            lastPos = change.position
                            if (dragAmount.x != 0f || dragAmount.y != 0f) {
                                val (localDxPx, localDyPx) = if (kotlin.math.abs(latestRotation) > 0.5f) {
                                    val rad = Math.toRadians((-latestRotation).toDouble())
                                    val c = cos(rad).toFloat()
                                    val s = sin(rad).toFloat()
                                    (dragAmount.x * c - dragAmount.y * s) to (dragAmount.x * s + dragAmount.y * c)
                                } else {
                                    dragAmount.x to dragAmount.y
                                }
                                latestResize(localDxPx / canvasWidthPx, localDyPx / canvasHeightPx)
                            }
                        }
                    } finally {
                        latestEnd()
                    }
                }
            }
            .testTag(tag),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(
                    width = when {
                        isHorizontalEdge -> 16.dp
                        isVerticalEdge -> 7.dp
                        else -> 11.dp
                    },
                    height = when {
                        isHorizontalEdge -> 7.dp
                        isVerticalEdge -> 16.dp
                        else -> 11.dp
                    }
                )
                .background(Color.White, RoundedCornerShape(2.dp))
                .border(1.5.dp, ZroCobalt, RoundedCornerShape(2.dp))
        )
    }
}

object CanvasGestureMath {
    /**
     * Converts a local drag delta measured inside a rotated Compose Box back into unrotated
     * canvas screen coordinates so dragging a rotated layer always follows the user's finger.
     */
    fun rotateLocalDragToCanvas(localDx: Float, localDy: Float, rotationDeg: Float): Pair<Float, Float> {
        if (kotlin.math.abs(rotationDeg) <= 0.5f) return localDx to localDy
        val rad = Math.toRadians(rotationDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        return (localDx * c - localDy * s) to (localDx * s + localDy * c)
    }

    /**
     * Hit-tests a pointer coordinate `(px, py)` in un-translated parent canvas pixel space
     * against a (possibly rotated) [SceneLayer] rectangle.
     */
    fun hitTestRotatedLayer(
        px: Float,
        py: Float,
        layer: SceneLayer,
        canvasWidthPx: Float,
        canvasHeightPx: Float
    ): Boolean {
        val left = layer.x * canvasWidthPx
        val top = layer.y * canvasHeightPx
        val w = (layer.width * canvasWidthPx).coerceAtLeast(1f)
        val h = (layer.height * canvasHeightPx).coerceAtLeast(1f)
        val cx = left + w * 0.5f
        val cy = top + h * 0.5f
        val dx = px - cx
        val dy = py - cy
        val (localX, localY) = if (kotlin.math.abs(layer.rotationDeg) > 0.5f) {
            val rad = Math.toRadians((-layer.rotationDeg).toDouble())
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            (dx * c - dy * s) to (dx * s + dy * c)
        } else {
            dx to dy
        }
        return localX >= -w * 0.5f && localX <= w * 0.5f &&
            localY >= -h * 0.5f && localY <= h * 0.5f
    }

    /**
     * Strict hit-test tie-break priority matching visual draw order from topmost overlay down
     * to background Gameplay Capture so Facecam/overlays always beat Gameplay Capture.
     */
    fun layerHitPriority(layer: SceneLayer): Int = when (layer.type) {
        LayerSourceType.WEBCAM -> 40
        LayerSourceType.CHAT_OVERLAY -> 30
        LayerSourceType.BRB_BANNER,
        LayerSourceType.ENDING_BANNER -> 10
        LayerSourceType.GAMEPLAY_SCREEN -> -10
        LayerSourceType.BACKGROUND -> -20
        else -> 20 // Sponsor/Branding Bar, Text, Images, GIFs, Logos, Web/Browser, Video Overlays
    }

    /**
     * Single shared visibility + lock predicate so canvas hit-testing matches drawn layers exactly.
     * Locked or hidden layers are always skipped so touches pass through cleanly.
     */
    fun isLayerInteractive(layer: SceneLayer, workspace: StudioWorkspaceState): Boolean {
        val isGameplayOrBg = layer.type == LayerSourceType.GAMEPLAY_SCREEN ||
            layer.type == LayerSourceType.BACKGROUND ||
            layer.type == LayerSourceType.BRB_BANNER ||
            layer.type == LayerSourceType.ENDING_BANNER
        val hiddenByBrb = workspace.brbActive &&
            (layer.type == LayerSourceType.GAMEPLAY_SCREEN || layer.type == LayerSourceType.WEBCAM)
        val hiddenByCamOff = layer.type == LayerSourceType.WEBCAM && !workspace.cameraEnabled
        return layer.visible &&
            !layer.locked &&
            !hiddenByBrb &&
            !hiddenByCamOff &&
            (isGameplayOrBg || workspace.overlaysGlobalVisible) &&
            (layer.type != LayerSourceType.CHAT_OVERLAY || workspace.chatOverlayEnabled)
    }

    /**
     * Resolves the winning interactive layer at `(px, py)` in canvas pixels using:
     * 1) Locked/hidden layers skipped via [isInteractive].
     * 2) Sticky priority for an already-selected overlay (non-background/gameplay) when touched
     *    inside its bounds so touching Facecam keeps Facecam active instead of jumping to Gameplay.
     * 3) Strict reverse draw order (`zIndex` desc, then [layerHitPriority] desc) so topmost
     *    overlays (`Facecam`, `Live Chat`, `Sponsor / Branding Bar`) always win over `Gameplay Capture`.
     */
    fun resolveHitLayer(
        px: Float,
        py: Float,
        layers: List<SceneLayer>,
        selectedLayerId: String?,
        canvasWidthPx: Float,
        canvasHeightPx: Float,
        isInteractive: (SceneLayer) -> Boolean
    ): SceneLayer? {
        val interactiveLayers = layers.filter(isInteractive)
        if (interactiveLayers.isEmpty()) return null

        if (selectedLayerId != null) {
            val selected = interactiveLayers.firstOrNull { it.id == selectedLayerId }
            val isFullBackground = selected?.type == LayerSourceType.GAMEPLAY_SCREEN ||
                selected?.type == LayerSourceType.BACKGROUND
            if (selected != null && !isFullBackground &&
                hitTestRotatedLayer(px, py, selected, canvasWidthPx, canvasHeightPx)
            ) {
                return selected
            }
        }

        return interactiveLayers
            .sortedWith(
                compareByDescending<SceneLayer> { it.zIndex }
                    .thenByDescending { layerHitPriority(it) }
            )
            .firstOrNull { l ->
                hitTestRotatedLayer(px, py, l, canvasWidthPx, canvasHeightPx)
            }
    }

    /**
     * Scales transform-handle hit radius down for compact layers like Facecam so the 8 handles
     * never swallow the entire draggable interior body.
     */
    fun effectiveHandleRadiusPx(
        layer: SceneLayer,
        canvasWidthPx: Float,
        canvasHeightPx: Float,
        baseRadiusPx: Float
    ): Float {
        val layerWpx = (layer.width * canvasWidthPx).coerceAtLeast(1f)
        val layerHpx = (layer.height * canvasHeightPx).coerceAtLeast(1f)
        return minOf(baseRadiusPx, minOf(layerWpx, layerHpx) * 0.16f)
    }

    /**
     * Returns true if `(px, py)` in canvas pixels falls within [handleRadiusPx] of the transform
     * handles of [layer] (4 corner handles when [cornersOnly] is true on compact layers like
     * Facecam, so side edges and interior stay freely draggable).
     */
    fun isOnLayerHandle(
        px: Float,
        py: Float,
        layer: SceneLayer,
        canvasWidthPx: Float,
        canvasHeightPx: Float,
        handleRadiusPx: Float,
        cornersOnly: Boolean = false
    ): Boolean {
        val left = layer.x * canvasWidthPx
        val top = layer.y * canvasHeightPx
        val w = (layer.width * canvasWidthPx).coerceAtLeast(1f)
        val h = (layer.height * canvasHeightPx).coerceAtLeast(1f)
        val cx = left + w * 0.5f
        val cy = top + h * 0.5f
        val dx = px - cx
        val dy = py - cy
        val (localX, localY) = if (kotlin.math.abs(layer.rotationDeg) > 0.5f) {
            val rad = Math.toRadians((-layer.rotationDeg).toDouble())
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            (dx * c - dy * s) to (dx * s + dy * c)
        } else {
            dx to dy
        }
        val hw = w * 0.5f
        val hh = h * 0.5f
        val r2 = handleRadiusPx * handleRadiusPx
        val hx = if (cornersOnly) floatArrayOf(-hw, hw, -hw, hw) else floatArrayOf(-hw, 0f, hw, -hw, hw, -hw, 0f, hw)
        val hy = if (cornersOnly) floatArrayOf(-hh, -hh, hh, hh) else floatArrayOf(-hh, -hh, -hh, 0f, 0f, hh, hh, hh)
        for (i in hx.indices) {
            val ddx = localX - hx[i]
            val ddy = localY - hy[i]
            if (ddx * ddx + ddy * ddy <= r2) return true
        }
        return false
    }

    /**
     * Returns true if `(px, py)` falls on any of the 4 edge crop handles when crop mode is active.
     */
    fun isOnCropEdgeHandle(
        px: Float,
        py: Float,
        layer: SceneLayer,
        canvasWidthPx: Float,
        canvasHeightPx: Float,
        handleThicknessPx: Float
    ): Boolean {
        val left = layer.x * canvasWidthPx
        val top = layer.y * canvasHeightPx
        val w = (layer.width * canvasWidthPx).coerceAtLeast(1f)
        val h = (layer.height * canvasHeightPx).coerceAtLeast(1f)
        val cx = left + w * 0.5f
        val cy = top + h * 0.5f
        val halfSpan = minOf(handleThicknessPx * 1.4f, minOf(w, h) * 0.35f)
        val hitLeft = kotlin.math.abs(px - left) <= handleThicknessPx && kotlin.math.abs(py - cy) <= halfSpan
        val hitRight = kotlin.math.abs(px - (left + w)) <= handleThicknessPx && kotlin.math.abs(py - cy) <= halfSpan
        val hitTop = kotlin.math.abs(py - top) <= handleThicknessPx && kotlin.math.abs(px - cx) <= halfSpan
        val hitBottom = kotlin.math.abs(py - (top + h)) <= handleThicknessPx && kotlin.math.abs(px - cx) <= halfSpan
        return hitLeft || hitRight || hitTop || hitBottom
    }
}

/**
 * Measures an uncropped child at its full virtual source size and positions it so ONLY the
 * cropped sub-rectangle `[cropLeft..1-cropRight, cropTop..1-cropBottom]` fills the parent's
 * exact visible bounding box (works identically for Compose Images, GIFs, Video TextureView, and WebView).
 */
private fun Modifier.croppedContentProjection(
    cropLeft: Float,
    cropTop: Float,
    cropRight: Float,
    cropBottom: Float
): Modifier = this.layout { measurable, constraints ->
    val visW = (1f - cropLeft - cropRight).coerceIn(StudioWorkspaceReducer.MIN_CROP_VISIBLE, 1f)
    val visH = (1f - cropTop - cropBottom).coerceIn(StudioWorkspaceReducer.MIN_CROP_VISIBLE, 1f)
    val boxW = constraints.maxWidth.coerceAtLeast(1)
    val boxH = constraints.maxHeight.coerceAtLeast(1)
    val fullW = (boxW / visW).roundToInt().coerceAtLeast(boxW)
    val fullH = (boxH / visH).roundToInt().coerceAtLeast(boxH)
    val placeable = measurable.measure(
        Constraints.fixed(fullW, fullH)
    )
    val offsetX = -(fullW * cropLeft).roundToInt()
    val offsetY = -(fullH * cropTop).roundToInt()
    layout(boxW, boxH) {
        placeable.place(offsetX, offsetY)
    }
}

@Composable
private fun SelectedLayerCropOverlay(
    layer: SceneLayer,
    canvasWidthPx: Float,
    canvasHeightPx: Float,
    onCropStart: () -> Unit = {},
    onCropEdge: (CropEdge, Float) -> Unit,
    onDragFinished: () -> Unit
) {
    val density = LocalDensity.current
    val layerW = (layer.width * canvasWidthPx).coerceAtLeast(20f)
    val layerH = (layer.height * canvasHeightPx).coerceAtLeast(20f)
    val boxLeftPx = (layer.x * canvasWidthPx).roundToInt()
    val boxTopPx = (layer.y * canvasHeightPx).roundToInt()
    val croppedWDp = with(density) { layerW.toDp() }
    val croppedHDp = with(density) { layerH.toDp() }
    val latestOnCropStart by rememberUpdatedState(onCropStart)
    val latestOnCrop by rememberUpdatedState(onCropEdge)
    val latestEnd by rememberUpdatedState(onDragFinished)

    Box(
        modifier = Modifier
            .offset { IntOffset(boxLeftPx, boxTopPx) }
            .size(width = croppedWDp, height = croppedHDp)
            .border(1.5.dp, ZroAmber)
            .testTag("selected_layer_crop_overlay")
    ) {
        // Left edge crop handle
        EdgeCropHandle(
            edge = CropEdge.LEFT,
            tag = "crop_handle_left",
            modifier = Modifier.align(Alignment.CenterStart),
            layerSpanPx = layerW,
            isHorizontal = false,
            onStart = { latestOnCropStart() },
            onCropDelta = { d -> latestOnCrop(CropEdge.LEFT, d) },
            onEnd = { latestEnd() }
        )
        // Right edge crop handle
        EdgeCropHandle(
            edge = CropEdge.RIGHT,
            tag = "crop_handle_right",
            modifier = Modifier.align(Alignment.CenterEnd),
            layerSpanPx = layerW,
            isHorizontal = false,
            onStart = { latestOnCropStart() },
            onCropDelta = { d -> latestOnCrop(CropEdge.RIGHT, d) },
            onEnd = { latestEnd() }
        )
        // Top edge crop handle
        EdgeCropHandle(
            edge = CropEdge.TOP,
            tag = "crop_handle_top",
            modifier = Modifier.align(Alignment.TopCenter),
            layerSpanPx = layerH,
            isHorizontal = true,
            onStart = { latestOnCropStart() },
            onCropDelta = { d -> latestOnCrop(CropEdge.TOP, d) },
            onEnd = { latestEnd() }
        )
        // Bottom edge crop handle
        EdgeCropHandle(
            edge = CropEdge.BOTTOM,
            tag = "crop_handle_bottom",
            modifier = Modifier.align(Alignment.BottomCenter),
            layerSpanPx = layerH,
            isHorizontal = true,
            onStart = { latestOnCropStart() },
            onCropDelta = { d -> latestOnCrop(CropEdge.BOTTOM, d) },
            onEnd = { latestEnd() }
        )
    }
}

@Composable
private fun EdgeCropHandle(
    edge: CropEdge,
    tag: String,
    modifier: Modifier,
    layerSpanPx: Float,
    isHorizontal: Boolean,
    onStart: () -> Unit = {},
    onCropDelta: (Float) -> Unit,
    onEnd: () -> Unit
) {
    val latestStart by rememberUpdatedState(onStart)
    val latestDelta by rememberUpdatedState(onCropDelta)
    val latestEnd by rememberUpdatedState(onEnd)
    val latestSpanPx by rememberUpdatedState(layerSpanPx)

    Box(
        modifier = modifier
            .size(width = if (isHorizontal) 34.dp else 22.dp, height = if (isHorizontal) 22.dp else 34.dp)
            .pointerInput(edge) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val pointerId = down.id
                    var lastPos = down.position
                    latestStart()
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            change.consume()
                            val dragAmount = change.position - lastPos
                            lastPos = change.position
                            val deltaPx = if (isHorizontal) dragAmount.y else dragAmount.x
                            if (deltaPx != 0f) {
                                latestDelta(deltaPx / latestSpanPx.coerceAtLeast(1f))
                            }
                        }
                    } finally {
                        latestEnd()
                    }
                }
            }
            .testTag(tag),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(width = if (isHorizontal) 20.dp else 5.dp, height = if (isHorizontal) 5.dp else 20.dp)
                .background(ZroAmber, RoundedCornerShape(3.dp))
                .border(1.dp, Color.Black, RoundedCornerShape(3.dp))
        )
    }
}

@Composable
private fun LayerContentVisual(
    layer: SceneLayer,
    mirroredFrame: Bitmap?,
    localCapturedFrame: Bitmap? = null,
    isAutoSoloFallback: Boolean = false,
    dualTelemetry: DualPhoneTelemetry,
    cameraSourceMode: CameraSourceMode,
    useFrontCamera: Boolean,
    cameraPermissionGranted: Boolean,
    enableLiveCameraPreview: Boolean,
    audioMeters: AudioMeterState,
    chatMessages: List<YouTubeChatMessage>,
    pinnedChatAuthor: String?,
    pinnedChatText: String?,
    chatTextSizeSp: Float,
    animProgress: Float,
    reducedMotion: Boolean,
    bypassGraphicAdjustment: Boolean = false,
    interactiveEditing: Boolean = true,
    allowWebPageInteraction: Boolean = false,
    onWebScrollChanged: ((Int, Int) -> Unit)? = null,
    onReconnectPeer: (() -> Unit)?
) {
    val bgColor = if (layer.transparentBackground) Color.Transparent else Color(layer.backgroundColorHex)
    val textColor = Color(layer.textColorHex)
    val resolvedFontFamily = when (layer.fontStyle) {
        "MONO" -> JetBrainsMonoFontFamily
        "DISPLAY" -> SpaceGroteskFontFamily
        else -> FontFamily.SansSerif
    }
    val chromaActive = !bypassGraphicAdjustment &&
        layer.graphicAdjustment.enabled &&
        layer.graphicAdjustment.chromaKey.enabled &&
        layer.type.supportsChromaKey()

    val mediaContentScale = if (layer.scaleMode == LayerScaleMode.FIT) {
        ContentScale.Fit
    } else {
        ContentScale.Crop
    }

    when (layer.type) {
        LayerSourceType.GAMEPLAY_SCREEN -> {
            val isPhone2 = dualTelemetry.role == DualPhoneRole.PHONE2_STUDIO
            val isConnected = dualTelemetry.linkState == DualLinkState.CONNECTED
            val liveTelemetry by ZroStreamCoordinator.telemetry.collectAsStateWithLifecycle()
            val liveMirroredFrame by com.example.dualphone.DualPhoneEngine.shared.mirroredFrame.collectAsStateWithLifecycle()
            val liveLocalCapturedFrame by ZroStreamCoordinator.localCapturedFrame.collectAsStateWithLifecycle()
            val effectiveMirrored = mirroredFrame ?: liveMirroredFrame
            val effectiveLocal = localCapturedFrame ?: liveLocalCapturedFrame
            val isLiveStreamingNow = liveTelemetry.state.isActive ||
                (liveTelemetry.captureActive && ZroStreamCoordinator.isCaptureActive())
            val showPersistentMirrorBehind = isPhone2 && isConnected && effectiveMirrored == null && !isLiveStreamingNow
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(if (chromaActive || showPersistentMirrorBehind) Color.Transparent else Color(0xFF0A0D13)),
                contentAlignment = Alignment.Center
            ) {
                // Real gameplay frame priority:
                // 1) Connected 2nd Phone mirrored feed
                // 2) Active zero-copy OpenGL ES live capture TextureView (immediate in Test Mode & Live Mode, zero Bitmap churn)
                // 3) Pre-stream MediaProjection Bitmap preview (or fallback)
                val activeGameplayBitmap: Bitmap? = when {
                    isPhone2 && isConnected -> effectiveMirrored
                    isPhone2 && !isConnected -> if (isAutoSoloFallback) effectiveLocal else null
                    else -> effectiveMirrored ?: effectiveLocal
                }
                val useZeroCopyGlPreview = isLiveStreamingNow &&
                    (!isPhone2 || isAutoSoloFallback) &&
                    effectiveMirrored == null &&
                    !chromaActive

                if (useZeroCopyGlPreview) {
                    LiveGlCapturePreviewSurface(
                        includeOverlays = false,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("live_gl_capture_preview_surface")
                    )
                    if (isPhone2 && !isConnected && isAutoSoloFallback) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = ZroAmber.copy(alpha = 0.88f),
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(6.dp)
                        ) {
                            Text(
                                text = "AUTO SOLO • LOCAL SCREEN",
                                fontSize = 8.sp,
                                fontFamily = JetBrainsMonoFontFamily,
                                fontWeight = FontWeight.Bold,
                                color = Color.Black,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                            )
                        }
                    }
                } else if (activeGameplayBitmap != null && !activeGameplayBitmap.isRecycled) {
                    val displayFrame = remember(activeGameplayBitmap, chromaActive, layer.graphicAdjustment.chromaKey) {
                        if (chromaActive) {
                            ChromaKeyProcessor.applyChromaKey(activeGameplayBitmap, layer.graphicAdjustment.chromaKey)
                        } else {
                            activeGameplayBitmap
                        }
                    }
                    Image(
                        bitmap = displayFrame.asImageBitmap(),
                        contentDescription = if (isPhone2 && isConnected) "Authorized Phone 1 Gameplay Feed" else "Live Phone Screen Capture",
                        contentScale = mediaContentScale,
                        modifier = Modifier.fillMaxSize()
                    )
                    if (isPhone2 && !isConnected && isAutoSoloFallback) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = ZroAmber.copy(alpha = 0.88f),
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(6.dp)
                        ) {
                            Text(
                                text = "AUTO SOLO • LOCAL SCREEN",
                                fontSize = 8.sp,
                                fontFamily = JetBrainsMonoFontFamily,
                                fontWeight = FontWeight.Bold,
                                color = Color.Black,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                            )
                        }
                    }
                } else if (isPhone2 && !isConnected) {
                    // STRICT PRIVACY GUARD: Never show Phone 2's own screen!
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier
                            .padding(12.dp)
                            .testTag("source_disconnected_banner")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.LinkOff,
                            contentDescription = "Source disconnected",
                            tint = ZroAmber,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "SOURCE DISCONNECTED",
                            fontSize = 11.sp,
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.Bold,
                            color = ZroAmber
                        )
                        Text(
                            text = "Waiting for authorized Phone 1 gameplay stream (Phone 2 screen is never captured)",
                            fontSize = 9.sp,
                            color = Color(0xFF9CA3AF),
                            textAlign = TextAlign.Center
                        )
                        if (onReconnectPeer != null) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Surface(
                                onClick = onReconnectPeer,
                                shape = RoundedCornerShape(4.dp),
                                color = ZroCobalt
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.Refresh,
                                        contentDescription = "Reconnect",
                                        tint = Color.White,
                                        modifier = Modifier.size(12.dp)
                                    )
                                    Text("Reconnect", fontSize = 9.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                                }
                            }
                        }
                    }
                } else if (isPhone2 && isConnected && effectiveMirrored == null) {
                    // Persistent TextureView is mounted at the StudioCanvasPreview root so Scene 2/3/4
                    // switches never release the H.264 decoder Surface. Here we only draw the status label
                    // until the first live frame arrives (or when Phone 1 declines).
                    if (dualTelemetry.lastFrameEpochMs == 0L) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color(0xCC0A0E17))
                                .padding(10.dp)
                        ) {
                            Text(
                                text = if (dualTelemetry.screenPermissionState == com.example.studio.ScreenMirrorPermissionState.DENIED) {
                                    "Phone 1 declined screen casting."
                                } else {
                                    "Waiting for Phone 1 screen permission..."
                                },
                                fontSize = 10.sp,
                                fontFamily = JetBrainsMonoFontFamily,
                                fontWeight = FontWeight.SemiBold,
                                color = if (dualTelemetry.screenPermissionState == com.example.studio.ScreenMirrorPermissionState.DENIED) {
                                    Color(0xFFF87171)
                                } else {
                                    ZroAmber
                                },
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                } else {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(10.dp)
                    ) {
                        Text(
                            text = layer.name.ifBlank { "GAMEPLAY SOURCE" }.uppercase(),
                            fontSize = 10.sp,
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF9CA3AF),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = when {
                                isPhone2 && dualTelemetry.screenPermissionState == com.example.studio.ScreenMirrorPermissionState.DENIED ->
                                    "Phone 1 declined screen casting."
                                isPhone2 ->
                                    "Waiting for Phone 1 screen permission..."
                                else ->
                                    "Select an authorized game capture in Live Setup"
                            },
                            fontSize = 9.sp,
                            color = if (isPhone2 && dualTelemetry.screenPermissionState == com.example.studio.ScreenMirrorPermissionState.DENIED) {
                                Color(0xFFF87171)
                            } else {
                                Color(0xFF6B7280)
                            },
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }

        LayerSourceType.MERGED_GROUP -> {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val groupW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                val groupH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
                val density = LocalDensity.current
                layer.mergedChildren.sortedBy { it.zIndex }.forEach { child ->
                    if (!child.visible) return@forEach
                    val cx = child.x * groupW
                    val cy = child.y * groupH
                    val cwDp = with(density) { (child.width * groupW).toDp() }
                    val chDp = with(density) { (child.height * groupH).toDp() }
                    val childShape = when {
                        child.type == LayerSourceType.WEBCAM -> when (child.facecamShape) {
                            FacecamShape.CIRCLE -> CircleShape
                            FacecamShape.SQUARE -> RectangleShape
                            FacecamShape.ROUNDED_RECT -> RoundedCornerShape(8.dp)
                        }
                        child.type == LayerSourceType.GAMEPLAY_SCREEN ||
                            child.type == LayerSourceType.BACKGROUND -> RectangleShape
                        else -> RoundedCornerShape(4.dp)
                    }
                    val childHasCrop = child.cropLeft > 0.001f || child.cropTop > 0.001f ||
                        child.cropRight > 0.001f || child.cropBottom > 0.001f

                    Box(
                        modifier = Modifier
                            .graphicsLayer {
                                translationX = cx
                                translationY = cy
                                rotationZ = child.rotationDeg
                                alpha = child.opacity.coerceIn(0.05f, 1f)
                            }
                            .size(width = cwDp, height = chDp)
                            .applyLayerOuterEffects(
                                adjustment = child.graphicAdjustment,
                                shape = childShape,
                                legacyShadowEnabled = child.shadowEnabled,
                                bypassForBeforePreview = false
                            )
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(childShape)
                                .clipToBounds()
                                .applyLayerInnerGraphicAdjustment(
                                    adjustment = child.graphicAdjustment,
                                    shape = childShape,
                                    bypassForBeforePreview = false
                                )
                        ) {
                            Box(
                                modifier = if (childHasCrop) {
                                    Modifier.croppedContentProjection(
                                        cropLeft = child.cropLeft,
                                        cropTop = child.cropTop,
                                        cropRight = child.cropRight,
                                        cropBottom = child.cropBottom
                                    )
                                } else {
                                    Modifier.fillMaxSize()
                                }
                            ) {
                                LayerContentVisual(
                                    layer = child,
                                    mirroredFrame = mirroredFrame,
                                    localCapturedFrame = localCapturedFrame,
                                    isAutoSoloFallback = isAutoSoloFallback,
                                    dualTelemetry = dualTelemetry,
                                    cameraSourceMode = cameraSourceMode,
                                    useFrontCamera = useFrontCamera,
                                    cameraPermissionGranted = cameraPermissionGranted,
                                    enableLiveCameraPreview = enableLiveCameraPreview,
                                    audioMeters = audioMeters,
                                    chatMessages = chatMessages,
                                    pinnedChatAuthor = pinnedChatAuthor,
                                    pinnedChatText = pinnedChatText,
                                    chatTextSizeSp = chatTextSizeSp,
                                    animProgress = animProgress,
                                    reducedMotion = reducedMotion,
                                    onReconnectPeer = onReconnectPeer
                                )
                            }
                        }
                    }
                }
            }
        }

        LayerSourceType.WEBCAM -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(if (chromaActive) Color.Transparent else Color(0xFF141821)),
                contentAlignment = Alignment.Center
            ) {
                val isPreviewableCamera = cameraSourceMode == CameraSourceMode.PHONE2_FRONT ||
                    cameraSourceMode == CameraSourceMode.PHONE2_REAR ||
                    cameraSourceMode == CameraSourceMode.DJI_USB_UVC ||
                    cameraSourceMode == CameraSourceMode.EXTERNAL_UVC
                val frontCam = cameraSourceMode == CameraSourceMode.PHONE2_FRONT ||
                    (cameraSourceMode != CameraSourceMode.PHONE2_REAR && useFrontCamera)
                if (enableLiveCameraPreview && cameraPermissionGranted && isPreviewableCamera) {
                    if (chromaActive) {
                        CameraXChromaFacecamView(
                            useFront = frontCam,
                            chromaSettings = layer.graphicAdjustment.chromaKey,
                            scaleMode = layer.scaleMode,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        CameraXFacecamPreview(
                            useFront = frontCam,
                            cameraSourceMode = cameraSourceMode,
                            scaleMode = layer.scaleMode,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                } else {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.padding(4.dp)
                    ) {
                        Icon(
                            imageVector = if (cameraPermissionGranted) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                            contentDescription = "Facecam",
                            tint = if (cameraPermissionGranted) ZroEmerald else ZroAmber,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = when (cameraSourceMode) {
                                CameraSourceMode.PHONE2_FRONT -> "FRONT CAM"
                                CameraSourceMode.PHONE2_REAR -> "REAR CAM"
                                CameraSourceMode.DJI_USB_UVC -> "DJI USB/UVC"
                                CameraSourceMode.EXTERNAL_UVC -> "HDMI / UVC"
                                CameraSourceMode.DJI_WIRELESS -> "DJI WIRELESS"
                                CameraSourceMode.PHONE1_REMOTE -> "PHONE 1 CAM"
                            },
                            fontSize = 8.sp,
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFD1D5DB),
                            maxLines = 1
                        )
                    }
                }
            }
        }

        LayerSourceType.IMAGE, LayerSourceType.LOGO, LayerSourceType.GIF -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(if (chromaActive) Color.Transparent else bgColor),
                contentAlignment = Alignment.Center
            ) {
                if (!layer.mediaUri.isNullOrBlank()) {
                    StudioImageLayerView(
                        layer = layer,
                        contentScale = mediaContentScale,
                        bypassGraphicAdjustment = bypassGraphicAdjustment,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text(
                        text = layer.textContent.ifBlank { layer.name },
                        color = textColor,
                        fontSize = (layer.fontSizeSp * 0.72f).coerceIn(8f, 20f).sp,
                        fontFamily = resolvedFontFamily,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(4.dp)
                    )
                }
            }
        }

        LayerSourceType.VIDEO_OVERLAY -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(if (chromaActive) Color.Transparent else Color(0xCC11141B)),
                contentAlignment = Alignment.Center
            ) {
                if (!layer.mediaUri.isNullOrBlank()) {
                    StudioVideoLayerView(
                        layer = layer,
                        bypassGraphicAdjustment = bypassGraphicAdjustment,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = ZroCobalt, modifier = Modifier.size(18.dp))
                        Text(
                            text = layer.name,
                            fontSize = 8.sp,
                            fontFamily = JetBrainsMonoFontFamily,
                            color = Color.White,
                            maxLines = 1
                        )
                    }
                }
            }
        }

        LayerSourceType.BROWSER_WEB -> {
            StudioWebSourceView(
                url = layer.webUrl,
                reloadNonce = layer.webReloadNonce,
                interactiveEditing = interactiveEditing,
                allowPageInteraction = allowWebPageInteraction,
                layerId = layer.id,
                viewportPreset = layer.webViewportPreset,
                cropLeft = layer.cropLeft,
                cropTop = layer.cropTop,
                cropRight = layer.cropRight,
                cropBottom = layer.cropBottom,
                webScrollX = layer.webScrollX,
                webScrollY = layer.webScrollY,
                onWebScrollChanged = onWebScrollChanged,
                chromaKey = if (bypassGraphicAdjustment || !layer.graphicAdjustment.enabled) {
                    com.example.studio.LayerChromaKeySettings.DEFAULT
                } else {
                    layer.graphicAdjustment.chromaKey
                },
                opacity = if (bypassGraphicAdjustment) 1.0f else layer.opacity,
                modifier = Modifier.fillMaxSize()
            )
        }

        LayerSourceType.SUBSCRIBER_COUNTER -> {
            // Subscriber Goal widget removed — keep empty for backward compatibility with legacy scenes
            Box(modifier = Modifier.fillMaxSize())
        }

        LayerSourceType.CHAT_OVERLAY -> {
            val chatShadow = androidx.compose.ui.graphics.Shadow(
                color = Color.Black.copy(alpha = 0.88f),
                offset = Offset(1f, 2f),
                blurRadius = 4f
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Transparent)
                    .padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (!pinnedChatText.isNullOrBlank()) {
                    Text(
                        text = "${pinnedChatAuthor.orEmpty()}: $pinnedChatText",
                        fontSize = (chatTextSizeSp * 0.68f).coerceIn(8f, 13f).sp,
                        fontWeight = FontWeight.SemiBold,
                        color = ZroAmber,
                        style = androidx.compose.ui.text.TextStyle(shadow = chatShadow),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                chatMessages.takeLast(5).forEach { msg ->
                    Text(
                        text = "${msg.authorName}: ${msg.messageText}",
                        fontSize = (chatTextSizeSp * 0.72f).coerceIn(8f, 14f).sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White,
                        style = androidx.compose.ui.text.TextStyle(shadow = chatShadow),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        LayerSourceType.AUDIO_VISUALIZER -> {
            val liveMeters by com.example.audio.ZroAudioEngine.meterState.collectAsStateWithLifecycle()
            val effectiveMeters = if (audioMeters.micLevel > 0f) audioMeters else liveMeters
            val level = effectiveMeters.micLevel.coerceIn(0f, 1f)
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bgColor)
                    .padding(horizontal = 5.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                val weights = listOf(0.55f, 0.85f, 1.0f, 0.72f, 0.92f, 0.62f, 0.78f, 0.50f)
                weights.forEach { w ->
                    val frac = (level * w).coerceIn(0.08f, 1f)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize(frac)
                            .background(if (frac > 0.85f) ZroLiveRed else ZroEmerald, RoundedCornerShape(1.dp))
                    )
                }
            }
        }

        LayerSourceType.BACKGROUND -> {
            Box(modifier = Modifier.fillMaxSize().background(if (chromaActive) Color.Transparent else bgColor)) {
                if (!layer.mediaUri.isNullOrBlank()) {
                    StudioImageLayerView(
                        layer = layer,
                        contentScale = mediaContentScale,
                        bypassGraphicAdjustment = bypassGraphicAdjustment,
                        modifier = Modifier.fillMaxSize()
                    )
                } else if (layer.motionBackgroundEnabled) {
                    BroadcastMotionBackdrop(
                        baseColor = bgColor,
                        accentColor = Color(layer.borderColorHex),
                        progress = if (reducedMotion) 0.25f else animProgress
                    )
                }
            }
        }

        LayerSourceType.BRB_BANNER, LayerSourceType.ENDING_BANNER, LayerSourceType.STARTING_SOON -> {
            val accentColor = Color(layer.borderColorHex)
            val bundledBackdropRes = when (layer.type) {
                LayerSourceType.STARTING_SOON -> R.drawable.img_scene_starting_soon
                LayerSourceType.BRB_BANNER -> R.drawable.img_scene_brb_gaming_1795732558862
                LayerSourceType.ENDING_BANNER -> R.drawable.img_scene_ending_gaming_1795732560448
                else -> R.drawable.img_scene_starting_soon
            }
            Box(modifier = Modifier.fillMaxSize()) {
                if (!layer.mediaUri.isNullOrBlank()) {
                    StudioImageLayerView(
                        layer = layer,
                        contentScale = ContentScale.Crop,
                        bypassGraphicAdjustment = bypassGraphicAdjustment,
                        modifier = Modifier.fillMaxSize()
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0x78080B14))
                    )
                } else if (!layer.transparentBackground) {
                    Image(
                        painter = painterResource(id = bundledBackdropRes),
                        contentDescription = layer.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color(0x55060912),
                                        Color(0x88060912),
                                        Color(0xA8060912)
                                    )
                                )
                            )
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Box(
                        modifier = Modifier
                            .width(42.dp)
                            .height(2.5.dp)
                            .background(accentColor, RoundedCornerShape(2.dp))
                    )
                    Spacer(modifier = Modifier.height(7.dp))
                    Text(
                        text = layer.textContent.ifBlank { layer.name },
                        color = textColor,
                        fontSize = (layer.fontSizeSp * 0.78f).coerceIn(11f, 26f).sp,
                        fontFamily = resolvedFontFamily,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.4.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (layer.subtitleText.isNotBlank()) {
                        Spacer(modifier = Modifier.height(5.dp))
                        Text(
                            text = layer.subtitleText,
                            color = Color(0xFFD6DEEC),
                            fontSize = 9.5.sp,
                            fontFamily = FontFamily.SansSerif,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        LayerSourceType.DECORATIVE_FRAME -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .border(
                        width = layer.borderWidthDp.coerceAtLeast(1.5f).dp,
                        color = Color(layer.borderColorHex),
                        shape = RoundedCornerShape(4.dp)
                    )
            )
        }

        else -> {
            val textShadow = androidx.compose.ui.graphics.Shadow(
                color = Color.Black.copy(alpha = 0.90f),
                offset = Offset(1f, 2f),
                blurRadius = 4f
            )
            val resolvedTextBg = if (layer.type == LayerSourceType.TEXT && layer.transparentBackground) {
                Color.Transparent
            } else {
                bgColor
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(resolvedTextBg)
                    .padding(horizontal = 6.dp, vertical = 3.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = layer.textContent.ifBlank { layer.name },
                    color = textColor,
                    fontSize = (layer.fontSizeSp * 0.72f).coerceIn(8f, 22f).sp,
                    fontFamily = resolvedFontFamily,
                    fontWeight = FontWeight.Bold,
                    style = androidx.compose.ui.text.TextStyle(shadow = textShadow),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun BroadcastMotionBackdrop(
    baseColor: Color,
    accentColor: Color,
    progress: Float
) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawRect(
            brush = Brush.linearGradient(
                colors = listOf(baseColor, Color(0xFF151923), baseColor),
                start = Offset(0f, 0f),
                end = Offset(size.width, size.height)
            )
        )
        // Subtle dark broadcast diagonal scan lines moving smoothly
        val step = 28f
        val shift = progress * step
        val lineColor = accentColor.copy(alpha = 0.09f)
        var x = -size.height + shift
        while (x < size.width + size.height) {
            drawLine(
                color = lineColor,
                start = Offset(x, 0f),
                end = Offset(x + size.height * 0.45f, size.height),
                strokeWidth = 1.2f
            )
            x += step
        }
        // Clean horizontal accent hairline near bottom
        val sweepX = size.width * progress
        drawLine(
            color = accentColor.copy(alpha = 0.35f),
            start = Offset((sweepX - size.width * 0.18f).coerceAtLeast(0f), size.height * 0.88f),
            end = Offset((sweepX + size.width * 0.18f).coerceAtMost(size.width), size.height * 0.88f),
            strokeWidth = 2f
        )
    }
}

/**
 * Non-touch-intercepting [FrameLayout] wrapper for camera preview surfaces (`PreviewView`,
 * `TextureView`, `SurfaceView`) so touch/drag events always pass directly to the Compose canvas
 * gesture layer and Facecam layers can be freely dragged and repositioned anywhere on the stage.
 */
class NonTouchInterceptingPreviewContainer(context: Context) : FrameLayout(context) {
    init {
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        isLongClickable = false
        setOnTouchListener { _, _ -> false }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = false

    override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean = false

    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    override fun onViewAdded(child: View?) {
        super.onViewAdded(child)
        child?.let { disableTouchTree(it) }
    }

    companion object {
        fun disableTouchTree(view: View) {
            view.isClickable = false
            view.isFocusable = false
            view.isFocusableInTouchMode = false
            view.isLongClickable = false
            view.setOnTouchListener { _, _ -> false }
            if (view is ViewGroup) {
                view.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                    override fun onChildViewAdded(parent: View?, child: View?) {
                        child?.let { disableTouchTree(it) }
                    }

                    override fun onChildViewRemoved(parent: View?, child: View?) = Unit
                })
                for (i in 0 until view.childCount) {
                    disableTouchTree(view.getChildAt(i))
                }
            }
        }
    }
}

/**
 * Real CameraX PreviewView used ONLY when the user explicitly toggles Camera ON
 * and has granted runtime CAMERA permission. Supports Front, Rear, and External USB/UVC
 * (including DJI Osmo Action/Pocket UVC webcam mode and HDMI-to-USB UVC capture cards).
 * Uses [NonTouchInterceptingPreviewContainer] and binds CameraX via [LaunchedEffect] (never
 * inside `AndroidView.update`) so dragging the Facecam layer on canvas is instant and smooth.
 */
@androidx.annotation.OptIn(androidx.camera.core.ExperimentalLensFacing::class)
@Composable
fun CameraXFacecamPreview(
    useFront: Boolean,
    modifier: Modifier = Modifier,
    cameraSourceMode: CameraSourceMode = if (useFront) CameraSourceMode.PHONE2_FRONT else CameraSourceMode.PHONE2_REAR,
    scaleMode: LayerScaleMode = LayerScaleMode.STRETCH
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = androidx.compose.ui.platform.LocalContext.current
    var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            NonTouchInterceptingPreviewContainer(ctx).apply {
                val pv = PreviewView(ctx).apply {
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = if (scaleMode == LayerScaleMode.FIT) {
                        PreviewView.ScaleType.FIT_CENTER
                    } else {
                        PreviewView.ScaleType.FILL_CENTER
                    }
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                NonTouchInterceptingPreviewContainer.disableTouchTree(pv)
                addView(pv)
                previewViewRef = pv
            }
        },
        update = { container ->
            val pv = (container.getChildAt(0) as? PreviewView) ?: return@AndroidView
            val targetScale = if (scaleMode == LayerScaleMode.FIT) {
                PreviewView.ScaleType.FIT_CENTER
            } else {
                PreviewView.ScaleType.FILL_CENTER
            }
            if (pv.scaleType != targetScale) {
                pv.scaleType = targetScale
            }
            NonTouchInterceptingPreviewContainer.disableTouchTree(pv)
        }
    )

    LaunchedEffect(previewViewRef, lifecycleOwner, useFront, cameraSourceMode) {
        val pv = previewViewRef ?: return@LaunchedEffect
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            runCatching {
                val cameraProvider = providerFuture.get()
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = pv.surfaceProvider
                }
                val wantExternal = cameraSourceMode == CameraSourceMode.DJI_USB_UVC ||
                    cameraSourceMode == CameraSourceMode.EXTERNAL_UVC
                val selector = if (wantExternal) {
                    CameraSelector.Builder()
                        .addCameraFilter { cameras ->
                            val external = cameras.filter { cam ->
                                cam.lensFacing == CameraSelector.LENS_FACING_EXTERNAL
                            }
                            if (external.isNotEmpty()) external else cameras.take(1)
                        }
                        .build()
                } else if (cameraSourceMode == CameraSourceMode.PHONE2_FRONT || useFront) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }
                cameraProvider.unbindAll()
                if (cameraProvider.hasCamera(selector)) {
                    cameraProvider.bindToLifecycle(lifecycleOwner, selector, preview)
                } else {
                    val fallback = if (useFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                    if (cameraProvider.hasCamera(fallback)) {
                        cameraProvider.bindToLifecycle(lifecycleOwner, fallback, preview)
                    }
                }
            }
        }, ContextCompat.getMainExecutor(context))
    }

    DisposableEffect(lifecycleOwner, useFront, cameraSourceMode) {
        onDispose {
            runCatching {
                val future = ProcessCameraProvider.getInstance(context)
                if (future.isDone) {
                    future.get().unbindAll()
                }
            }
        }
    }
}

/**
 * Full-screen YouTube-standard 16:9 broadcast output preview dialog.
 * Allows checking exact final live output (layers, chroma key, facecam, borders, safe area)
 * before or during a live broadcast.
 */
@Composable
fun FullScreen16x9PreviewDialog(
    workspace: StudioWorkspaceState,
    mirroredFrame: Bitmap?,
    localCapturedFrame: Bitmap? = null,
    audioMeters: AudioMeterState,
    chatMessages: List<YouTubeChatMessage>,
    dualTelemetry: DualPhoneTelemetry,
    cameraPermissionGranted: Boolean,
    resolutionLabel: String,
    fps: Int,
    statusLabel: String,
    sourceLabel: String,
    isLive: Boolean,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF05070B))
                .padding(horizontal = 12.dp, vertical = 14.dp)
                .testTag("fullscreen_preview_dialog"),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top Broadcast HUD bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = if (isLive) ZroLiveRed else Color(0xFF1F2430)
                    ) {
                        Text(
                            text = statusLabel,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = JetBrainsMonoFontFamily,
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    Column {
                        Text(
                            text = "YouTube 16:9 Live Output Preview",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        Text(
                            text = "$resolutionLabel • ${fps} FPS • $sourceLabel",
                            fontSize = 11.sp,
                            fontFamily = JetBrainsMonoFontFamily,
                            color = Color(0xFF9CA3AF)
                        )
                    }
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("fullscreen_preview_close_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FullscreenExit,
                        contentDescription = "Exit full-screen preview",
                        tint = Color.White
                    )
                }
            }

            // Full-bleed 16:9 YouTube Output Canvas (zero grid/editing chrome)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                val cleanPreviewWorkspace = remember(workspace) {
                    workspace.copy(
                        showGrid = false,
                        showSnapGuides = false,
                        showSafeArea = false,
                        canvasZoom = 1f,
                        selectedLayerId = null
                    )
                }
                val previewAspect = if (workspace.activeScene.isVertical) 9f / 16f else 16f / 9f
                StudioCanvasPreview(
                    workspace = cleanPreviewWorkspace,
                    mirroredFrame = mirroredFrame,
                    localCapturedFrame = localCapturedFrame,
                    audioMeters = audioMeters,
                    chatMessages = chatMessages,
                    reducedMotion = false,
                    dualTelemetry = dualTelemetry,
                    cameraPermissionGranted = cameraPermissionGranted,
                    enableLiveCameraPreview = workspace.cameraEnabled && cameraPermissionGranted,
                    interactive = false,
                    modifier = if (workspace.activeScene.isVertical) {
                        Modifier.aspectRatio(previewAspect)
                    } else {
                        Modifier.fillMaxWidth().aspectRatio(previewAspect)
                    }
                )
            }

            // Bottom scene readout bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Scene: ${workspace.activeScene.name} (${workspace.activeScene.layers.count { it.visible }} active layers)",
                    fontSize = 11.sp,
                    fontFamily = JetBrainsMonoFontFamily,
                    color = Color(0xFF9CA3AF)
                )
                Surface(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(6.dp),
                    color = Color(0xFF1A202E),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                        Text("Close Preview", fontSize = 11.sp, color = Color.White, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}

/**
 * Zero-copy OpenGL ES live capture preview host bound directly to [ZroStreamCoordinator.liveStudioPreviewTarget].
 * Wrapped inside [NonTouchInterceptingPreviewContainer] so dragging/selecting layers on the canvas works smoothly,
 * and cleans up its EGL window Surface immediately on detach/background for zero GPU cost while gaming.
 */
@Composable
private fun LiveGlCapturePreviewSurface(
    includeOverlays: Boolean = true,
    modifier: Modifier = Modifier
) {
    val activeSurfaceHolder = remember { arrayOfNulls<Surface>(1) }
    val textureViewHolder = remember { arrayOfNulls<TextureView>(1) }
    val latestIncludeOverlays by rememberUpdatedState(includeOverlays)
    val lifecycleOwner = LocalLifecycleOwner.current

    fun attachIfAvailable(tv: TextureView?) {
        val view = tv ?: return
        val st = view.surfaceTexture
        if (!view.isAvailable || st == null || view.width <= 0 || view.height <= 0) return
        runCatching { st.setDefaultBufferSize(view.width, view.height) }
        val existing = activeSurfaceHolder[0]
        val surface = if (existing != null && existing.isValid) {
            existing
        } else {
            ZroStreamCoordinator.clearLiveStudioPreviewSurfaceIfMatches(existing, releaseAfterClear = true)
            runCatching { Surface(st) }.getOrNull()?.takeIf { it.isValid }.also {
                activeSurfaceHolder[0] = it
            }
        }
        if (surface != null && surface.isValid) {
            ZroStreamCoordinator.setLiveStudioPreviewSurface(
                surface = surface,
                width = view.width,
                height = view.height,
                includeOverlays = latestIncludeOverlays
            )
            ZroStreamCoordinator.requestPreviewRefresh()
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                attachIfAvailable(textureViewHolder[0])
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            val prev = activeSurfaceHolder[0]
            activeSurfaceHolder[0] = null
            textureViewHolder[0] = null
            ZroStreamCoordinator.clearLiveStudioPreviewSurfaceIfMatches(prev, releaseAfterClear = true)
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            NonTouchInterceptingPreviewContainer(ctx).apply {
                val tv = TextureView(ctx).apply {
                    isOpaque = true
                    isClickable = false
                    isFocusable = false
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                            if (width <= 0 || height <= 0) return
                            runCatching { st.setDefaultBufferSize(width, height) }
                            val prev = activeSurfaceHolder[0]
                            ZroStreamCoordinator.clearLiveStudioPreviewSurfaceIfMatches(prev, releaseAfterClear = true)
                            val surface = runCatching { Surface(st) }.getOrNull()?.takeIf { it.isValid }
                            activeSurfaceHolder[0] = surface
                            ZroStreamCoordinator.setLiveStudioPreviewSurface(
                                surface = surface,
                                width = width,
                                height = height,
                                includeOverlays = latestIncludeOverlays
                            )
                            ZroStreamCoordinator.requestPreviewRefresh()
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                            if (width <= 0 || height <= 0) return
                            runCatching { st.setDefaultBufferSize(width, height) }
                            val surface = activeSurfaceHolder[0]
                            if (surface != null && surface.isValid) {
                                ZroStreamCoordinator.setLiveStudioPreviewSurface(
                                    surface = surface,
                                    width = width,
                                    height = height,
                                    includeOverlays = latestIncludeOverlays
                                )
                                ZroStreamCoordinator.requestPreviewRefresh()
                            } else {
                                attachIfAvailable(this@apply)
                            }
                        }

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            val prev = activeSurfaceHolder[0]
                            activeSurfaceHolder[0] = null
                            ZroStreamCoordinator.clearLiveStudioPreviewSurfaceIfMatches(prev, releaseAfterClear = true)
                            return true
                        }

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                    }
                }
                textureViewHolder[0] = tv
                addView(
                    tv,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
        },
        update = { container ->
            val tv = textureViewHolder[0] ?: (container.getChildAt(0) as? TextureView)
            if (tv != null) {
                textureViewHolder[0] = tv
                attachIfAvailable(tv)
            }
        }
    )
}

