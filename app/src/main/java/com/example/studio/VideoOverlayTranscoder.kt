package com.example.studio

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * Hardware-accelerated MP4 video overlay optimizer for Zro live.
 *
 * When a user imports a heavy video overlay (e.g., 75 MB 4K clip or any clip above 1080p / 20 MB),
 * this transcoder scales and re-encodes it on [Dispatchers.IO] via [MediaExtractor] + hardware
 * [MediaCodec] (Surface-to-Surface EGL bridge) + [MediaMuxer] to a crisp 1080p 8 Mbps H.264 MP4
 * (~10–15 MB) inside app-private `filesDir/overlays/`, preserving original audio if present.
 */
object VideoOverlayTranscoder {

    const val MAX_OUTPUT_LONG_EDGE_PX = 1920
    const val MAX_OUTPUT_SHORT_EDGE_PX = 1080
    const val TARGET_BITRATE_BPS = 8_000_000 // 8 Mbps crisp 1080p H.264
    const val TARGET_FPS = 30
    const val KEYFRAME_INTERVAL_SEC = 1
    const val TRANSCODE_SIZE_THRESHOLD_BYTES = 20L * 1024L * 1024L // 20 MB

    private const val CODEC_TIMEOUT_US = 10_000L

    /**
     * Returns true when a video overlay should be hardware-transcoded to crisp 1080p 8 Mbps MP4
     * (either exceeds 1080p resolution OR exceeds 20 MB on disk).
     */
    fun shouldTranscodeVideo(
        widthPx: Int,
        heightPx: Int,
        fileSizeBytes: Long
    ): Boolean {
        val longEdge = maxOf(widthPx, heightPx)
        val shortEdge = minOf(widthPx, heightPx)
        return longEdge > MAX_OUTPUT_LONG_EDGE_PX ||
            shortEdge > MAX_OUTPUT_SHORT_EDGE_PX ||
            fileSizeBytes > TRANSCODE_SIZE_THRESHOLD_BYTES
    }

    /**
     * Computes aspect-preserving, 8-pixel-aligned target dimensions capped at exact 1920x1080
     * (or 1080x1920 for portrait video). Never upscales videos that are already <= 1080p.
     */
    fun computeTargetDimensions(srcWidth: Int, srcHeight: Int): Pair<Int, Int> {
        if (srcWidth <= 0 || srcHeight <= 0) {
            return MAX_OUTPUT_LONG_EDGE_PX to MAX_OUTPUT_SHORT_EDGE_PX
        }
        val isPortrait = srcHeight > srcWidth
        val maxW = if (isPortrait) MAX_OUTPUT_SHORT_EDGE_PX else MAX_OUTPUT_LONG_EDGE_PX
        val maxH = if (isPortrait) MAX_OUTPUT_LONG_EDGE_PX else MAX_OUTPUT_SHORT_EDGE_PX

        val scale = minOf(
            1f,
            maxW.toFloat() / srcWidth.toFloat(),
            maxH.toFloat() / srcHeight.toFloat()
        )
        val rawW = (srcWidth * scale).roundToInt().coerceAtLeast(64)
        val rawH = (srcHeight * scale).roundToInt().coerceAtLeast(64)
        val alignedW = (rawW / 8 * 8).coerceIn(64, maxW)
        val alignedH = (rawH / 8 * 8).coerceIn(64, maxH)
        return alignedW to alignedH
    }

    /**
     * Builds the hardware H.264 MediaFormat for crisp 1080p 8 Mbps surface-input encoding.
     */
    fun buildEncoderMediaFormat(
        width: Int,
        height: Int,
        bitrateBps: Int = TARGET_BITRATE_BPS,
        fps: Int = TARGET_FPS
    ): MediaFormat {
        return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEYFRAME_INTERVAL_SEC)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
        }
    }

    /**
     * Hardware-transcodes [sourceFile] to a crisp 1080p 8 Mbps H.264 MP4 at [outputFile]
     * on [Dispatchers.IO]. Passes through any AAC/audio track without re-encoding.
     */
    suspend fun transcodeTo1080pMp4(
        sourceFile: File,
        outputFile: File
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(sourceFile.exists() && sourceFile.length() > 0L) {
                "Source video does not exist"
            }

            val extractor = MediaExtractor()
            var audioExtractor: MediaExtractor? = null
            var decoder: MediaCodec? = null
            var encoder: MediaCodec? = null
            var muxer: MediaMuxer? = null
            var eglBridge: EglTranscodeBridge? = null
            var muxerStarted = false

            try {
                extractor.setDataSource(sourceFile.absolutePath)
                var videoTrackIdx = -1
                var audioTrackIdx = -1
                var srcVideoFormat: MediaFormat? = null
                var srcAudioFormat: MediaFormat? = null

                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (videoTrackIdx < 0 && mime.startsWith("video/")) {
                        videoTrackIdx = i
                        srcVideoFormat = fmt
                    } else if (audioTrackIdx < 0 && mime.startsWith("audio/")) {
                        audioTrackIdx = i
                        srcAudioFormat = fmt
                    }
                }

                val videoFormat = srcVideoFormat
                    ?: throw IllegalStateException("No video track found in source file")
                val videoMime = videoFormat.getString(MediaFormat.KEY_MIME)
                    ?: throw IllegalStateException("Missing video MIME type")

                val rawWidth = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
                val rawHeight = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
                val rotation = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                    videoFormat.getInteger(MediaFormat.KEY_ROTATION)
                } else {
                    0
                }
                val (displayW, displayH) = if (rotation == 90 || rotation == 270) {
                    rawHeight to rawWidth
                } else {
                    rawWidth to rawHeight
                }
                val srcFps = if (videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    runCatching { videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE) }
                        .getOrDefault(TARGET_FPS)
                        .coerceIn(24, 60)
                } else {
                    TARGET_FPS
                }

                val (outW, outH) = computeTargetDimensions(displayW, displayH)
                val encFormat = buildEncoderMediaFormat(
                    width = outW,
                    height = outH,
                    bitrateBps = TARGET_BITRATE_BPS,
                    fps = srcFps
                )

                val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                encoder = enc
                enc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val encoderInputSurface = enc.createInputSurface()
                enc.start()

                val bridge = EglTranscodeBridge(encoderInputSurface, outW, outH)
                eglBridge = bridge

                val dec = MediaCodec.createDecoderByType(videoMime)
                decoder = dec
                extractor.selectTrack(videoTrackIdx)
                dec.configure(videoFormat, bridge.decoderOutputSurface, null, 0)
                dec.start()

                if (outputFile.exists()) outputFile.delete()
                val mx = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = mx

                var muxerVideoTrack = -1
                var muxerAudioTrack = -1
                val decInfo = MediaCodec.BufferInfo()
                val encInfo = MediaCodec.BufferInfo()
                var extractorDone = false
                var decoderDone = false
                var encoderDone = false

                fun drainEncoder(endOfStream: Boolean) {
                    if (endOfStream) {
                        enc.signalEndOfInputStream()
                    }
                    while (true) {
                        val outIdx = enc.dequeueOutputBuffer(encInfo, CODEC_TIMEOUT_US)
                        when {
                            outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                                if (!endOfStream) break
                            }
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                if (!muxerStarted) {
                                    muxerVideoTrack = mx.addTrack(enc.outputFormat)
                                    if (srcAudioFormat != null) {
                                        muxerAudioTrack = runCatching {
                                            mx.addTrack(srcAudioFormat)
                                        }.getOrDefault(-1)
                                    }
                                    mx.start()
                                    muxerStarted = true
                                }
                            }
                            outIdx >= 0 -> {
                                val encodedData = enc.getOutputBuffer(outIdx)
                                if (encodedData != null) {
                                    if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                        encInfo.size = 0
                                    }
                                    if (encInfo.size > 0 && muxerStarted && muxerVideoTrack >= 0) {
                                        encodedData.position(encInfo.offset)
                                        encodedData.limit(encInfo.offset + encInfo.size)
                                        mx.writeSampleData(muxerVideoTrack, encodedData, encInfo)
                                    }
                                }
                                enc.releaseOutputBuffer(outIdx, false)
                                if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    encoderDone = true
                                    break
                                }
                            }
                        }
                    }
                }

                while (!encoderDone) {
                    if (!extractorDone) {
                        val inIdx = dec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                        if (inIdx >= 0) {
                            val inBuf = dec.getInputBuffer(inIdx)
                            val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                            if (sampleSize < 0) {
                                dec.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                extractorDone = true
                            } else {
                                dec.queueInputBuffer(
                                    inIdx,
                                    0,
                                    sampleSize,
                                    extractor.sampleTime,
                                    extractor.sampleFlags
                                )
                                extractor.advance()
                            }
                        }
                    }

                    if (!decoderDone) {
                        val decOutIdx = dec.dequeueOutputBuffer(decInfo, CODEC_TIMEOUT_US)
                        if (decOutIdx >= 0) {
                            val render = decInfo.size > 0
                            dec.releaseOutputBuffer(decOutIdx, render)
                            if (render) {
                                bridge.awaitNewImageAndDraw(decInfo.presentationTimeUs * 1000L)
                            }
                            if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                decoderDone = true
                                drainEncoder(endOfStream = true)
                            }
                        }
                    }

                    if (!encoderDone) {
                        drainEncoder(endOfStream = false)
                    }
                }

                // Pass through original audio samples directly into the MP4 container
                if (muxerStarted && muxerAudioTrack >= 0 && audioTrackIdx >= 0) {
                    val aExt = MediaExtractor()
                    audioExtractor = aExt
                    aExt.setDataSource(sourceFile.absolutePath)
                    aExt.selectTrack(audioTrackIdx)
                    val maxAudioBuf = srcAudioFormat?.let { fmt ->
                        if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(64 * 1024, 512 * 1024)
                        } else {
                            256 * 1024
                        }
                    } ?: (256 * 1024)
                    val audioBuf = ByteBuffer.allocateDirect(maxAudioBuf)
                    val audioInfo = MediaCodec.BufferInfo()
                    while (true) {
                        audioBuf.clear()
                        val size = aExt.readSampleData(audioBuf, 0)
                        if (size < 0) break
                        audioInfo.offset = 0
                        audioInfo.size = size
                        audioInfo.presentationTimeUs = aExt.sampleTime.coerceAtLeast(0L)
                        audioInfo.flags = aExt.sampleFlags
                        mx.writeSampleData(muxerAudioTrack, audioBuf, audioInfo)
                        aExt.advance()
                    }
                }

                if (!outputFile.exists() || outputFile.length() <= 0L) {
                    throw IllegalStateException("Transcoded output MP4 is empty")
                }
                outputFile
            } catch (t: Throwable) {
                runCatching { if (outputFile.exists()) outputFile.delete() }
                throw t
            } finally {
                runCatching { decoder?.stop() }
                runCatching { decoder?.release() }
                runCatching { encoder?.stop() }
                runCatching { encoder?.release() }
                runCatching { eglBridge?.release() }
                runCatching { if (muxerStarted) muxer?.stop() }
                runCatching { muxer?.release() }
                runCatching { extractor.release() }
                runCatching { audioExtractor?.release() }
            }
        }
    }

    /**
     * Offscreen EGL14 + GLES20 SurfaceTexture bridge connecting hardware decoder output
     * directly into the hardware H.264 encoder's input Surface with zero CPU frame copies.
     */
    private class EglTranscodeBridge(
        private val encoderSurface: Surface,
        private val outWidth: Int,
        private val outHeight: Int
    ) : SurfaceTexture.OnFrameAvailableListener {

        private val frameLock = Object()
        @Volatile private var frameAvailable = false

        private val eglDisplay: EGLDisplay
        private val eglContext: EGLContext
        private val eglSurface: EGLSurface
        private val oesTextureId: Int
        private val programId: Int
        private val stMatrix = FloatArray(16)
        private val vertexBuffer: FloatBuffer

        private val surfaceTexture: SurfaceTexture
        val decoderOutputSurface: Surface

        init {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            require(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Unable to get EGL14 display" }
            val version = IntArray(2)
            require(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                "Unable to initialize EGL14"
            }

            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            require(
                EGL14.eglChooseConfig(
                    eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0
                ) && numConfigs[0] > 0
            ) { "Unable to choose EGLConfig for video transcoding" }

            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
            )
            eglContext = EGL14.eglCreateContext(
                eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0
            )
            require(eglContext != EGL14.EGL_NO_CONTEXT) { "Unable to create EGLContext" }

            val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, configs[0], encoderSurface, surfaceAttribs, 0
            )
            require(eglSurface != EGL14.EGL_NO_SURFACE) { "Unable to create EGLWindowSurface" }
            require(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                "eglMakeCurrent failed"
            }

            val quad = floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
            )
            vertexBuffer = ByteBuffer.allocateDirect(quad.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(quad)
                    position(0)
                }

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            oesTextureId = texIds[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE
            )

            programId = createOesProgram()
            surfaceTexture = SurfaceTexture(oesTextureId)
            surfaceTexture.setOnFrameAvailableListener(this)
            decoderOutputSurface = Surface(surfaceTexture)
        }

        override fun onFrameAvailable(st: SurfaceTexture?) {
            synchronized(frameLock) {
                frameAvailable = true
                frameLock.notifyAll()
            }
        }

        fun awaitNewImageAndDraw(presentationTimeNs: Long) {
            synchronized(frameLock) {
                var waited = 0L
                while (!frameAvailable && waited < 2500L) {
                    val start = System.currentTimeMillis()
                    frameLock.wait(250L)
                    waited += (System.currentTimeMillis() - start).coerceAtLeast(1L)
                }
                if (!frameAvailable) return
                frameAvailable = false
            }

            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(stMatrix)

            GLES20.glViewport(0, 0, outWidth, outHeight)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(programId)

            val posLoc = GLES20.glGetAttribLocation(programId, "aPosition")
            val texLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
            val matLoc = GLES20.glGetUniformLocation(programId, "uStMatrix")

            GLES20.glUniformMatrix4fv(matLoc, 1, false, stMatrix, 0)

            vertexBuffer.position(0)
            GLES20.glEnableVertexAttribArray(posLoc)
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)

            vertexBuffer.position(2)
            GLES20.glEnableVertexAttribArray(texLoc)
            GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(posLoc)
            GLES20.glDisableVertexAttribArray(texLoc)

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        fun release() {
            runCatching { decoderOutputSurface.release() }
            runCatching { surfaceTexture.release() }
            runCatching {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
            }
            runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
            runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
            runCatching { EGL14.eglTerminate(eglDisplay) }
            runCatching { encoderSurface.release() }
        }

        private fun createOesProgram(): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            return prog
        }

        private fun compileShader(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            return shader
        }

        companion object {
            private const val EGL_RECORDABLE_ANDROID = 0x3142

            private const val VERTEX_SHADER = """
                attribute vec4 aPosition;
                attribute vec4 aTexCoord;
                uniform mat4 uStMatrix;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = aPosition;
                    vTexCoord = (uStMatrix * aTexCoord).xy;
                }
            """

            private const val FRAGMENT_SHADER = """
                #extension GL_OES_EGL_image_external : require
                precision highp float;
                varying vec2 vTexCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, vTexCoord);
                }
            """
        }
    }
}
