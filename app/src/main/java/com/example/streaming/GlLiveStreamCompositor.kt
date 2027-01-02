package com.example.streaming

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.example.R
import com.example.audio.ZroAudioEngine
import com.example.studio.LayerScaleMode
import com.example.studio.LayerSourceType
import com.example.studio.SceneLayer
import com.example.studio.SceneSlot
import com.example.studio.StudioWorkspaceState
import com.example.studio.WebLayerManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure GPU Zero-Copy OpenGL ES 2.0 Live Broadcast Compositor.
 *
 * Pipeline:
 *   `VirtualDisplay` -> `SurfaceTexture` (`GL_TEXTURE_EXTERNAL_OES`) -> OpenGL ES Compositor -> `MediaCodec.createInputSurface()`
 *
 * Key optimizations for BGMI & low-end Android devices:
 * 1. **Zero-Copy Gameplay Capture**: Gameplay frames flow directly through GPU external OES
 *    textures with zero CPU `ImageReader` readback and zero `Bitmap.compress()`.
 * 2. **Strict 16:9 Landscape Aspect Lock**: Uses pre-allocated aspect-fit / aspect-fill
 *    matrices so 20:9 ultrawide phones never stretch or rotate sideways on 1280x720 / 1920x1080 output.
 * 3. **Zero-Allocation `onDrawFrame()`**: All vertex/texCoord buffers, 4x4 matrices, shader handles,
 *    and texture slots are pre-allocated at initialization.
 * 4. **Overlay Upload Throttling**:
 *    - Static PNG/JPG/WebP image overlays upload to GPU ONLY when their URI/revision changes.
 *    - WebView overlays throttle texture uploads to 10–15 FPS (`WEB_OVERLAY_UPLOAD_INTERVAL_MS = 80ms`).
 *    - GPU Chroma Key & normalized UV crop run in fragment shader via [GlChromaShaderSpec].
 * 5. **Monotonic Presentation Timestamps**: Calls `EGLExt.eglPresentationTimeANDROID()` using the
 *    exact monotonic `System.nanoTime()` clock shared with `ZroAudioEngine` for drift-free A/V sync.
 */
class GlLiveStreamCompositor(
    private val context: Context,
    val outputWidth: Int,
    val outputHeight: Int,
    private val targetFps: Int = DEFAULT_FPS,
    private val lockLandscape16x9: Boolean = true
) {
    companion object {
        private const val TAG = "GlLiveStreamCompositor"
        const val DEFAULT_FPS = 30
        const val IN_APP_PREVIEW_MAX_FPS = 30
        const val IN_APP_PREVIEW_MIN_INTERVAL_MS = 33L // Clean 30 FPS throttle for in-app preview
        const val WEB_OVERLAY_UPLOAD_INTERVAL_MS = 80L // ~12.5 FPS (within 10–15 FPS budget)
        private const val MAX_OVERLAY_SLOTS = 12
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val OES_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uMvpMatrix;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        internal const val OES_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            uniform samplerExternalOES uTexture;
            uniform vec4 uCropRect;
            uniform float uAlpha;
            uniform vec2 uTexelSize;
            uniform float uSharpenStrength;
            varying vec2 vTexCoord;
            void main() {
                vec2 uv = clamp(vTexCoord, vec2(0.0), vec2(1.0));
                float visW = max(0.05, 1.0 - uCropRect.x - uCropRect.z);
                float visH = max(0.05, 1.0 - uCropRect.y - uCropRect.w);
                vec2 croppedUv = vec2(
                    uCropRect.x + uv.x * visW,
                    uCropRect.y + uv.y * visH
                );
                vec4 center = texture2D(uTexture, croppedUv);
                // VirtualDisplay RGBX/RGBA buffers can report alpha=0.0 on some Qualcomm/MediaTek/ROM drivers;
                // always treat captured gameplay as opaque and modulate strictly by layer uAlpha.
                float outAlpha = clamp(uAlpha, 0.0, 1.0);
                if (uSharpenStrength > 0.001) {
                    vec2 stepUv = uTexelSize * vec2(visW, visH);
                    vec3 blur = (
                        texture2D(uTexture, clamp(croppedUv + vec2(stepUv.x, 0.0), vec2(0.0), vec2(1.0))).rgb +
                        texture2D(uTexture, clamp(croppedUv - vec2(stepUv.x, 0.0), vec2(0.0), vec2(1.0))).rgb +
                        texture2D(uTexture, clamp(croppedUv + vec2(0.0, stepUv.y), vec2(0.0), vec2(1.0))).rgb +
                        texture2D(uTexture, clamp(croppedUv - vec2(0.0, stepUv.y), vec2(0.0), vec2(1.0))).rgb
                    ) * 0.25;
                    vec3 crispRgb = clamp(center.rgb + (center.rgb - blur) * uSharpenStrength, 0.0, 1.0);
                    gl_FragColor = vec4(crispRgb, outAlpha);
                } else {
                    gl_FragColor = vec4(center.rgb, outAlpha);
                }
            }
        """

        private const val OVERLAY_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uMvpMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTexCoord = aTexCoord;
            }
        """

        // Pure opaque blit shader for copying the single composed offscreen FBO texture identically
        // to all 3 outputs (MediaCodec encoder, in-app Live Studio Preview, floating Preview).
        private const val BLIT_FRAGMENT_SHADER = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            uniform sampler2D uTexture;
            varying vec2 vTexCoord;
            void main() {
                vec3 rgb = texture2D(uTexture, clamp(vTexCoord, vec2(0.0), vec2(1.0))).rgb;
                gl_FragColor = vec4(rgb, 1.0);
            }
        """

        // Fullscreen quad: X, Y
        private val QUAD_VERTICES = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
        )

        // OpenGL texture coordinates (bottom-left origin)
        private val QUAD_TEX_COORDS_OES = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )

        // Bitmap/Android 2D texture coordinates (top-left origin flipped Y for GLUtils.texImage2D)
        private val QUAD_TEX_COORDS_2D = floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f
        )

        /**
         * Computes a pure 4x4 scale matrix that maps a source frame ([srcWidth] x [srcHeight])
         * cleanly into the locked output canvas ([dstWidth] x [dstHeight]) without stretching
         * or rotating sideways (e.g., 20:9 ultrawide gameplay into locked 16:9 landscape output).
         *
         * Writes directly into [outMatrix] (length >= 16) with zero allocations.
         */
        fun computeAspectLockMatrix(
            srcWidth: Int,
            srcHeight: Int,
            dstWidth: Int,
            dstHeight: Int,
            fillMode: Boolean,
            outMatrix: FloatArray
        ) {
            require(outMatrix.size >= 16) { "outMatrix must have at least 16 elements" }
            setIdentity(outMatrix)
            if (srcWidth <= 0 || srcHeight <= 0 || dstWidth <= 0 || dstHeight <= 0) return

            val srcAspect = srcWidth.toFloat() / srcHeight.toFloat()
            val dstAspect = dstWidth.toFloat() / dstHeight.toFloat()
            if (kotlin.math.abs(srcAspect - dstAspect) < 0.002f) return

            val scaleX: Float
            val scaleY: Float
            if (fillMode) {
                // Aspect-Fill (center crop): no letterboxing, no distortion
                if (srcAspect > dstAspect) {
                    scaleX = srcAspect / dstAspect
                    scaleY = 1f
                } else {
                    scaleX = 1f
                    scaleY = dstAspect / srcAspect
                }
            } else {
                // Aspect-Fit (letterbox/pillarbox): preserve full HUD, zero stretching
                if (srcAspect > dstAspect) {
                    scaleX = 1f
                    scaleY = dstAspect / srcAspect
                } else {
                    scaleX = srcAspect / dstAspect
                    scaleY = 1f
                }
            }
            outMatrix[0] = scaleX
            outMatrix[5] = scaleY
        }

        /**
         * Builds a layer placement MVP matrix in OpenGL NDC space `[-1, 1]` from normalized
         * top-left Studio coordinates `(normX, normY, normW, normH)` with zero allocations.
         */
        fun computeLayerNdcMatrix(
            normX: Float,
            normY: Float,
            normW: Float,
            normH: Float,
            outMatrix: FloatArray
        ) {
            require(outMatrix.size >= 16) { "outMatrix must have at least 16 elements" }
            setIdentity(outMatrix)
            val safeW = normW.coerceIn(0.01f, 2f)
            val safeH = normH.coerceIn(0.01f, 2f)
            val centerNdcX = (normX + safeW * 0.5f) * 2f - 1f
            val centerNdcY = 1f - (normY + safeH * 0.5f) * 2f
            outMatrix[0] = safeW
            outMatrix[5] = safeH
            outMatrix[12] = centerNdcX
            outMatrix[13] = centerNdcY
        }

        /**
         * Builds a layer placement MVP matrix in OpenGL NDC space `[-1, 1]` including optional
         * aspect-correct rotation around the layer center in destination pixel coordinates.
         */
        fun computeLayerNdcMatrix(
            normX: Float,
            normY: Float,
            normW: Float,
            normH: Float,
            rotationDeg: Float,
            dstWidth: Int,
            dstHeight: Int,
            outMatrix: FloatArray
        ) {
            if (kotlin.math.abs(rotationDeg) <= 0.5f || dstWidth <= 0 || dstHeight <= 0) {
                computeLayerNdcMatrix(normX, normY, normW, normH, outMatrix)
                return
            }
            require(outMatrix.size >= 16) { "outMatrix must have at least 16 elements" }
            val safeW = normW.coerceIn(0.01f, 2f)
            val safeH = normH.coerceIn(0.01f, 2f)
            val centerNdcX = (normX + safeW * 0.5f) * 2f - 1f
            val centerNdcY = 1f - (normY + safeH * 0.5f) * 2f
            val aspect = dstWidth.toFloat() / dstHeight.toFloat()
            // Convert quad from NDC into square pixel-aspect space, rotate clockwise (-deg in GL), then back to NDC
            setIdentity(outMatrix)
            Matrix.translateM(outMatrix, 0, centerNdcX, centerNdcY, 0f)
            Matrix.scaleM(outMatrix, 0, 1f / aspect, 1f, 1f)
            Matrix.rotateM(outMatrix, 0, -rotationDeg, 0f, 0f, 1f)
            Matrix.scaleM(outMatrix, 0, safeW * aspect, safeH, 1f)
        }

        /**
         * Determines whether gameplay capture should use aspect-FIT (never cropping/zooming out of frame).
         * Always enforces aspect-FIT when source and destination orientations differ (e.g., 9:16 portrait
         * phone home screen inside a 16:9 landscape broadcast canvas), guaranteeing the portrait screen
         * renders centered at full canvas height and expands smoothly to full 16:9 in landscape games.
         */
        fun shouldUseAspectFitForGameplay(
            srcWidth: Int,
            srcHeight: Int,
            dstWidth: Int,
            dstHeight: Int,
            scaleMode: LayerScaleMode
        ): Boolean {
            if (scaleMode == LayerScaleMode.FIT) return true
            if (srcWidth <= 0 || srcHeight <= 0 || dstWidth <= 0 || dstHeight <= 0) return true
            val srcPortrait = srcHeight > srcWidth
            val dstPortrait = dstHeight > dstWidth
            if (srcPortrait != dstPortrait) return true
            return false
        }

        /**
         * Rejects degenerate/all-zero SurfaceTexture transform matrices that can occur on driver reset
         * and would otherwise collapse sampled gameplay UVs into a single corner pixel.
         */
        fun isValidTransformMatrix(m: FloatArray): Boolean {
            if (m.size < 16) return false
            val det2x2 = kotlin.math.abs(m[0] * m[5] - m[1] * m[4])
            return det2x2.isFinite() && det2x2 > 0.001f
        }

        private fun setIdentity(m: FloatArray) {
            for (i in 0 until 16) m[i] = 0f
            m[0] = 1f
            m[5] = 1f
            m[10] = 1f
            m[15] = 1f
        }
    }

    /** Pre-allocated texture slot for static PNG overlays or throttled WebView overlays. */
    private class OverlayTextureSlot(val textureId: Int) {
        var layerId: String = ""
        var contentKey: String = ""
        var lastUploadElapsedMs: Long = 0L
        var lastWebRevision: Long = -1L
        var hasValidTexture: Boolean = false
        var lastUsedFrame: Long = 0L
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var usingPbufferSurface: Boolean = false

    val hasEncoderSurface: Boolean
        get() = !usingPbufferSurface && eglSurface != EGL14.EGL_NO_SURFACE

    // Optional secondary zero-copy EGL window surface for in-app Live Studio Preview (30fps throttled)
    private var boundPreviewSurface: Surface? = null
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewLastSwapMs: Long = 0L

    // Optional tertiary zero-copy EGL window surface for Floating Overlay Preview TextureView (30fps throttled)
    private var boundFloatingSurface: Surface? = null
    private var floatingEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var floatingLastSwapMs: Long = 0L

    // Single offscreen composed FBO holding the authoritative composed broadcast frame (Gameplay + Overlays)
    private var composedFboId = 0
    private var composedTexId = 0
    private var composedFboW = 0
    private var composedFboH = 0
    private var hasValidComposedFrame = false
    private val eglDimQueryBuf = IntArray(1)

    // Anti-mirror GPU snapshot FBO holding the latest clean scene/gameplay frame captured
    // BEFORE the floating panel expands in Full Screen capture mode (prevents infinity mirror).
    private var cleanFloatingFboId = 0
    private var cleanFloatingTexId = 0
    private var cleanFloatingFboW = 0
    private var cleanFloatingFboH = 0
    private var hasValidCleanFloatingFrame = false
    private var lastCleanFloatingCopyMs = 0L

    private var blitProgram = 0
    private var blitPosLoc = -1
    private var blitTexLoc = -1
    private var blitMvpLoc = -1
    private var blitSamplerLoc = -1

    private var oesProgram = 0
    private var oesPosLoc = -1
    private var oesTexLoc = -1
    private var oesMvpLoc = -1
    private var oesTexMatrixLoc = -1
    private var oesCropLoc = -1
    private var oesAlphaLoc = -1
    private var oesSamplerLoc = -1
    private var oesTexelSizeLoc = -1
    private var oesSharpenStrengthLoc = -1

    @Volatile var thermalMitigationActive: Boolean = false
    private val isLowEndDevice: Boolean = WebLayerManager.isLowEndDevice(context)

    private var overlayProgram = 0
    private var overlayPosLoc = -1
    private var lastHealthLogMs = 0L
    private var overlayTexLoc = -1
    private var overlayMvpLoc = -1
    private var overlaySamplerLoc = -1
    private var overlayCropLoc = -1
    private var overlayKeyColorLoc = -1
    private var overlayChromaEnabledLoc = -1
    private var overlaySimLoc = -1
    private var overlaySmoothLoc = -1
    private var overlaySpillLoc = -1
    private var overlayIsLumaLoc = -1
    private var overlayAlphaLoc = -1

    private var oesTextureId = 0
    private var statusCardTextureId = 0
    private var statusCardUploaded = false
    private var sceneCanvasTextureId = 0
    private var sceneCanvasUploaded = false
    private var sceneCanvasBitmap: Bitmap? = null
    private var sceneCanvas: Canvas? = null
    private var lastSceneCanvasSignature: Int = 0
    private var lastSceneCanvasUploadMs: Long = 0L
    private val studioCanvasCompositor: StudioLiveCompositor by lazy { StudioLiveCompositor(context) }
    private val pendingEvictLayerIds = ConcurrentHashMap.newKeySet<String>()

    private var surfaceTexture: SurfaceTexture? = null
    private var inputVirtualSurface: Surface? = null

    val virtualDisplaySurface: Surface?
        get() = inputVirtualSurface

    private val frameAvailable = AtomicBoolean(false)
    private val initialized = AtomicBoolean(false)
    private val hasReceivedOesFrame = AtomicBoolean(false)
    private val receivedOesFrameCount = AtomicLong(0L)
    @Volatile private var lastOesTimestampNsValue = 0L
    private val pendingBufferResize = AtomicBoolean(false)
    private var lastOesPollElapsedMs = 0L
    private var lastOesErrorLogMs = 0L
    private var lastGlErrorLogMs = 0L
    private val sourceWidth = AtomicInteger(outputWidth)
    private val sourceHeight = AtomicInteger(outputHeight)

    val oesFramesReceived: Long
        get() = receivedOesFrameCount.get()

    val lastOesTimestampNs: Long
        get() = lastOesTimestampNsValue

    // Pre-allocated zero-GC buffers & matrices used inside onDrawFrame()
    private val vertexBuffer: FloatBuffer = ByteBuffer.allocateDirect(QUAD_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(QUAD_VERTICES); position(0) }

    private val texCoordOesBuffer: FloatBuffer = ByteBuffer.allocateDirect(QUAD_TEX_COORDS_OES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(QUAD_TEX_COORDS_OES); position(0) }

    private val texCoord2DBuffer: FloatBuffer = ByteBuffer.allocateDirect(QUAD_TEX_COORDS_2D.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(QUAD_TEX_COORDS_2D); position(0) }

    private val stMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val layerMvpMatrix = FloatArray(16)
    private val tempCombinedMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16).also { setIdentity(it) }
    private val overlaySlots = ArrayList<OverlayTextureSlot>(MAX_OVERLAY_SLOTS)
    private val failedImageKeys = HashSet<String>()
    private var frameCounter = 0L

    /** Strict frame interval in nanoseconds (supports 15..90 FPS). */
    val frameIntervalNs: Long = 1_000_000_000L / targetFps.coerceIn(15, 90)

    /**
     * Initializes EGL14 on the caller's dedicated GL thread and binds to [encoderInputSurface]
     * (from `MediaCodec.createInputSurface()`), or to a 1x1 offscreen EGL pbuffer surface when
     * [encoderInputSurface] is `null` (offline Test Mode / unified preview pipeline).
     * Returns `false` cleanly if EGL is unavailable.
     */
    fun initialize(encoderInputSurface: Surface?, callbackHandler: Handler): Boolean {
        if (initialized.get()) return true
        return try {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return false
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return false
            eglDisplay = display

            val attribRgbaPbuffer = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val attribRgba = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val attribRgb = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            val choseRgbaPbuffer = EGL14.eglChooseConfig(display, attribRgbaPbuffer, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null
            val choseRgba = !choseRgbaPbuffer &&
                EGL14.eglChooseConfig(display, attribRgba, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null
            val choseConfig = choseRgbaPbuffer || choseRgba || (
                EGL14.eglChooseConfig(display, attribRgb, 0, configs, 0, 1, numConfigs, 0) &&
                    numConfigs[0] > 0 && configs[0] != null
                )
            if (!choseConfig) {
                Log.e(TAG, "eglChooseConfig failed (err=0x${Integer.toHexString(EGL14.eglGetError())})")
                release()
                return false
            }
            val config = configs[0]!!
            eglConfig = config

            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
            )
            val ctx = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
            if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) {
                Log.e(TAG, "eglCreateContext failed (err=0x${Integer.toHexString(EGL14.eglGetError())})")
                release()
                return false
            }
            eglContext = ctx

            val useWindow = encoderInputSurface != null && encoderInputSurface.isValid
            val surf = if (useWindow) {
                EGL14.eglCreateWindowSurface(display, config, encoderInputSurface, intArrayOf(EGL14.EGL_NONE), 0)
            } else {
                EGL14.eglCreatePbufferSurface(
                    display,
                    config,
                    intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                    0
                )
            }
            if (surf == null || surf == EGL14.EGL_NO_SURFACE) {
                Log.e(TAG, "eglCreateSurface(useWindow=$useWindow) failed (err=0x${Integer.toHexString(EGL14.eglGetError())})")
                release()
                return false
            }
            eglSurface = surf
            usingPbufferSurface = !useWindow

            if (!EGL14.eglMakeCurrent(display, surf, surf, ctx)) {
                Log.e(TAG, "eglMakeCurrent(primary) failed (err=0x${Integer.toHexString(EGL14.eglGetError())})")
                release()
                return false
            }

            // Compile OES gameplay shader + 2D overlay Chroma/Crop shader + shared FBO blit shader
            oesProgram = buildProgram(OES_VERTEX_SHADER, OES_FRAGMENT_SHADER)
            overlayProgram = buildProgram(
                OVERLAY_VERTEX_SHADER,
                GlChromaShaderSpec.FRAGMENT_SHADER_2D
            )
            blitProgram = buildProgram(OVERLAY_VERTEX_SHADER, BLIT_FRAGMENT_SHADER)
            if (oesProgram == 0 || overlayProgram == 0 || blitProgram == 0) {
                release()
                return false
            }
            cacheUniformLocations()

            // Allocate external OES texture for VirtualDisplay zero-copy input
            val texIds = IntArray(1 + 2 + MAX_OVERLAY_SLOTS)
            GLES20.glGenTextures(texIds.size, texIds, 0)
            oesTextureId = texIds[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            // Pre-allocate 2D texture for Privacy Shield card
            statusCardTextureId = texIds[1]
            configure2DTexture(statusCardTextureId)

            // Pre-allocate 2D texture for Screen 2 / 3 / 4 & Studio Canvas widgets (Text/Chat/Banners)
            sceneCanvasTextureId = texIds[2]
            configure2DTexture(sceneCanvasTextureId)

            // Pre-allocate overlay texture slot pool (zero allocations inside onDrawFrame)
            overlaySlots.clear()
            for (i in 0 until MAX_OVERLAY_SLOTS) {
                val id = texIds[3 + i]
                configure2DTexture(id)
                overlaySlots.add(OverlayTextureSlot(id))
            }

            if (!ensureComposedFbo(outputWidth, outputHeight)) {
                Log.w(TAG, "Composed offscreen FBO unavailable at ${outputWidth}x${outputHeight}; encoder-direct fallback enabled")
            }

            // Create SurfaceTexture + Surface for VirtualDisplay on this exact GL/EGL thread
            val initSrcW = sourceWidth.get().coerceAtLeast(16)
            val initSrcH = sourceHeight.get().coerceAtLeast(16)
            val st = SurfaceTexture(oesTextureId).apply {
                setDefaultBufferSize(initSrcW, initSrcH)
                setOnFrameAvailableListener({
                    frameAvailable.set(true)
                }, callbackHandler)
            }
            surfaceTexture = st
            inputVirtualSurface = Surface(st)
            setIdentity(stMatrix)
            pendingBufferResize.set(false)

            GLES20.glViewport(0, 0, outputWidth, outputHeight)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

            val initGlErr = GLES20.glGetError()
            if (initGlErr != GLES20.GL_NO_ERROR) {
                Log.w(TAG, "GL init warning (err=0x${Integer.toHexString(initGlErr)})")
            }
            Log.i(
                TAG,
                "GL compositor ready: out=${outputWidth}x${outputHeight} src=${initSrcW}x${initSrcH} " +
                    "oesTex=$oesTextureId fbo=$composedFboId vdSurfaceValid=${inputVirtualSurface?.isValid == true}"
            )

            initialized.set(true)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "GPU OpenGL compositor unavailable (${t.message}); falling back safely")
            release()
            false
        }
    }

    /**
     * Rebinds the primary EGL surface between an offscreen 1x1 pbuffer (Test Mode) and a live
     * MediaCodec encoder [Surface] (Live Mode) on the owning GL thread without recreating
     * `oesTextureId`, `SurfaceTexture`, `VirtualDisplay`, or attached preview surfaces.
     */
    fun attachEncoderSurface(encoderInputSurface: Surface?): Boolean {
        if (!initialized.get() || eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT) {
            return false
        }
        val cfg = eglConfig ?: return false
        val useWindow = encoderInputSurface != null && encoderInputSurface.isValid
        val newSurf = if (useWindow) {
            runCatching {
                EGL14.eglCreateWindowSurface(eglDisplay, cfg, encoderInputSurface, intArrayOf(EGL14.EGL_NONE), 0)
            }.getOrNull()
        } else {
            runCatching {
                EGL14.eglCreatePbufferSurface(
                    eglDisplay,
                    cfg,
                    intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                    0
                )
            }.getOrNull()
        }
        if (newSurf == null || newSurf == EGL14.EGL_NO_SURFACE) {
            Log.w(TAG, "attachEncoderSurface(useWindow=$useWindow) failed (err=0x${Integer.toHexString(EGL14.eglGetError())})")
            return false
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, newSurf, newSurf, eglContext)) {
            runCatching { EGL14.eglDestroySurface(eglDisplay, newSurf) }
            Log.w(TAG, "eglMakeCurrent failed in attachEncoderSurface (err=0x${Integer.toHexString(EGL14.eglGetError())})")
            return false
        }
        val oldSurf = eglSurface
        eglSurface = newSurf
        usingPbufferSurface = !useWindow
        if (oldSurf != EGL14.EGL_NO_SURFACE && oldSurf != newSurf) {
            runCatching { EGL14.eglDestroySurface(eglDisplay, oldSurf) }
        }
        // Force immediate preview push after mode transition
        previewLastSwapMs = 0L
        floatingLastSwapMs = 0L
        Log.i(TAG, "Primary EGL surface switched: hasEncoderSurface=${hasEncoderSurface}")
        return true
    }

    fun requestThumbnailNow() {
        previewLastSwapMs = 0L
        floatingLastSwapMs = 0L
        lastOesPollElapsedMs = 0L
        frameAvailable.set(true)
    }

    /**
     * Thread-safe source dimension update. Applies `SurfaceTexture.setDefaultBufferSize` strictly
     * on the owning GL/EGL thread during the next [onDrawFrame] tick.
     */
    fun updateSourceDimensions(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            val prevW = sourceWidth.getAndSet(width)
            val prevH = sourceHeight.getAndSet(height)
            if (prevW != width || prevH != height) {
                pendingBufferResize.set(true)
            }
        }
    }

    fun evictLayerTexture(layerId: String) {
        if (layerId.isNotBlank()) {
            pendingEvictLayerIds.add(layerId)
        }
    }

    private fun drainPendingEvictions() {
        if (pendingEvictLayerIds.isEmpty()) return
        val iter = pendingEvictLayerIds.iterator()
        while (iter.hasNext()) {
            val id = iter.next()
            iter.remove()
            for (i in 0 until overlaySlots.size) {
                val slot = overlaySlots[i]
                if (slot.layerId == id) {
                    slot.layerId = ""
                    slot.contentKey = ""
                    slot.lastWebRevision = -1L
                    slot.hasValidTexture = false
                }
            }
            studioCanvasCompositor.evictLayer(id)
        }
        failedImageKeys.clear()
        lastSceneCanvasSignature = 0
    }

    private fun ensureSceneCanvasBuffer(): Canvas? {
        // Use sharp 1080p overlay canvas on standard devices (720p on low-RAM) so banners/text match gameplay crispness
        val maxLong = if (isLowEndDevice) 1280 else 1920
        val maxShort = if (isLowEndDevice) 720 else 1080
        val targetW = if (outputWidth >= outputHeight) outputWidth.coerceAtMost(maxLong) else outputWidth.coerceAtMost(maxShort)
        val targetH = if (outputWidth >= outputHeight) outputHeight.coerceAtMost(maxShort) else outputHeight.coerceAtMost(maxLong)
        if (targetW <= 0 || targetH <= 0) return null
        var bmp = sceneCanvasBitmap
        if (bmp == null || bmp.isRecycled || bmp.width != targetW || bmp.height != targetH) {
            runCatching { bmp?.recycle() }
            bmp = try {
                Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            } catch (_: OutOfMemoryError) {
                Log.w(TAG, "OOM allocating scene canvas ${targetW}x${targetH}; retrying half-res")
                runCatching {
                    Bitmap.createBitmap((targetW / 2).coerceAtLeast(16), (targetH / 2).coerceAtLeast(16), Bitmap.Config.ARGB_8888)
                }.getOrNull()
            } ?: return null
            sceneCanvasBitmap = bmp
            sceneCanvas = Canvas(bmp)
            lastSceneCanvasSignature = 0
        }
        return sceneCanvas
    }

    private fun hasAnimatedCanvasWidgets(layers: List<SceneLayer>): Boolean {
        for (i in 0 until layers.size) {
            val l = layers[i]
            if (l.visible && l.type == LayerSourceType.AUDIO_VISUALIZER) return true
        }
        return false
    }

    private fun drawFullSceneViaCanvas(
        workspace: StudioWorkspaceState,
        remoteGameplayBitmap: Bitmap?,
        nowElapsedMs: Long
    ) {
        val chatMessages = ZroStreamCoordinator.liveChatMessages.value
        val activeLayers = workspace.activeScene.layers
        val hasAnimated = hasAnimatedCanvasWidgets(activeLayers)
        val sig = (workspace.activeSceneSlot.ordinal * 31) +
            activeLayers.hashCode() +
            (if (workspace.brbActive) 7919 else 0) +
            (chatMessages.size * 17) +
            (chatMessages.lastOrNull()?.id?.hashCode() ?: 0) +
            (if (remoteGameplayBitmap != null) System.identityHashCode(remoteGameplayBitmap) else 0)
        val refreshIntervalMs = if (isLowEndDevice || thermalMitigationActive) 450L else 280L
        val needsUpload = !sceneCanvasUploaded ||
            sig != lastSceneCanvasSignature ||
            (hasAnimated && (nowElapsedMs - lastSceneCanvasUploadMs) >= refreshIntervalMs)
        if (needsUpload) {
            val canvas = ensureSceneCanvasBuffer()
            val bmp = sceneCanvasBitmap
            if (canvas != null && bmp != null && !bmp.isRecycled) {
                studioCanvasCompositor.renderFrame(
                    canvas = canvas,
                    workspace = workspace,
                    gameplayBitmap = remoteGameplayBitmap,
                    audioMeters = ZroAudioEngine.meterState.value,
                    chatMessages = chatMessages,
                    privacyShieldActive = false,
                    forceVerticalSceneOverride = false
                )
                uploadBitmapToTexture(sceneCanvasTextureId, bmp, generateMipmaps = false)
                sceneCanvasUploaded = true
                lastSceneCanvasSignature = sig
                lastSceneCanvasUploadMs = nowElapsedMs
            }
        }
        if (sceneCanvasUploaded) {
            draw2DQuad(
                textureId = sceneCanvasTextureId,
                mvp = identityMatrix,
                cropLeft = 0f,
                cropTop = 0f,
                cropRight = 0f,
                cropBottom = 0f,
                alpha = 1f,
                chromaEnabled = false,
                isLumaKey = false,
                keyR = 0f,
                keyG = 1f,
                keyB = 0f,
                similarity = 0.35f,
                smoothness = 0.1f,
                spill = 0.2f
            )
        }
    }

    private fun drawScreen1CanvasWidgetsIfNeeded(
        workspace: StudioWorkspaceState,
        nowElapsedMs: Long
    ) {
        val layers = workspace.activeScene.layers
        var hasWidget = false
        var hasAnimated = false
        for (i in 0 until layers.size) {
            val l = layers[i]
            if (!l.visible) continue
            if (l.type == LayerSourceType.AUDIO_VISUALIZER) hasAnimated = true
            if (l.type != LayerSourceType.GAMEPLAY_SCREEN &&
                l.type != LayerSourceType.BROWSER_WEB &&
                l.type != LayerSourceType.IMAGE &&
                l.type != LayerSourceType.LOGO &&
                l.type != LayerSourceType.BACKGROUND
            ) {
                hasWidget = true
            }
        }
        if (!hasWidget) return
        val chatMessages = ZroStreamCoordinator.liveChatMessages.value
        val sig = (workspace.activeSceneSlot.ordinal * 31) +
            layers.hashCode() +
            (if (workspace.overlaysGlobalVisible) 131 else 0) +
            (chatMessages.size * 17) +
            (chatMessages.lastOrNull()?.id?.hashCode() ?: 0)
        val refreshIntervalMs = if (isLowEndDevice || thermalMitigationActive) 500L else 300L
        val needsUpload = !sceneCanvasUploaded ||
            sig != lastSceneCanvasSignature ||
            (hasAnimated && (nowElapsedMs - lastSceneCanvasUploadMs) >= refreshIntervalMs)
        if (needsUpload) {
            val canvas = ensureSceneCanvasBuffer()
            val bmp = sceneCanvasBitmap
            if (canvas != null && bmp != null && !bmp.isRecycled) {
                val drewAny = studioCanvasCompositor.renderCanvasWidgetsOnly(
                    canvas = canvas,
                    workspace = workspace,
                    audioMeters = ZroAudioEngine.meterState.value,
                    chatMessages = chatMessages
                )
                if (drewAny) {
                    uploadBitmapToTexture(sceneCanvasTextureId, bmp, generateMipmaps = false)
                    sceneCanvasUploaded = true
                    lastSceneCanvasSignature = sig
                    lastSceneCanvasUploadMs = nowElapsedMs
                } else {
                    sceneCanvasUploaded = false
                }
            }
        }
        if (sceneCanvasUploaded) {
            draw2DQuad(
                textureId = sceneCanvasTextureId,
                mvp = identityMatrix,
                cropLeft = 0f,
                cropTop = 0f,
                cropRight = 0f,
                cropBottom = 0f,
                alpha = 1f,
                chromaEnabled = false,
                isLumaKey = false,
                keyR = 0f,
                keyG = 1f,
                keyB = 0f,
                similarity = 0.35f,
                smoothness = 0.1f,
                spill = 0.2f
            )
        }
    }

    /**
     * Single unified scene renderer used identically by all 3 outputs:
     *   1. Hardware `MediaCodec` encoder `Surface` (`eglSurface`)
     *   2. In-app `Live Studio Preview` `TextureView` (`previewEglSurface`)
     *   3. Floating `Preview` window FBO (`floatingThumbFboId`)
     *
     * Always draws Gameplay Capture FIRST (full opacity base layer, aspect-locked crop) behind overlays.
     */
    private fun renderSceneContent(
        targetWidth: Int,
        targetHeight: Int,
        workspace: StudioWorkspaceState,
        privacyShieldActive: Boolean,
        remoteGameplayBitmap: Bitmap?,
        nowElapsedMs: Long,
        bypassSharpen: Boolean = false
    ) {
        GLES20.glViewport(0, 0, targetWidth.coerceAtLeast(1), targetHeight.coerceAtLeast(1))
        GLES20.glClearColor(0.039f, 0.055f, 0.086f, 1.0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        // 1. Privacy Shield override (zero-alloc cached texture)
        if (privacyShieldActive) {
            ensureStatusCardUploaded()
            if (statusCardUploaded) {
                draw2DQuad(
                    textureId = statusCardTextureId,
                    mvp = identityMatrix,
                    cropLeft = 0f,
                    cropTop = 0f,
                    cropRight = 0f,
                    cropBottom = 0f,
                    alpha = 1f,
                    chromaEnabled = false,
                    isLumaKey = false,
                    keyR = 0f,
                    keyG = 1f,
                    keyB = 0f,
                    similarity = 0.35f,
                    smoothness = 0.1f,
                    spill = 0.2f
                )
            }
            return
        }

        // 1b. Phone 1 (Gameplay Sender) mirror mode: output clean raw gameplay ONLY (zero Phone 2 overlays)
        if (com.example.dualphone.DualPhoneEngine.shared.telemetry.value.role == com.example.studio.DualPhoneRole.PHONE1_GAMEPLAY) {
            val useFit = shouldUseAspectFitForGameplay(
                srcWidth = sourceWidth.get(),
                srcHeight = sourceHeight.get(),
                dstWidth = targetWidth,
                dstHeight = targetHeight,
                scaleMode = LayerScaleMode.STRETCH
            )
            computeAspectLockMatrix(
                srcWidth = sourceWidth.get(),
                srcHeight = sourceHeight.get(),
                dstWidth = targetWidth,
                dstHeight = targetHeight,
                fillMode = !useFit,
                outMatrix = mvpMatrix
            )
            drawOesQuad(
                mvp = mvpMatrix,
                texMat = if (isValidTransformMatrix(stMatrix)) stMatrix else identityMatrix,
                cropLeft = 0f,
                cropTop = 0f,
                cropRight = 0f,
                cropBottom = 0f,
                alpha = 1f,
                forceBypassSharpen = bypassSharpen
            )
            return
        }

        // 2. Non-Gameplay Scenes (Screen 2 • Start, Screen 3 • BRB, Screen 4 • End) or BRB mode:
        if (workspace.activeSceneSlot != SceneSlot.GAMEPLAY_LIVE || workspace.brbActive) {
            val sceneLayers = workspace.activeScene.layers
            if (!workspace.brbActive) {
                for (i in 0 until sceneLayers.size) {
                    val layer = sceneLayers[i]
                    if (layer.visible && layer.type == LayerSourceType.GAMEPLAY_SCREEN) {
                        drawGameplayLayer(layer, remoteGameplayBitmap, targetWidth, targetHeight, bypassSharpen)
                    }
                }
            }
            drawFullSceneViaCanvas(workspace, remoteGameplayBitmap, nowElapsedMs)
            for (i in 0 until sceneLayers.size) {
                val layer = sceneLayers[i]
                if (layer.visible && layer.type == LayerSourceType.BROWSER_WEB) {
                    drawOverlayLayer(layer, nowElapsedMs)
                }
            }
            return
        }

        val activeScene = workspace.activeScene
        val layers = activeScene.layers
        var drewGameplay = false

        // 3. ALWAYS draw Gameplay Capture base layer FIRST behind overlays (full opacity, aspect-locked)
        for (i in 0 until layers.size) {
            val layer = layers[i]
            if (!layer.visible || layer.type != LayerSourceType.GAMEPLAY_SCREEN) continue
            drewGameplay = true
            drawGameplayLayer(layer, remoteGameplayBitmap, targetWidth, targetHeight, bypassSharpen)
        }
        if (!drewGameplay && !hasVisibleFullBackground(layers)) {
            val useFit = shouldUseAspectFitForGameplay(
                srcWidth = sourceWidth.get(),
                srcHeight = sourceHeight.get(),
                dstWidth = targetWidth,
                dstHeight = targetHeight,
                scaleMode = if (lockLandscape16x9) LayerScaleMode.FIT else LayerScaleMode.STRETCH
            )
            computeAspectLockMatrix(
                srcWidth = sourceWidth.get(),
                srcHeight = sourceHeight.get(),
                dstWidth = targetWidth,
                dstHeight = targetHeight,
                fillMode = !useFit,
                outMatrix = mvpMatrix
            )
            drawOesQuad(
                mvp = mvpMatrix,
                texMat = if (isValidTransformMatrix(stMatrix)) stMatrix else identityMatrix,
                cropLeft = 0f,
                cropTop = 0f,
                cropRight = 0f,
                cropBottom = 0f,
                alpha = 1f,
                forceBypassSharpen = bypassSharpen
            )
        }

        // 4. GPU Overlays (static PNG/image uploaded on change; WebView throttled to 10–15 FPS)
        for (i in 0 until layers.size) {
            val layer = layers[i]
            if (!layer.visible || layer.type == LayerSourceType.GAMEPLAY_SCREEN) continue
            drawOverlayLayer(layer, nowElapsedMs)
        }

        // 5. Screen 1 vector/text/chat/banner widget overlays on top
        drawScreen1CanvasWidgetsIfNeeded(workspace, nowElapsedMs)
    }

    /**
     * Zero-allocation per-frame GPU composite + monotonic presentation timestamp submit.
     * Must be invoked on the same GL thread that called [initialize].
     * When [submitToEncoder] is `false` (e.g. RTMP queue congestion), SurfaceTexture drain,
     * in-app preview, and floating preview continue smoothly without stalling SurfaceFlinger.
     */
    fun onDrawFrame(
        presentationTimeNs: Long,
        workspace: StudioWorkspaceState,
        privacyShieldActive: Boolean,
        remoteGameplayBitmap: Bitmap? = null,
        submitToEncoder: Boolean = true
    ): Boolean {
        if (!initialized.get() || eglDisplay == EGL14.EGL_NO_DISPLAY) return false
        frameCounter++
        drainPendingEvictions()

        val nowElapsedMs = SystemClock.elapsedRealtime()
        if (EGL14.eglGetCurrentContext() != eglContext || EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW) != eglSurface) {
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                Log.w(TAG, "Failed to restore encoder EGL context (err=0x${Integer.toHexString(EGL14.eglGetError())})")
                return false
            }
        }

        // Apply any queued source buffer resize strictly on this owning GL/EGL thread
        val st = surfaceTexture
        if (st != null && pendingBufferResize.getAndSet(false)) {
            val sw = sourceWidth.get().coerceAtLeast(16)
            val sh = sourceHeight.get().coerceAtLeast(16)
            runCatching {
                st.setDefaultBufferSize(sw, sh)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                Log.i(TAG, "SurfaceTexture buffer synced: ${sw}x${sh} (encoder=${outputWidth}x${outputHeight})")
            }.onFailure { Log.w(TAG, "setDefaultBufferSize(${sw}x${sh}) failed: ${it.message}") }
        }

        // Always drain SurfaceTexture on the exact GL/EGL thread where oesTextureId was created.
        // Use a lightweight 33ms (~30fps) fallback pump whenever ANY preview surface is active so
        // Test Mode never freezes on an old frame if an OEM driver drops an onFrameAvailable callback.
        val hasActivePreview = ZroStreamCoordinator.floatingPreviewActive.value ||
            ZroStreamCoordinator.floatingPreviewTarget.get() != null ||
            ZroStreamCoordinator.liveStudioPreviewTarget.get() != null
        val pollFallbackMs = if (thermalMitigationActive || isLowEndDevice) 50L else 33L
        val shouldPullOes = frameAvailable.getAndSet(false) ||
            (!hasReceivedOesFrame.get() && (nowElapsedMs - lastOesPollElapsedMs) >= 50L) ||
            (hasActivePreview && (nowElapsedMs - lastOesPollElapsedMs) >= pollFallbackMs)
        if (shouldPullOes && st != null) {
            lastOesPollElapsedMs = nowElapsedMs
            try {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
                st.updateTexImage()
                st.getTransformMatrix(stMatrix)
                if (!isValidTransformMatrix(stMatrix)) {
                    if ((nowElapsedMs - lastOesErrorLogMs) >= 3_000L) {
                        lastOesErrorLogMs = nowElapsedMs
                        Log.w(TAG, "Degenerate SurfaceTexture transform matrix detected; falling back to identity")
                    }
                    setIdentity(stMatrix)
                }
                val ts = st.timestamp
                if (ts > 0L) {
                    lastOesTimestampNsValue = ts
                }
                receivedOesFrameCount.incrementAndGet()
                if (hasReceivedOesFrame.compareAndSet(false, true)) {
                    Log.i(TAG, "First live OES gameplay frame received (ts=$ts, src=${sourceWidth.get()}x${sourceHeight.get()})")
                }
            } catch (t: Throwable) {
                if ((nowElapsedMs - lastOesErrorLogMs) >= 3_000L) {
                    lastOesErrorLogMs = nowElapsedMs
                    Log.w(TAG, "SurfaceTexture.updateTexImage failed: ${t.message}")
                }
            }
        }

        // Skip the full offscreen FBO copy during background gaming when no preview surface is active
        // (unless we need a fresh ~2Hz clean anti-mirror snapshot while the floating panel is collapsed).
        val panelExpanded = ZroStreamCoordinator.floatingPanelExpanded.value
        val isSingleAppIsolated = ZroStreamCoordinator.telemetry.value.captureMode == com.example.data.model.CaptureMode.GAME_APP_ONLY
        val settledAfterCollapse = (nowElapsedMs - ZroStreamCoordinator.floatingPanelCollapsedAtMs) >= 350L
        val previewAttached = ZroStreamCoordinator.liveStudioPreviewTarget.get() != null ||
            ZroStreamCoordinator.floatingPreviewTarget.get() != null ||
            ZroStreamCoordinator.floatingPreviewActive.value
        val needCleanSnapshot = !isSingleAppIsolated && !panelExpanded && settledAfterCollapse &&
            (nowElapsedMs - lastCleanFloatingCopyMs) >= 250L
        val effectiveSubmit = submitToEncoder && hasEncoderSurface
        val useComposedFbo = previewAttached || needCleanSnapshot || !effectiveSubmit

        var submitted = false
        val encTargetSize = if (effectiveSubmit) {
            querySurfaceSize(eglSurface, outputWidth, outputHeight)
        } else {
            outputWidth to outputHeight
        }
        val encW = encTargetSize.first
        val encH = encTargetSize.second
        if (useComposedFbo && ensureComposedFbo(outputWidth, outputHeight)) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, composedFboId)
            renderSceneContent(
                targetWidth = outputWidth,
                targetHeight = outputHeight,
                workspace = workspace,
                privacyShieldActive = privacyShieldActive,
                remoteGameplayBitmap = remoteGameplayBitmap,
                nowElapsedMs = nowElapsedMs,
                bypassSharpen = false
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            hasValidComposedFrame = true

            // Output 1: Hardware MediaCodec Encoder Surface (blits the exact composed frame to full surface viewport)
            if (effectiveSubmit) {
                blitComposedToCurrentSurface(encW, encH, fitToViewport = false)
                val glErr = GLES20.glGetError()
                if (glErr != GLES20.GL_NO_ERROR && (nowElapsedMs - lastGlErrorLogMs) >= 3_000L) {
                    lastGlErrorLogMs = nowElapsedMs
                    Log.w(TAG, "GL render error (err=0x${Integer.toHexString(glErr)})")
                }
                submitted = submitFrame(presentationTimeNs)
            }
        } else if (effectiveSubmit) {
            // Fast direct-to-encoder path (zero offscreen FBO copy overhead while gaming with previews closed)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            renderSceneContent(
                targetWidth = encW,
                targetHeight = encH,
                workspace = workspace,
                privacyShieldActive = privacyShieldActive,
                remoteGameplayBitmap = remoteGameplayBitmap,
                nowElapsedMs = nowElapsedMs,
                bypassSharpen = false
            )
            val glErr = GLES20.glGetError()
            if (glErr != GLES20.GL_NO_ERROR && (nowElapsedMs - lastGlErrorLogMs) >= 3_000L) {
                lastGlErrorLogMs = nowElapsedMs
                Log.w(TAG, "GL render error (err=0x${Integer.toHexString(glErr)})")
            }
            submitted = submitFrame(presentationTimeNs)
        }

        // Output 2: In-App Live Studio Preview TextureView (up to 30 FPS) — exact same composed frame!
        if (previewAttached) {
            renderToInAppPreviewSurfaceIfAttached(
                workspace = workspace,
                privacyShieldActive = privacyShieldActive,
                remoteGameplayBitmap = remoteGameplayBitmap,
                nowElapsedMs = nowElapsedMs
            )
        }

        // Maintain anti-mirror snapshot in ALL capture modes whenever the floating panel is collapsed
        // (waits 350ms after collapse so panel close animations never leak into the snapshot).
        if (hasValidComposedFrame && needCleanSnapshot) {
            copyComposedToCleanFloatingFbo(nowElapsedMs)
        }

        // Output 3: Floating Overlay Preview TextureView.
        // In Game Only mode, WindowManager overlays never enter the single-app VirtualDisplay so we render live 30fps.
        // In Full Screen mode, use the clean anti-mirror snapshot whenever the floating panel is expanded.
        renderToFloatingPreviewSurfaceIfAttached(
            nowElapsedMs = nowElapsedMs,
            useCleanAntiMirror = panelExpanded && !isSingleAppIsolated
        )

        if ((nowElapsedMs - lastHealthLogMs) >= 5_000L) {
            lastHealthLogMs = nowElapsedMs
            Log.i(
                TAG,
                "GL health: oesFrames=${receivedOesFrameCount.get()} lastTs=$lastOesTimestampNsValue " +
                    "src=${sourceWidth.get()}x${sourceHeight.get()} out=${outputWidth}x${outputHeight} " +
                    "fboValid=$hasValidComposedFrame previewBound=${boundPreviewSurface != null} " +
                    "floatingBound=${boundFloatingSurface != null}"
            )
        }
        return submitted
    }

    /**
     * Zero-copy shared OpenGL ES blit directly to the in-app `Live Studio Preview` TextureView
     * Surface (throttled cleanly to 30 FPS or 15 FPS when thermal-throttled, zero Bitmap allocs).
     * Blits the exact same composed offscreen FBO frame as YouTube Live when `includeOverlays` is true.
     */
    private fun renderToInAppPreviewSurfaceIfAttached(
        workspace: StudioWorkspaceState,
        privacyShieldActive: Boolean,
        remoteGameplayBitmap: Bitmap?,
        nowElapsedMs: Long
    ) {
        val minIntervalMs = if (thermalMitigationActive || isLowEndDevice) 40L else IN_APP_PREVIEW_MIN_INTERVAL_MS
        val cfg = eglConfig ?: return

        synchronized(ZroStreamCoordinator.previewSurfaceLock) {
            val target = ZroStreamCoordinator.liveStudioPreviewTarget.get()
            if (target == null || !target.surface.isValid || target.width <= 0 || target.height <= 0) {
                destroyPreviewEglSurface()
                return
            }
            val surfaceChanged = boundPreviewSurface !== target.surface || previewEglSurface == EGL14.EGL_NO_SURFACE
            if (!surfaceChanged && ZroStreamCoordinator.uiScrollInProgress.get()) return
            if (!surfaceChanged && (nowElapsedMs - previewLastSwapMs) < minIntervalMs) return
            try {
                if (surfaceChanged) {
                    destroyPreviewEglSurface()
                    previewLastSwapMs = 0L
                    val created = EGL14.eglCreateWindowSurface(
                        eglDisplay,
                        cfg,
                        target.surface,
                        intArrayOf(EGL14.EGL_NONE),
                        0
                    )
                    if (created == null || created == EGL14.EGL_NO_SURFACE) {
                        return
                    }
                    previewEglSurface = created
                    boundPreviewSurface = target.surface
                }

                if (EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                    val (pw, ph) = querySurfaceSize(previewEglSurface, target.width, target.height)
                    if (pw <= 0 || ph <= 0) return
                    if (target.includeOverlays && hasValidComposedFrame) {
                        blitComposedToCurrentSurface(pw, ph, fitToViewport = true)
                    } else if (target.includeOverlays) {
                        renderSceneContent(
                            targetWidth = pw,
                            targetHeight = ph,
                            workspace = workspace,
                            privacyShieldActive = privacyShieldActive,
                            remoteGameplayBitmap = remoteGameplayBitmap,
                            nowElapsedMs = nowElapsedMs,
                            bypassSharpen = true
                        )
                    } else {
                        GLES20.glViewport(0, 0, pw, ph)
                        GLES20.glClearColor(0.039f, 0.055f, 0.086f, 1.0f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                        computeAspectLockMatrix(
                            srcWidth = sourceWidth.get(),
                            srcHeight = sourceHeight.get(),
                            dstWidth = pw,
                            dstHeight = ph,
                            fillMode = false,
                            outMatrix = mvpMatrix
                        )
                        drawOesQuad(
                            mvp = mvpMatrix,
                            texMat = if (isValidTransformMatrix(stMatrix)) stMatrix else identityMatrix,
                            cropLeft = 0f,
                            cropTop = 0f,
                            cropRight = 0f,
                            cropBottom = 0f,
                            alpha = 1f,
                            forceBypassSharpen = true
                        )
                    }
                    val swapped = EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
                    if (!swapped) {
                        Log.w(TAG, "Preview eglSwapBuffers failed (err=0x${Integer.toHexString(EGL14.eglGetError())}); recreating surface")
                        destroyPreviewEglSurface()
                    } else {
                        previewLastSwapMs = nowElapsedMs
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Preview render error: ${t.message}")
                destroyPreviewEglSurface()
            } finally {
                // Always restore primary MediaCodec encoder EGLSurface before returning
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                    val (rw, rh) = querySurfaceSize(eglSurface, outputWidth, outputHeight)
                    GLES20.glViewport(0, 0, rw, rh)
                }
            }
        }
    }

    /**
     * Zero-copy shared OpenGL ES blit directly to the floating overlay `Preview` TextureView
     * Surface. Attaches/detaches gracefully without ever interrupting the encoder or compositor.
     */
    private fun renderToFloatingPreviewSurfaceIfAttached(
        nowElapsedMs: Long,
        useCleanAntiMirror: Boolean = false
    ) {
        val useCleanTex = useCleanAntiMirror && hasValidCleanFloatingFrame && cleanFloatingTexId != 0
        if (!useCleanTex && !hasValidComposedFrame) return
        val minIntervalMs = if (thermalMitigationActive || isLowEndDevice) 40L else IN_APP_PREVIEW_MIN_INTERVAL_MS
        val cfg = eglConfig ?: return

        synchronized(ZroStreamCoordinator.floatingPreviewSurfaceLock) {
            val target = ZroStreamCoordinator.floatingPreviewTarget.get()
            if (target == null || !target.surface.isValid || target.width <= 0 || target.height <= 0) {
                destroyFloatingEglSurface()
                return
            }
            val surfaceChanged = boundFloatingSurface !== target.surface || floatingEglSurface == EGL14.EGL_NO_SURFACE
            if (!surfaceChanged && (nowElapsedMs - floatingLastSwapMs) < minIntervalMs) return
            try {
                if (surfaceChanged) {
                    destroyFloatingEglSurface()
                    floatingLastSwapMs = 0L
                    val created = EGL14.eglCreateWindowSurface(
                        eglDisplay,
                        cfg,
                        target.surface,
                        intArrayOf(EGL14.EGL_NONE),
                        0
                    )
                    if (created == null || created == EGL14.EGL_NO_SURFACE) {
                        return
                    }
                    floatingEglSurface = created
                    boundFloatingSurface = target.surface
                }

                if (EGL14.eglMakeCurrent(eglDisplay, floatingEglSurface, floatingEglSurface, eglContext)) {
                    val (fw, fh) = querySurfaceSize(floatingEglSurface, target.width, target.height)
                    if (fw <= 0 || fh <= 0) return
                    blitTextureToCurrentSurface(
                        texId = if (useCleanTex) cleanFloatingTexId else composedTexId,
                        srcW = if (useCleanTex) cleanFloatingFboW else composedFboW,
                        srcH = if (useCleanTex) cleanFloatingFboH else composedFboH,
                        dstW = fw,
                        dstH = fh,
                        fitToViewport = true
                    )
                    val swapped = EGL14.eglSwapBuffers(eglDisplay, floatingEglSurface)
                    if (!swapped) {
                        Log.w(TAG, "Floating preview eglSwapBuffers failed (err=0x${Integer.toHexString(EGL14.eglGetError())}); recreating surface")
                        destroyFloatingEglSurface()
                    } else {
                        floatingLastSwapMs = nowElapsedMs
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Floating preview render error: ${t.message}")
                destroyFloatingEglSurface()
            } finally {
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                    val (rw, rh) = querySurfaceSize(eglSurface, outputWidth, outputHeight)
                    GLES20.glViewport(0, 0, rw, rh)
                }
            }
        }
    }

    private fun copyComposedToCleanFloatingFbo(nowElapsedMs: Long) {
        if (!hasValidComposedFrame || composedTexId == 0) return
        val targetW = composedFboW.coerceAtLeast(16)
        val targetH = composedFboH.coerceAtLeast(16)
        if (!ensureCleanFloatingFbo(targetW, targetH)) return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, cleanFloatingFboId)
        GLES20.glViewport(0, 0, cleanFloatingFboW, cleanFloatingFboH)
        GLES20.glDisable(GLES20.GL_BLEND)
        setIdentity(mvpMatrix)
        GLES20.glUseProgram(blitProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, composedTexId)
        GLES20.glUniform1i(blitSamplerLoc, 0)
        GLES20.glUniformMatrix4fv(blitMvpLoc, 1, false, mvpMatrix, 0)
        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(blitPosLoc)
        GLES20.glVertexAttribPointer(blitPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        texCoordOesBuffer.position(0)
        GLES20.glEnableVertexAttribArray(blitTexLoc)
        GLES20.glVertexAttribPointer(blitTexLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordOesBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(blitPosLoc)
        GLES20.glDisableVertexAttribArray(blitTexLoc)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        hasValidCleanFloatingFrame = true
        lastCleanFloatingCopyMs = nowElapsedMs
    }

    private fun ensureCleanFloatingFbo(width: Int, height: Int): Boolean {
        val safeW = width.coerceAtLeast(16)
        val safeH = height.coerceAtLeast(16)
        if (cleanFloatingFboId != 0 && cleanFloatingTexId != 0 && cleanFloatingFboW == safeW && cleanFloatingFboH == safeH) {
            return true
        }
        destroyCleanFloatingFbo()
        val ids = IntArray(1)
        GLES20.glGenFramebuffers(1, ids, 0)
        val fboId = ids[0]
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        if (fboId == 0 || texId == 0) return false
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, safeW, safeH, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, texId, 0
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
            return false
        }
        cleanFloatingFboId = fboId
        cleanFloatingTexId = texId
        cleanFloatingFboW = safeW
        cleanFloatingFboH = safeH
        hasValidCleanFloatingFrame = false
        return true
    }

    private fun destroyCleanFloatingFbo() {
        if (cleanFloatingFboId != 0) {
            runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(cleanFloatingFboId), 0) }
            cleanFloatingFboId = 0
        }
        if (cleanFloatingTexId != 0) {
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(cleanFloatingTexId), 0) }
            cleanFloatingTexId = 0
        }
        cleanFloatingFboW = 0
        cleanFloatingFboH = 0
        hasValidCleanFloatingFrame = false
    }

    private fun querySurfaceSize(surface: EGLSurface, fallbackW: Int, fallbackH: Int): Pair<Int, Int> {
        var w = 0
        var h = 0
        if (surface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (EGL14.eglQuerySurface(eglDisplay, surface, EGL14.EGL_WIDTH, eglDimQueryBuf, 0)) {
                w = eglDimQueryBuf[0]
            }
            if (EGL14.eglQuerySurface(eglDisplay, surface, EGL14.EGL_HEIGHT, eglDimQueryBuf, 0)) {
                h = eglDimQueryBuf[0]
            }
        }
        val finalW = if (w > 0) w else fallbackW.coerceAtLeast(1)
        val finalH = if (h > 0) h else fallbackH.coerceAtLeast(1)
        return finalW to finalH
    }

    private fun blitComposedToCurrentSurface(dstW: Int, dstH: Int, fitToViewport: Boolean) {
        blitTextureToCurrentSurface(
            texId = composedTexId,
            srcW = composedFboW,
            srcH = composedFboH,
            dstW = dstW,
            dstH = dstH,
            fitToViewport = fitToViewport
        )
    }

    private fun blitTextureToCurrentSurface(
        texId: Int,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        fitToViewport: Boolean
    ) {
        val safeW = dstW.coerceAtLeast(1)
        val safeH = dstH.coerceAtLeast(1)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, safeW, safeH)
        GLES20.glClearColor(0.039f, 0.055f, 0.086f, 1.0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_BLEND)

        if (fitToViewport) {
            computeAspectLockMatrix(
                srcWidth = srcW.coerceAtLeast(1),
                srcHeight = srcH.coerceAtLeast(1),
                dstWidth = safeW,
                dstHeight = safeH,
                fillMode = false,
                outMatrix = mvpMatrix
            )
        } else {
            setIdentity(mvpMatrix)
        }

        GLES20.glUseProgram(blitProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glUniform1i(blitSamplerLoc, 0)
        GLES20.glUniformMatrix4fv(blitMvpLoc, 1, false, mvpMatrix, 0)

        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(blitPosLoc)
        GLES20.glVertexAttribPointer(blitPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        // OpenGL FBO origin is bottom-left — do NOT flip V when blitting FBO textures.
        texCoordOesBuffer.position(0)
        GLES20.glEnableVertexAttribArray(blitTexLoc)
        GLES20.glVertexAttribPointer(blitTexLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordOesBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(blitPosLoc)
        GLES20.glDisableVertexAttribArray(blitTexLoc)
    }

    private fun destroyPreviewEglSurface() {
        if (previewEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            }
        }
        previewEglSurface = EGL14.EGL_NO_SURFACE
        boundPreviewSurface = null
    }

    private fun destroyFloatingEglSurface() {
        if (floatingEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                EGL14.eglDestroySurface(eglDisplay, floatingEglSurface)
            }
        }
        floatingEglSurface = EGL14.EGL_NO_SURFACE
        boundFloatingSurface = null
    }

    private fun ensureComposedFbo(width: Int, height: Int): Boolean {
        val safeW = width.coerceAtLeast(16)
        val safeH = height.coerceAtLeast(16)
        if (composedFboId != 0 && composedTexId != 0 && composedFboW == safeW && composedFboH == safeH) {
            return true
        }
        destroyComposedFbo()
        val ids = IntArray(1)
        GLES20.glGenFramebuffers(1, ids, 0)
        val fboId = ids[0]
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        if (fboId == 0 || texId == 0) return false

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, safeW, safeH, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, texId, 0
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
            return false
        }
        composedFboId = fboId
        composedTexId = texId
        composedFboW = safeW
        composedFboH = safeH
        hasValidComposedFrame = false
        return true
    }

    private fun destroyComposedFbo() {
        if (composedFboId != 0) {
            runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(composedFboId), 0) }
            composedFboId = 0
        }
        if (composedTexId != 0) {
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(composedTexId), 0) }
            composedTexId = 0
        }
        composedFboW = 0
        composedFboH = 0
        hasValidComposedFrame = false
    }

    private fun hasVisibleFullBackground(layers: List<SceneLayer>): Boolean {
        for (i in 0 until layers.size) {
            val l = layers[i]
            if (l.visible && (l.type == LayerSourceType.BACKGROUND || l.type == LayerSourceType.IMAGE) &&
                l.width >= 0.95f && l.height >= 0.95f && !l.mediaUri.isNullOrBlank()
            ) {
                return true
            }
        }
        return false
    }

    private fun drawGameplayLayer(
        layer: SceneLayer,
        remoteGameplayBitmap: Bitmap?,
        dstWidth: Int = outputWidth,
        dstHeight: Int = outputHeight,
        forceBypassSharpen: Boolean = false
    ) {
        val dualSnap = com.example.dualphone.DualPhoneEngine.shared.telemetry.value
        val isPhone2Mirror = dualSnap.role == com.example.studio.DualPhoneRole.PHONE2_STUDIO &&
            dualSnap.linkState == com.example.studio.DualLinkState.CONNECTED
        val srcW = when {
            remoteGameplayBitmap != null && !remoteGameplayBitmap.isRecycled -> remoteGameplayBitmap.width
            isPhone2Mirror && dualSnap.mirroredWidth > 0 -> {
                val rot = ((dualSnap.mirroredRotation % 360) + 360) % 360
                if (rot == 90 || rot == 270) dualSnap.mirroredHeight.coerceAtLeast(1) else dualSnap.mirroredWidth
            }
            else -> sourceWidth.get()
        }
        val srcH = when {
            remoteGameplayBitmap != null && !remoteGameplayBitmap.isRecycled -> remoteGameplayBitmap.height
            isPhone2Mirror && dualSnap.mirroredHeight > 0 -> {
                val rot = ((dualSnap.mirroredRotation % 360) + 360) % 360
                if (rot == 90 || rot == 270) dualSnap.mirroredWidth.coerceAtLeast(1) else dualSnap.mirroredHeight
            }
            else -> sourceHeight.get()
        }
        val effectiveScaleMode = if (isPhone2Mirror) {
            if (dualSnap.mirrorFillMode) LayerScaleMode.STRETCH else LayerScaleMode.FIT
        } else {
            layer.scaleMode
        }
        val layerDstW = (dstWidth * layer.width.coerceIn(0.01f, 2f)).toInt().coerceAtLeast(1)
        val layerDstH = (dstHeight * layer.height.coerceIn(0.01f, 2f)).toInt().coerceAtLeast(1)
        val fillMode = if (isPhone2Mirror && dualSnap.mirrorFillMode) {
            true
        } else {
            !shouldUseAspectFitForGameplay(srcW, srcH, layerDstW, layerDstH, effectiveScaleMode)
        }
        val cropL = layer.cropLeft.coerceIn(0f, 0.9f)
        val cropT = layer.cropTop.coerceIn(0f, 0.9f)
        val cropR = layer.cropRight.coerceIn(0f, 0.9f)
        val cropB = layer.cropBottom.coerceIn(0f, 0.9f)

        computeLayerNdcMatrix(
            normX = layer.x,
            normY = layer.y,
            normW = layer.width,
            normH = layer.height,
            rotationDeg = layer.rotationDeg,
            dstWidth = dstWidth,
            dstHeight = dstHeight,
            outMatrix = layerMvpMatrix
        )
        if (remoteGameplayBitmap != null && !remoteGameplayBitmap.isRecycled) {
            val slot = acquireOverlaySlot("__remote_gameplay__")
            uploadBitmapToTexture(slot.textureId, remoteGameplayBitmap, generateMipmaps = false)
            slot.hasValidTexture = true
            slot.lastUsedFrame = frameCounter
            computeAspectLockMatrix(
                srcWidth = remoteGameplayBitmap.width,
                srcHeight = remoteGameplayBitmap.height,
                dstWidth = layerDstW,
                dstHeight = layerDstH,
                fillMode = fillMode,
                outMatrix = mvpMatrix
            )
            Matrix.multiplyMM(tempCombinedMatrix, 0, layerMvpMatrix, 0, mvpMatrix, 0)
            draw2DQuad(
                textureId = slot.textureId,
                mvp = tempCombinedMatrix,
                cropLeft = cropL,
                cropTop = cropT,
                cropRight = cropR,
                cropBottom = cropB,
                alpha = layer.opacity.coerceIn(0f, 1f),
                chromaEnabled = false,
                isLumaKey = false,
                keyR = 0f,
                keyG = 1f,
                keyB = 0f,
                similarity = 0.35f,
                smoothness = 0.1f,
                spill = 0.2f
            )
            return
        }

        computeAspectLockMatrix(
            srcWidth = srcW,
            srcHeight = srcH,
            dstWidth = layerDstW,
            dstHeight = layerDstH,
            fillMode = fillMode,
            outMatrix = mvpMatrix
        )
        Matrix.multiplyMM(tempCombinedMatrix, 0, layerMvpMatrix, 0, mvpMatrix, 0)
        drawOesQuad(
            mvp = tempCombinedMatrix,
            texMat = if (isValidTransformMatrix(stMatrix)) stMatrix else identityMatrix,
            cropLeft = cropL,
            cropTop = cropT,
            cropRight = cropR,
            cropBottom = cropB,
            alpha = layer.opacity.coerceIn(0f, 1f),
            forceBypassSharpen = forceBypassSharpen
        )
    }

    private fun drawOverlayLayer(layer: SceneLayer, nowElapsedMs: Long) {
        val slot: OverlayTextureSlot
        when (layer.type) {
            LayerSourceType.BROWSER_WEB -> {
                slot = acquireOverlaySlot(layer.id)
                slot.lastUsedFrame = frameCounter
                // Throttle WebView texture uploads to 10–15 FPS (~80ms) to keep GPU cool for BGMI
                if (!slot.hasValidTexture || (nowElapsedMs - slot.lastUploadElapsedMs) >= WEB_OVERLAY_UPLOAD_INTERVAL_MS) {
                    val webBmp = WebLayerManager.getLatestFrame(layer.id)
                    if (webBmp != null && !webBmp.isRecycled) {
                        val genId = webBmp.generationId.toLong()
                        if (!slot.hasValidTexture || genId != slot.lastWebRevision) {
                            uploadBitmapToTexture(slot.textureId, webBmp, generateMipmaps = false)
                            slot.lastWebRevision = genId
                            slot.hasValidTexture = true
                        }
                    }
                    slot.lastUploadElapsedMs = nowElapsedMs
                }
            }
            LayerSourceType.IMAGE, LayerSourceType.LOGO, LayerSourceType.BACKGROUND -> {
                val uriStr = layer.mediaUri
                if (uriStr.isNullOrBlank()) return
                slot = acquireOverlaySlot(layer.id)
                slot.lastUsedFrame = frameCounter
                // Upload static PNG/image overlay ONLY when URI/source changes
                if (!slot.hasValidTexture || slot.contentKey != uriStr) {
                    if (!failedImageKeys.contains(uriStr)) {
                        val bmp = decodeStaticOverlayBitmap(uriStr)
                        if (bmp != null) {
                            uploadBitmapToTexture(slot.textureId, bmp, generateMipmaps = true)
                            bmp.recycle()
                            slot.contentKey = uriStr
                            slot.hasValidTexture = true
                        } else {
                            failedImageKeys.add(uriStr)
                        }
                    }
                }
            }
            else -> return
        }

        if (!slot.hasValidTexture) return

        val cropL = layer.cropLeft.coerceIn(0f, 0.9f)
        val cropT = layer.cropTop.coerceIn(0f, 0.9f)
        val cropR = layer.cropRight.coerceIn(0f, 0.9f)
        val cropB = layer.cropBottom.coerceIn(0f, 0.9f)

        computeLayerNdcMatrix(layer.x, layer.y, layer.width, layer.height, layerMvpMatrix)

        val chroma = layer.graphicAdjustment.chromaKey
        val keyColor = chroma.keyColorHex.toInt()
        val keyR = Color.red(keyColor) / 255f
        val keyG = Color.green(keyColor) / 255f
        val keyB = Color.blue(keyColor) / 255f
        val isLuma = chroma.preset == com.example.studio.ChromaKeyPreset.BLACK_LUMA

        draw2DQuad(
            textureId = slot.textureId,
            mvp = layerMvpMatrix,
            cropLeft = cropL,
            cropTop = cropT,
            cropRight = cropR,
            cropBottom = cropB,
            alpha = layer.opacity.coerceIn(0f, 1f),
            chromaEnabled = chroma.enabled,
            isLumaKey = isLuma,
            keyR = keyR,
            keyG = keyG,
            keyB = keyB,
            similarity = chroma.similarity,
            smoothness = chroma.smoothness,
            spill = chroma.spillReduction
        )
    }

    private fun acquireOverlaySlot(layerId: String): OverlayTextureSlot {
        var freeSlot: OverlayTextureSlot? = null
        var oldestSlot = overlaySlots[0]
        for (i in 0 until overlaySlots.size) {
            val s = overlaySlots[i]
            if (s.layerId == layerId) return s
            if (s.layerId.isEmpty() && freeSlot == null) freeSlot = s
            if (s.lastUsedFrame < oldestSlot.lastUsedFrame) oldestSlot = s
        }
        val target = freeSlot ?: oldestSlot
        target.layerId = layerId
        target.contentKey = ""
        target.lastWebRevision = -1L
        target.hasValidTexture = false
        target.lastUploadElapsedMs = 0L
        return target
    }

    private fun ensureStatusCardUploaded() {
        if (statusCardUploaded) return
        val bmp = runCatching {
            BitmapFactory.decodeResource(context.resources, R.drawable.img_scene_brb_gaming_1795732558862)
        }.getOrNull() ?: return
        uploadBitmapToTexture(statusCardTextureId, bmp, generateMipmaps = true)
        bmp.recycle()
        statusCardUploaded = true
    }

    private fun decodeStaticOverlayBitmap(uriStr: String): Bitmap? {
        return runCatching {
            if (uriStr.startsWith("drawable://")) {
                val resName = uriStr.removePrefix("drawable://")
                val resId = context.resources.getIdentifier(resName, "drawable", context.packageName)
                if (resId != 0) BitmapFactory.decodeResource(context.resources, resId) else null
            } else {
                val uri = Uri.parse(uriStr)
                val (rawW, rawH) = com.example.studio.StudioMediaStore.probeImageDimensionsFromUri(context, uri)
                val sample = com.example.studio.StudioMediaStore.calculatePowerOfTwoSampleSize(rawW, rawH, 2048)
                val stream = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                    java.io.File(uri.path!!).takeIf { it.exists() }?.inputStream()
                } else {
                    context.contentResolver.openInputStream(uri)
                }
                stream?.use { s ->
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    BitmapFactory.decodeStream(s, null, opts)
                }
            }
        }.getOrNull()
    }

    private fun uploadBitmapToTexture(
        textureId: Int,
        bitmap: Bitmap,
        generateMipmaps: Boolean = false
    ) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        // Generate mipmaps ONLY for static Power-Of-Two image/logo overlays (never per-frame dynamic canvases)
        val isPot = generateMipmaps &&
            (bitmap.width and (bitmap.width - 1)) == 0 &&
            (bitmap.height and (bitmap.height - 1)) == 0
        if (isPot) {
            GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR_MIPMAP_LINEAR
            )
        } else {
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR
            )
        }
    }

    private fun drawOesQuad(
        mvp: FloatArray,
        texMat: FloatArray,
        cropLeft: Float,
        cropTop: Float,
        cropRight: Float,
        cropBottom: Float,
        alpha: Float,
        forceBypassSharpen: Boolean = false
    ) {
        if (alpha >= 0.999f) {
            GLES20.glDisable(GLES20.GL_BLEND)
        } else {
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        }
        GLES20.glUseProgram(oesProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(oesSamplerLoc, 0)
        GLES20.glUniformMatrix4fv(oesMvpLoc, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(oesTexMatrixLoc, 1, false, texMat, 0)
        GLES20.glUniform4f(oesCropLoc, cropLeft, cropTop, cropRight, cropBottom)
        GLES20.glUniform1f(oesAlphaLoc, alpha)
        if (oesTexelSizeLoc >= 0) {
            val texW = sourceWidth.get().takeIf { it > 0 } ?: outputWidth
            val texH = sourceHeight.get().takeIf { it > 0 } ?: outputHeight
            GLES20.glUniform2f(
                oesTexelSizeLoc,
                1f / texW.coerceAtLeast(1).toFloat(),
                1f / texH.coerceAtLeast(1).toFloat()
            )
        }
        if (oesSharpenStrengthLoc >= 0) {
            // Subtle crisp unsharp pass keeps small in-game HUD text sharp; relax >60fps, bypass under thermal/low-RAM
            val sharpen = when {
                forceBypassSharpen || thermalMitigationActive || isLowEndDevice -> 0.0f
                targetFps > 60 -> 0.15f
                else -> 0.28f
            }
            GLES20.glUniform1f(oesSharpenStrengthLoc, sharpen)
        }

        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(oesPosLoc)
        GLES20.glVertexAttribPointer(oesPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        texCoordOesBuffer.position(0)
        GLES20.glEnableVertexAttribArray(oesTexLoc)
        GLES20.glVertexAttribPointer(oesTexLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordOesBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(oesPosLoc)
        GLES20.glDisableVertexAttribArray(oesTexLoc)
    }

    private fun draw2DQuad(
        textureId: Int,
        mvp: FloatArray,
        cropLeft: Float,
        cropTop: Float,
        cropRight: Float,
        cropBottom: Float,
        alpha: Float,
        chromaEnabled: Boolean,
        isLumaKey: Boolean,
        keyR: Float,
        keyG: Float,
        keyB: Float,
        similarity: Float,
        smoothness: Float,
        spill: Float
    ) {
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(overlayProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glUniform1i(overlaySamplerLoc, 0)
        GLES20.glUniformMatrix4fv(overlayMvpLoc, 1, false, mvp, 0)
        GLES20.glUniform4f(overlayCropLoc, cropLeft, cropTop, cropRight, cropBottom)
        GLES20.glUniform3f(overlayKeyColorLoc, keyR, keyG, keyB)
        GLES20.glUniform1i(overlayChromaEnabledLoc, if (chromaEnabled) 1 else 0)
        GLES20.glUniform1i(overlayIsLumaLoc, if (isLumaKey) 1 else 0)
        GLES20.glUniform1f(overlaySimLoc, similarity)
        GLES20.glUniform1f(overlaySmoothLoc, smoothness)
        GLES20.glUniform1f(overlaySpillLoc, spill)
        GLES20.glUniform1f(overlayAlphaLoc, alpha)

        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(overlayPosLoc)
        GLES20.glVertexAttribPointer(overlayPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        texCoord2DBuffer.position(0)
        GLES20.glEnableVertexAttribArray(overlayTexLoc)
        GLES20.glVertexAttribPointer(overlayTexLoc, 2, GLES20.GL_FLOAT, false, 0, texCoord2DBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(overlayPosLoc)
        GLES20.glDisableVertexAttribArray(overlayTexLoc)
    }

    private fun submitFrame(presentationTimeNs: Long): Boolean {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) return false
        return runCatching {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }.getOrElse { err ->
            Log.w(TAG, "submitFrame EGL error: ${err.message}")
            false
        }
    }

    private fun configure2DTexture(textureId: Int) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun cacheUniformLocations() {
        oesPosLoc = GLES20.glGetAttribLocation(oesProgram, "aPosition")
        oesTexLoc = GLES20.glGetAttribLocation(oesProgram, "aTexCoord")
        oesMvpLoc = GLES20.glGetUniformLocation(oesProgram, "uMvpMatrix")
        oesTexMatrixLoc = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix")
        oesCropLoc = GLES20.glGetUniformLocation(oesProgram, "uCropRect")
        oesAlphaLoc = GLES20.glGetUniformLocation(oesProgram, "uAlpha")
        oesSamplerLoc = GLES20.glGetUniformLocation(oesProgram, "uTexture")
        oesTexelSizeLoc = GLES20.glGetUniformLocation(oesProgram, "uTexelSize")
        oesSharpenStrengthLoc = GLES20.glGetUniformLocation(oesProgram, "uSharpenStrength")

        overlayPosLoc = GLES20.glGetAttribLocation(overlayProgram, "aPosition")
        overlayTexLoc = GLES20.glGetAttribLocation(overlayProgram, "aTexCoord")
        overlayMvpLoc = GLES20.glGetUniformLocation(overlayProgram, "uMvpMatrix")
        overlaySamplerLoc = GLES20.glGetUniformLocation(overlayProgram, "uTexture")
        overlayCropLoc = GLES20.glGetUniformLocation(overlayProgram, GlChromaShaderSpec.UNIFORM_CROP_RECT)
        overlayKeyColorLoc = GLES20.glGetUniformLocation(overlayProgram, GlChromaShaderSpec.UNIFORM_KEY_COLOR)
        overlayChromaEnabledLoc = GLES20.glGetUniformLocation(overlayProgram, GlChromaShaderSpec.UNIFORM_CHROMA_ENABLED)
        overlayIsLumaLoc = GLES20.glGetUniformLocation(overlayProgram, GlChromaShaderSpec.UNIFORM_IS_LUMA_KEY)
        overlaySimLoc = GLES20.glGetUniformLocation(overlayProgram, GlChromaShaderSpec.UNIFORM_SIMILARITY)
        overlaySmoothLoc = GLES20.glGetUniformLocation(overlayProgram, GlChromaShaderSpec.UNIFORM_SMOOTHNESS)
        overlaySpillLoc = GLES20.glGetUniformLocation(overlayProgram, GlChromaShaderSpec.UNIFORM_SPILL_REDUCTION)
        overlayAlphaLoc = GLES20.glGetUniformLocation(overlayProgram, GlChromaShaderSpec.UNIFORM_OPACITY)

        blitPosLoc = GLES20.glGetAttribLocation(blitProgram, "aPosition")
        blitTexLoc = GLES20.glGetAttribLocation(blitProgram, "aTexCoord")
        blitMvpLoc = GLES20.glGetUniformLocation(blitProgram, "uMvpMatrix")
        blitSamplerLoc = GLES20.glGetUniformLocation(blitProgram, "uTexture")
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        if (vs == 0) return 0
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        if (fs == 0) {
            GLES20.glDeleteShader(vs)
            return 0
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            Log.e(TAG, "GL program link failed: ${GLES20.glGetProgramInfoLog(prog)}")
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "GL shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    /**
     * Clears non-essential failed-key caches under `onTrimMemory()` while keeping the active
     * EGL context, OES gameplay texture, and encoder pipeline intact.
     */
    fun trimNonEssentialCaches() {
        failedImageKeys.clear()
    }

    fun release() {
        initialized.set(false)
        hasReceivedOesFrame.set(false)
        receivedOesFrameCount.set(0L)
        lastOesTimestampNsValue = 0L
        pendingBufferResize.set(false)
        frameAvailable.set(false)
        runCatching { inputVirtualSurface?.release() }
        inputVirtualSurface = null
        runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            destroyComposedFbo()
            destroyCleanFloatingFbo()
            if (oesProgram != 0) {
                runCatching { GLES20.glDeleteProgram(oesProgram) }
                oesProgram = 0
            }
            if (overlayProgram != 0) {
                runCatching { GLES20.glDeleteProgram(overlayProgram) }
                overlayProgram = 0
            }
            if (blitProgram != 0) {
                runCatching { GLES20.glDeleteProgram(blitProgram) }
                blitProgram = 0
            }
            if (floatingEglSurface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, floatingEglSurface) }
                floatingEglSurface = EGL14.EGL_NO_SURFACE
            }
            boundFloatingSurface = null
            if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, previewEglSurface) }
                previewEglSurface = EGL14.EGL_NO_SURFACE
            }
            boundPreviewSurface = null
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            usingPbufferSurface = false
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            runCatching { EGL14.eglTerminate(eglDisplay) }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglConfig = null
        }
        overlaySlots.clear()
        failedImageKeys.clear()
        pendingEvictLayerIds.clear()
        statusCardUploaded = false
        sceneCanvasUploaded = false
        lastSceneCanvasSignature = 0
        runCatching { sceneCanvasBitmap?.recycle() }
        sceneCanvasBitmap = null
        sceneCanvas = null
        runCatching { studioCanvasCompositor.release() }
    }
}
