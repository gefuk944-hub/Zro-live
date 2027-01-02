package com.example.overlay

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.MainActivity
import com.example.R
import com.example.audio.BackgroundMusicEngine
import com.example.chat.LiveStreamStats
import com.example.chat.YouTubeLiveChatAutoResolver
import com.example.data.model.CaptureMode
import com.example.data.model.LiveVideoSource
import com.example.data.model.OverlayChatFontSize
import com.example.data.model.OverlayCorner
import com.example.data.model.OverlayIconShape
import com.example.data.model.StreamLifecycleState
import com.example.data.model.YouTubeChatMessage
import com.example.dualphone.DualPhoneEngine
import com.example.dualphone.DualPhoneProtocol
import com.example.dualphone.DualRemoteCommand
import com.example.streaming.StreamNotificationManager
import com.example.streaming.StreamStateManager
import com.example.streaming.ZroStreamCoordinator
import com.example.studio.DualLinkState
import com.example.studio.DualPhoneRole
import com.example.studio.SceneSlot
import com.example.studio.StudioWorkspaceReducer
import com.example.telemetry.DeviceTelemetryMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Lightweight, memory-efficient floating live-control bubble & studio mini-panel rendered over games
 * via SYSTEM_ALERT_WINDOW.
 *
 * Features:
 * - Default Zro Live logo or user-uploaded custom channel logo image, custom shapes & sizes
 * - Drag-to-Dismiss Cancel (X) target at bottom-center with crimson highlight + haptic feedback
 * - Tap Studio Panel (#0B0D10 / #14171D) with draggable header, transparency/height toggles,
 *   Live Screen Preview, Auto YouTube Live Chat (zero Client ID / zero manual link), Scene Controls,
 *   and always-reachable Mic Mute & Stop/Start Live footer buttons
 * - Optional Edge-Hide docking so closing via button tucks neatly to the screen edge
 */
class FloatingOverlayService : Service() {

    private enum class PanelTab { PREVIEW, CHAT, CONTROLS }

    companion object {
        const val ACTION_SHOW = "com.example.zro.OVERLAY_SHOW"
        const val ACTION_HIDE = "com.example.zro.OVERLAY_HIDE"
        const val ACTION_REFRESH = "com.example.zro.OVERLAY_REFRESH"
        const val ACTION_RESTORE = "com.example.zro.OVERLAY_RESTORE"
        const val ACTION_MINIMIZE_EDGE = "com.example.zro.OVERLAY_MINIMIZE_EDGE"

        /**
         * BGMI multi-touch claw & joystick safe WindowManager flags:
         * FLAG_NOT_FOCUSABLE + FLAG_NOT_TOUCH_MODAL with WRAP_CONTENT bounds ensure touches
         * outside the compact floating icon pass straight through to the game without interference.
         */
        const val OVERLAY_WINDOW_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        /**
         * Builds WindowManager flags for the floating `Z` bubble & expanded panel:
         * - Preserves multi-touch gaming safety (`FLAG_NOT_FOCUSABLE`, `FLAG_NOT_TOUCH_MODAL`, `FLAG_LAYOUT_IN_SCREEN`).
         * - Never applies `FLAG_SECURE`, preventing solid black rectangles over the floating icon or panel.
         */
        fun computeOverlayWindowFlags(
            focusable: Boolean = false
        ): Int {
            var flags = OVERLAY_WINDOW_FLAGS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            if (focusable) {
                flags = flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            }
            return flags
        }

        const val CANCEL_TARGET_DIAMETER_DP = 64
        const val CANCEL_TARGET_BOTTOM_MARGIN_DP = 48
        const val CANCEL_HIT_RADIUS_DP = 68

        /**
         * Pure hit-test determining whether the user's dragged finger is hovering inside
         * the bottom-center circular Cancel (X) drop zone.
         */
        fun isWithinCancelDropTarget(
            touchRawX: Float,
            touchRawY: Float,
            screenWidthPx: Int,
            screenHeightPx: Int,
            density: Float
        ): Boolean {
            if (screenWidthPx <= 0 || screenHeightPx <= 0 || density <= 0f) return false
            val targetCenterX = screenWidthPx * 0.5f
            val targetCenterY = screenHeightPx - ((CANCEL_TARGET_BOTTOM_MARGIN_DP + CANCEL_TARGET_DIAMETER_DP * 0.5f) * density)
            val hitRadiusPx = CANCEL_HIT_RADIUS_DP * density
            return hypot(touchRawX - targetCenterX, touchRawY - targetCenterY) <= hitRadiusPx
        }

        /** Controls tab label strictly showing `Team Unmute` or `Team Mute`. */
        fun formatTeamButtonLabel(teamVoiceUnmuted: Boolean): String =
            if (teamVoiceUnmuted) "Team Unmute" else "Team Mute"

        /** Controls tab label for looping background music toggle (`Music ON` / `Music OFF`). */
        fun formatMusicButtonLabel(musicEnabled: Boolean): String =
            if (musicEnabled) "Music ON" else "Music OFF"

        /**
         * Shows the `00:00:00 • 37.0°C` mini status pill underneath the `Z` icon ONLY when
         * the floating panel is expanded; hides it (`View.GONE`) when collapsed so only the `Z` icon shows.
         */
        fun shouldShowMiniStatusPill(
            isExpanded: Boolean,
            showTimer: Boolean,
            showTemp: Boolean
        ): Boolean = isExpanded && (showTimer || showTemp)

        /**
         * Smart floating icon opacity:
         * - When collapsed (`!isExpanded`), applies the user's saved `Overlay Opacity` slider value (e.g., `48%`).
         * - When expanded (`isExpanded == true`), switches immediately to `100%` (`1.0f`) so Preview,
         *   Live Chat, and Controls are completely solid and readable.
         */
        fun resolveOverlayContainerAlpha(
            isExpanded: Boolean,
            isEdgeHidden: Boolean,
            userSavedOpacity: Float
        ): Float = when {
            isExpanded -> 1.0f
            isEdgeHidden -> 0.72f
            else -> userSavedOpacity.coerceIn(0.20f, 1.0f)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var windowManager: WindowManager? = null
    private var rootContainer: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    // Bottom-center circular Cancel (X) drag-to-dismiss target window
    private var cancelTargetContainer: FrameLayout? = null
    private var cancelTargetCircle: TextView? = null
    private var cancelTargetParams: WindowManager.LayoutParams? = null
    private var isCancelTargetShown = false
    private var isHoveringCancelTarget = false

    private var activeBadgeHolder: LinearLayout? = null
    private var logoFrame: FrameLayout? = null
    private var logoImageView: ImageView? = null
    private var badgeDotView: View? = null
    private var liveMiniStrip: LinearLayout? = null
    private var badgeTimerText: TextView? = null
    private var badgeTempText: TextView? = null

    private var edgeDockContainer: FrameLayout? = null
    private var edgeDockLogoImage: ImageView? = null
    private var edgeDockDotView: View? = null

    private var drawerPanel: LinearLayout? = null
    private var drawerHeaderBar: LinearLayout? = null
    private var drawerStatusText: TextView? = null
    private var drawerLiveStatsText: TextView? = null
    private var drawerMetaText: TextView? = null
    private var drawerOpacityBtn: TextView? = null
    private var drawerHeightBtn: TextView? = null
    private var realStatsPollJob: Job? = null

    private var tabPreviewBtn: TextView? = null
    private var tabChatBtn: TextView? = null
    private var tabControlsBtn: TextView? = null

    private var previewTabContainer: LinearLayout? = null
    private var previewTextureView: TextureView? = null
    private val floatingPreviewSurfaceHolder = arrayOfNulls<Surface>(1)
    private var previewImageView: ImageView? = null
    private var previewHintText: TextView? = null
    private var antiMirrorBadge: TextView? = null
    @Volatile private var lastCleanPreviewBitmap: Bitmap? = null
    private var previewWatchdogJob: Job? = null
    @Volatile private var lastPreviewFrameArrivalMs: Long = 0L

    private var chatTabContainer: LinearLayout? = null
    private var chatFeedHostView: FrameLayout? = null
    private var chatScrollView: ScrollView? = null
    private var chatMessagesColumn: LinearLayout? = null
    private var chatStatusText: TextView? = null
    private var chatEmptyStateText: TextView? = null
    private var chatFontButtons: Map<OverlayChatFontSize, TextView> = emptyMap()
    private var chatInputField: EditText? = null
    private var ownChatResolveJob: Job? = null
    private var lastLoadedChatVideoId: String? = null

    private var controlsTabContainer: LinearLayout? = null
    private var drawerStreamBtn: TextView? = null
    private var drawerPauseBtn: TextView? = null
    private var drawerBitrateRow: LinearLayout? = null
    private var drawerBitrateLabel: TextView? = null
    private var drawerMicBtn: TextView? = null
    private var drawerMusicBtn: TextView? = null
    private var drawerTeamBtn: TextView? = null
    private val sceneButtons = mutableMapOf<SceneSlot, TextView>()

    private var activeTab: PanelTab = PanelTab.PREVIEW
    private var panelAlphaSteps = floatArrayOf(1.0f, 0.85f, 0.70f)
    private var panelAlphaStepIdx = 0
    private var panelTallMode = false

    private var isExpanded = false
    private var isEdgeHidden = false
    private var cachedLogoUri: String? = null
    private var cachedCustomLogoBitmap: Bitmap? = null
    private var lastNonHiddenX: Int = 0
    private var lastNonHiddenY: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> {
                removeOverlay()
                stopSelf()
            }
            ACTION_REFRESH -> {
                if (rootContainer != null) {
                    applyAppearancePreferences()
                    refreshControlsText()
                }
            }
            ACTION_MINIMIZE_EDGE -> {
                if (rootContainer != null) {
                    minimizeToEdgeDock()
                }
            }
            ACTION_RESTORE -> {
                if (!Settings.canDrawOverlays(this)) {
                    ZroStreamCoordinator.setOverlayVisible(false)
                    stopSelf()
                    return START_NOT_STICKY
                }
                showOverlayIfNeeded()
                restoreFromEdgeDock(openControls = false, resetToDefaultCorner = true)
                applyAppearancePreferences()
                refreshControlsText()
            }
            else -> {
                if (!Settings.canDrawOverlays(this)) {
                    ZroStreamCoordinator.setOverlayVisible(false)
                    stopSelf()
                    return START_NOT_STICKY
                }
                showOverlayIfNeeded()
                applyAppearancePreferences()
                refreshControlsText()
            }
        }
        return START_NOT_STICKY
    }

    private fun showOverlayIfNeeded() {
        if (rootContainer != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val overlaySettings = ZroStreamCoordinator.currentOverlaySettings
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            alpha = resolveOverlayContainerAlpha(
                isExpanded = false,
                isEdgeHidden = false,
                userSavedOpacity = overlaySettings.opacity
            )
        }

        // 1. Active Floating Logo Icon + unobtrusive live mini pill (timer/temp only when active)
        val badgeHolder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        activeBadgeHolder = badgeHolder

        val (initW, initH) = overlaySettings.effectiveDimensionsDp()
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(initW), dp(initH))
            clipToOutline = true
        }
        logoFrame = frame

        val logoImg = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.img_zro_logo_fg)
            contentDescription = "Zro Live floating controls"
        }
        logoImageView = logoImg
        frame.addView(logoImg)

        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#3B82F6"))
                setStroke(dp(1), Color.parseColor("#FF0B0D10"))
            }
        }
        badgeDotView = dot
        frame.addView(
            dot,
            FrameLayout.LayoutParams(dp(11), dp(11), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(3)
                marginEnd = dp(3)
            }
        )
        badgeHolder.addView(frame)

        // Compact live timer/temp strip underneath logo (hidden when idle so icon stays super clean)
        val miniStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60B0D10"))
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), Color.parseColor("#552563EB"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) }
        }
        liveMiniStrip = miniStrip

        val timerTv = TextView(this).apply {
            text = ""
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
        }
        badgeTimerText = timerTv
        miniStrip.addView(timerTv)

        val tempTv = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(4), 0, 0, 0)
        }
        badgeTempText = tempTv
        miniStrip.addView(tempTv)

        badgeHolder.addView(miniStrip)
        root.addView(badgeHolder)

        // 2. Compact Edge-Docked Hidden Zro Live Icon (shown when user taps Edge-Hide)
        val edgeDock = FrameLayout(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(46))
            setPadding(dp(4), dp(6), dp(4), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC0B0D10"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#992563EB"))
            }
        }
        edgeDockContainer = edgeDock

        val edgeImg = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.img_zro_logo_fg)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            contentDescription = "Restore Zro Live floating controls"
        }
        edgeDockLogoImage = edgeImg
        edgeDock.addView(edgeImg)

        val edgeDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#3B82F6"))
            }
        }
        edgeDockDotView = edgeDot
        edgeDock.addView(
            edgeDot,
            FrameLayout.LayoutParams(dp(7), dp(7), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(2)
                marginEnd = dp(2)
            }
        )
        root.addView(edgeDock)

        // 3. Compact Draggable Dark-Matte Studio Panel (#0B0D10 / #14171D)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F40B0D10"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#443B82F6"))
            }
        }
        val panelParams = LinearLayout.LayoutParams(dp(276), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        }

        // Draggable Panel Header: Status + Opacity + Size + Collapse
        val headerBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        drawerHeaderBar = headerBar

        val statusCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val statusTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val statusTv = TextView(this).apply {
            text = "STANDBY • Ready"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        drawerStatusText = statusTv
        statusTopRow.addView(statusTv)

        val statsTv = TextView(this).apply {
            text = buildLiveStatsBadgeText(LiveStreamStats())
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            setPadding(dp(5), dp(1), dp(5), dp(1))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF14171D"))
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), Color.parseColor("#33EF4444"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(5) }
        }
        drawerLiveStatsText = statsTv
        statusTopRow.addView(statsTv)
        statusCol.addView(statusTopRow)

        val metaTv = TextView(this).apply {
            text = "Temp: -- • Screen 1"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
        }
        drawerMetaText = metaTv
        statusCol.addView(metaTv)
        headerBar.addView(statusCol)

        val opacityBtn = createMicroPill("100%") {
            panelAlphaStepIdx = (panelAlphaStepIdx + 1) % panelAlphaSteps.size
            val nextAlpha = panelAlphaSteps[panelAlphaStepIdx]
            drawerPanel?.alpha = nextAlpha
            drawerOpacityBtn?.text = "${(nextAlpha * 100).toInt()}%"
        }
        drawerOpacityBtn = opacityBtn
        headerBar.addView(opacityBtn)

        val heightBtn = createMicroPill("↕") {
            panelTallMode = !panelTallMode
            updateDynamicContentHeights()
        }
        drawerHeightBtn = heightBtn
        headerBar.addView(heightBtn)

        val collapseX = createMicroPill("✕") {
            toggleDrawer(false)
        }
        headerBar.addView(collapseX)
        panel.addView(headerBar)

        // Tab Switcher Row: Preview | Live Chat | Controls
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF14171D"))
                cornerRadius = dp(10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val previewTab = createTabChip("Preview") { selectPanelTab(PanelTab.PREVIEW) }
        val chatTab = createTabChip("Live Chat") { selectPanelTab(PanelTab.CHAT) }
        val controlsTab = createTabChip("Controls") { selectPanelTab(PanelTab.CONTROLS) }
        tabPreviewBtn = previewTab
        tabChatBtn = chatTab
        tabControlsBtn = controlsTab
        tabRow.addView(previewTab)
        tabRow.addView(chatTab)
        tabRow.addView(controlsTab)
        panel.addView(tabRow)

        // --- TAB 1: LIVE SCREEN PREVIEW ---
        val previewSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val previewCard = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(144)
            )
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF14171D"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
            }
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(10).toFloat())
                }
            }
        }
        val previewImg = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Live stream screen preview"
        }
        previewImageView = previewImg
        previewCard.addView(previewImg)

        val previewTv = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            isOpaque = true
            isClickable = false
            isFocusable = false
            visibility = View.GONE
            contentDescription = "Live composited stream preview"
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                    if (width <= 0 || height <= 0) return
                    runCatching { st.setDefaultBufferSize(width, height) }
                    val prev = floatingPreviewSurfaceHolder[0]
                    ZroStreamCoordinator.clearFloatingPreviewSurfaceIfMatches(prev, releaseAfterClear = true)
                    val surface = runCatching { Surface(st) }.getOrNull()?.takeIf { it.isValid }
                    floatingPreviewSurfaceHolder[0] = surface
                    if (shouldUseFloatingGlTexture()) {
                        ZroStreamCoordinator.setFloatingPreviewSurface(surface, width, height)
                        ZroStreamCoordinator.requestPreviewRefresh()
                    } else {
                        ZroStreamCoordinator.clearFloatingPreviewSurfaceIfMatches(surface, releaseAfterClear = false)
                    }
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                    if (width <= 0 || height <= 0) return
                    runCatching { st.setDefaultBufferSize(width, height) }
                    val surface = floatingPreviewSurfaceHolder[0]
                    if (surface != null && surface.isValid && shouldUseFloatingGlTexture()) {
                        ZroStreamCoordinator.setFloatingPreviewSurface(surface, width, height)
                        ZroStreamCoordinator.requestPreviewRefresh()
                    }
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    val prev = floatingPreviewSurfaceHolder[0]
                    floatingPreviewSurfaceHolder[0] = null
                    ZroStreamCoordinator.clearFloatingPreviewSurfaceIfMatches(prev, releaseAfterClear = true)
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                    lastPreviewFrameArrivalMs = SystemClock.elapsedRealtime()
                }
            }
        }
        previewTextureView = previewTv
        previewCard.addView(previewTv)

        val hintTv = TextView(this).apply {
            text = "Live Screen Preview appears here while capturing or streaming"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        previewHintText = hintTv
        previewCard.addView(hintTv)

        val antiMirrorPill = TextView(this).apply {
            text = "Clean View • Anti-Mirror"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(7), dp(3), dp(7), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC0F172A"))
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), Color.parseColor("#5538BDF8"))
            }
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(6)
                marginEnd = dp(6)
            }
        }
        antiMirrorBadge = antiMirrorPill
        previewCard.addView(antiMirrorPill)

        previewSection.addView(previewCard)
        previewTabContainer = previewSection
        panel.addView(previewSection)

        // --- TAB 2: AUTO-SYNCED NATIVE LIVE CHAT (FONT SIZE CONTROLS + SEND MESSAGE) ---
        val chatSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        // Top Chat Header: Status + S/M/L Font Size Pills + Refresh
        val chatToolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val chatStatusTv = TextView(this).apply {
            text = ZroStreamCoordinator.liveChatStatusText.value
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        chatStatusText = chatStatusTv
        chatToolbar.addView(chatStatusTv)

        val fontPillMap = linkedMapOf<OverlayChatFontSize, TextView>()
        OverlayChatFontSize.entries.forEach { fontOpt ->
            val pill = createMicroPill(fontOpt.shortLabel) {
                ZroStreamCoordinator.requestUpdateOverlayChatFontSize(fontOpt)
            }
            fontPillMap[fontOpt] = pill
            chatToolbar.addView(pill)
        }
        chatFontButtons = fontPillMap

        val refreshChatPill = createMicroPill("↻") {
            ZroStreamCoordinator.requestRefreshLiveChat()
            discoverLiveVideoIdForOverlay(force = true)
        }
        chatToolbar.addView(refreshChatPill)
        chatSection.addView(chatToolbar)

        // Live Chat Feed Container
        val chatHost = FrameLayout(this).apply {
            id = View.generateViewId()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(212)
            )
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF0B0D10"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
            }
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(10).toFloat())
                }
            }
        }
        val chatScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val messagesCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        chatScroll.addView(messagesCol)
        chatScrollView = chatScroll
        chatMessagesColumn = messagesCol
        chatHost.addView(chatScroll)

        val emptyChatTv = TextView(this).apply {
            text = "Waiting for your live chat..."
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, ZroStreamCoordinator.overlayChatFontSize.value.spValue.toFloat())
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        chatEmptyStateText = emptyChatTv
        chatHost.addView(emptyChatTv)
        chatFeedHostView = chatHost
        chatSection.addView(chatHost)

        // Bottom Send Message Bar (EditText + Send Button with dynamic IME focus toggle)
        val composerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val inputEt = EditText(this).apply {
            hint = "Reply to live chat..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            maxLines = 2
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF14171D"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#475569"))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnTouchListener { v, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    setOverlayInputFocusEnabled(true)
                    v.requestFocus()
                }
                false
            }
            setOnFocusChangeListener { _, hasFocus ->
                setOverlayInputFocusEnabled(hasFocus)
                if (hasFocus) {
                    showKeyboardForInput(this)
                }
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitFloatingChatInput()
                    true
                } else {
                    false
                }
            }
        }
        chatInputField = inputEt
        composerRow.addView(inputEt)

        val sendChatBtn = TextView(this).apply {
            text = "Send"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF2563EB"))
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener { submitFloatingChatInput() }
        }
        composerRow.addView(sendChatBtn)
        chatSection.addView(composerRow)

        chatTabContainer = chatSection
        panel.addView(chatSection)

        // --- TAB 3: STUDIO CONTROLS (Pause, Bitrate, Scene 1-4, Game/Team, Studio, Edge-Hide) ---
        val controlsSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        // Pause/Resume + Live Bitrate Quick Adjustment Row
        val pauseBtn = createCompactTile("Pause Stream", "#B45309") {
            if (ZroStreamCoordinator.telemetry.value.state.isActive) {
                ZroStreamCoordinator.requestPauseResumeStream(this)
                refreshControlsText()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        drawerPauseBtn = pauseBtn
        controlsSection.addView(pauseBtn)

        val brRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val brMinus = createCompactTile("-500", "#14171D") {
            val current = ZroStreamCoordinator.telemetry.value.selectedBitrateKbps
                .takeIf { it > 0 } ?: ZroStreamCoordinator.currentStreamSettings.bitrateKbps
            ZroStreamCoordinator.requestUpdateLiveBitrate(
                this,
                (current - 500).coerceAtLeast(DeviceTelemetryMonitor.MIN_BITRATE_KBPS)
            )
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f).apply { marginEnd = dp(4) }
        }
        val brLabel = TextView(this).apply {
            text = "4.5 Mbps"
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f)
        }
        drawerBitrateLabel = brLabel
        val brPlus = createCompactTile("+500", "#14171D") {
            val current = ZroStreamCoordinator.telemetry.value.selectedBitrateKbps
                .takeIf { it > 0 } ?: ZroStreamCoordinator.currentStreamSettings.bitrateKbps
            ZroStreamCoordinator.requestUpdateLiveBitrate(
                this,
                (current + 500).coerceAtMost(DeviceTelemetryMonitor.UNLOCKED_MAX_BITRATE_KBPS)
            )
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f).apply { marginStart = dp(4) }
        }
        brRow.addView(brMinus)
        brRow.addView(brLabel)
        brRow.addView(brPlus)
        drawerBitrateRow = brRow
        controlsSection.addView(brRow)

        val sceneHeader = TextView(this).apply {
            text = "SWITCH SCREEN"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(2), 0, dp(4))
        }
        controlsSection.addView(sceneHeader)

        sceneButtons.clear()
        val sceneRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        sceneRow1.addView(createSceneTile(SceneSlot.GAMEPLAY_LIVE, "Screen 1 • Live", marginEndDp = 4))
        sceneRow1.addView(createSceneTile(SceneSlot.SHORTS_VERTICAL, "Screen 2 • Start", marginStartDp = 4))
        controlsSection.addView(sceneRow1)

        val sceneRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        sceneRow2.addView(createSceneTile(SceneSlot.BRB_BREAK, "Screen 3 • BRB", marginEndDp = 4))
        sceneRow2.addView(createSceneTile(SceneSlot.ENDING_THANKS, "Screen 4 • End", marginStartDp = 4))
        controlsSection.addView(sceneRow2)

        val audioExtraRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val musicBtn = createCompactTile(formatMusicButtonLabel(false), "#14171D") {
            ZroStreamCoordinator.emitAudioQuickAction(ZroStreamCoordinator.AudioQuickAction.TOGGLE_MUSIC)
            refreshControlsText()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) }
        }
        val teamBtn = createCompactTile(formatTeamButtonLabel(false), "#14171D") {
            ZroStreamCoordinator.emitAudioQuickAction(ZroStreamCoordinator.AudioQuickAction.TOGGLE_TEAM)
            refreshControlsText()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(3) }
        }
        drawerMusicBtn = musicBtn
        drawerTeamBtn = teamBtn
        audioExtraRow.addView(musicBtn)
        audioExtraRow.addView(teamBtn)
        controlsSection.addView(audioExtraRow)

        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val studioBtn = createCompactTile("Open Studio", "#312E81") {
            openAppDestination(ZroStreamCoordinator.DeepLinkTarget.LIVE_CONTROLS)
            toggleDrawer(false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) }
        }
        val edgeHideBtn = createCompactTile("Dock Edge", "#1E293B") {
            minimizeToEdgeDock()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(3) }
        }
        utilRow.addView(studioBtn)
        utilRow.addView(edgeHideBtn)
        controlsSection.addView(utilRow)

        controlsTabContainer = controlsSection
        panel.addView(controlsSection)

        // --- ALWAYS-ACCESSIBLE HARDWARE-STYLE FOOTER: MIC MUTE + STOP / START LIVE ---
        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val micBtn = createCompactTile("Mic ON", "#14171D") {
            ZroStreamCoordinator.emitAudioQuickAction(ZroStreamCoordinator.AudioQuickAction.TOGGLE_MIC)
            val dual = DualPhoneEngine.shared.telemetry.value
            if (dual.role == DualPhoneRole.PHONE1_GAMEPLAY && dual.linkState == DualLinkState.CONNECTED) {
                DualPhoneEngine.shared.sendRemoteCommand(DualRemoteCommand(DualPhoneProtocol.CMD_MUTE_MIC))
            }
            refreshControlsText()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) }
        }
        drawerMicBtn = micBtn

        val streamBtn = createCompactTile("Start Live", "#2563EB") {
            val state = ZroStreamCoordinator.telemetry.value.state
            val dual = DualPhoneEngine.shared.telemetry.value
            val isPairedPhone1 = dual.role == DualPhoneRole.PHONE1_GAMEPLAY && dual.linkState == DualLinkState.CONNECTED
            if (state.isActive) {
                if (isPairedPhone1) {
                    DualPhoneEngine.shared.sendRemoteCommand(DualRemoteCommand(DualPhoneProtocol.CMD_END_LIVE))
                }
                ZroStreamCoordinator.stopLiveStream(this)
            } else if (isPairedPhone1) {
                // Lightweight runtime command to Phone 2 Studio; never pulls Phone 2 assets/settings onto Phone 1
                DualPhoneEngine.shared.sendRemoteCommand(DualRemoteCommand(DualPhoneProtocol.CMD_START_LIVE))
            } else {
                ZroStreamCoordinator.requestStartLiveFromOverlay()
                openAppDestination(ZroStreamCoordinator.DeepLinkTarget.LIVE_CONTROLS)
            }
            toggleDrawer(false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.25f).apply { marginStart = dp(4) }
        }
        drawerStreamBtn = streamBtn
        footerRow.addView(micBtn)
        footerRow.addView(streamBtn)
        panel.addView(footerRow)

        drawerPanel = panel
        root.addView(panel, panelParams)

        val typeFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val (grav, initX, initY) = cornerParams(overlaySettings.position)
        lastNonHiddenX = initX
        lastNonHiddenY = initY

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            typeFlag,
            computeOverlayWindowFlags(focusable = false),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = grav
            x = initX
            y = initY
        }

        attachDragAndTapHandler(badgeHolder, lp, wm, root, isEdgeDock = false, enableCancelTarget = true)
        attachDragAndTapHandler(edgeDock, lp, wm, root, isEdgeDock = true, enableCancelTarget = true)
        attachHeaderDragHandler(headerBar, lp, wm, root)

        runCatching {
            wm.addView(root, lp)
            rootContainer = root
            layoutParams = lp
            isEdgeHidden = false
            ZroStreamCoordinator.setOverlayVisible(true)
            ZroStreamCoordinator.setOverlayEdgeHidden(false)
        }

        selectPanelTab(PanelTab.PREVIEW)

        scope.launch {
            ZroStreamCoordinator.telemetry.collectLatest {
                refreshControlsText()
            }
        }
        scope.launch {
            StreamStateManager.state.collectLatest {
                refreshControlsText()
            }
        }
        scope.launch {
            ZroStreamCoordinator.activeStudioWorkspace.collectLatest {
                refreshControlsText()
            }
        }
        scope.launch {
            DualPhoneEngine.shared.telemetry.collectLatest {
                refreshControlsText()
            }
        }
        scope.launch {
            ZroStreamCoordinator.deviceTemperatureLabel.collectLatest {
                refreshControlsText()
            }
        }
        scope.launch {
            combine(
                ZroStreamCoordinator.localCapturedFrame,
                ZroStreamCoordinator.localCapturedFrameSeq
            ) { bmp, _ -> bmp }.collectLatest { bmp ->
                lastPreviewFrameArrivalMs = SystemClock.elapsedRealtime()
                updateLivePreviewBitmap(bmp)
            }
        }
        scope.launch {
            DualPhoneEngine.shared.mirroredFrame.collectLatest { bmp ->
                if (ZroStreamCoordinator.localCapturedFrame.value == null) {
                    lastPreviewFrameArrivalMs = SystemClock.elapsedRealtime()
                    updateLivePreviewBitmap(bmp)
                }
            }
        }
        scope.launch {
            combine(
                ZroStreamCoordinator.liveChatMessages,
                ZroStreamCoordinator.liveChatStatusText,
                ZroStreamCoordinator.overlayChatFontSize
            ) { msgs, status, fontSize ->
                Triple(msgs, status, fontSize)
            }.collectLatest { (msgs, status, fontSize) ->
                renderNativeLiveChat(msgs, status, fontSize)
            }
        }
        scope.launch {
            ZroStreamCoordinator.detectedLiveVideoId.collectLatest { videoId ->
                if (videoId.isNotBlank() && isExpanded && activeTab == PanelTab.CHAT && videoId != lastLoadedChatVideoId) {
                    discoverLiveVideoIdForOverlay(force = false)
                }
            }
        }
        scope.launch {
            ZroStreamCoordinator.liveStreamStats.collectLatest {
                refreshControlsText()
            }
        }
        scope.launch {
            ZroStreamCoordinator.audioSettings.collectLatest {
                refreshControlsText()
            }
        }
        scope.launch {
            BackgroundMusicEngine.state.collectLatest {
                refreshControlsText()
            }
        }
        startRealStatsPollingLoop()
    }

    private fun resolveConfiguredChannelHandleOrUrl(): String {
        val raw = ZroStreamCoordinator.currentStreamSettings.youtubeVideoId.trim()
        if (raw.isNotBlank() && YouTubeLiveChatAutoResolver.extractVideoIdFromUrl(raw) == null) {
            return raw
        }
        return YouTubeLiveChatAutoResolver.DEFAULT_OWN_CHANNEL_HANDLE
    }

    private fun startRealStatsPollingLoop() {
        realStatsPollJob?.cancel()
        realStatsPollJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val isActiveOrExpanded = ZroStreamCoordinator.telemetry.value.state.isActive || isExpanded
                val cookies = runCatching {
                    CookieManager.getInstance().getCookie("https://www.youtube.com")
                }.getOrNull()
                val rawVideoId = ZroStreamCoordinator.detectedLiveVideoId.value.ifBlank {
                    ZroStreamCoordinator.currentStreamSettings.youtubeVideoId
                }
                var cleanId = YouTubeLiveChatAutoResolver.extractVideoIdFromUrl(rawVideoId)
                if (cleanId == null && isActiveOrExpanded) {
                    val resolvedOwnId = YouTubeLiveChatAutoResolver.resolveOwnChannelLiveVideoId(
                        channelHandleOrUrl = resolveConfiguredChannelHandleOrUrl(),
                        cookieHeader = cookies
                    )
                    if (resolvedOwnId != null) {
                        cleanId = resolvedOwnId
                        ZroStreamCoordinator.updateDetectedLiveVideoId(resolvedOwnId)
                    }
                }
                if (cleanId != null && isActiveOrExpanded) {
                    val realStats = YouTubeLiveChatAutoResolver.fetchRealLiveStats(cleanId, cookies)
                    ZroStreamCoordinator.updateLiveStreamStats(realStats)
                } else if (cleanId == null && !ZroStreamCoordinator.telemetry.value.state.isActive) {
                    ZroStreamCoordinator.resetLiveStreamStats()
                }
                delay(12_000L)
            }
        }
    }

    private fun buildLiveStatsBadgeText(stats: LiveStreamStats): CharSequence {
        val watching = YouTubeLiveChatAutoResolver.formatCompactCount(stats.watchingCount)
        val likes = YouTubeLiveChatAutoResolver.formatCompactCount(stats.likeCount)
        return SpannableStringBuilder().apply {
            append("● ")
            setSpan(
                ForegroundColorSpan(Color.parseColor("#EF4444")),
                0,
                1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            append("👤 $watching  👍 $likes")
        }
    }

    // --- BOTTOM-CENTER CANCEL (X) DROP TARGET FOR DRAG-TO-DISMISS ---

    private fun showCancelDropTarget() {
        val wm = windowManager ?: return
        if (isCancelTargetShown) return

        val container = cancelTargetContainer ?: FrameLayout(this).apply {
            val circle = TextView(this@FloatingOverlayService).apply {
                text = "✕"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    dp(CANCEL_TARGET_DIAMETER_DP),
                    dp(CANCEL_TARGET_DIAMETER_DP),
                    Gravity.CENTER
                )
                background = buildCancelCircleDrawable(highlighted = false)
                contentDescription = "Drop here to close floating icon"
            }
            cancelTargetCircle = circle
            addView(circle)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }.also { cancelTargetContainer = it }

        val typeFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val lp = cancelTargetParams ?: WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            typeFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(CANCEL_TARGET_BOTTOM_MARGIN_DP)
        }.also { cancelTargetParams = it }

        isHoveringCancelTarget = false
        cancelTargetCircle?.scaleX = 1f
        cancelTargetCircle?.scaleY = 1f
        cancelTargetCircle?.background = buildCancelCircleDrawable(highlighted = false)

        runCatching {
            wm.addView(container, lp)
            isCancelTargetShown = true
        }
    }

    private fun updateCancelDropHover(touchRawX: Float, touchRawY: Float, sourceView: View) {
        val dm = resources.displayMetrics
        val hovering = isWithinCancelDropTarget(
            touchRawX = touchRawX,
            touchRawY = touchRawY,
            screenWidthPx = dm.widthPixels,
            screenHeightPx = dm.heightPixels,
            density = dm.density
        )
        if (hovering != isHoveringCancelTarget) {
            isHoveringCancelTarget = hovering
            cancelTargetCircle?.background = buildCancelCircleDrawable(highlighted = hovering)
            cancelTargetCircle?.animate()
                ?.scaleX(if (hovering) 1.16f else 1f)
                ?.scaleY(if (hovering) 1.16f else 1f)
                ?.setDuration(110L)
                ?.start()
            if (hovering) {
                triggerSubtleHaptic(sourceView)
            }
        }
    }

    private fun hideCancelDropTarget() {
        if (!isCancelTargetShown) return
        val wm = windowManager
        val container = cancelTargetContainer
        isCancelTargetShown = false
        isHoveringCancelTarget = false
        if (wm != null && container != null) {
            runCatching { wm.removeView(container) }
        }
    }

    private fun buildCancelCircleDrawable(highlighted: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(if (highlighted) "#EEEF4444" else "#DD14171D"))
            setStroke(dp(2), Color.parseColor(if (highlighted) "#FFFFFFFF" else "#99FFFFFF"))
        }

    private fun triggerSubtleHaptic(view: View) {
        val handled = runCatching {
            view.performHapticFeedback(
                HapticFeedbackConstants.LONG_PRESS,
                HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
            )
        }.getOrDefault(false)
        if (!handled) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    vm?.defaultVibrator?.vibrate(
                        VibrationEffect.createOneShot(20L, VibrationEffect.DEFAULT_AMPLITUDE)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vib?.vibrate(VibrationEffect.createOneShot(20L, VibrationEffect.DEFAULT_AMPLITUDE))
                    }
                }
            }
        }
    }

    private fun dismissOverlayByUserCancel(sourceView: View) {
        triggerSubtleHaptic(sourceView)
        hideCancelDropTarget()
        ZroStreamCoordinator.notifyOverlayDismissedByUser()
        removeOverlay()
        stopSelf()
    }

    // --- PANEL TABS, LIVE PREVIEW & AUTO LIVE CHAT (NO CLIENT ID) ---

    private fun selectPanelTab(tab: PanelTab) {
        activeTab = tab
        previewTabContainer?.visibility = if (tab == PanelTab.PREVIEW) View.VISIBLE else View.GONE
        chatTabContainer?.visibility = if (tab == PanelTab.CHAT) View.VISIBLE else View.GONE
        controlsTabContainer?.visibility = if (tab == PanelTab.CONTROLS) View.VISIBLE else View.GONE

        styleTabChip(tabPreviewBtn, tab == PanelTab.PREVIEW)
        styleTabChip(tabChatBtn, tab == PanelTab.CHAT)
        styleTabChip(tabControlsBtn, tab == PanelTab.CONTROLS)

        // Activate shared GL floating preview ONLY while Preview tab is open and visible
        val previewShouldRun = isExpanded && tab == PanelTab.PREVIEW
        ZroStreamCoordinator.setFloatingPreviewActive(previewShouldRun)
        syncPreviewSurfaceVisibility()
        if (previewShouldRun) {
            startPreviewStaleWatchdog()
            if (!shouldUseFloatingGlTexture()) {
                val latest = ZroStreamCoordinator.localCapturedFrame.value
                    ?: DualPhoneEngine.shared.mirroredFrame.value
                updateLivePreviewBitmap(latest)
            }
            ZroStreamCoordinator.requestPreviewRefresh()
        } else {
            stopPreviewStaleWatchdog()
        }
        if (tab != PanelTab.CHAT) {
            setOverlayInputFocusEnabled(false)
        }
        if (isExpanded && tab == PanelTab.CHAT) {
            renderNativeLiveChat(
                messages = ZroStreamCoordinator.liveChatMessages.value,
                statusText = ZroStreamCoordinator.liveChatStatusText.value,
                fontSize = ZroStreamCoordinator.overlayChatFontSize.value
            )
            discoverLiveVideoIdForOverlay(force = false)
            if (ZroStreamCoordinator.isSessionActive() && ZroStreamCoordinator.liveChatMessages.value.isEmpty()) {
                ZroStreamCoordinator.requestRefreshLiveChat()
            }
        }
    }

    private fun updateDynamicContentHeights() {
        val previewCard = previewTabContainer?.getChildAt(0)
        if (previewCard != null) {
            previewCard.layoutParams = (previewCard.layoutParams as LinearLayout.LayoutParams).apply {
                height = dp(if (panelTallMode) 176 else 144)
            }
            previewCard.requestLayout()
        }
        val chatHost = chatFeedHostView
        if (chatHost != null) {
            chatHost.layoutParams = (chatHost.layoutParams as LinearLayout.LayoutParams).apply {
                height = dp(if (panelTallMode) 296 else 212)
            }
            chatHost.requestLayout()
        }
    }

    private fun shouldUseFloatingGlTexture(): Boolean {
        if (!isExpanded || isEdgeHidden || activeTab != PanelTab.PREVIEW) return false
        val tel = ZroStreamCoordinator.telemetry.value
        val hasGlPipeline = ZroStreamCoordinator.isSessionActive() || ZroStreamCoordinator.isCaptureActive()
        return hasGlPipeline && tel.activeVideoSource != LiveVideoSource.REMOTE_SECOND_PHONE
    }

    private fun syncPreviewSurfaceVisibility() {
        val useGl = shouldUseFloatingGlTexture()
        val tv = previewTextureView
        val iv = previewImageView
        if (useGl) {
            if (tv != null) {
                tv.visibility = View.VISIBLE
                val w = tv.width
                val h = tv.height
                val surface = floatingPreviewSurfaceHolder[0]
                if (w > 0 && h > 0) {
                    if (surface != null && surface.isValid) {
                        ZroStreamCoordinator.setFloatingPreviewSurface(surface, w, h)
                        ZroStreamCoordinator.requestPreviewRefresh()
                    } else if (tv.isAvailable && tv.surfaceTexture != null) {
                        val st = tv.surfaceTexture!!
                        runCatching { st.setDefaultBufferSize(w, h) }
                        val created = runCatching { Surface(st) }.getOrNull()?.takeIf { it.isValid }
                        floatingPreviewSurfaceHolder[0] = created
                        ZroStreamCoordinator.setFloatingPreviewSurface(created, w, h)
                        ZroStreamCoordinator.requestPreviewRefresh()
                    }
                }
            }
            iv?.setImageDrawable(null)
            iv?.visibility = View.GONE
            previewHintText?.visibility = View.GONE
        } else {
            val prev = floatingPreviewSurfaceHolder[0]
            ZroStreamCoordinator.clearFloatingPreviewSurfaceIfMatches(prev, releaseAfterClear = false)
            tv?.visibility = View.GONE
            iv?.visibility = View.VISIBLE
            val hasBmp = (iv?.drawable != null)
            previewHintText?.visibility = if (hasBmp) View.GONE else View.VISIBLE
        }
        antiMirrorBadge?.visibility = if (isExpanded && activeTab == PanelTab.PREVIEW && (ZroStreamCoordinator.isSessionActive() || ZroStreamCoordinator.isCaptureActive())) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun updateLivePreviewBitmap(bmp: Bitmap?) {
        val iv = previewImageView ?: return
        val settledAfterCollapse = (SystemClock.elapsedRealtime() - ZroStreamCoordinator.floatingPanelCollapsedAtMs) >= 350L
        if (bmp != null && !bmp.isRecycled && !isExpanded && settledAfterCollapse) {
            lastCleanPreviewBitmap = bmp
        }
        if (shouldUseFloatingGlTexture()) {
            previewHintText?.visibility = View.GONE
            return
        }
        val displayBmp = if (isExpanded) {
            lastCleanPreviewBitmap?.takeIf { !it.isRecycled } ?: bmp
        } else {
            bmp
        }
        if (displayBmp != null && !displayBmp.isRecycled) {
            iv.setImageBitmap(displayBmp)
            iv.invalidate()
            previewHintText?.visibility = View.GONE
        } else {
            iv.setImageDrawable(null)
            iv.invalidate()
            previewHintText?.visibility = View.VISIBLE
        }
    }

    private fun startPreviewStaleWatchdog() {
        if (previewWatchdogJob?.isActive == true) return
        lastPreviewFrameArrivalMs = SystemClock.elapsedRealtime()
        previewWatchdogJob = scope.launch {
            while (isActive && isExpanded && activeTab == PanelTab.PREVIEW) {
                delay(900L)
                if (!isExpanded || activeTab != PanelTab.PREVIEW) break
                val captureRunning = ZroStreamCoordinator.isSessionActive() || ZroStreamCoordinator.isCaptureActive()
                if (captureRunning) {
                    val elapsedSinceFrame = SystemClock.elapsedRealtime() - lastPreviewFrameArrivalMs
                    if (elapsedSinceFrame >= 900L) {
                        ZroStreamCoordinator.requestPreviewRefresh()
                    }
                }
            }
        }
    }

    private fun stopPreviewStaleWatchdog() {
        previewWatchdogJob?.cancel()
        previewWatchdogJob = null
    }

    private fun setOverlayInputFocusEnabled(focusable: Boolean) {
        val wm = windowManager ?: return
        val root = rootContainer ?: return
        val lp = layoutParams ?: return
        val desiredFlags = computeOverlayWindowFlags(focusable = focusable)
        if (lp.flags != desiredFlags) {
            lp.flags = desiredFlags
            runCatching { wm.updateViewLayout(root, lp) }
        }
        if (!focusable) {
            chatInputField?.let { et ->
                et.clearFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(et.windowToken, 0)
            }
        }
    }

    private fun showKeyboardForInput(editText: EditText) {
        editText.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun submitFloatingChatInput() {
        val et = chatInputField ?: return
        val text = et.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            ZroStreamCoordinator.requestSendLiveChatMessage(text)
            et.setText("")
        }
        setOverlayInputFocusEnabled(false)
    }

    private fun renderNativeLiveChat(
        messages: List<YouTubeChatMessage>,
        statusText: String,
        fontSize: OverlayChatFontSize
    ) {
        chatStatusText?.text = statusText
        chatFontButtons.forEach { (sz, btn) ->
            val selected = sz == fontSize
            btn.setTextColor(Color.parseColor(if (selected) "#FFFFFFFF" else "#FFE2E8F0"))
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (selected) "#FF2563EB" else "#FF14171D"))
                cornerRadius = dp(7).toFloat()
                setStroke(dp(1), Color.parseColor(if (selected) "#FF60A5FA" else "#33FFFFFF"))
            }
        }

        val col = chatMessagesColumn ?: return
        val emptyTv = chatEmptyStateText
        val sp = fontSize.spValue.toFloat()

        if (messages.isEmpty()) {
            col.removeAllViews()
            emptyTv?.visibility = View.VISIBLE
            emptyTv?.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            emptyTv?.text = statusText.ifBlank { "Waiting for chat messages..." }
            return
        }

        emptyTv?.visibility = View.GONE
        col.removeAllViews()
        val recent = messages.takeLast(60)
        for (msg in recent) {
            val rowTv = TextView(this).apply {
                val authorColor = when {
                    msg.isOwner -> "#FBBF24"
                    msg.isModerator -> "#34D399"
                    else -> "#60A5FA"
                }
                val builder = SpannableStringBuilder().apply {
                    val authorPrefix = if (msg.isOwner) "★ ${msg.authorName}: " else "${msg.authorName}: "
                    append(authorPrefix)
                    setSpan(
                        ForegroundColorSpan(Color.parseColor(authorColor)),
                        0,
                        authorPrefix.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    val msgStart = length
                    append(msg.messageText)
                    setSpan(
                        ForegroundColorSpan(Color.WHITE),
                        msgStart,
                        length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                text = builder
                setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
                setLineSpacing(dp(3).toFloat(), 1.12f)
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#FF14171D"))
                    cornerRadius = dp(7).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            col.addView(rowTv)
        }
        chatScrollView?.post {
            chatScrollView?.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun discoverLiveVideoIdForOverlay(force: Boolean) {
        val knownId = YouTubeLiveChatAutoResolver.extractVideoIdFromUrl(
            ZroStreamCoordinator.detectedLiveVideoId.value.ifBlank {
                ZroStreamCoordinator.currentStreamSettings.youtubeVideoId
            }
        )
        if (knownId != null) {
            lastLoadedChatVideoId = knownId
            return
        }
        if (ownChatResolveJob?.isActive == true && !force) return
        ownChatResolveJob?.cancel()
        ownChatResolveJob = scope.launch {
            val cookies = runCatching {
                CookieManager.getInstance().getCookie("https://www.youtube.com")
            }.getOrNull()
            val ownVideoId = YouTubeLiveChatAutoResolver.resolveOwnChannelLiveVideoId(
                channelHandleOrUrl = resolveConfiguredChannelHandleOrUrl(),
                cookieHeader = cookies
            )
            if (ownVideoId != null) {
                lastLoadedChatVideoId = ownVideoId
                ZroStreamCoordinator.updateDetectedLiveVideoId(ownVideoId)
            }
        }
    }

    private fun cornerParams(position: OverlayCorner): Triple<Int, Int, Int> {
        return when (position) {
            OverlayCorner.TOP_LEFT -> Triple(Gravity.TOP or Gravity.START, dp(12), dp(96))
            OverlayCorner.TOP_RIGHT -> Triple(Gravity.TOP or Gravity.END, dp(12), dp(96))
            OverlayCorner.BOTTOM_LEFT -> Triple(Gravity.BOTTOM or Gravity.START, dp(12), dp(128))
            OverlayCorner.BOTTOM_RIGHT -> Triple(Gravity.BOTTOM or Gravity.END, dp(12), dp(128))
        }
    }

    /**
     * Minimizes the floating icon into a tiny semi-transparent Zro Live icon pinned to the screen edge
     * so it stays out of the way of game controls and can be tapped anytime to reopen.
     */
    private fun minimizeToEdgeDock() {
        val lp = layoutParams ?: return
        val root = rootContainer ?: return
        val wm = windowManager ?: return
        if (!isEdgeHidden) {
            lastNonHiddenX = lp.x
            lastNonHiddenY = lp.y
        }
        isExpanded = false
        isEdgeHidden = true
        ZroStreamCoordinator.setFloatingPreviewActive(false)
        syncPreviewSurfaceVisibility()
        drawerPanel?.visibility = View.GONE
        activeBadgeHolder?.visibility = View.GONE
        edgeDockContainer?.visibility = View.VISIBLE
        root.alpha = 0.72f

        lp.x = 0
        runCatching { wm.updateViewLayout(root, lp) }
        ZroStreamCoordinator.setOverlayEdgeHidden(true)
        refreshControlsText()
    }

    /**
     * Restores the floating icon from its edge-docked hidden state back to full clarity
     * and optionally opens the floating control panel immediately.
     */
    private fun restoreFromEdgeDock(openControls: Boolean, resetToDefaultCorner: Boolean = false) {
        val lp = layoutParams ?: return
        val root = rootContainer ?: return
        val wm = windowManager ?: return
        val cfg = ZroStreamCoordinator.currentOverlaySettings

        isEdgeHidden = false
        isExpanded = openControls
        edgeDockContainer?.visibility = View.GONE
        activeBadgeHolder?.visibility = View.VISIBLE
        root.alpha = resolveOverlayContainerAlpha(
            isExpanded = openControls,
            isEdgeHidden = false,
            userSavedOpacity = cfg.opacity
        )
        if (openControls) {
            panelAlphaStepIdx = 0
            drawerPanel?.alpha = 1.0f
            drawerOpacityBtn?.text = "100%"
        }

        if (resetToDefaultCorner) {
            val (grav, initX, initY) = cornerParams(cfg.position)
            lp.gravity = grav
            lp.x = initX
            lp.y = initY
            lastNonHiddenX = initX
            lastNonHiddenY = initY
        } else {
            lp.x = lastNonHiddenX.coerceAtLeast(dp(10))
            lp.y = lastNonHiddenY
        }
        drawerPanel?.visibility = if (openControls) View.VISIBLE else View.GONE
        ZroStreamCoordinator.setFloatingPreviewActive(openControls && activeTab == PanelTab.PREVIEW)
        syncPreviewSurfaceVisibility()
        runCatching { wm.updateViewLayout(root, lp) }
        ZroStreamCoordinator.setOverlayEdgeHidden(false)
        refreshControlsText()
    }

    private fun createSceneTile(
        slot: SceneSlot,
        label: String,
        marginStartDp: Int = 0,
        marginEndDp: Int = 0
    ): TextView {
        val tv = createCompactTile(label, "#14171D") {
            val dual = DualPhoneEngine.shared.telemetry.value
            if (dual.role == DualPhoneRole.PHONE1_GAMEPLAY && dual.linkState == DualLinkState.CONNECTED) {
                // Dispatch lightweight runtime scene switch to Phone 2 Studio without syncing Phone 2 assets/settings
                DualPhoneEngine.shared.sendRemoteCommand(
                    DualRemoteCommand(DualPhoneProtocol.CMD_SWITCH_SCENE, stringArg = slot.name)
                )
            } else {
                // Update active studio workspace immediately AND notify ForegroundService GL compositor
                val nextWs = StudioWorkspaceReducer.switchScene(ZroStreamCoordinator.activeStudioWorkspace.value, slot)
                ZroStreamCoordinator.updateStudioWorkspace(nextWs)
                ZroStreamCoordinator.requestSwitchScene(this, slot)
            }
            refreshControlsText()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(marginStartDp)
                marginEnd = dp(marginEndDp)
            }
        }
        sceneButtons[slot] = tv
        return tv
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachHeaderDragHandler(
        headerView: View,
        lp: WindowManager.LayoutParams,
        wm: WindowManager,
        root: View
    ) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0

        headerView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    val isEnd = (lp.gravity and Gravity.END) == Gravity.END
                    val isBottom = (lp.gravity and Gravity.BOTTOM) == Gravity.BOTTOM
                    lp.x = if (isEnd) startX - dx else startX + dx
                    lp.y = if (isBottom) startY - dy else startY + dy
                    lastNonHiddenX = lp.x
                    lastNonHiddenY = lp.y
                    runCatching { wm.updateViewLayout(root, lp) }
                    true
                }
                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragAndTapHandler(
        targetView: View,
        lp: WindowManager.LayoutParams,
        wm: WindowManager,
        root: View,
        isEdgeDock: Boolean,
        enableCancelTarget: Boolean
    ) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false

        targetView.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (!dragged && (abs(dx) > dp(6) || abs(dy) > dp(6))) {
                        dragged = true
                        if (enableCancelTarget) {
                            showCancelDropTarget()
                        }
                    }
                    if (dragged) {
                        val isEnd = (lp.gravity and Gravity.END) == Gravity.END
                        val isBottom = (lp.gravity and Gravity.BOTTOM) == Gravity.BOTTOM
                        if (isEdgeDock) {
                            lp.x = if (isEnd) startX - dx else startX + dx
                            lp.y = if (isBottom) startY - dy else startY + dy
                        } else {
                            lp.x = if (isEnd) startX - dx else startX + dx
                            lp.y = if (isBottom) startY - dy else startY + dy
                            lastNonHiddenX = lp.x
                            lastNonHiddenY = lp.y
                        }
                        runCatching { wm.updateViewLayout(root, lp) }
                        if (enableCancelTarget) {
                            updateCancelDropHover(event.rawX, event.rawY, v)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val droppedOnCancel = dragged && enableCancelTarget && isHoveringCancelTarget
                    hideCancelDropTarget()
                    if (droppedOnCancel) {
                        dismissOverlayByUserCancel(v)
                    } else if (!dragged) {
                        v.performClick()
                        if (isEdgeDock) {
                            restoreFromEdgeDock(openControls = true)
                        } else {
                            toggleDrawer(!isExpanded)
                        }
                    } else if (isEdgeDock) {
                        // Snap edge dock cleanly back to screen edge if not cancelled
                        lp.x = 0
                        runCatching { wm.updateViewLayout(root, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    hideCancelDropTarget()
                    true
                }
                else -> false
            }
        }
    }

    private fun toggleDrawer(expand: Boolean) {
        if (isEdgeHidden) {
            restoreFromEdgeDock(openControls = expand)
            return
        }
        isExpanded = expand
        // Set expanded state BEFORE changing panel visibility so the GL anti-mirror snapshot
        // freezes strictly before Full Screen MediaProjection can see the expanded panel.
        ZroStreamCoordinator.setFloatingPanelExpanded(expand)
        val cfg = ZroStreamCoordinator.currentOverlaySettings
        rootContainer?.alpha = resolveOverlayContainerAlpha(
            isExpanded = expand,
            isEdgeHidden = isEdgeHidden,
            userSavedOpacity = cfg.opacity
        )
        if (expand) {
            panelAlphaStepIdx = 0
            drawerPanel?.alpha = 1.0f
            drawerOpacityBtn?.text = "100%"
        }
        drawerPanel?.visibility = if (expand) View.VISIBLE else View.GONE
        val previewActive = expand && activeTab == PanelTab.PREVIEW
        ZroStreamCoordinator.setFloatingPreviewActive(previewActive)
        syncPreviewSurfaceVisibility()
        if (expand) {
            if (activeTab == PanelTab.PREVIEW) {
                startPreviewStaleWatchdog()
                if (!shouldUseFloatingGlTexture()) {
                    updateLivePreviewBitmap(
                        ZroStreamCoordinator.localCapturedFrame.value
                            ?: DualPhoneEngine.shared.mirroredFrame.value
                    )
                }
            } else if (activeTab == PanelTab.CHAT) {
                renderNativeLiveChat(
                    messages = ZroStreamCoordinator.liveChatMessages.value,
                    statusText = ZroStreamCoordinator.liveChatStatusText.value,
                    fontSize = ZroStreamCoordinator.overlayChatFontSize.value
                )
                discoverLiveVideoIdForOverlay(force = false)
                if (ZroStreamCoordinator.isSessionActive() && ZroStreamCoordinator.liveChatMessages.value.isEmpty()) {
                    ZroStreamCoordinator.requestRefreshLiveChat()
                }
            }
        } else {
            stopPreviewStaleWatchdog()
            setOverlayInputFocusEnabled(false)
        }
        refreshControlsText()
    }

    private fun applyAppearancePreferences() {
        val cfg = ZroStreamCoordinator.currentOverlaySettings
        val root = rootContainer ?: return
        root.alpha = resolveOverlayContainerAlpha(
            isExpanded = isExpanded,
            isEdgeHidden = isEdgeHidden,
            userSavedOpacity = cfg.opacity
        )

        // Apply custom dimensions & shape (Circle / Square / Rectangle + Small / Medium / Large / Custom Size)
        val (widthDp, heightDp) = cfg.effectiveDimensionsDp()
        val widthPx = dp(widthDp)
        val heightPx = dp(heightDp)
        val cornerPx = when (cfg.shape) {
            OverlayIconShape.CIRCLE -> (minOf(widthPx, heightPx) / 2f)
            OverlayIconShape.SQUARE -> dp(12).toFloat()
            OverlayIconShape.RECTANGLE -> dp(10).toFloat()
        }

        logoFrame?.let { frame ->
            val flp = frame.layoutParams as? LinearLayout.LayoutParams
                ?: LinearLayout.LayoutParams(widthPx, heightPx)
            flp.width = widthPx
            flp.height = heightPx
            frame.layoutParams = flp
            frame.background = GradientDrawable().apply {
                setColor(Color.parseColor("#EC0B0D10"))
                cornerRadius = cornerPx
                setStroke(dp(2), Color.parseColor("#CC3B82F6"))
            }
            frame.clipToOutline = true
            frame.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    if (cfg.shape == OverlayIconShape.CIRCLE) {
                        outline.setOval(0, 0, view.width, view.height)
                    } else {
                        outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
                    }
                }
            }
            frame.invalidateOutline()
        }

        // Load default Zro Live logo or user-selected custom channel logo safely
        val desiredUri = cfg.customLogoUri?.trim()?.takeIf { it.isNotBlank() }
        if (desiredUri != cachedLogoUri) {
            cachedLogoUri = desiredUri
            runCatching { cachedCustomLogoBitmap?.recycle() }
            cachedCustomLogoBitmap = desiredUri?.let { decodeCustomLogoSafely(it) }
        }
        val bmp = cachedCustomLogoBitmap?.takeIf { !it.isRecycled }
        if (bmp != null) {
            logoImageView?.setImageBitmap(bmp)
            edgeDockLogoImage?.setImageBitmap(bmp)
        } else {
            logoImageView?.setImageResource(R.drawable.img_zro_logo_fg)
            edgeDockLogoImage?.setImageResource(R.drawable.img_zro_logo_fg)
        }

        val lp = layoutParams
        val wm = windowManager
        if (lp != null && wm != null) {
            var needsUpdate = false
            val isCurrentlyFocusable = (lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
            val desiredFlags = computeOverlayWindowFlags(focusable = isCurrentlyFocusable)
            if (lp.flags != desiredFlags) {
                lp.flags = desiredFlags
                needsUpdate = true
            }
            if (!isEdgeHidden) {
                val (grav, _, _) = cornerParams(cfg.position)
                if (lp.gravity != grav) {
                    val (_, initX, initY) = cornerParams(cfg.position)
                    lp.gravity = grav
                    lp.x = initX
                    lp.y = initY
                    lastNonHiddenX = initX
                    lastNonHiddenY = initY
                    needsUpdate = true
                }
            }
            if (needsUpdate) {
                runCatching { wm.updateViewLayout(root, lp) }
            }
        }
    }

    private fun decodeCustomLogoSafely(uriOrPath: String): Bitmap? {
        return runCatching {
            val uri = Uri.parse(uriOrPath)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (uri.scheme == "file" || uri.scheme.isNullOrBlank()) {
                val path = uri.path ?: uriOrPath
                val f = File(path)
                if (!f.exists()) return null
                BitmapFactory.decodeFile(f.absolutePath, bounds)
                val maxDim = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
                var sample = 1
                while (maxDim / sample > 256) sample *= 2
                BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            } else {
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                val maxDim = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
                var sample = 1
                while (maxDim / sample > 256) sample *= 2
                contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                }
            }
        }.getOrNull()
    }

    private fun refreshControlsText() {
        syncPreviewSurfaceVisibility()
        val tel = ZroStreamCoordinator.telemetry.value
        val audio = ZroStreamCoordinator.currentAudioSettings
        val workspace = ZroStreamCoordinator.activeStudioWorkspace.value
        val isLive = tel.state == StreamLifecycleState.LIVE
        val isPaused = tel.state == StreamLifecycleState.PAUSED
        val isActive = tel.state.isActive
        val timerState = StreamStateManager.state.value
        val timerStr = if (timerState.isStreaming || isActive) {
            timerState.formattedDuration
        } else {
            ZroStreamCoordinator.formatDuration(tel.durationSec)
        }
        val tempLabel = tel.deviceTempCelsius?.let { "${String.format(Locale.US, "%.1f", it)}°C" }
            ?: ZroStreamCoordinator.deviceTemperatureLabel.value

        val dotColor = when {
            tel.privacyShieldActive -> Color.parseColor("#10B981")
            isLive -> Color.parseColor("#EF4444")
            isPaused || tel.state == StreamLifecycleState.RECONNECTING -> Color.parseColor("#F59E0B")
            else -> Color.parseColor("#3B82F6")
        }
        (badgeDotView?.background as? GradientDrawable)?.setColor(dotColor)
        (edgeDockDotView?.background as? GradientDrawable)?.setColor(dotColor)

        val showTimer = isLive || isPaused
        val showTemp = tempLabel.isNotBlank() && tempLabel != "Unmeasured" && isActive
        liveMiniStrip?.visibility = if (shouldShowMiniStatusPill(isExpanded, showTimer, showTemp)) {
            View.VISIBLE
        } else {
            View.GONE
        }
        badgeTimerText?.text = if (showTimer) timerStr else ""
        badgeTempText?.text = if (showTemp) tempLabel else ""
        badgeTempText?.setTextColor(
            if ((tel.deviceTempCelsius ?: 0f) >= ZroStreamCoordinator.currentPerfSettings.thermalThresholdCelsius) {
                Color.parseColor("#FCA5A5")
            } else {
                Color.parseColor("#93C5FD")
            }
        )

        drawerStatusText?.text = when {
            tel.privacyShieldActive && isLive -> "PRIVACY • $timerStr"
            isLive -> "LIVE • $timerStr"
            tel.state == StreamLifecycleState.SENDING_VIDEO -> "SENDING VIDEO…"
            tel.state == StreamLifecycleState.CONNECTED -> "CONNECTED…"
            tel.state == StreamLifecycleState.CONNECTING -> "CONNECTING…"
            isPaused -> "PAUSED • $timerStr"
            tel.state == StreamLifecycleState.RECONNECTING -> "RECONNECTING…"
            tel.state == StreamLifecycleState.ERROR -> "ERROR • Check Setup"
            tel.capturePreviewActive -> "PREVIEW • Ready"
            else -> "${tel.state.displayLabel} • ${tel.resolutionLabel} ${tel.targetFps}fps"
        }

        drawerLiveStatsText?.text = buildLiveStatsBadgeText(ZroStreamCoordinator.liveStreamStats.value)

        val dual = DualPhoneEngine.shared.telemetry.value
        val isPairedPhone1 = dual.role == DualPhoneRole.PHONE1_GAMEPLAY && dual.linkState == DualLinkState.CONNECTED
        val effectiveActiveSlot = if (isPairedPhone1) {
            dual.remoteActiveSceneSlot ?: workspace.activeSceneSlot
        } else {
            workspace.activeSceneSlot
        }
        val effectiveSceneLabel = if (isPairedPhone1 && dual.remoteActiveSceneSlot != null) {
            workspace.scenes[dual.remoteActiveSceneSlot]?.name ?: dual.remoteActiveSceneSlot.name
        } else {
            workspace.activeScene.name
        }

        val actualMbps = String.format(Locale.US, "%.1f", tel.actualBitrateKbps / 1000f)
        val targetMbps = String.format(Locale.US, "%.1f", (tel.selectedBitrateKbps.takeIf { it > 0 } ?: tel.targetBitrateKbps) / 1000f)
        drawerMetaText?.text = if (isActive) {
            "Temp: $tempLabel • $actualMbps/$targetMbps Mbps • $effectiveSceneLabel"
        } else {
            "Temp: $tempLabel • $effectiveSceneLabel"
        }

        drawerStreamBtn?.text = if (isActive) "Stop Live ($timerStr)" else "Start Live"
        (drawerStreamBtn?.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (isActive) "#DC2626" else "#2563EB")
        )

        drawerPauseBtn?.visibility = if (isActive) View.VISIBLE else View.GONE
        drawerPauseBtn?.text = if (isPaused) "Resume Stream" else "Pause Stream"
        (drawerPauseBtn?.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (isPaused) "#059669" else "#B45309")
        )

        drawerBitrateRow?.visibility = if (isActive) View.VISIBLE else View.GONE
        drawerBitrateLabel?.text = "Target $targetMbps M"

        sceneButtons.forEach { (slot, btn) ->
            val selected = effectiveActiveSlot == slot
            (btn.background as? GradientDrawable)?.setColor(
                Color.parseColor(if (selected) "#2563EB" else "#14171D")
            )
        }

        drawerMicBtn?.text = if (audio.micEnabled) "Mic ON" else "Mic MUTED"
        (drawerMicBtn?.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (audio.micEnabled) "#14171D" else "#7F1D1D")
        )
        drawerMusicBtn?.text = formatMusicButtonLabel(audio.musicEnabled)
        (drawerMusicBtn?.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (audio.musicEnabled) "#065F46" else "#14171D")
        )
        drawerTeamBtn?.text = formatTeamButtonLabel(audio.teamVoiceToLive)
        (drawerTeamBtn?.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (audio.teamVoiceToLive) "#14171D" else "#7F1D1D")
        )
    }

    private fun createTabChip(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onClick() }
        }
    }

    private fun styleTabChip(tv: TextView?, selected: Boolean) {
        if (tv == null) return
        tv.setTextColor(Color.parseColor(if (selected) "#FFFFFFFF" else "#FF94A3B8"))
        tv.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (selected) "#FF2563EB" else "#00000000"))
            cornerRadius = dp(8).toFloat()
        }
    }

    private fun createMicroPill(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#FFE2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(4), dp(7), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(4) }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF14171D"))
                cornerRadius = dp(7).toFloat()
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createCompactTile(label: String, bgHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(8), dp(6), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#26FFFFFF"))
            }
            setOnClickListener { onClick() }
        }
    }

    private fun openAppDestination(target: ZroStreamCoordinator.DeepLinkTarget) {
        ZroStreamCoordinator.emitNavEvent(target)
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(StreamNotificationManager.EXTRA_NAV_TARGET, target.name)
        }
        runCatching { startActivity(intent) }
    }

    private fun removeOverlay() {
        realStatsPollJob?.cancel()
        realStatsPollJob = null
        previewWatchdogJob?.cancel()
        previewWatchdogJob = null
        ownChatResolveJob?.cancel()
        ownChatResolveJob = null
        setOverlayInputFocusEnabled(false)
        hideCancelDropTarget()
        ZroStreamCoordinator.setFloatingPreviewActive(false)
        val prevFloatingSurface = floatingPreviewSurfaceHolder[0]
        floatingPreviewSurfaceHolder[0] = null
        ZroStreamCoordinator.clearFloatingPreviewSurfaceIfMatches(prevFloatingSurface, releaseAfterClear = true)
        previewTextureView?.surfaceTextureListener = null
        previewTextureView = null
        chatFeedHostView = null
        chatScrollView = null
        chatMessagesColumn = null
        chatStatusText = null
        chatEmptyStateText = null
        chatFontButtons = emptyMap()
        chatInputField = null
        lastLoadedChatVideoId = null

        rootContainer?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        rootContainer = null
        layoutParams = null
        isEdgeHidden = false
        runCatching { cachedCustomLogoBitmap?.recycle() }
        cachedCustomLogoBitmap = null
        cachedLogoUri = null
        ZroStreamCoordinator.setOverlayVisible(false)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    override fun onDestroy() {
        super.onDestroy()
        removeOverlay()
        scope.cancel()
    }
}
