package com.streamindex.app

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

class VideoPlayerActivity : AppCompatActivity() {

    private var exoPlayer: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var rotateButton: ImageButton
    private lateinit var subtitleButton: ImageButton
    private lateinit var videoTitleText: TextView
    private lateinit var gestureIndicator: TextView
    private lateinit var audioManager: AudioManager

    // Swipe gesture state
    private var gestureZone = ZONE_NONE
    private var gestureActive = false
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var gestureLastY = 0f
    private var gestureLevel = 0f
    private var swallowRelease = false
    private val hideIndicatorRunnable = Runnable { gestureIndicator.visibility = View.GONE }

    private var playWhenReady = true
    private var currentItem = 0
    private var playbackPosition = 0L

    private lateinit var resumePrefs: SharedPreferences
    private var playlistFiles: List<File> = emptyList()
    private var resumeChecked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_video_player)

        playerView = findViewById(R.id.playerView)
        rotateButton = findViewById(R.id.rotateButton)
        subtitleButton = findViewById(R.id.subtitleButton)
        videoTitleText = findViewById(R.id.videoTitleText)
        gestureIndicator = findViewById(R.id.gestureIndicator)
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        resumePrefs = getSharedPreferences("resume_positions", MODE_PRIVATE)

        enterImmersiveMode()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (savedInstanceState == null) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }

        rotateButton.setOnClickListener { toggleOrientation() }
        subtitleButton.setOnClickListener { toggleSubtitles() }
        setupSwipeGestures()

        // Sync header controls (Title, Subtitles, Rotation) with PlayerView overlay
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                val vis = if (visibility == View.VISIBLE) View.VISIBLE else View.GONE
                rotateButton.visibility = vis
                subtitleButton.visibility = vis
                videoTitleText.visibility = vis
            }
        )

        if (savedInstanceState == null) {
            currentItem = intent.getIntExtra("EXTRA_START_INDEX", 0)
        }

        savedInstanceState?.let {
            resumeChecked = true
            playbackPosition = it.getLong("playbackPosition", 0L)
            currentItem = it.getInt("currentItem", 0)
            playWhenReady = it.getBoolean("playWhenReady", true)
        }

        subtitleButton.setOnClickListener { toggleSubtitles() }
    }

    private fun formatCleanTitle(fileName: String): String {
        val clean = fileName.removeSuffix(".ts").removeSuffix(".TS")
        val parts = clean.split("_")
        if (parts.size >= 2) {
            val titleParts = parts.dropLast(1).joinToString(" ")
            return titleParts.replace(Regex("(?i)_?S(\\d+)E(\\d+)"), " - S$1 E$2")
        }
        return clean.replace("_", " ")
    }

    private fun toggleSubtitles() {
        val player = exoPlayer ?: return
        val currentParams = player.trackSelectionParameters
        val hasSubtracks = player.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT }

        if (!hasSubtracks) {
            Toast.makeText(this, "No subtitles available for this video", Toast.LENGTH_SHORT).show()
            return
        }

        val isCurrentlyDisabled = currentParams.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val newDisabledState = !isCurrentlyDisabled

        player.trackSelectionParameters = currentParams.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, newDisabledState)
            .build()

        Toast.makeText(
            this,
            if (newDisabledState) "Subtitles Disabled" else "Subtitles Enabled",
            Toast.LENGTH_SHORT
        ).show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupSwipeGestures() {
        val slop = ViewConfiguration.get(this).scaledTouchSlop

        val doubleTapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val player = exoPlayer ?: return false
                val width = playerView.width
                return when {
                    e.x < width * 0.4f -> {
                        player.seekBack()
                        showIndicator("-10 s")
                        swallowRelease = true
                        true
                    }
                    e.x > width * 0.6f -> {
                        player.seekForward()
                        showIndicator("+10 s")
                        swallowRelease = true
                        true
                    }
                    else -> false
                }
            }
        })

        playerView.setOnTouchListener { v, event ->
            doubleTapDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gestureActive = false
                    gestureStartX = event.x
                    gestureStartY = event.y
                    gestureLastY = event.y
                    gestureZone = when {
                        event.x < v.width * 0.3f -> ZONE_LEFT
                        event.x > v.width * 0.7f -> ZONE_RIGHT
                        else -> ZONE_NONE
                    }
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (gestureZone == ZONE_NONE) {
                        false
                    } else {
                        if (!gestureActive) {
                            val movedX = abs(event.x - gestureStartX)
                            val movedY = abs(event.y - gestureStartY)
                            if (movedY > slop && movedY > movedX) {
                                gestureActive = true
                                beginGesture()
                                gestureLastY = event.y
                            }
                        }
                        if (gestureActive) {
                            val deltaUp = gestureLastY - event.y
                            gestureLastY = event.y
                            applyGesture(deltaUp, v.height)
                            true
                        } else {
                            false
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val consume = gestureActive || swallowRelease
                    gestureActive = false
                    swallowRelease = false
                    gestureZone = ZONE_NONE
                    consume
                }
                else -> false
            }
        }
    }

    private fun beginGesture() {
        gestureLevel = if (gestureZone == ZONE_LEFT) {
            val windowBrightness = window.attributes.screenBrightness
            if (windowBrightness >= 0f) windowBrightness else systemBrightness()
        } else {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
        }
    }

    private fun systemBrightness(): Float = try {
        Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
    } catch (e: Exception) {
        0.5f
    }

    private fun applyGesture(deltaUp: Float, viewHeight: Int) {
        val fraction = deltaUp / (viewHeight * 0.7f)

        if (gestureZone == ZONE_LEFT) {
            gestureLevel = (gestureLevel + fraction).coerceIn(0.02f, 1f)
            window.attributes = window.attributes.apply { screenBrightness = gestureLevel }
            showIndicator("Brightness ${(gestureLevel * 100).roundToInt()}%")
        } else {
            val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            gestureLevel = (gestureLevel + fraction * maxVolume).coerceIn(0f, maxVolume.toFloat())
            try {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, gestureLevel.roundToInt(), 0)
            } catch (e: SecurityException) {
                Log.w("VideoPlayer", "Volume change not allowed: ${e.message}")
            }
            showIndicator("Volume ${(gestureLevel / maxVolume * 100).roundToInt()}%")
        }
    }

    private fun showIndicator(text: String) {
        gestureIndicator.text = text
        gestureIndicator.visibility = View.VISIBLE
        gestureIndicator.removeCallbacks(hideIndicatorRunnable)
        gestureIndicator.postDelayed(hideIndicatorRunnable, 800)
    }

    private fun toggleOrientation() {
        val isLandscape =
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (isLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
    }

    private fun resumeKey(file: File) = "${file.name}_${file.length()}_${file.lastModified()}"

    private fun savedPosition(file: File): Long = resumePrefs.getLong(resumeKey(file), 0L)

    private fun clearProgress(file: File) {
        resumePrefs.edit().remove(resumeKey(file)).apply()
    }

    private fun persistProgress(file: File, positionMs: Long, durationMs: Long) {
        val finished = durationMs != C.TIME_UNSET && durationMs > 0 &&
            positionMs >= durationMs - FINISHED_MARGIN_MS
        val forget = positionMs < MIN_RESUME_MS || finished
        if (forget) {
            clearProgress(file)
        } else {
            resumePrefs.edit().putLong(resumeKey(file), positionMs).apply()
        }
    }

    private fun reportToApp(file: File, positionMs: Long, durationMs: Long, finished: Boolean) {
        var duration = if (durationMs != C.TIME_UNSET && durationMs > 0) durationMs else 0L
        if (duration == 0L) {
            duration = TsIndexBuilder.cachedIndex(file, cacheDir)?.let { it.durationUs / 1000L } ?: 0L
        }
        val done = finished || (duration > 0 && positionMs >= duration - FINISHED_MARGIN_MS)
        PlaybackReport.add(file.name, if (done && duration > 0) duration else positionMs, duration, done)
    }

    private fun snapToSeekPoint(file: File, positionMs: Long): Long {
        val index = TsIndexBuilder.cachedIndex(file, cacheDir) ?: return positionMs
        return TsIndexBuilder.snapToSeekPoint(index, positionMs)
    }

    private fun formatTime(ms: Long): String {
        val total = ms / 1000
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val seconds = total % 60
        return if (hours > 0) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    private fun playlistPaths(): List<String> {
        val list = intent.getStringArrayListExtra("EXTRA_FILE_PATHS")
        if (!list.isNullOrEmpty()) return list
        val single = intent.getStringExtra("EXTRA_FILE_PATH")
        return if (single.isNullOrEmpty()) emptyList() else listOf(single)
    }

    @OptIn(UnstableApi::class)
    private fun initializeExoPlayer() {
        val files = playlistPaths().map { File(it) }.filter { it.exists() && it.isFile }
        if (files.isEmpty()) {
            Toast.makeText(this, "Offline file not found.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val startIndex = currentItem.coerceIn(0, files.size - 1)
        playlistFiles = files

        val activeFile = files[startIndex]
        videoTitleText.text = formatCleanTitle(activeFile.name)

        if (!resumeChecked) {
            resumeChecked = true
            val saved = savedPosition(activeFile)
            if (saved > 0L) {
                playbackPosition = saved
                Toast.makeText(this, "Resuming at ${formatTime(saved)}", Toast.LENGTH_SHORT).show()
            }
        }
        if (playbackPosition > 0L) {
            playbackPosition = snapToSeekPoint(activeFile, playbackPosition)
        }

        val extractorsFactory = TsIndexExtractorsFactory(cacheDir)

        exoPlayer = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this, extractorsFactory))
            .setSeekBackIncrementMs(SKIP_MS)
            .setSeekForwardIncrementMs(SKIP_MS)
            .build().also { player ->

            // Force ExoPlayer track selector to prefer and activate text tracks
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setPreferredTextLanguage("en")
                .setSelectUndeterminedTextLanguage(true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .build()

            player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
            // Previous always goes to the previous episode (the stock button first restarts
            // the current one when more than 3 s have played).
            playerView.player = object : ForwardingPlayer(player) {
                override fun seekToPrevious() {
                    if (hasPreviousMediaItem()) seekToPreviousMediaItem() else super.seekToPrevious()
                }
            }

            // Ensure PlayerView renders subtitle cues over the video
            playerView.subtitleView?.setUserDefaultStyle()
            playerView.subtitleView?.setUserDefaultTextSize()

            val hasPlaylist = files.size > 1
            playerView.setShowNextButton(hasPlaylist)
            playerView.setShowPreviousButton(hasPlaylist)

            // Comprehensive search for local .vtt subtitle files
            val mediaItems = files.map { file ->
                val builder = MediaItem.Builder().setUri(Uri.fromFile(file))

                val vttFile = sequenceOf(
                    File("${file.absolutePath}.vtt"),
                    File(file.absolutePath.replace(Regex("(?i)\\.(ts|mp4)$"), ".vtt")),
                    File(file.parentFile?.parent, file.name + ".vtt"),
                    File(file.parentFile?.parent, file.name.replace(Regex("(?i)\\.(ts|mp4)$"), ".vtt")),
                    File(file.parentFile, file.name + ".vtt")
                ).firstOrNull { it.exists() && it.isFile }

                if (vttFile != null) {
                    Log.d("VideoPlayer", "Loaded offline subtitle: ${vttFile.absolutePath}")
                    Toast.makeText(this, "Subtitle found: ${vttFile.name}", Toast.LENGTH_SHORT).show()

                    try {
                        val firstLine = vttFile.useLines { it.firstOrNull() }
                        Log.d("VideoPlayer", "VTT First Line: $firstLine")
                    } catch (e: Exception) { }

                    val subtitleConfig = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(vttFile))
                        .setMimeType(MimeTypes.TEXT_VTT)
                        .setLanguage("en")
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_FORCED)
                        .setRoleFlags(C.ROLE_FLAG_SUBTITLE)
                        .setId("vtt_sub_en")
                        .build()
                    builder.setSubtitleConfigurations(listOf(subtitleConfig))
                } else {
                    Toast.makeText(this, "No .vtt subtitle file found on disk", Toast.LENGTH_SHORT).show()
                }

                builder.build()
            }

            player.setMediaItems(
                mediaItems,
                startIndex,
                playbackPosition
            )

            player.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    val file = playlistFiles.getOrNull(player.currentMediaItemIndex) ?: return
                    videoTitleText.text = formatCleanTitle(file.name)

                    if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                        reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                    ) return
                    val saved = savedPosition(file)
                    if (saved > 0L) {
                        Toast.makeText(
                            this@VideoPlayerActivity,
                            "Resuming at ${formatTime(saved)}",
                            Toast.LENGTH_SHORT
                        ).show()
                        player.seekTo(saved)
                    }
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int
                ) {
                    if (oldPosition.mediaItemIndex == newPosition.mediaItemIndex) return
                    val left = playlistFiles.getOrNull(oldPosition.mediaItemIndex) ?: return
                    if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                        // Finished: forget its resume point so going back starts it from 0.
                        clearProgress(left)
                        reportToApp(left, 0L, C.TIME_UNSET, true)
                    } else if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                        // Left with Next/Previous: remember where it was.
                        val dur = TsIndexBuilder.cachedIndex(left, cacheDir)?.let { it.durationUs / 1000L } ?: C.TIME_UNSET
                        persistProgress(left, oldPosition.positionMs, dur)
                        reportToApp(left, oldPosition.positionMs, dur, false)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) {
                        playlistFiles.getOrNull(player.currentMediaItemIndex)?.let {
                            clearProgress(it)
                            reportToApp(it, 0L, C.TIME_UNSET, true)
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    Log.e("VideoPlayer", "Playback error: ${error.message}")
                    Toast.makeText(this@VideoPlayerActivity, "Codec error or corrupted file.", Toast.LENGTH_LONG).show()
                    finish()
                }
            })

            player.playWhenReady = playWhenReady
            player.prepare()
        }
    }

    override fun onDestroy() {
        gestureIndicator.removeCallbacks(hideIndicatorRunnable)
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        initializeExoPlayer()
    }

    override fun onStop() {
        super.onStop()
        exoPlayer?.let { player ->
            playbackPosition = player.currentPosition
            currentItem = player.currentMediaItemIndex
            playWhenReady = player.playWhenReady
            playlistFiles.getOrNull(currentItem)?.let {
                persistProgress(it, playbackPosition, player.duration)
                reportToApp(it, playbackPosition, player.duration, false)
            }
            player.release()
        }
        exoPlayer = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        exoPlayer?.let { player ->
            outState.putLong("playbackPosition", player.currentPosition)
            outState.putInt("currentItem", player.currentMediaItemIndex)
            outState.putBoolean("playWhenReady", player.playWhenReady)
        } ?: run {
            outState.putLong("playbackPosition", playbackPosition)
            outState.putInt("currentItem", currentItem)
            outState.putBoolean("playWhenReady", playWhenReady)
        }
    }

    companion object {
        private const val SKIP_MS = 10_000L
        private const val MIN_RESUME_MS = 10_000L
        private const val FINISHED_MARGIN_MS = 60_000L

        private const val ZONE_NONE = 0
        private const val ZONE_LEFT = 1
        private const val ZONE_RIGHT = 2
    }
}