package com.xiaobei206.hongguotvlite

import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.xiaobei206.hongguotvlite.model.PlayerState
import com.xiaobei206.hongguotvlite.model.Watch
import com.xiaobei206.hongguotvlite.playback.PlaybackDiagnostics
import com.xiaobei206.hongguotvlite.playback.PlaybackService
import com.xiaobei206.hongguotvlite.playback.VideoAspectMode
import com.xiaobei206.hongguotvlite.playback.calculateVideoViewportSize
import com.xiaobei206.hongguotvlite.playback.resolveAutoVideoAspectRatio
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Android 5+ receiver-only UI: no content catalogue, ranking, search, or detail browser. */
class LiteActivity : Activity() {
    private lateinit var app: TvApplication
    private lateinit var playerView: PlayerView
    private lateinit var rootView: FrameLayout
    private lateinit var panel: LinearLayout
    private var homeStatusDot: View? = null
    private var homeStatusText: TextView? = null
    private var homeIpText: TextView? = null
    private var homeCodeText: TextView? = null
    private var homeServiceText: TextView? = null
    private var homeNoticeText: TextView? = null
    private var hudStatusText: TextView? = null
    private var hudTimeText: TextView? = null
    private var hudProgressFill: View? = null
    private var hudSwitchText: TextView? = null
    private var panelMode = PanelMode.HOME
    private var statusOverride = ""
    private var handoffGeneration = 0L
    private var lastWasPlaying = false
    private var preventScreenSaverOnPause = true
    private var videoAspectMode = VideoAspectMode.AUTO
    private var usingTextureSurface = false
    private var lastAppliedRatioSignature = ""
    private var lastHudEpisodeKey = ""
    private var debugLogView: TextView? = null
    private var activeUpdateProgress: ProgressDialog? = null
    private val updateCheckRunning = AtomicBoolean(false)
    private val updateDownloadRunning = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())
    private var backArmedUntilMs = 0L
    private var lastBackHandledAtMs = 0L
    private val consumedDownKeys = HashSet<Int>()

    private enum class PanelMode { HOME, PLAYBACK, DEBUG }

    private val ticker = object : Runnable {
        override fun run() {
            renderPlaybackState()
            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        applyImmersiveFullscreen()

        app = application as TvApplication
        val displayPreferences = getSharedPreferences("lite_display_settings", MODE_PRIVATE)
        preventScreenSaverOnPause = displayPreferences.getBoolean("prevent_screen_saver_on_pause", true)
        videoAspectMode = VideoAspectMode.fromId(displayPreferences.getString("video_aspect_mode", "auto"))
        DebugCenter.startNewSession()
        DebugCenter.record(DebugCategory.APP_DATA, "HongguoTV Lite started; version=${BuildConfig.VERSION_NAME}")

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        rootView = root
        playerView = inflatePlayerView(useTexture = false, parent = root)
        root.addView(
            playerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        root.addOnLayoutChangeListener { view, _, _, _, _, oldLeft, oldTop, oldRight, oldBottom ->
            if (view.width != oldRight - oldLeft || view.height != oldBottom - oldTop) {
                applyVideoAspectMode()
            }
        }
        app.video.onVideoGeometryChanged = {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                ensureSurfaceSupportsRotation()
                applyVideoAspectMode()
            }
        }

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        root.addView(
            panel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(root)
        root.post { applyVideoAspectMode() }
        showHomePanel()
        focusFirstControl()
        renderPlaybackState()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveFullscreen() {
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        app.handoffServer?.let { server ->
            server.start()
            server.updateListener(if (server.enabled) ::handleHandoffRequest else null)
            server.setForeground(true)
        }
        app.model?.let { model ->
            runCatching { model.player.returnToApp() }
            if (model.player.isPresented && model.player.playing) ensurePlaybackServiceStarted()
        }
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        maybeCheckUpdatesAutomatically()
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        val model = app.model
        val keepPlaybackAlive = model?.player?.let { player ->
            player.isPresented && player.playing &&
                (player.state == PlayerState.Playing ||
                    player.state == PlayerState.Buffering ||
                    player.state == PlayerState.Resolving)
        } == true

        if (keepPlaybackAlive) {
            // Let MediaSessionService own playback while Android temporarily backgrounds the Activity.
            ensurePlaybackServiceStarted()
        } else {
            handoffGeneration++
            model?.let { runCatching { it.player.leaveApp() } }
        }

        app.handoffServer?.let { server ->
            // The active TCP handoff already has a callback; don't turn it into a false failure
            // just because the Activity was stopped while the receiver was starting playback.
            server.updateListener(null)
            server.setForeground(false, cancelPending = !keepPlaybackAlive)
        }
        model?.let {
            runCatching { it.history.persistNow() }
            runCatching { it.saveSession(it.session()) }
            runCatching { it.flush(timeoutMs = 250L) }
        }
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        runCatching { activeUpdateProgress?.dismiss() }
        activeUpdateProgress = null
        if (::app.isInitialized) app.video.onVideoGeometryChanged = null
        if (::playerView.isInitialized) runCatching { playerView.player = null }
        super.onDestroy()
    }

    /**
     * Handle remote keys before the focused SurfaceView can consume them. Some TV firmware
     * delivers the remote to the video surface instead of the Activity's key listener.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (handleRemoteKey(event)) {
                consumedDownKeys.add(event.keyCode)
                return true
            }
        } else if (event.action == KeyEvent.ACTION_UP) {
            if (consumedDownKeys.remove(event.keyCode)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && handleRemoteKey(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun handleRemoteKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val model = app.model
        val playback = model?.player
        val active = playback?.isPresented == true

        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_B -> {
                if (event.repeatCount > 0) return true
                val now = SystemClock.elapsedRealtime()
                if (now - lastBackHandledAtMs < 180L) return true
                lastBackHandledAtMs = now

                when {
                    active && panelMode == PanelMode.PLAYBACK && panel.visibility == View.VISIBLE -> {
                        // First Back closes the compact playback HUD. A second Back returns to
                        // the receiver home page instead of trapping the viewer in playback.
                        panel.visibility = View.GONE
                        backArmedUntilMs = now + 2_000L
                    }
                    active && panelMode != PanelMode.PLAYBACK && panel.visibility == View.VISIBLE -> {
                        showPlaybackMenu()
                        backArmedUntilMs = 0L
                        focusFirstControl()
                    }
                    active && now <= backArmedUntilMs -> {
                        backArmedUntilMs = 0L
                        stopCurrentPlayback()
                    }
                    active -> {
                        backArmedUntilMs = now + 2_000L
                        Toast.makeText(this, "再按一次返回退出播放", Toast.LENGTH_SHORT).show()
                    }
                    panelMode != PanelMode.HOME -> {
                        backArmedUntilMs = 0L
                        showHomePanel()
                        focusFirstControl()
                    }
                    panel.visibility != View.VISIBLE -> {
                        backArmedUntilMs = 0L
                        showHomePanel()
                        focusFirstControl()
                    }
                    else -> finish()
                }
                return true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                if (event.repeatCount > 0) return true
                if (active) playback?.togglePause() else resumeLatestHistory()
                return true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (active) playback?.video?.play() else resumeLatestHistory()
                return true
            }

            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (active) playback?.video?.pause()
                return true
            }

            KeyEvent.KEYCODE_MEDIA_STOP -> {
                if (active) stopCurrentPlayback()
                return true
            }

            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (active) playback?.skip(-10.0)
                return true
            }

            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (active) playback?.skip(10.0)
                return true
            }

            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
            KeyEvent.KEYCODE_MEDIA_STEP_FORWARD, KeyEvent.KEYCODE_CHANNEL_UP,
            KeyEvent.KEYCODE_PAGE_UP -> {
                if (active) playback?.step(1)
                return true
            }

            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
            KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD, KeyEvent.KEYCODE_CHANNEL_DOWN,
            KeyEvent.KEYCODE_PAGE_DOWN -> {
                if (active) playback?.step(-1)
                return true
            }

            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (panel.visibility != View.VISIBLE) {
                    if (active) showPlaybackMenu() else showHomePanel()
                    focusFirstControl()
                    return true
                }
            }

            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (panel.visibility != View.VISIBLE && active) {
                    playback?.skip(-10.0)
                    return true
                }
                if (panel.visibility != View.VISIBLE) {
                    showHomePanel()
                    focusFirstControl()
                    return true
                }
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (panel.visibility != View.VISIBLE && active) {
                    playback?.skip(10.0)
                    return true
                }
                if (panel.visibility != View.VISIBLE) {
                    showHomePanel()
                    focusFirstControl()
                    return true
                }
            }

            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (panel.visibility != View.VISIBLE) {
                    if (active) showPlaybackMenu() else showHomePanel()
                    focusFirstControl()
                    return true
                }
            }
        }
        return false
    }

    /**
     * A compact TV HUD inspired by hongguoTV-next. Speed and quality are single cycling
     * controls, rather than a grid of every possible value, so the overlay never grows to
     * cover most of the screen on Android 5-era TVs.
     */
    /**
     * Next-style playback HUD: a slim bottom bar with a single horizontally scrollable row.
     * Keep every action on the same focus path so older TV remotes can navigate left/right.
     */
    private fun setPanelPlacement(playback: Boolean) {
        val params = (panel.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        if (playback) {
            params.width = FrameLayout.LayoutParams.MATCH_PARENT
            params.height = FrameLayout.LayoutParams.WRAP_CONTENT
            params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            params.setMargins(0, 0, 0, 0)
            panel.setPadding(dp(36), dp(34), dp(36), dp(22))
            panel.background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(
                    Color.argb(244, 9, 13, 20),
                    Color.argb(214, 9, 13, 20),
                    Color.argb(0, 9, 13, 20),
                ),
            )
            panel.elevation = dp(12).toFloat()
        } else {
            params.width = FrameLayout.LayoutParams.MATCH_PARENT
            params.height = FrameLayout.LayoutParams.MATCH_PARENT
            params.gravity = Gravity.FILL
            params.setMargins(0, 0, 0, 0)
            panel.setPadding(dp(36), dp(26), dp(36), dp(24))
            panel.background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(12, 18, 28), Color.rgb(7, 10, 16)),
            )
            panel.elevation = 0f
        }
        panel.layoutParams = params
    }

    private fun clearPanelViewRefs() {
        homeStatusDot = null
        homeStatusText = null
        homeIpText = null
        homeCodeText = null
        homeServiceText = null
        homeNoticeText = null
        hudStatusText = null
        hudTimeText = null
        hudProgressFill = null
        hudSwitchText = null
        debugLogView = null
    }

    private fun showPlaybackMenu(focusKey: String? = null) {
        val model = app.model ?: return
        val playback = model.player
        if (!playback.isPresented) {
            showHomePanel()
            focusFirstControl()
            return
        }

        panelMode = PanelMode.PLAYBACK
        lastHudEpisodeKey = "${playback.seriesID.orEmpty()}#${playback.number}"
        setPanelPlacement(playback = true)
        panel.visibility = View.VISIBLE
        clearPanelViewRefs()
        panel.removeAllViews()

        val menuContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        panel.addView(menuContent, fullWidthParams())

        val seriesTitle = playback.page?.series?.title?.takeIf { it.isNotBlank() }
            ?: model.history.list.firstOrNull { it.seriesID == playback.seriesID }?.title.orEmpty()
        val header = horizontalRow().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = text(
            seriesTitle.ifBlank { "剧集 ${playback.seriesID.orEmpty()}" },
            20f,
            Color.WHITE,
            bold = true,
        ).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val epBadge = pillBadge(
            "第 ${playback.number} 集",
            textColor = Color.rgb(205, 255, 105),
            fillColor = Color.argb(42, 168, 224, 99),
            textSizeSp = 15f,
        )
        header.addView(
            epBadge,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(10) },
        )

        val stateBadge = pillBadge(
            currentPlaybackStatusLabel(playback.state),
            textColor = Color.rgb(225, 232, 240),
            fillColor = Color.argb(56, 255, 255, 255),
            textSizeSp = 14f,
        )
        hudStatusText = stateBadge
        header.addView(
            stateBadge,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) },
        )

        val switchView = text(
            if (statusOverride.startsWith("正在切换到")) statusOverride else "",
            14f,
            Color.rgb(205, 255, 105),
            bold = true,
        ).apply {
            maxLines = 1
            visibility = if (statusOverride.startsWith("正在切换到")) View.VISIBLE else View.GONE
        }
        hudSwitchText = switchView
        header.addView(
            switchView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(12) },
        )

        val timeView = text("", 16f, Color.rgb(206, 216, 228)).apply {
            typeface = Typeface.MONOSPACE
            maxLines = 1
        }
        hudTimeText = timeView
        header.addView(
            timeView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(14) },
        )

        menuContent.addView(header, fullWidthParams())
        menuContent.addView(spacer(10))

        val (progressTrack, progressFill) = buildProgressBar(permille = 0, heightDp = 5)
        hudProgressFill = progressFill
        menuContent.addView(progressTrack)
        menuContent.addView(spacer(14))
        updateHudLiveInfo()

        val controlsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(6))
        }
        val controlsRow = horizontalRow().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        fun addControl(control: Button) {
            control.textSize = 16f
            control.minWidth = dp(106)
            control.minHeight = dp(50)
            control.setPadding(dp(16), dp(8), dp(16), dp(8))
            controlsRow.addView(
                control,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = dp(10)
                },
            )
        }

        addControl(playbackButton("pause", if (playback.video.wantsToPlay) "暂停" else "继续播放") {
            playback.togglePause()
            showPlaybackMenu("pause")
        })
        addControl(playbackButton("rewind", "后退 10 秒") {
            playback.skip(-10.0)
        })
        addControl(playbackButton("forward", "快进 10 秒") {
            playback.skip(10.0)
        })
        addControl(playbackButton("previous", "上一集") {
            playback.step(-1)
            showPlaybackMenu("previous")
        }.apply {
            isEnabled = playback.hasPrevious
        })
        addControl(playbackButton("next", "下一集") {
            playback.step(1)
            showPlaybackMenu("next")
        }.apply {
            isEnabled = playback.hasNext
        })

        val speedOptions = listOf(1f, 1.25f, 1.5f, 2f, 2.5f, 3f)
        addControl(playbackButton("speed", "倍速 · ${formatSpeed(playback.speed)}") {
            val current = speedOptions.indexOfFirst { kotlin.math.abs(it - playback.speed) < 0.01f }
            playback.chooseSpeed(speedOptions[(current + 1) % speedOptions.size])
            showPlaybackMenu("speed")
        })

        val qualities = playback.qualities.filter { it > 0 }.distinct().sortedDescending()
        val currentQuality = playback.quality.takeIf { it > 0 }?.let { "${it}P" } ?: "解析中"
        addControl(playbackButton("quality", "清晰度 · $currentQuality") {
            when {
                qualities.isEmpty() -> {
                    Toast.makeText(this, "本集清晰度还在加载，请稍后再试", Toast.LENGTH_SHORT).show()
                }
                qualities.size == 1 -> {
                    Toast.makeText(this, "本集只有 ${qualities.first()}P", Toast.LENGTH_SHORT).show()
                }
                else -> {
                    val current = qualities.indexOf(playback.quality).coerceAtLeast(-1)
                    val nextQuality = qualities[(current + 1) % qualities.size]
                    playback.chooseQuality(nextQuality)
                    statusOverride = "正在切换到 ${nextQuality}P"
                    showPlaybackMenu("quality")
                }
            }
        })

        addControl(playbackButton("aspect", videoAspectButtonLabel()) {
            videoAspectMode = videoAspectMode.next()
            getSharedPreferences("lite_display_settings", MODE_PRIVATE).edit()
                .putString("video_aspect_mode", videoAspectMode.id)
                .apply()
            applyVideoAspectMode()
            DebugCenter.record(
                DebugCategory.PLAYBACK,
                "video_aspect_mode_selected id=${videoAspectMode.id} viewport=${playerView.width}x${playerView.height}",
            )
            Toast.makeText(this, "画面比例：${videoAspectMode.buttonLabel.substringAfter(':')}", Toast.LENGTH_SHORT).show()
            showPlaybackMenu("aspect")
        })

        addControl(
            playbackButton(
                "screensaver",
                "暂停防屏保 · ${if (preventScreenSaverOnPause) "开" else "关"}",
            ) {
                preventScreenSaverOnPause = !preventScreenSaverOnPause
                getSharedPreferences("lite_display_settings", MODE_PRIVATE).edit()
                    .putBoolean("prevent_screen_saver_on_pause", preventScreenSaverOnPause)
                    .apply()
                applyScreenAwakePolicy()
                showPlaybackMenu("screensaver")
            },
        )
        addControl(playbackButton("home", "返回首页") {
            stopCurrentPlayback()
        })
        addControl(playbackButton("hide", "收起") {
            panel.visibility = View.GONE
            backArmedUntilMs = 0L
        })

        controlsScroll.addView(
            controlsRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        menuContent.addView(controlsScroll, fullWidthParams())

        if (focusKey == null) {
            focusFirstControl()
        } else {
            panel.post {
                val target = findTaggedView(panel, "playback:$focusKey")
                if (target == null || !target.requestFocus()) focusFirstControl()
            }
        }
    }

    private fun playbackButton(key: String, label: String, click: () -> Unit): Button =
        button(label, click).apply { tag = "playback:$key" }

    private fun findTaggedView(view: View, tagValue: String): View? {
        if (view.tag == tagValue && view.isFocusable && view.isEnabled && view.visibility == View.VISIBLE) {
            return view
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findTaggedView(view.getChildAt(index), tagValue)?.let { return it }
            }
        }
        return null
    }

    private fun videoAspectButtonLabel(): String =
        videoAspectMode.buttonLabel.replaceFirst("比例:", "画面比例 · ")

    private fun inflatePlayerView(useTexture: Boolean, parent: ViewGroup): PlayerView {
        usingTextureSurface = useTexture
        app.video.surfaceKind = if (useTexture) "texture_view" else "surface_view"
        val layoutRes = if (useTexture) R.layout.tv_player_view_texture else R.layout.tv_player_view_surface
        return (layoutInflater.inflate(layoutRes, parent, false) as PlayerView).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShutterBackgroundColor(Color.BLACK)
            setKeepScreenOn(false)
            player = app.video.exo
        }
    }

    /**
     * A SurfaceView cannot apply every 90/270-degree transform. Switch only when the renderer
     * explicitly reports an unapplied rotation; keep SurfaceView for ordinary playback.
     */
    private fun ensureSurfaceSupportsRotation() {
        if (usingTextureSurface || !::rootView.isInitialized || !::playerView.isInitialized) return
        val degrees = ((app.video.outputUnappliedRotationDegrees % 360) + 360) % 360
        if (degrees != 90 && degrees != 270) return
        val index = rootView.indexOfChild(playerView).takeIf { it >= 0 } ?: 0
        val oldParams = playerView.layoutParams ?: FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER,
        )
        val oldKeepScreenOn = playerView.keepScreenOn
        runCatching { playerView.player = null }
        rootView.removeView(playerView)
        playerView = inflatePlayerView(useTexture = true, parent = rootView).apply {
            keepScreenOn = oldKeepScreenOn
        }
        rootView.addView(playerView, index, oldParams)
        DebugCenter.record(
            DebugCategory.PLAYBACK,
            "surface_switched_to_texture_for_rotation rot=${app.video.outputUnappliedRotationDegrees}",
        )
    }

    /**
     * Apply a centered video viewport. AUTO derives the intended display ratio from the source
     * metadata and container format, avoiding corrupted dimensions reported by some TV decoders.
     * A manual ratio remains an explicit user override and the selected mode survives restarts.
     */
    private fun applyVideoAspectMode() {
        if (!::playerView.isInitialized || !::rootView.isInitialized) return
        val containerWidth = rootView.width
        val containerHeight = rootView.height
        if (containerWidth <= 0 || containerHeight <= 0) return

        val modelPlayer = app.model?.player
        val autoRatio = if (modelPlayer?.isPresented == true) {
            resolveAutoVideoAspectRatio(
                sourceWidth = modelPlayer.sourceWidth,
                sourceHeight = modelPlayer.sourceHeight,
                inputWidth = app.video.inputVideoWidth,
                inputHeight = app.video.inputVideoHeight,
                inputPixelWidthHeightRatio = app.video.inputPixelWidthHeightRatio,
                inputRotationDegrees = app.video.inputRotationDegrees,
                outputWidth = app.video.outputVideoWidth,
                outputHeight = app.video.outputVideoHeight,
                outputPixelWidthHeightRatio = app.video.outputPixelWidthHeightRatio,
                outputUnappliedRotationDegrees = app.video.outputUnappliedRotationDegrees,
                surfaceCanRotate = usingTextureSurface,
            )
        } else null
        val targetRatio = videoAspectMode.targetRatio ?: autoRatio
        val viewport = calculateVideoViewportSize(containerWidth, containerHeight, targetRatio)
        if (viewport.width <= 0 || viewport.height <= 0) return

        val desiredResizeMode = if (targetRatio == null) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
        if (playerView.resizeMode != desiredResizeMode) playerView.resizeMode = desiredResizeMode
        val params = (playerView.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(viewport.width, viewport.height, Gravity.CENTER)
        var changed = false
        if (params.width != viewport.width) { params.width = viewport.width; changed = true }
        if (params.height != viewport.height) { params.height = viewport.height; changed = true }
        if (params.gravity != Gravity.CENTER) { params.gravity = Gravity.CENTER; changed = true }
        if (params.leftMargin != 0 || params.topMargin != 0 || params.rightMargin != 0 || params.bottomMargin != 0) {
            params.setMargins(0, 0, 0, 0)
            changed = true
        }
        if (changed) playerView.layoutParams = params
        val signature = "${videoAspectMode.id}|${viewport.width}x${viewport.height}|$desiredResizeMode|" +
            "${modelPlayer?.sourceWidth ?: 0}x${modelPlayer?.sourceHeight ?: 0}|" +
            "${app.video.inputVideoWidth}x${app.video.inputVideoHeight}:${app.video.inputPixelWidthHeightRatio}:${app.video.inputRotationDegrees}|" +
            "${app.video.outputVideoWidth}x${app.video.outputVideoHeight}:${app.video.outputPixelWidthHeightRatio}:${app.video.outputUnappliedRotationDegrees}|" +
            app.video.surfaceKind
        if (signature != lastAppliedRatioSignature) {
            lastAppliedRatioSignature = signature
            DebugCenter.record(
                DebugCategory.PLAYBACK,
                "video_viewport_applied mode=${videoAspectMode.id} auto_ratio=$autoRatio target_ratio=$targetRatio " +
                    "viewport=${viewport.width}x${viewport.height} container=${containerWidth}x${containerHeight} " +
                    "resize=$desiredResizeMode surface=${app.video.surfaceKind}",
            )
        }
    }

    private fun formatSpeed(speed: Float): String =
        speed.toString().removeSuffix(".0") + "×"

    /**
     * Keep awake while media is starting/playing. Also allow a persisted user preference to keep
     * the TV awake during a pause, where some box firmware otherwise launches its screen saver.
     * Apply to the Activity window and both the root and video views so focus/overlay changes do
     * not accidentally drop the keep-screen-on flag.
     */
    private fun applyScreenAwakePolicy() {
        if (!::rootView.isInitialized || !::playerView.isInitialized) return
        val playback = app.model?.player
        val active = playback?.isPresented == true
        val state = playback?.state
        val isPlayingOrLoading = playback?.playing == true &&
            (state == PlayerState.Playing || state == PlayerState.Buffering || state == PlayerState.Resolving)
        val keepAwake = active && state !is PlayerState.Failed &&
            (isPlayingOrLoading || preventScreenSaverOnPause)
        rootView.keepScreenOn = keepAwake
        playerView.keepScreenOn = keepAwake
        if (keepAwake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun stopCurrentPlayback() {
        backArmedUntilMs = 0L
        handoffGeneration++
        runCatching { app.model?.player?.leave() }
        statusOverride = ""
        showHomePanel()
        focusFirstControl()
    }

    private fun resumeLatestHistory() {
        val model = app.model ?: return
        val recent = model.history.list.firstOrNull() ?: run {
            showHomePanel()
            focusFirstControl()
            return
        }
        playWatch(recent)
    }

    private fun playWatch(watch: Watch) {
        val latest = app.model ?: return
        val start = if (watch.finished || !watch.position.isFinite()) 0.0
            else (watch.position - 3.0).coerceAtLeast(0.0)
        handoffGeneration++
        ensurePlaybackServiceStarted()
        latest.player.play(watch.seriesID, watch.episode, start)
        statusOverride = ""
        showHomePanel()
        panel.visibility = View.GONE
    }

    private fun ensurePlaybackServiceStarted() {
        try {
            // The Activity is foreground when this is first called, so normal startService is safe
            // on Android 8+; MediaSessionService promotes itself while media is actively playing.
            startService(Intent(this, PlaybackService::class.java))
            DebugCenter.record(DebugCategory.PLAYBACK, "media_session_service_start_requested")
        } catch (error: Exception) {
            DebugCenter.record(
                DebugCategory.PLAYBACK,
                "media_session_service_start_failed type=${error.javaClass.simpleName}",
            )
        }
    }

    private fun focusFirstControl() {
        if (!::panel.isInitialized) return
        panel.post {
            if (panelMode == PanelMode.HOME) {
                val primary = findTaggedView(panel, "home:primary")
                if (primary != null && primary.requestFocus()) return@post
            }
            findFirstFocusable(panel)?.requestFocus()
        }
    }

    private fun findFirstFocusable(view: View): View? {
        if (view.isFocusable && view.isEnabled && view.visibility == View.VISIBLE) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findFirstFocusable(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun handleHandoffRequest(request: TvHandoffRequest, reply: (TvHandoffReply) -> Unit) {
        val startedAt = SystemClock.elapsedRealtime()
        val transferFp = DebugCenter.shortFingerprint(request.transferId)
        runOnUiThread {
            val server = app.handoffServer
            if (isFinishing || isDestroyed) {
                DebugCenter.record(DebugCategory.HANDOFF, "lite_inbound_rejected reason=activity_not_started transfer_fp=$transferFp")
                reply(
                    TvHandoffReply(
                        request.transferId, false, "电视接力页面已关闭",
                        server?.deviceId.orEmpty(), state = "cancelled",
                        displayName = server?.displayName.orEmpty(),
                    ),
                )
                return@runOnUiThread
            }
            val model = app.model
            if (model == null) {
                DebugCenter.record(DebugCategory.HANDOFF, "lite_inbound_rejected reason=model_uninitialized transfer_fp=$transferFp")
                reply(
                    TvHandoffReply(
                        request.transferId, false, "电视播放器尚未初始化：${app.startupError}",
                        server?.deviceId.orEmpty(), state = "failed",
                        displayName = server?.displayName.orEmpty(),
                    ),
                )
                return@runOnUiThread
            }

            val handoffToken = ++handoffGeneration
            statusOverride = "正在加载手机接力任务……"
            showHomePanel()
            DebugCenter.record(
                DebugCategory.HANDOFF,
                "lite_inbound_start handoff_seq=$handoffToken transfer_fp=$transferFp series=${request.seriesId} ep=${request.episode} pos_ms=${request.positionMs}",
            )
            model.cancelBackgroundFeeds()
            app.covers.cancelPendingLoads()
            ensurePlaybackServiceStarted()
            model.player.play(request.seriesId, request.episode, request.positionMs.coerceAtLeast(0L) / 1000.0)

            // Application-scoped playback work survives Activity teardown, so every peer receives a terminal reply.
            model.scope.launch {
                var replied = false
                fun sendOnce(value: TvHandoffReply) {
                    if (replied) return
                    replied = true
                    runCatching { reply(value) }
                }
                val currentServer = app.handoffServer
                try {
                    val observed = withTimeoutOrNull<Triple<PlayerState, Boolean, Boolean>>(34_000L) {
                        // Use ExoPlayer's live state as a fallback for older TV firmware where
                        // the rendered player can start before the model's state settles.
                        // A successful acknowledgement still requires this transfer to own the
                        // active player; receiving the request alone never counts as success.
                        var terminal: Triple<PlayerState, Boolean, Boolean>? = null
                        while (terminal == null) {
                            val currentPlayer = model.player
                            val playerState = currentPlayer.state
                            val sameTask = handoffGeneration == handoffToken &&
                                currentPlayer.seriesID == request.seriesId &&
                                currentPlayer.number == request.episode
                            val presented = currentPlayer.isPresented
                            terminal = when {
                                !sameTask || !presented || playerState == PlayerState.Idle ||
                                    playerState is PlayerState.Failed ->
                                    Triple(playerState, presented, sameTask)
                                playerState == PlayerState.Playing || app.video.exo.isPlaying ->
                                    Triple(PlayerState.Playing, presented, sameTask)
                                else -> null
                            }
                            if (terminal == null) delay(100L)
                        }
                        terminal ?: Triple(PlayerState.Idle, false, false)
                    }
                    val state = observed?.first
                    val sameTarget = handoffGeneration == handoffToken &&
                        model.player.seriesID == request.seriesId &&
                        model.player.number == request.episode
                    val current = sameTarget && model.player.isPresented
                    val resolvedTitle = model.player.page?.series?.title?.takeIf { it.isNotBlank() }
                        ?: request.seriesTitle.ifBlank { model.history.get(request.seriesId)?.title.orEmpty() }
                    val selfName = currentServer?.displayName.orEmpty().ifBlank { "电视" }
                    val titlePart = resolvedTitle.takeIf { it.isNotBlank() }?.let { "《$it》" }.orEmpty()
                    val posPart = if (request.positionMs > 0L) {
                        " (${com.xiaobei206.hongguotvlite.cast.RelayDeviceNames.formatPositionMs(request.positionMs)})"
                    } else ""

                    val result = when {
                        !sameTarget -> TvHandoffReply(
                            request.transferId, false, "电视播放任务已被其他操作替代",
                            currentServer?.deviceId.orEmpty(), state = "cancelled", displayName = selfName,
                        )
                        !current || state == PlayerState.Idle -> TvHandoffReply(
                            request.transferId, false, "电视已取消当前播放任务",
                            currentServer?.deviceId.orEmpty(), state = "cancelled", displayName = selfName,
                        )
                        state == PlayerState.Playing -> TvHandoffReply(
                            transferId = request.transferId,
                            accepted = true,
                            message = "$selfName 已开始播放${titlePart}第 ${request.episode} 集$posPart",
                            deviceId = currentServer?.deviceId.orEmpty(),
                            state = "playing",
                            displayName = selfName,
                            deviceType = "tv",
                            seriesId = request.seriesId,
                            seriesTitle = resolvedTitle,
                            episode = request.episode,
                            positionMs = request.positionMs.coerceAtLeast(0L),
                        )
                        state is PlayerState.Failed -> {
                            model.player.leave()
                            TvHandoffReply(
                                request.transferId, false, state.message,
                                currentServer?.deviceId.orEmpty(), state = "failed", displayName = selfName,
                            )
                        }
                        else -> {
                            model.player.leave()
                            TvHandoffReply(
                                request.transferId, false, "电视加载视频超时",
                                currentServer?.deviceId.orEmpty(), state = "timeout", displayName = selfName,
                            )
                        }
                    }
                    val elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
                    DebugCenter.record(
                        DebugCategory.HANDOFF,
                        "lite_inbound_done handoff_seq=$handoffToken transfer_fp=$transferFp accepted=${result.accepted} " +
                            "elapsed_ms=$elapsedMs player_state=${state?.javaClass?.simpleName ?: "timeout"} " +
                            "exo_playing=${app.video.exo.isPlaying} current_presented=${model.player.isPresented}",
                    )
                    com.xiaobei206.hongguotvlite.cast.TvHandoffResultRecord.save(
                        context = applicationContext,
                        deviceName = request.senderName.ifBlank { request.remoteHost.ifBlank { "手机" } },
                        payload = com.xiaobei206.hongguotvlite.cast.TvHandoffPayload(
                            seriesId = request.seriesId,
                            episode = request.episode,
                            positionMs = request.positionMs,
                            seriesTitle = resolvedTitle,
                        ),
                        success = result.accepted,
                        outcomeUnknown = false,
                        message = result.message,
                        deviceType = request.senderDeviceType.ifBlank { "phone" },
                        host = request.remoteHost,
                        direction = "inbound",
                        seriesTitle = resolvedTitle,
                    )
                    sendOnce(result)
                    val senderPrefix = request.senderName.takeIf { it.isNotBlank() }?.let { "「$it」" }.orEmpty()
                    Toast.makeText(
                        applicationContext,
                        if (result.accepted) "已接收${senderPrefix}接力：${titlePart}第 ${request.episode} 集$posPart"
                        else "接力失败：${result.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        statusOverride = if (result.accepted) "" else "接力失败：${result.message}"
                        if (result.accepted) {
                            panel.visibility = View.GONE
                        } else {
                            showHomePanel()
                        }
                    }
                } catch (cancelled: CancellationException) {
                    sendOnce(
                        TvHandoffReply(
                            request.transferId, false, "电视接力等待已取消",
                            currentServer?.deviceId.orEmpty(), state = "cancelled",
                            displayName = currentServer?.displayName.orEmpty(),
                        ),
                    )
                    throw cancelled
                } catch (error: Exception) {
                    if (handoffGeneration == handoffToken &&
                        model.player.seriesID == request.seriesId &&
                        model.player.number == request.episode
                    ) {
                        model.player.leave()
                    }
                    DebugCenter.record(
                        DebugCategory.HANDOFF,
                        "lite_inbound_error transfer_fp=$transferFp type=${error.javaClass.simpleName}",
                    )
                    sendOnce(
                        TvHandoffReply(
                            request.transferId, false,
                            error.message ?: "电视确认播放结果时发生错误",
                            currentServer?.deviceId.orEmpty(), state = "failed",
                            displayName = currentServer?.displayName.orEmpty(),
                        ),
                    )
                } finally {
                    if (!replied) {
                        sendOnce(
                            TvHandoffReply(
                                request.transferId, false, "电视接力等待已结束",
                                currentServer?.deviceId.orEmpty(), state = "cancelled",
                                displayName = currentServer?.displayName.orEmpty(),
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun showHomePanel() {
        setPanelPlacement(playback = false)
        panelMode = PanelMode.HOME
        panel.visibility = View.VISIBLE
        clearPanelViewRefs()
        panel.removeAllViews()

        val model = app.model
        val history = model?.history?.list.orEmpty()
        val activePlayback = model?.player?.isPresented == true

        // Top bar: brand title on the left, live handoff status pill + LAN IP on the right.
        val topBar = horizontalRow().apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val brandBox = horizontalRow().apply { gravity = Gravity.CENTER_VERTICAL }
        brandBox.addView(
            View(this).apply {
                background = roundedBackground(Color.rgb(168, 224, 99), Color.TRANSPARENT, 0, radiusDp = 4)
            },
            LinearLayout.LayoutParams(dp(8), dp(30)).apply { marginEnd = dp(12) },
        )
        brandBox.addView(text("红果 TV Lite", 30f, Color.WHITE, bold = true))
        topBar.addView(brandBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val statusPill = horizontalRow().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(7), dp(16), dp(7))
            background = roundedBackground(Color.rgb(22, 31, 44), Color.rgb(58, 74, 94), 1, radiusDp = 20)
        }
        val dot = View(this).apply {
            background = roundedBackground(Color.rgb(168, 224, 99), Color.TRANSPARENT, 0, radiusDp = 5)
        }
        homeStatusDot = dot
        statusPill.addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(9) })
        val statusLabel = text("等待手机接力", 16f, Color.rgb(224, 234, 244), bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, 0)
        }
        homeStatusText = statusLabel
        statusPill.addView(statusLabel)
        topBar.addView(statusPill)

        val ipView = text("", 15f, Color.rgb(142, 158, 178)).apply {
            typeface = Typeface.MONOSPACE
            maxLines = 1
            setPadding(0, 0, 0, 0)
        }
        homeIpText = ipView
        topBar.addView(
            ipView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(16) },
        )
        panel.addView(topBar, fullWidthParams())
        panel.addView(spacer(18))

        // Main 2-column 16:9 dashboard body.
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        panel.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // Left column (34%): Pairing code card + secondary actions + quiet footer.
        val leftColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        body.addView(
            leftColumn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.34f).apply {
                marginEnd = dp(26)
            },
        )

        val pairingCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = roundedBackground(Color.rgb(20, 28, 41), Color.rgb(58, 74, 94), 1, radiusDp = 16)
        }
        pairingCard.addView(
            text("手机接力设备码", 15f, Color.rgb(154, 170, 190)).apply {
                gravity = Gravity.CENTER
            },
        )
        val codeView = text("----", 38f, Color.rgb(168, 224, 99), bold = true).apply {
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(4))
        }
        homeCodeText = codeView
        pairingCard.addView(codeView)
        val serviceView = text("", 14f, Color.rgb(142, 158, 178)).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        homeServiceText = serviceView
        pairingCard.addView(serviceView)
        leftColumn.addView(pairingCard, fullWidthParams())

        val noticeView = text("", 15f, Color.rgb(255, 214, 138)).apply {
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedBackground(Color.argb(48, 245, 166, 35), Color.rgb(180, 126, 40), 1, radiusDp = 10)
            visibility = View.GONE
        }
        homeNoticeText = noticeView
        leftColumn.addView(
            noticeView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            },
        )

        leftColumn.addView(spacer(16))

        val sidebarActions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(2), dp(4), dp(4))
        }
        fun addSidebarButton(label: String, isPrimaryFallback: Boolean = false, click: () -> Unit) {
            val btn = button(label, click).apply {
                textSize = 18f
                minHeight = dp(54)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                if (isPrimaryFallback && history.isEmpty()) tag = "home:primary"
            }
            sidebarActions.addView(
                btn,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                },
            )
        }

        if (activePlayback) {
            addSidebarButton("返回当前播放", isPrimaryFallback = true) {
                panel.visibility = View.GONE
            }
            addSidebarButton("停止当前播放") {
                stopCurrentPlayback()
            }
        }
        addSidebarButton("检查更新", isPrimaryFallback = !activePlayback) {
            checkForUpdates(manual = true)
        }
        addSidebarButton("调试中心") {
            showDebugPanel()
        }
        if (!activePlayback) {
            addSidebarButton("隐藏待机面板") {
                panel.visibility = View.GONE
            }
        }

        val sidebarScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(sidebarActions)
        }
        leftColumn.addView(sidebarScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        leftColumn.addView(
            text("v${BuildConfig.VERSION_NAME}  ·  _hongguotv._tcp.", 13f, Color.rgb(104, 118, 136)).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )

        // Right column (66%): Primary continue-watching stage + full scrollable text history.
        val rightColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        body.addView(rightColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.66f))

        val rightHeader = horizontalRow().apply { gravity = Gravity.CENTER_VERTICAL }
        rightHeader.addView(
            text(if (history.isNotEmpty()) "继续观看" else "手机接力投屏指南", 22f, Color.WHITE, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (history.isNotEmpty()) {
            rightHeader.addView(
                text("共 ${history.size.coerceAtMost(30)} 部 · 按确定键直接续播", 15f, Color.rgb(148, 164, 184)),
            )
        }
        rightColumn.addView(rightHeader, fullWidthParams())
        rightColumn.addView(spacer(10))

        if (history.isEmpty()) {
            rightColumn.addView(buildEmptyGuideCard(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        } else {
            val rows = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                setPadding(dp(8), dp(6), dp(8), dp(16))
            }
            val items = history.take(30)
            val heroCard = buildHistoryCard(items.first(), hero = true).apply {
                tag = "home:primary"
            }
            rows.addView(
                heroCard,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(16)
                },
            )
            if (items.size > 1) {
                rows.addView(
                    text("最近看过", 17f, Color.rgb(154, 170, 190), bold = true).apply {
                        setPadding(dp(4), dp(2), 0, dp(8))
                    },
                )
                items.drop(1).forEach { watch ->
                    rows.addView(
                        buildHistoryCard(watch, hero = false),
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(10)
                        },
                    )
                }
            }
            val historyScroll = ScrollView(this).apply {
                isFillViewport = false
                clipChildren = false
                clipToPadding = false
                addView(rows)
            }
            rightColumn.addView(historyScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        refreshHomeDetails()
        focusFirstControl()
    }

    private fun buildEmptyGuideCard(): View {
        val code = app.handoffServer?.shortCode ?: "----"
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(26), dp(28), dp(26))
            background = roundedBackground(Color.rgb(20, 28, 41), Color.rgb(54, 68, 86), 1, radiusDp = 16)
            addView(text("暂无播放记录", 24f, Color.WHITE, bold = true))
            addView(spacer(10))
            addView(text("1. 确认手机和电视连在同一个 Wi-Fi 局域网", 18f, Color.rgb(208, 218, 230)))
            addView(spacer(6))
            addView(text("2. 在手机端打开短剧，点击「投屏 / 接力」", 18f, Color.rgb(208, 218, 230)))
            addView(spacer(6))
            addView(text("3. 选择左侧设备码「$code」对应的电视，即可开始播放", 18f, Color.rgb(168, 224, 99), bold = true))
            addView(spacer(12))
            addView(text("接力成功后的剧集会自动保存在这里，以后打开直接按确定键就能继续看。", 15f, Color.rgb(142, 158, 178)))
        }
    }

    private fun buildHistoryCard(watch: Watch, hero: Boolean): View {
        val title = watch.title.ifBlank { "剧集 ${watch.seriesID}" }.take(48)
        val episodeLabel = if (watch.total > 0) "第 ${watch.episode} / ${watch.total} 集" else "第 ${watch.episode} 集"
        val progressLabel = when {
            watch.finished -> if (hero) "已看完 · 按确定键从头播放" else "已看完"
            watch.duration.isFinite() && watch.duration > 0.0 ->
                "看到 ${formatHistoryPosition(watch.position)} / ${formatHistoryPosition(watch.duration)}"
            watch.position.isFinite() && watch.position > 0.0 ->
                "看到 ${formatHistoryPosition(watch.position)}"
            else -> "准备播放"
        }
        val permille = watchProgressPermille(watch)

        val normalBg = if (hero) {
            roundedBackground(Color.rgb(22, 33, 46), Color.rgb(84, 118, 66), 2, radiusDp = 14)
        } else {
            roundedBackground(Color.rgb(20, 27, 39), Color.rgb(52, 65, 82), 1, radiusDp = 12)
        }
        val focusedBg = roundedBackground(Color.rgb(205, 255, 105), Color.WHITE, 3, radiusDp = if (hero) 14 else 12)
        val pressedBg = roundedBackground(Color.rgb(164, 224, 49), Color.WHITE, 3, radiusDp = if (hero) 14 else 12)
        val cardBg = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressedBg)
            addState(intArrayOf(android.R.attr.state_focused), focusedBg)
            addState(intArrayOf(), normalBg)
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            background = cardBg
            minimumHeight = dp(if (hero) 118 else 76)
            setPadding(dp(if (hero) 20 else 18), dp(if (hero) 16 else 12), dp(20), dp(if (hero) 16 else 12))
        }

        val accentBar = if (hero) {
            View(this).apply {
                background = roundedBackground(Color.rgb(168, 224, 99), Color.TRANSPARENT, 0, radiusDp = 3)
            }.also { bar ->
                card.addView(bar, LinearLayout.LayoutParams(dp(5), dp(76)).apply { marginEnd = dp(16) })
            }
        } else null

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(content, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val titleView = text(title, if (hero) 24f else 20f, Color.WHITE, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, 0)
        }
        val epPill = pillBadge(
            episodeLabel,
            textColor = Color.rgb(205, 255, 105),
            fillColor = Color.argb(42, 168, 224, 99),
            textSizeSp = if (hero) 15f else 14f,
        )
        val progressView = text(progressLabel, if (hero) 16f else 15f, Color.rgb(176, 190, 208)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, 0)
        }
        val ctaBadge = if (hero) {
            pillBadge(
                "▶ 继续",
                textColor = Color.rgb(15, 22, 9),
                fillColor = Color.rgb(168, 224, 99),
                textSizeSp = 15f,
            )
        } else null

        if (hero) {
            val topLine = horizontalRow().apply { gravity = Gravity.CENTER_VERTICAL }
            topLine.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            ctaBadge?.let { badge ->
                topLine.addView(
                    badge,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = dp(12) },
                )
            }
            content.addView(topLine, fullWidthParams())
            content.addView(spacer(10))
            val metaLine = horizontalRow().apply { gravity = Gravity.CENTER_VERTICAL }
            metaLine.addView(epPill)
            metaLine.addView(
                progressView,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) },
            )
            content.addView(metaLine, fullWidthParams())
        } else {
            val rowLine = horizontalRow().apply { gravity = Gravity.CENTER_VERTICAL }
            rowLine.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            rowLine.addView(
                epPill,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(12) },
            )
            rowLine.addView(
                progressView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(10) },
            )
            content.addView(rowLine, fullWidthParams())
        }

        val (track, fill) = buildProgressBar(permille, heightDp = if (hero) 5 else 3)
        content.addView(spacer(if (hero) 12 else 10))
        content.addView(track)

        fun applyCardFocusStyle(focused: Boolean) {
            val darkInk = Color.rgb(15, 22, 9)
            val darkSub = Color.rgb(34, 48, 22)
            titleView.setTextColor(if (focused) darkInk else Color.WHITE)
            progressView.setTextColor(if (focused) darkSub else Color.rgb(176, 190, 208))
            epPill.setTextColor(if (focused) Color.rgb(205, 255, 105) else Color.rgb(205, 255, 105))
            epPill.background = roundedBackground(
                if (focused) darkInk else Color.argb(42, 168, 224, 99),
                Color.TRANSPARENT,
                0,
                radiusDp = 6,
            )
            ctaBadge?.let { badge ->
                badge.setTextColor(if (focused) Color.rgb(205, 255, 105) else darkInk)
                badge.background = roundedBackground(
                    if (focused) darkInk else Color.rgb(168, 224, 99),
                    Color.TRANSPARENT,
                    0,
                    radiusDp = 8,
                )
            }
            accentBar?.background = roundedBackground(
                if (focused) darkInk else Color.rgb(168, 224, 99),
                Color.TRANSPARENT,
                0,
                radiusDp = 3,
            )
            track.background = roundedBackground(
                if (focused) Color.argb(56, 15, 22, 9) else Color.argb(46, 255, 255, 255),
                Color.TRANSPARENT,
                0,
                radiusDp = if (hero) 5 else 3,
            )
            fill.background = roundedBackground(
                if (focused) darkInk else Color.rgb(168, 224, 99),
                Color.TRANSPARENT,
                0,
                radiusDp = if (hero) 5 else 3,
            )
        }

        applyCardFocusStyle(focused = false)
        card.setOnFocusChangeListener { view, focused ->
            applyCardFocusStyle(focused)
            animateFocusable(view, focused, scale = if (hero) 1.018f else 1.015f)
        }
        card.setOnClickListener { playWatch(watch) }
        return card
    }

    private fun watchProgressPermille(watch: Watch): Int {
        if (watch.finished) return 1000
        if (!watch.position.isFinite() || !watch.duration.isFinite() || watch.duration <= 0.0) return 0
        return ((watch.position / watch.duration) * 1000.0).toInt().coerceIn(0, 1000)
    }

    private fun buildProgressBar(permille: Int, heightDp: Int): Pair<LinearLayout, View> {
        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 1000f
            background = roundedBackground(Color.argb(46, 255, 255, 255), Color.TRANSPARENT, 0, radiusDp = heightDp)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp))
        }
        val fill = View(this).apply {
            background = roundedBackground(Color.rgb(168, 224, 99), Color.TRANSPARENT, 0, radiusDp = heightDp)
        }
        val clamped = permille.coerceIn(0, 1000)
        fill.visibility = if (clamped > 0) View.VISIBLE else View.INVISIBLE
        track.addView(
            fill,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, clamped.coerceAtLeast(1).toFloat()),
        )
        return track to fill
    }

    private fun pillBadge(label: String, textColor: Int, fillColor: Int, textSizeSp: Float): TextView =
        TextView(this).apply {
            text = label
            textSize = textSizeSp
            setTextColor(textColor)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(3), dp(10), dp(3))
            background = roundedBackground(fillColor, Color.TRANSPARENT, 0, radiusDp = 6)
        }

    private fun currentPlaybackStatusLabel(state: PlayerState?): String = when {
        state == PlayerState.Playing || app.video.exo.isPlaying -> "播放中"
        state == PlayerState.Buffering -> "缓冲中"
        state == PlayerState.Resolving -> "解析中"
        else -> "已暂停"
    }

    private fun updateHudLiveInfo() {
        val playback = app.model?.player ?: return
        hudStatusText?.text = currentPlaybackStatusLabel(playback.state)
        hudSwitchText?.let { view ->
            val switching = statusOverride.startsWith("正在切换到")
            view.text = if (switching) statusOverride else ""
            view.visibility = if (switching) View.VISIBLE else View.GONE
        }
        val pos = playback.video.position
        val dur = playback.video.duration
        val posText = if (pos.isFinite() && pos >= 0.0) formatHistoryPosition(pos) else "00:00"
        val durText = if (dur.isFinite() && dur > 0.0) formatHistoryPosition(dur) else "--:--"
        hudTimeText?.text = "$posText / $durText"
        val permille = if (pos.isFinite() && dur.isFinite() && dur > 0.0) {
            ((pos / dur) * 1000.0).toInt().coerceIn(0, 1000)
        } else 0
        hudProgressFill?.let { fill ->
            val lp = fill.layoutParams as? LinearLayout.LayoutParams ?: return@let
            val nextVis = if (permille > 0) View.VISIBLE else View.INVISIBLE
            val nextWeight = permille.coerceAtLeast(1).toFloat()
            if (fill.visibility != nextVis) fill.visibility = nextVis
            if (lp.weight != nextWeight) {
                lp.weight = nextWeight
                fill.layoutParams = lp
            }
        }
    }

    private fun formatHistoryPosition(seconds: Double): String {
        val safeSeconds = if (seconds.isFinite()) seconds.coerceAtLeast(0.0).toLong() else 0L
        return com.xiaobei206.hongguotvlite.cast.RelayDeviceNames.formatPositionMs(safeSeconds * 1000L)
    }

    private fun refreshHomeDetails() {
        val server = app.handoffServer
        val model = app.model
        val playerState = model?.player?.state
        val active = model?.player?.isPresented == true
        val localIp = server?.localIpv4Addresses()?.firstOrNull().orEmpty()

        homeCodeText?.text = server?.shortCode?.toCharArray()?.joinToString(" ") ?: "- - - -"
        homeServiceText?.text = server?.advertisedServiceName ?: "接力服务启动中…"
        homeIpText?.text = if (localIp.isNotBlank()) localIp else "等待 Wi-Fi"

        val statusLabel = when {
            statusOverride.isNotBlank() -> statusOverride
            app.startupError.isNotBlank() -> "初始化异常"
            playerState is PlayerState.Failed -> "播放失败"
            active && playerState == PlayerState.Playing -> "正在播放"
            active && playerState == PlayerState.Buffering -> "正在缓冲"
            active && playerState == PlayerState.Resolving -> "正在解析"
            server?.enabled == true -> "接力就绪"
            else -> "等待接力"
        }
        homeStatusText?.text = statusLabel
        val dotColor = when {
            playerState is PlayerState.Failed || app.startupError.isNotBlank() || statusOverride.startsWith("接力失败") ->
                Color.rgb(255, 108, 108)
            statusOverride.isNotBlank() || (active && playerState != PlayerState.Playing) ->
                Color.rgb(255, 204, 88)
            else -> Color.rgb(168, 224, 99)
        }
        homeStatusDot?.background = roundedBackground(dotColor, Color.TRANSPARENT, 0, radiusDp = 5)

        val notice = buildString {
            if (app.startupError.isNotBlank()) append("启动错误：").append(app.startupError)
            if (statusOverride.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append(statusOverride)
            }
        }
        homeNoticeText?.let { view ->
            view.text = notice
            view.visibility = if (notice.isNotBlank()) View.VISIBLE else View.GONE
        }
    }

    private fun showDebugPanel() {
        setPanelPlacement(playback = false)
        panelMode = PanelMode.DEBUG
        panel.visibility = View.VISIBLE
        clearPanelViewRefs()
        panel.removeAllViews()

        val header = horizontalRow().apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(
            text("调试中心", 28f, Color.WHITE, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(text("日志分类默认关闭，开启后才会采集诊断日志", 15f, Color.rgb(148, 164, 184)))
        panel.addView(header, fullWidthParams())
        panel.addView(spacer(14))

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        panel.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val leftContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(2), dp(4), dp(4))
        }
        DebugCategory.values().forEach { category ->
            lateinit var toggle: Button
            fun label(checked: Boolean) = (if (checked) "☑  " else "☐  ") + category.title
            toggle = button(label(DebugCenter.isEnabled(category))) {
                val checked = !DebugCenter.isEnabled(category)
                DebugCenter.setEnabled(category, checked)
                toggle.text = label(checked)
                refreshDebugLog()
            }.apply {
                textSize = 17f
                minHeight = dp(48)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }
            leftContent.addView(
                toggle,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                },
            )
        }
        leftContent.addView(spacer(8))

        val row1 = horizontalRow()
        row1.addView(button("刷新日志") { refreshDebugLog() }.apply { textSize = 16f; minHeight = dp(48) }, weightedParams())
        row1.addView(button("复制报告") { copyDebugReport() }.apply { textSize = 16f; minHeight = dp(48) }, weightedParams(endMarginDp = 0))
        leftContent.addView(row1, fullWidthParams())
        leftContent.addView(spacer(8))

        val row2 = horizontalRow()
        row2.addView(button("清空日志") {
            AlertDialog.Builder(this)
                .setTitle("清空诊断日志")
                .setMessage("这会删除本机 Lite 诊断日志。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空") { _, _ ->
                    DebugCenter.clearAll()
                    refreshDebugLog()
                }.show()
        }.apply { textSize = 16f; minHeight = dp(48) }, weightedParams())
        row2.addView(button(if (app.model?.player?.isPresented == true) "返回播放" else "返回首页") {
            if (app.model?.player?.isPresented == true) showPlaybackMenu() else showHomePanel()
        }.apply { textSize = 16f; minHeight = dp(48) }, weightedParams(endMarginDp = 0))
        leftContent.addView(row2, fullWidthParams())

        val leftScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            addView(leftContent)
        }
        body.addView(
            leftScroll,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.34f).apply {
                marginEnd = dp(20)
            },
        )

        val logView = text("", 13f, Color.rgb(168, 224, 99)).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        debugLogView = logView
        val logContainer = ScrollView(this).apply {
            isFillViewport = true
            background = roundedBackground(Color.rgb(10, 15, 23), Color.rgb(48, 62, 78), 1, radiusDp = 12)
            addView(logView)
        }
        body.addView(logContainer, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.66f))
        refreshDebugLog()
        focusFirstControl()
    }
    private fun debugSnapshot(): String = buildString {
        append("app=HongguoTV-Lite version=").append(BuildConfig.VERSION_NAME).append("\n")
        append("sdk=").append(android.os.Build.VERSION.SDK_INT).append("\n")
        append("manufacturer=").append(android.os.Build.MANUFACTURER).append("\n")
        append("model=").append(android.os.Build.MODEL).append("\n")
        append("server=").append(app.handoffServer?.diagnosticSummary().orEmpty()).append("\n")
        val model = app.model
        append("player_state=").append(model?.player?.state?.javaClass?.simpleName ?: "unavailable")
            .append(" series_fp=").append(DebugCenter.shortFingerprint(model?.player?.seriesID))
            .append(" episode=").append(model?.player?.number ?: 0).append("\n")
        append("video_aspect_mode=").append(videoAspectMode.id)
            .append(" surface=").append(app.video.surfaceKind)
            .append(" viewport=").append(if (::playerView.isInitialized) "${playerView.width}x${playerView.height}" else "0x0")
            .append(" source=").append("${model?.player?.sourceWidth ?: 0}x${model?.player?.sourceHeight ?: 0}")
            .append(" input=").append("${app.video.inputVideoWidth}x${app.video.inputVideoHeight}(par=${app.video.inputPixelWidthHeightRatio},rot=${app.video.inputRotationDegrees})")
            .append(" output=").append("${app.video.outputVideoWidth}x${app.video.outputVideoHeight}(par=${app.video.outputPixelWidthHeightRatio},urot=${app.video.outputUnappliedRotationDegrees})\n")
        append("playback_diag=").append(PlaybackDiagnostics.compactSnapshotSummary()).append("\n")
        if (app.startupError.isNotBlank()) append("startup_error=").append(app.startupError).append("\n")
    }

    private fun refreshDebugLog() {
        val categories = DebugCenter.enabledCategories().ifEmpty { DebugCategory.values().toSet() }
        debugLogView?.text = DebugCenter.buildReport(debugSnapshot(), categories).takeLast(8_000)
    }

    private fun copyDebugReport() {
        val categories = DebugCenter.enabledCategories().ifEmpty { DebugCategory.values().toSet() }
        val report = DebugCenter.buildReport(debugSnapshot(), categories)
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Hongguo TV Lite debug report", report))
        Toast.makeText(this, "调试报告已复制", Toast.LENGTH_SHORT).show()
    }

    private fun maybeCheckUpdatesAutomatically() {
        val prefs = getSharedPreferences("lite_update_preferences", Context.MODE_PRIVATE)
        val last = prefs.getLong("last_auto_check_ms", 0L)
        if (System.currentTimeMillis() - last < 6 * 60 * 60 * 1000L) return
        prefs.edit().putLong("last_auto_check_ms", System.currentTimeMillis()).apply()
        checkForUpdates(manual = false)
    }

    private fun checkForUpdates(manual: Boolean) {
        if (!updateCheckRunning.compareAndSet(false, true)) {
            if (manual) Toast.makeText(this, "正在检查更新", Toast.LENGTH_SHORT).show()
            return
        }
        if (manual) {
            statusOverride = "正在检查 GitHub Release 更新……"
            if (panelMode == PanelMode.HOME && panel.visibility == View.VISIBLE) refreshHomeDetails()
        }
        val appCtx = applicationContext
        Thread({
            try {
                DebugCenter.record(DebugCategory.UPDATE_INSTALL, "update_check_start current=${BuildConfig.VERSION_NAME}")
                val info = AppUpdateManager.checkLatest(appCtx, BuildConfig.VERSION_NAME)
                DebugCenter.record(DebugCategory.UPDATE_INSTALL, "update_check_done remote=${info.version} available=${info.updateAvailable}")
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    statusOverride = ""
                    if (info.updateAvailable) {
                        AlertDialog.Builder(this)
                            .setTitle("发现新版本 v${info.version}")
                            .setMessage(
                                (info.releaseNotes.ifBlank { "有新的 Lite 版本可用。" }.take(1_500)) +
                                    "\n\n下载后将校验 SHA-256，再交由 Android 系统确认安装。",
                            )
                            .setNegativeButton("稍后", null)
                            .setPositiveButton("下载并安装") { _, _ -> downloadAndInstall(info) }
                            .show()
                    } else if (manual) {
                        Toast.makeText(this, "当前已是最新版本", Toast.LENGTH_SHORT).show()
                    }
                    if (panelMode == PanelMode.HOME && panel.visibility == View.VISIBLE) refreshHomeDetails()
                }
            } catch (error: Exception) {
                DebugCenter.record(DebugCategory.UPDATE_INSTALL, "update_check_failed type=${error.javaClass.simpleName}")
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    statusOverride = ""
                    if (manual) {
                        AlertDialog.Builder(this).setTitle("检查更新失败")
                            .setMessage(error.message ?: error.javaClass.simpleName)
                            .setPositiveButton("确定", null).show()
                    }
                    if (panelMode == PanelMode.HOME && panel.visibility == View.VISIBLE) refreshHomeDetails()
                }
            } finally {
                updateCheckRunning.set(false)
            }
        }, "LiteUpdateCheck").apply { isDaemon = true }.start()
    }

    private fun downloadAndInstall(info: AppUpdateInfo) {
        if (!updateDownloadRunning.compareAndSet(false, true)) {
            Toast.makeText(this, "正在下载更新", Toast.LENGTH_SHORT).show()
            return
        }
        val progress = ProgressDialog(this).apply {
            setTitle("红果 TV Lite 更新")
            setMessage("正在下载并校验 APK……")
            setProgressStyle(ProgressDialog.STYLE_SPINNER)
            setCancelable(false)
            show()
        }
        activeUpdateProgress = progress
        val appCtx = applicationContext
        Thread({
            try {
                val apk = AppUpdateManager.downloadAndVerify(appCtx, info) { percent ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && progress.isShowing) {
                            progress.setMessage("正在下载并校验 APK：$percent%")
                        }
                    }
                }
                DebugCenter.recordCritical(DebugCategory.UPDATE_INSTALL, "update_download_verified file=${apk.name} bytes=${apk.length()}")
                val result = AppUpdateManager.startInstaller(appCtx, apk)
                runOnUiThread {
                    if (activeUpdateProgress === progress) activeUpdateProgress = null
                    runCatching { if (progress.isShowing) progress.dismiss() }
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val message = when (result) {
                        UpdateInstallResult.INSTALLER_OPENED -> "已打开系统安装器，请确认安装。"
                        UpdateInstallResult.INSTALL_PERMISSION_SETTINGS_OPENED -> "请允许 Lite 安装此来源的应用，然后返回继续。"
                        UpdateInstallResult.SESSION_SUBMITTED -> "已提交系统安装会话，请按系统提示完成安装。"
                        UpdateInstallResult.FALLBACK_REQUIRED -> "系统安装器未能启动，请打开调试中心查看安装日志。"
                    }
                    AlertDialog.Builder(this).setTitle("更新下载完成").setMessage(message)
                        .setPositiveButton("确定", null).show()
                }
            } catch (error: Exception) {
                DebugCenter.record(DebugCategory.UPDATE_INSTALL, "update_download_failed type=${error.javaClass.simpleName}")
                runOnUiThread {
                    if (activeUpdateProgress === progress) activeUpdateProgress = null
                    runCatching { if (progress.isShowing) progress.dismiss() }
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    AlertDialog.Builder(this).setTitle("下载或校验更新失败")
                        .setMessage(error.message ?: error.javaClass.simpleName)
                        .setPositiveButton("确定", null).show()
                }
            } finally {
                updateDownloadRunning.set(false)
            }
        }, "LiteUpdateDownload").apply { isDaemon = true }.start()
    }

    private fun renderPlaybackState() {
        if (!::panel.isInitialized) return
        val model = app.model
        val playerState = model?.player?.state
        val active = model?.player?.isPresented == true
        val playingOrLoading = active && (
            playerState == PlayerState.Playing || playerState == PlayerState.Buffering ||
                playerState == PlayerState.Resolving
            )
        applyScreenAwakePolicy()
        // Stream metadata can change during a seamless transition without a PlayerState change.
        applyVideoAspectMode()
        if (playingOrLoading) {
            if (panelMode == PanelMode.HOME && playerState == PlayerState.Playing && !lastWasPlaying) {
                panel.visibility = View.GONE
            }
            val currentHudEpisodeKey = "${model?.player?.seriesID.orEmpty()}#${model?.player?.number ?: 0}"
            val episodeChangedInHud = currentHudEpisodeKey != lastHudEpisodeKey
            if (panelMode == PanelMode.PLAYBACK && panel.visibility == View.VISIBLE &&
                ((playerState == PlayerState.Playing && !lastWasPlaying) || episodeChangedInHud)
            ) {
                val focusedTag = panel.findFocus()?.tag as? String
                val focusKey = focusedTag?.takeIf { it.startsWith("playback:") }?.removePrefix("playback:")
                if (statusOverride.startsWith("正在切换到")) statusOverride = ""
                showPlaybackMenu(focusKey)
            } else if (panelMode == PanelMode.PLAYBACK && panel.visibility == View.VISIBLE) {
                updateHudLiveInfo()
            }
            lastWasPlaying = playerState == PlayerState.Playing
        } else {
            if (panelMode == PanelMode.HOME || panelMode == PanelMode.PLAYBACK) {
                if (playerState is PlayerState.Failed &&
                    (panel.visibility != View.VISIBLE || panelMode == PanelMode.PLAYBACK)
                ) {
                    statusOverride = "播放失败：${playerState.message}"
                    showHomePanel()
                } else if (lastWasPlaying &&
                    (panel.visibility != View.VISIBLE || panelMode == PanelMode.PLAYBACK)
                ) {
                    statusOverride = ""
                    showHomePanel()
                }
            }
            lastWasPlaying = false
        }
        if (panelMode == PanelMode.PLAYBACK && panel.visibility == View.VISIBLE) {
            updateHudLiveInfo()
        }
        if (panelMode == PanelMode.HOME && panel.visibility == View.VISIBLE) {
            refreshHomeDetails()
        }
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(3))
        }

    private fun button(label: String, click: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 18f
            isAllCaps = false
            isFocusable = true
            isFocusableInTouchMode = false
            minHeight = dp(54)
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = focusButtonBackground()
            setTextColor(
                ColorStateList(
                    arrayOf(
                        intArrayOf(android.R.attr.state_pressed),
                        intArrayOf(android.R.attr.state_focused),
                        intArrayOf(),
                    ),
                    intArrayOf(Color.rgb(15, 22, 9), Color.rgb(15, 22, 9), Color.WHITE),
                ),
            )
            setOnFocusChangeListener { view, focused -> animateFocusable(view, focused) }
            setOnClickListener { click() }
        }

    /** A clear lime-and-white focus ring, independent of the TV vendor's theme defaults. */
    private fun focusButtonBackground(): StateListDrawable = StateListDrawable().apply {
        addState(
            intArrayOf(android.R.attr.state_pressed),
            roundedBackground(Color.rgb(164, 224, 49), Color.WHITE, 3, radiusDp = 11),
        )
        addState(
            intArrayOf(android.R.attr.state_focused),
            roundedBackground(Color.rgb(205, 255, 105), Color.WHITE, 3, radiusDp = 11),
        )
        addState(
            intArrayOf(),
            roundedBackground(Color.rgb(26, 35, 48), Color.rgb(74, 92, 114), 1, radiusDp = 11),
        )
    }

    private fun roundedBackground(fill: Int, stroke: Int, strokeDp: Int, radiusDp: Int = 10): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeDp > 0) setStroke(dp(strokeDp), stroke)
        }

    private fun animateFocusable(view: View, focused: Boolean, scale: Float = 1.035f) {
        view.animate().cancel()
        view.animate()
            .scaleX(if (focused) scale else 1f)
            .scaleY(if (focused) scale else 1f)
            .setDuration(100L)
            .start()
        view.elevation = if (focused) dp(9).toFloat() else dp(1).toFloat()
    }

    private fun horizontalRow() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    private fun weightedParams(endMarginDp: Int = 8) =
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(endMarginDp) }

    private fun fullWidthParams() =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)

    private fun spacer(heightDp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(heightDp))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
