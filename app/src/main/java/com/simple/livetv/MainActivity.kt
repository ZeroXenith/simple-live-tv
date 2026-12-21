package com.simple.livetv

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "SimpleTV.Main"
        private const val PREF_NAME = "simple_tv_prefs"
        private const val KEY_LAST_CHANNEL = "last_channel_name"
        private const val KEY_ASPECT_FILL = "aspect_fill"
        private const val KEY_INVERT_UP_DOWN = "invert_up_down"
        private const val KEY_LAST_CRASH_MS = "last_crash_ms"

        private const val INITIAL_STALL_TIMEOUT_MS = 5500L
        private const val MID_PLAYBACK_STALL_MS = 14_000L
        private const val REBUFFER_STORM_WINDOW_MS = 45_000L
        private const val REBUFFER_STORM_THRESHOLD = 4
        private const val OSD_HIDE_DELAY_MS = 3800L
        private const val DIGIT_COMMIT_DELAY_MS = 1600L
        private const val PERIODIC_REFRESH_INTERVAL_MS = 12L * 3600L * 1000L // Every 12 hours silently
        private const val EMERGENCY_REFRESH_COOLDOWN_MS = 10L * 60L * 1000L  // At most once per 10 min
    }

    private lateinit var playerView: PlayerView
    private lateinit var tvStatus: TextView
    private lateinit var tvDigitInput: TextView
    private lateinit var layoutOsd: LinearLayout
    private lateinit var tvOsdNumber: TextView
    private lateinit var tvOsdName: TextView
    private lateinit var tvOsdMeta: TextView
    private lateinit var layoutDrawer: LinearLayout
    private lateinit var lvGroups: ListView
    private lateinit var lvChannels: ListView
    private lateinit var tvDrawerTitle: TextView

    private lateinit var repository: PlaylistRepository
    private var player: ExoPlayer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var refreshJob: Job? = null
    private var periodicRefreshJob: Job? = null

    private var channels: List<Channel> = emptyList()
    private var currentChannelIndex = 0
    private var currentOrderedUrls: List<String> = emptyList()
    private var currentUrlIndex = 0
    private var forcedHlsRetry = false
    private var hasRenderedFrame = false
    private var hasFetchedOnlineThisSession = false
    private var currentResolution = ""
    private var lastEmergencyRefreshMs = 0L
    private var behindWindowCount = 0
    private var lastBehindWindowMs = 0L
    private var endedRetryCount = 0
    private val recentRebuffers = ArrayDeque<Long>()

    // Drawer state (clean 4-tab layout: All / CCTV / Satellite / Animation)
    private val groupNames = listOf("全部", "央视", "卫视", "动画")
    private var selectedGroupIdx = 0
    private var displayedChannels: List<Channel> = emptyList()
    private var inCartoonMode = false

    // Direct digit tuning
    private val digitBuffer = StringBuilder()

    // Hidden combo for remotes without Menu button: LEFT, RIGHT, LEFT, RIGHT, CENTER
    private val secretCombo = listOf(
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER
    )
    private val recentKeys = ArrayDeque<Pair<Int, Long>>()

    // Network auto-recovery (crucial for cold boot before Wi-Fi/Ethernet comes up)
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.post {
                Log.i(TAG, "Network available; fetchedOnline=$hasFetchedOnlineThisSession hasFrame=$hasRenderedFrame")
                if (channels.isEmpty() || !hasFetchedOnlineThisSession) {
                    loadChannels(forceOnline = true, isEmergency = false)
                }
                if (channels.isNotEmpty() && !hasRenderedFrame) {
                    playCurrentUrl()
                }
            }
        }
    }

    private val hideOsdRunnable = Runnable { layoutOsd.visibility = View.GONE }
    private val playDebouncedRunnable = Runnable { playCurrentUrl() }

    private val initialStallWatchdog = Runnable {
        if (!hasRenderedFrame && channels.isNotEmpty()) {
            Log.w(TAG, "Initial stream stall timeout on urlIndex=$currentUrlIndex, switching backup...")
            val failedUrl = currentOrderedUrls.getOrNull(currentUrlIndex)
            if (failedUrl != null) repository.recordHostFailure(failedUrl)
            tryNextUrlOrHeal("线路响应超时，自动切换备用线路...")
        }
    }

    private val midPlaybackStallWatchdog = Runnable {
        if (hasRenderedFrame && channels.isNotEmpty() && player?.playbackState == Player.STATE_BUFFERING) {
            Log.w(TAG, "Mid-playback buffering stall (>12s) on urlIndex=$currentUrlIndex, switching backup...")
            val failedUrl = currentOrderedUrls.getOrNull(currentUrlIndex)
            if (failedUrl != null) repository.recordHostFailure(failedUrl)
            hasRenderedFrame = false
            tryNextUrlOrHeal("信号卡顿，自动切换流畅线路...")
        }
    }

    private val retryDelayedRunnable = Runnable {
        if (!hasRenderedFrame && channels.isNotEmpty()) {
            playCurrentUrl()
        }
    }

    private val commitDigitRunnable = Runnable {
        val raw = digitBuffer.toString()
        digitBuffer.clear()
        tvDigitInput.visibility = View.GONE
        val num = raw.toIntOrNull() ?: return@Runnable
        val mainstream = channels.filter { it.group != "动画" }
        val picked = mainstream.getOrNull(num - 1) ?: channels.getOrNull(num - 1) ?: return@Runnable
        val globalIdx = channels.indexOfFirst { it.name == picked.name }
        if (globalIdx >= 0) {
            inCartoonMode = false
            switchToChannel(globalIdx, immediate = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashAutoRestartHandler()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        applyImmersiveFullscreen()

        repository = PlaylistRepository(applicationContext)
        BootJobService.ensureScheduled(applicationContext)
        ensureAudibleBoxVolume()
        bindViews()
        setupDrawer()
        initPlayer()
        registerNetworkMonitor()
        loadChannels(forceOnline = true, isEmergency = false)
        startPeriodicRefreshLoop()
    }

    override fun onResume() {
        super.onResume()
        TvHomeGuardService.isMainForeground = true
        TvHomeGuardService.pausedUntilReboot = false
        applyImmersiveFullscreen()
        if (player == null) {
            initPlayer()
        }
        player?.playWhenReady = true
        val state = player?.playbackState ?: Player.STATE_IDLE
        if (channels.isNotEmpty() && (!hasRenderedFrame || state == Player.STATE_IDLE || state == Player.STATE_ENDED)) {
            playCurrentUrl()
        }
    }

    override fun onPause() {
        super.onPause()
        TvHomeGuardService.isMainForeground = false
        cancelPlaybackWatchdogs()
        player?.playWhenReady = false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (layoutDrawer.visibility == View.VISIBLE) {
            closeDrawer()
        }
        applyImmersiveFullscreen()
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterNetworkMonitor()
        mainHandler.removeCallbacksAndMessages(null)
        periodicRefreshJob?.cancel()
        uiScope.cancel()
        releasePlayer()
    }

    private fun installCrashAutoRestartHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "Uncaught exception, scheduling safe auto-restart", throwable)
            try {
                val prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
                val now = System.currentTimeMillis()
                val lastCrash = prefs.getLong(KEY_LAST_CRASH_MS, 0L)
                // Guard against rapid crash loops: only auto-relaunch if >20s since previous crash
                if (now - lastCrash > 20_000L) {
                    prefs.edit().putLong(KEY_LAST_CRASH_MS, now).commit()
                    val restartIntent = Intent(applicationContext, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    val pi = PendingIntent.getActivity(
                        applicationContext,
                        1001,
                        restartIntent,
                        PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                    am?.set(AlarmManager.RTC, System.currentTimeMillis() + 1800L, pi)
                }
            } catch (_: Throwable) {
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun startPeriodicRefreshLoop() {
        periodicRefreshJob?.cancel()
        periodicRefreshJob = uiScope.launch {
            while (isActive) {
                delay(PERIODIC_REFRESH_INTERVAL_MS)
                Log.i(TAG, "12h periodic silent refresh triggered")
                loadChannels(forceOnline = true, isEmergency = false)
            }
        }
    }

    private fun bindViews() {
        playerView = findViewById(R.id.playerView)
        tvStatus = findViewById(R.id.tvStatus)
        tvDigitInput = findViewById(R.id.tvDigitInput)
        layoutOsd = findViewById(R.id.layoutOsd)
        tvOsdNumber = findViewById(R.id.tvOsdNumber)
        tvOsdName = findViewById(R.id.tvOsdName)
        tvOsdMeta = findViewById(R.id.tvOsdMeta)
        layoutDrawer = findViewById(R.id.layoutDrawer)
        lvGroups = findViewById(R.id.lvGroups)
        lvChannels = findViewById(R.id.lvChannels)
        tvDrawerTitle = findViewById(R.id.tvDrawerTitle)

        applyAspectRatio()
    }

    private fun applyAspectRatio() {
        val fill = getSharedPreferences(PREF_NAME, MODE_PRIVATE).getBoolean(KEY_ASPECT_FILL, true)
        playerView.resizeMode = if (fill) {
            AspectRatioFrameLayout.RESIZE_MODE_FILL
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    private fun releasePlayer() {
        try {
            playerView.player = null
            player?.release()
        } catch (_: Throwable) {
        }
        player = null
    }

    private fun rebuildPlayer() {
        Log.w(TAG, "Rebuilding ExoPlayer to recover hardware codec state")
        releasePlayer()
        initPlayer()
    }

    private fun ensureAudibleBoxVolume() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            // TV boxes output via HDMI into the TV with a 0..15 line-level scale; never override
            // built-in smart TV speaker volume (typically 0..100 scale, e.g. Hisense VIDAA).
            if (maxVol in 10..20 && curVol in 1..6) {
                val target = (maxVol * 13) / 15
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                Log.i(TAG, "Raised near-silent box STREAM_MUSIC volume from $curVol/$maxVol to $target/$maxVol")
            }
        } catch (_: Throwable) {
        }
    }

    private fun initPlayer() {
        // Dynamically adapt buffer ceiling to actual physical RAM:
        // - 1GB TV/box (e.g. Aurora 7SE, Hisense MTK9255): 64MB / 45s (safe within LMK budget)
        // - 2GB+ smart TV: 128MB / 60s (extra runway for high-bitrate 1080P/4K streams)
        val totalRamMb = try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            mi.totalMem / (1024L * 1024L)
        } catch (_: Throwable) {
            1024L
        }
        val highRam = totalRamMb >= 1536L
        val minBufMs = if (highRam) 20_000 else 15_000
        val maxBufMs = if (highRam) 60_000 else 45_000
        val targetBufBytes = if (highRam) 128 * 1024 * 1024 else 64 * 1024 * 1024
        Log.i(TAG, "Player buffer profile: totalRam=${totalRamMb}MB highRam=$highRam ceiling=${targetBufBytes / (1024 * 1024)}MB/${maxBufMs / 1000}s")

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                minBufMs, // minBufferMs (always keep >= 2.5 full chunks ahead)
                maxBufMs, // maxBufferMs (live window ceiling)
                2500,     // bufferForPlaybackMs (2.5s solid runway eliminates initial chunk seam stutter)
                4000      // bufferForPlaybackAfterRebufferMs (clean 4s recovery runway)
            )
            .setTargetBufferBytes(targetBufBytes)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        // Lock maximum sharpness (1080P highest bitrate) on any adaptive HLS stream; never downgrade to blurry SD!
        val trackSelector = DefaultTrackSelector(this).apply {
            parameters = buildUponParameters()
                .setForceHighestSupportedBitrate(true)
                .setMaxVideoSize(1920, 1080)
                .setPreferredAudioLanguage("zh")
                .build()
        }

        // Disable 1.03x live-edge catch-up speedup so ExoPlayer never creeps against unpublished 6s HLS chunks
        val liveSpeedControl = DefaultLivePlaybackSpeedControl.Builder()
            .setFallbackMinPlaybackSpeed(1.0f)
            .setFallbackMaxPlaybackSpeed(1.0f)
            .build()

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(PlaylistRepository.PLAYER_USER_AGENT)
            .setConnectTimeoutMs(4000)
            .setReadTimeoutMs(12000)
            .setAllowCrossProtocolRedirects(true)

        // EXTENSION_RENDERER_MODE_PREFER: Video still uses 100% hardware OMX/C2 decoder (ffmpeg ext has audio only),
        // while Jellyfin FfmpegAudioRenderer decodes AAC/HE-AAC/MP2/AC-3 cleanly without Android 9 FDK-AAC DRC muddiness!
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)

        val mediaSourceFactory = DefaultMediaSourceFactory(this)
            .setDataSourceFactory(httpFactory)

        // CONTENT_TYPE_MUSIC keeps TV audio HAL on crisp full-range stereo instead of muffled cinema bass EQ
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setLivePlaybackSpeedControl(liveSpeedControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttrs, true)
            .build()
        exo.volume = 1.0f

        exo.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                hasRenderedFrame = true
                endedRetryCount = 0
                cancelPlaybackWatchdogs()
                tvStatus.visibility = View.GONE
                val okUrl = currentOrderedUrls.getOrNull(currentUrlIndex)
                if (okUrl != null) {
                    repository.recordHostSuccess(okUrl)
                    Log.i(TAG, "PLAYING OK [${channels.getOrNull(currentChannelIndex)?.name}] line=${currentUrlIndex + 1}/${currentOrderedUrls.size} url=$okUrl")
                }
                updateOsdMeta()
            }

            override fun onTracksChanged(tracks: Tracks) {
                var vInfo = "none"
                var aInfo = "none"
                for (group in tracks.groups) {
                    if (!group.isSelected) continue
                    for (i in 0 until group.length) {
                        if (!group.isTrackSelected(i)) continue
                        val f = group.getTrackFormat(i)
                        if (group.type == C.TRACK_TYPE_VIDEO) {
                            val fpsStr = if (f.frameRate > 0f) " ${f.frameRate.toInt()}fps" else ""
                            val brStr = if (f.bitrate > 0) " ${f.bitrate / 1000}kbps" else ""
                            vInfo = "${f.sampleMimeType} ${f.width}x${f.height}$fpsStr$brStr"
                        } else if (group.type == C.TRACK_TYPE_AUDIO) {
                            aInfo = "${f.sampleMimeType} ${f.sampleRate}Hz ${f.channelCount}ch"
                        }
                    }
                }
                Log.i(TAG, "TRACKS SELECTED video=[$vInfo] audio=[$aInfo]")
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.height > 0) {
                    currentResolution = when {
                        videoSize.height >= 2000 -> "4K"
                        videoSize.height >= 1000 -> "1080P"
                        videoSize.height >= 700 -> "720P"
                        else -> "${videoSize.height}P"
                    }
                    updateOsdMeta()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (!hasRenderedFrame) {
                            showStatus("正在加载 ${channels.getOrNull(currentChannelIndex)?.name ?: ""}...")
                        } else {
                            val now = System.currentTimeMillis()
                            val curUrl = currentOrderedUrls.getOrNull(currentUrlIndex)
                            recentRebuffers.addLast(now)
                            while (recentRebuffers.isNotEmpty() && now - recentRebuffers.first() > REBUFFER_STORM_WINDOW_MS) {
                                recentRebuffers.removeFirst()
                            }
                            Log.w(TAG, "Mid-playback rebuffer #${recentRebuffers.size} in 35s on [${channels.getOrNull(currentChannelIndex)?.name}] url=$curUrl")
                            // Rebuffer-storm detector: if same server stutters >=3 times in 35s ("播两秒卡一下"),
                            // automatically penalize it and switch to the next smooth line!
                            if (recentRebuffers.size >= REBUFFER_STORM_THRESHOLD && currentOrderedUrls.size > 1) {
                                Log.w(TAG, "Rebuffer storm detected! Demoting stuttering host and auto-switching...")
                                recentRebuffers.clear()
                                if (curUrl != null) repository.recordHostFailure(curUrl)
                                hasRenderedFrame = false
                                cancelPlaybackWatchdogs()
                                tryNextUrlOrHeal("当前线路频繁卡顿，自动切换流畅线路...")
                                return
                            }
                            // Arm single-stall watchdog so a frozen stream never hangs forever
                            mainHandler.removeCallbacks(midPlaybackStallWatchdog)
                            mainHandler.postDelayed(midPlaybackStallWatchdog, MID_PLAYBACK_STALL_MS)
                        }
                    }
                    Player.STATE_READY -> {
                        mainHandler.removeCallbacks(midPlaybackStallWatchdog)
                        if (hasRenderedFrame) {
                            tvStatus.visibility = View.GONE
                        }
                    }
                    Player.STATE_ENDED -> {
                        Log.w(TAG, "Live stream ended unexpectedly (endedRetryCount=$endedRetryCount); reconnecting...")
                        hasRenderedFrame = false
                        val curUrl = currentOrderedUrls.getOrNull(currentUrlIndex)
                        if (endedRetryCount < 1 && curUrl != null) {
                            endedRetryCount++
                            startMediaItem(curUrl, forceHls = forcedHlsRetry)
                        } else {
                            endedRetryCount = 0
                            tryNextUrlOrHeal("信号中断，正在切换备用线路...")
                        }
                    }
                    Player.STATE_IDLE -> {}
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val url = currentOrderedUrls.getOrNull(currentUrlIndex) ?: ""
                Log.w(TAG, "Player error (${error.errorCodeName}) on $url: ${error.message}")
                cancelPlaybackWatchdogs()

                // Official Media3 recovery for live HLS window drift: jump back to live edge in 0.3s
                // instead of discarding a healthy server and stepping through backups!
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    val now = System.currentTimeMillis()
                    if (now - lastBehindWindowMs > 25_000L) behindWindowCount = 0
                    lastBehindWindowMs = now
                    behindWindowCount++
                    if (behindWindowCount <= 2) {
                        Log.i(TAG, "Recovering from BEHIND_LIVE_WINDOW via seekToDefaultPosition() (count=$behindWindowCount)")
                        exo.seekToDefaultPosition()
                        exo.prepare()
                        exo.playWhenReady = true
                        mainHandler.postDelayed(initialStallWatchdog, INITIAL_STALL_TIMEOUT_MS)
                        return
                    }
                    // If same stream drifts repeatedly (>2x in 25s), it's genuinely congested -> switch line!
                    behindWindowCount = 0
                }

                hasRenderedFrame = false

                // If hardware decoder wedged on Allwinner OMX, rebuild player cleanly
                val isDecoderError = error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
                if (isDecoderError) {
                    rebuildPlayer()
                }

                // Retry extensionless URLs explicitly as HLS once before skipping
                val isContainerIssue = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                if (isContainerIssue && !forcedHlsRetry && !url.contains(".m3u8", ignoreCase = true)) {
                    forcedHlsRetry = true
                    Log.i(TAG, "Retrying extensionless stream explicitly as HLS: $url")
                    startMediaItem(url, forceHls = true)
                    return
                }

                if (url.isNotEmpty()) repository.recordHostFailure(url)
                tryNextUrlOrHeal("当前线路不可用，自动切换下一线路...")
            }
        })

        player = exo
        playerView.player = exo
    }

    private fun cancelPlaybackWatchdogs() {
        mainHandler.removeCallbacks(initialStallWatchdog)
        mainHandler.removeCallbacks(midPlaybackStallWatchdog)
        mainHandler.removeCallbacks(retryDelayedRunnable)
        mainHandler.removeCallbacks(playDebouncedRunnable)
    }

    private fun loadChannels(forceOnline: Boolean, isEmergency: Boolean) {
        refreshJob?.cancel()
        refreshJob = uiScope.launch {
            // 1. Instant start from local cache (skip if emergency refresh)
            if (!isEmergency) {
                val cached = repository.loadCachedChannels()
                if (cached.isNotEmpty() && channels.isEmpty()) {
                    applyChannels(cached, preserveCurrent = false)
                } else if (channels.isEmpty()) {
                    showStatus("正在获取在线电视直播源...")
                }
            }

            // 2. Refresh latest remote sources.txt + online playlists & run parallel host speed probe
            if (forceOnline) {
                val online = repository.fetchOnlineChannels()
                if (online.isNotEmpty()) {
                    hasFetchedOnlineThisSession = true
                    val wasEmpty = channels.isEmpty()
                    if (wasEmpty || isEmergency) {
                        showStatus("正在自动测速筛选最快直播线路...")
                        repository.probeTopHosts(online, maxConcurrency = 4)
                        applyChannels(online, preserveCurrent = isEmergency && !wasEmpty, forceRestart = isEmergency)
                    } else {
                        // Silent background refresh: never interrupt or steal Wi-Fi bandwidth from playing TV!
                        applyChannels(online, preserveCurrent = true, forceRestart = false)
                        if (repository.shouldRunSpeedProbe(force = false)) {
                            repository.probeTopHosts(online, maxConcurrency = 1)
                            channels.getOrNull(currentChannelIndex)?.let { cur ->
                                val activeUrl = currentOrderedUrls.getOrNull(currentUrlIndex)
                                val resorted = repository.sortUrlsByHealth(cur.urls)
                                currentOrderedUrls = resorted
                                if (activeUrl != null) {
                                    val newIdx = resorted.indexOf(activeUrl)
                                    if (newIdx >= 0) currentUrlIndex = newIdx
                                } else if (currentUrlIndex >= resorted.size) {
                                    currentUrlIndex = 0
                                }
                            }
                        }
                    }
                } else if (channels.isEmpty()) {
                    showStatus("等待网络连接...\n按「菜单键」可进入 Wi-Fi 设置")
                } else if (isEmergency) {
                    // Online refresh failed (maybe Wi-Fi temporarily down); retry locally in 12s
                    showStatus("网络连接异常，12 秒后自动重试...")
                    mainHandler.removeCallbacks(retryDelayedRunnable)
                    mainHandler.postDelayed(retryDelayedRunnable, 12_000L)
                }
            }
        }
    }

    private fun applyChannels(newList: List<Channel>, preserveCurrent: Boolean, forceRestart: Boolean = false) {
        val prevName = if (preserveCurrent) {
            channels.getOrNull(currentChannelIndex)?.name
        } else {
            getSharedPreferences(PREF_NAME, MODE_PRIVATE).getString(KEY_LAST_CHANNEL, null)
        }

        channels = newList
        val targetIdx = if (prevName != null) {
            channels.indexOfFirst { it.name == prevName }.takeIf { it >= 0 } ?: 0
        } else {
            0
        }

        if (!preserveCurrent || !hasRenderedFrame || forceRestart) {
            if (!preserveCurrent) {
                inCartoonMode = (channels.getOrNull(targetIdx)?.group == "动画")
            }
            switchToChannel(targetIdx, immediate = true)
        } else {
            currentChannelIndex = targetIdx
            val activeUrl = currentOrderedUrls.getOrNull(currentUrlIndex)
            val resorted = repository.sortUrlsByHealth(channels[targetIdx].urls)
            currentOrderedUrls = resorted
            currentUrlIndex = if (activeUrl != null) {
                resorted.indexOf(activeUrl).takeIf { it >= 0 } ?: 0
            } else {
                0
            }
        }
    }

    private fun stepChannelInPool(delta: Int) {
        if (channels.isEmpty()) return
        // Use explicit inCartoonMode so even CCTV-14 少儿 stays inside 动画 pool when opened from 动画 tab,
        // and stays inside 央视/全部 pool when Grandpa zaps normally!
        val poolIndices = if (inCartoonMode) {
            channels.indices.filter { channels[it].group == "动画" || channels[it].name == "CCTV-14 少儿" }
        } else {
            channels.indices.filter { channels[it].group != "动画" }
        }
        if (poolIndices.isEmpty()) {
            switchToChannel(currentChannelIndex + delta)
            return
        }
        val pos = poolIndices.indexOf(currentChannelIndex).coerceAtLeast(0)
        val nextGlobalIdx = poolIndices[((pos + delta) % poolIndices.size + poolIndices.size) % poolIndices.size]
        switchToChannel(nextGlobalIdx)
    }

    private fun switchToChannel(index: Int, immediate: Boolean = false) {
        if (channels.isEmpty()) return
        cancelPlaybackWatchdogs()
        val safeIdx = ((index % channels.size) + channels.size) % channels.size
        currentChannelIndex = safeIdx
        val ch = channels[safeIdx]
        currentOrderedUrls = repository.sortUrlsByHealth(ch.urls)
        currentUrlIndex = 0
        currentResolution = ""

        getSharedPreferences(PREF_NAME, MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_CHANNEL, ch.name)
            .apply()

        showOsd()
        if (immediate) {
            playCurrentUrl()
        } else {
            mainHandler.postDelayed(playDebouncedRunnable, 160L)
        }
    }

    private fun switchSourceLine(delta: Int) {
        if (currentOrderedUrls.size <= 1) {
            showOsd()
            return
        }
        cancelPlaybackWatchdogs()
        currentUrlIndex = ((currentUrlIndex + delta) % currentOrderedUrls.size + currentOrderedUrls.size) % currentOrderedUrls.size
        currentResolution = ""
        showOsd()
        playCurrentUrl()
    }

    private fun playCurrentUrl(silentFailover: Boolean = false) {
        val ch = channels.getOrNull(currentChannelIndex) ?: return
        val url = currentOrderedUrls.getOrNull(currentUrlIndex) ?: return

        hasRenderedFrame = false
        forcedHlsRetry = false
        recentRebuffers.clear()
        if (silentFailover) {
            showStatus("正在为您切换更流畅线路（${currentUrlIndex + 1}/${currentOrderedUrls.size}）...")
        } else {
            showStatus("正在连接 ${ch.name}（线路 ${currentUrlIndex + 1}/${currentOrderedUrls.size}）...")
            updateOsdMeta()
        }
        startMediaItem(url, forceHls = false)
    }

    private fun startMediaItem(url: String, forceHls: Boolean) {
        if (player == null) initPlayer()
        val exo = player ?: return
        cancelPlaybackWatchdogs()
        mainHandler.postDelayed(initialStallWatchdog, INITIAL_STALL_TIMEOUT_MS)

        val builder = MediaItem.Builder().setUri(url)
        val lowerUrl = url.lowercase()
        val likelyHls = forceHls ||
            lowerUrl.contains(".m3u8") ||
            lowerUrl.contains("/163189/") ||
            lowerUrl.contains("tl.php") ||
            lowerUrl.contains("go.bkpcp.top") ||
            lowerUrl.contains("168.sryze.cc")
        if (likelyHls) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        exo.stop()
        exo.clearMediaItems()
        exo.setMediaItem(builder.build())
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun tryNextUrlOrHeal(statusMsg: String) {
        if (currentOrderedUrls.isEmpty()) return
        if (currentUrlIndex + 1 < currentOrderedUrls.size) {
            currentUrlIndex++
            // Do not flash bottom channel OSD on automatic failover (only show subtle center status)
            playCurrentUrl(silentFailover = true)
            return
        }

        // All backup lines for this channel failed -> emergency online refresh (with 10-min cooldown)
        val now = System.currentTimeMillis()
        val chName = channels.getOrNull(currentChannelIndex)?.name ?: ""
        if (now - lastEmergencyRefreshMs > EMERGENCY_REFRESH_COOLDOWN_MS) {
            lastEmergencyRefreshMs = now
            Log.w(TAG, "All ${currentOrderedUrls.size} lines failed for $chName; triggering emergency online self-heal!")
            showStatus("$chName 正在自动刷新最新线路...")
            loadChannels(forceOnline = true, isEmergency = true)
        } else {
            showStatus("$chName 暂时波动，8 秒后自动重连...")
            currentUrlIndex = 0
            cancelPlaybackWatchdogs()
            mainHandler.postDelayed(retryDelayedRunnable, 8_000L)
        }
    }

    private fun showStatus(msg: String) {
        tvStatus.text = msg
        tvStatus.visibility = View.VISIBLE
    }

    private fun showOsd() {
        val ch = channels.getOrNull(currentChannelIndex) ?: return
        val displayNum = if (inCartoonMode) {
            val cartoonPool = channels.filter { it.group == "动画" || it.name == "CCTV-14 少儿" }
            (cartoonPool.indexOfFirst { it.name == ch.name } + 1).coerceAtLeast(1)
        } else {
            currentChannelIndex + 1
        }
        tvOsdNumber.text = String.format("%02d", displayNum)
        tvOsdName.text = ch.name
        updateOsdMeta()
        layoutOsd.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideOsdRunnable)
        mainHandler.postDelayed(hideOsdRunnable, OSD_HIDE_DELAY_MS)
    }

    private fun updateOsdMeta() {
        val ch = channels.getOrNull(currentChannelIndex) ?: return
        val resTag = if (currentResolution.isNotEmpty()) " · $currentResolution" else ""
        val grpLabel = if (inCartoonMode) "动画" else ch.group
        tvOsdMeta.text = "$grpLabel · 线路 ${currentUrlIndex + 1}/${currentOrderedUrls.size.coerceAtLeast(1)}$resTag"
    }

    // ==================== CHANNEL DRAWER ====================

    private fun setupDrawer() {
        lvGroups.adapter = object : ArrayAdapter<String>(this, R.layout.item_group, groupNames) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView ?: LayoutInflater.from(context).inflate(R.layout.item_group, parent, false)) as TextView
                tv.text = groupNames[position]
                tv.setTextColor(if (position == selectedGroupIdx) Color.parseColor("#FFFFB300") else Color.WHITE)
                return tv
            }
        }

        lvGroups.setOnItemClickListener { _, _, pos, _ ->
            selectGroup(pos)
            if (displayedChannels.isNotEmpty()) {
                lvChannels.requestFocus()
            }
        }

        lvGroups.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (layoutDrawer.visibility == View.VISIBLE && pos != selectedGroupIdx) {
                    selectGroup(pos)
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        })

        lvChannels.setOnItemClickListener { _, _, pos, _ ->
            val picked = displayedChannels.getOrNull(pos) ?: return@setOnItemClickListener
            val globalIdx = channels.indexOfFirst { it.name == picked.name }
            inCartoonMode = (groupNames.getOrNull(selectedGroupIdx) == "动画")
            closeDrawer()
            if (globalIdx >= 0) {
                switchToChannel(globalIdx, immediate = true)
            }
        }
    }

    private fun openDrawer() {
        if (channels.isEmpty()) {
            showMaintenanceMenu()
            return
        }
        layoutOsd.visibility = View.GONE
        layoutDrawer.visibility = View.VISIBLE
        if (inCartoonMode) {
            selectedGroupIdx = groupNames.indexOf("动画").coerceAtLeast(0)
        } else if (groupNames.getOrNull(selectedGroupIdx) == "动画") {
            selectedGroupIdx = 0
        }
        selectGroup(selectedGroupIdx)

        val currentName = channels.getOrNull(currentChannelIndex)?.name
        val posInGroup = displayedChannels.indexOfFirst { it.name == currentName }.coerceAtLeast(0)
        if (displayedChannels.isNotEmpty()) {
            lvChannels.setSelection(posInGroup)
            lvChannels.post { lvChannels.requestFocus() }
        } else {
            lvGroups.post { lvGroups.requestFocus() }
        }
    }

    private fun closeDrawer() {
        layoutDrawer.visibility = View.GONE
    }

    private fun selectGroup(groupIdx: Int) {
        selectedGroupIdx = groupIdx
        val grp = groupNames[groupIdx]
        displayedChannels = when (grp) {
            // 全部 keeps ONLY mainstream 央视 + 卫视 for grandparents; 动画 stays cleanly isolated
            "全部" -> channels.filter { it.group != "动画" }
            "动画" -> channels.filter { it.group == "动画" || it.name == "CCTV-14 少儿" }
            else -> channels.filter { it.group == grp }
        }
        tvDrawerTitle.text = "$grp（${displayedChannels.size} 台）"
        (lvGroups.adapter as? ArrayAdapter<*>)?.notifyDataSetChanged()

        val currentName = channels.getOrNull(currentChannelIndex)?.name
        lvChannels.adapter = object : ArrayAdapter<Channel>(this, R.layout.item_channel, displayedChannels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_channel, parent, false)
                val ch = displayedChannels[position]
                val displayNum = if (grp == "动画") {
                    position + 1
                } else {
                    channels.indexOfFirst { it.name == ch.name } + 1
                }
                val tvIdx = row.findViewById<TextView>(R.id.tvChannelIndex)
                val tvName = row.findViewById<TextView>(R.id.tvChannelName)
                val tvCount = row.findViewById<TextView>(R.id.tvSourceCount)

                tvIdx.text = String.format("%02d", displayNum.coerceAtLeast(1))
                tvName.text = ch.name
                tvCount.text = "${ch.urls.size}源"
                tvName.setTextColor(if (ch.name == currentName) Color.parseColor("#FFFFB300") else Color.WHITE)
                return row
            }
        }
    }

    // ==================== REMOTE KEY HANDLING ====================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val code = event.keyCode

            // Track hidden maintenance combo (LEFT, RIGHT, LEFT, RIGHT, CENTER)
            if (layoutDrawer.visibility != View.VISIBLE && checkSecretCombo(code)) {
                showMaintenanceMenu()
                return true
            }

            // Menu button opens maintenance menu directly
            if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_SETTINGS) {
                closeDrawer()
                showMaintenanceMenu()
                return true
            }

            // Long press OK opens maintenance menu
            if ((code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) &&
                event.repeatCount == 8 && layoutDrawer.visibility != View.VISIBLE
            ) {
                showMaintenanceMenu()
                return true
            }

            // When Channel Drawer is open
            if (layoutDrawer.visibility == View.VISIBLE) {
                when (code) {
                    KeyEvent.KEYCODE_BACK -> {
                        closeDrawer()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (lvChannels.hasFocus()) {
                            lvGroups.requestFocus()
                            lvGroups.setSelection(selectedGroupIdx)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (lvGroups.hasFocus() && displayedChannels.isNotEmpty()) {
                            lvChannels.requestFocus()
                            return true
                        }
                    }
                }
                return super.dispatchKeyEvent(event)
            }

            // Fullscreen TV remote controls
            val invertUpDown = getSharedPreferences(PREF_NAME, MODE_PRIVATE).getBoolean(KEY_INVERT_UP_DOWN, false)
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    stepChannelInPool(if (invertUpDown) 1 else -1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    stepChannelInPool(if (invertUpDown) -1 else 1)
                    return true
                }
                KeyEvent.KEYCODE_CHANNEL_UP -> {
                    stepChannelInPool(1)
                    return true
                }
                KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    stepChannelInPool(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    switchSourceLine(+1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    switchSourceLine(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (event.repeatCount == 0) {
                        openDrawer()
                    }
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    // Prevent accidental exit by elderly users; show OSD briefly
                    showOsd()
                    return true
                }
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                    handleDigitKey(code - KeyEvent.KEYCODE_0)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleDigitKey(digit: Int) {
        if (digitBuffer.length >= 3) digitBuffer.clear()
        digitBuffer.append(digit)
        tvDigitInput.text = digitBuffer.toString()
        tvDigitInput.visibility = View.VISIBLE
        mainHandler.removeCallbacks(commitDigitRunnable)
        mainHandler.postDelayed(commitDigitRunnable, DIGIT_COMMIT_DELAY_MS)
    }

    private fun checkSecretCombo(keyCode: Int): Boolean {
        val now = System.currentTimeMillis()
        recentKeys.addLast(keyCode to now)
        while (recentKeys.size > secretCombo.size) {
            recentKeys.removeFirst()
        }
        if (recentKeys.size == secretCombo.size && (now - recentKeys.first().second) <= 4500L) {
            val match = recentKeys.map { it.first } == secretCombo
            if (match) {
                recentKeys.clear()
                return true
            }
        }
        return false
    }

    // ==================== MAINTENANCE MENU ====================

    private fun showMaintenanceMenu() {
        val prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
        val fill = prefs.getBoolean(KEY_ASPECT_FILL, true)
        val invert = prefs.getBoolean(KEY_INVERT_UP_DOWN, false)
        val remoteTag = if (repository.lastRemoteConfigLoaded) "已连远程总控" else "本地兜底"

        val items = arrayOf(
            "1. 打开 Wi-Fi / 网络设置",
            "2. 打开安卓原生系统设置",
            "3. 立即刷新在线直播源（${channels.size} 台 · $remoteTag · 每12h自动更）",
            "4. 切换预设直播源仓库",
            "5. 输入自定义 GitHub 直播源链接（.m3u / .txt）",
            "6. 画面比例：${if (fill) "铺满全屏（点击切原始比例）" else "原始比例（点击切铺满全屏）"}",
            "7. 上下键换台方向：${if (invert) "上键=下个台" else "下键=下个台（默认）"}",
            "8. 临时回电视原厂桌面（重启自动恢复纯直播）",
            "9. 打开无障碍守护开关（开机自启/主页键接管）"
        )

        AlertDialog.Builder(this)
            .setTitle("极简电视 · 维护菜单（按返回关闭）")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> openWifiSettings()
                    1 -> openSystemSettings()
                    2 -> {
                        Toast.makeText(this, "正在刷新远程总控与直播源...", Toast.LENGTH_SHORT).show()
                        loadChannels(forceOnline = true, isEmergency = true)
                    }
                    3 -> showPresetPicker()
                    4 -> showCustomUrlDialog()
                    5 -> {
                        prefs.edit().putBoolean(KEY_ASPECT_FILL, !fill).apply()
                        applyAspectRatio()
                        Toast.makeText(this, if (!fill) "已切为：铺满全屏" else "已切为：原始比例", Toast.LENGTH_SHORT).show()
                    }
                    6 -> {
                        prefs.edit().putBoolean(KEY_INVERT_UP_DOWN, !invert).apply()
                        Toast.makeText(this, "已切换上下键换台方向", Toast.LENGTH_SHORT).show()
                    }
                    7 -> openHomeChooser()
                    8 -> openAccessibilitySettings()
                }
            }
            .show()
    }

    private fun showPresetPicker() {
        val currentId = repository.getSelectedPresetId()
        val titles = PlaylistRepository.PRESETS.map {
            if (it.id == currentId) "✓ ${it.title}" else it.title
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("选择在线直播源")
            .setItems(titles) { _, idx ->
                val chosen = PlaylistRepository.PRESETS[idx]
                repository.setSelectedPresetId(chosen.id)
                Toast.makeText(this, "正在加载：${chosen.title}", Toast.LENGTH_SHORT).show()
                channels = emptyList()
                loadChannels(forceOnline = true, isEmergency = false)
            }
            .show()
    }

    private fun showCustomUrlDialog() {
        val input = EditText(this).apply {
            setText(repository.getCustomUrl())
            hint = "https://cdn.jsdelivr.net/gh/用户名/仓库@main/live.m3u"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("自定义 GitHub 直播源 URL")
            .setView(input)
            .setPositiveButton("保存并刷新") { _, _ ->
                val url = input.text.toString().trim()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    repository.setCustomUrl(url)
                    channels = emptyList()
                    loadChannels(forceOnline = true, isEmergency = false)
                } else {
                    Toast.makeText(this, "请输入 http:// 或 https:// 开头的链接", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openWifiSettings() {
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.android.tv.settings", "com.android.tv.settings.connectivity.NetworkActivity")),
            Intent(Settings.ACTION_WIFI_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (i in candidates) {
            try {
                startActivity(i)
                return
            } catch (_: Throwable) {
            }
        }
    }

    private fun openSystemSettings() {
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.android.tv.settings", "com.android.tv.settings.MainSettings")),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (i in candidates) {
            try {
                startActivity(i)
                return
            } catch (_: Throwable) {
            }
        }
    }

    private fun openHomeChooser() {
        TvHomeGuardService.pausedUntilReboot = true
        Toast.makeText(this, "已临时放行原厂桌面（再次打开极简电视或重启后自动恢复纯直播模式）", Toast.LENGTH_LONG).show()
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.jamdeo.tv.vod", "com.ju.main.launcher.LauncherActivity")),
            Intent().setComponent(ComponentName("com.ktcp.launcher", "com.ktcp.launcher.activity.LauncherMainActivity")),
            Intent(Settings.ACTION_HOME_SETTINGS)
        )
        for (i in candidates) {
            try {
                startActivity(i)
                return
            } catch (_: Throwable) {
            }
        }
    }

    private fun openAccessibilitySettings() {
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.android.tv.settings", "com.android.tv.settings.accessibility.AccessibilityActivity")),
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        )
        for (i in candidates) {
            try {
                startActivity(i)
                return
            } catch (_: Throwable) {
            }
        }
    }

    // ==================== SYSTEM HELPERS ====================

    private fun registerNetworkMonitor() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = cm
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, networkCallback)
            networkCallbackRegistered = true
        } catch (e: Throwable) {
            Log.w(TAG, "Network monitor registration failed", e)
        }
    }

    private fun unregisterNetworkMonitor() {
        if (networkCallbackRegistered) {
            try {
                connectivityManager?.unregisterNetworkCallback(networkCallback)
            } catch (_: Throwable) {
            }
            networkCallbackRegistered = false
        }
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveFullscreen() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )
    }
}
