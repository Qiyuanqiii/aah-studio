package dev.aah.lab

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.delay

private const val LOCAL_PLAYBACK_ERROR = "无法播放此文件，设备可能不支持其编码"

@Composable
internal fun StudioLocalMediaPlayer(media: StudioLocalMedia, modifier: Modifier = Modifier) = key(media) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val controller = remember(context, media) { StudioLocalPlayback(context, media) }
    val state = controller.state
    var drag by remember { mutableStateOf<Float?>(null) }
    DisposableEffect(controller, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> controller.foreground(true)
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> controller.foreground(false)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        controller.foreground(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        onDispose {
            lifecycle.removeObserver(observer)
            controller.foreground(false)
        }
    }
    LaunchedEffect(controller, state.playing) {
        while (state.playing) {
            delay(250)
            if (!controller.tick()) break
        }
    }
    LaunchedEffect(state.ready) { if (!state.ready) drag = null }

    Column(modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth().weight(1f)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainerLow), contentAlignment = Alignment.Center) {
            // Keep the holder valid throughout preparation; no media is played on its own.
            if (media.kind.isVideo && !state.failed) {
                val ratio = if (state.videoWidth > 0 && state.videoHeight > 0) {
                    (state.videoWidth.toFloat() / state.videoHeight).coerceIn(0.2f, 5f)
                } else 16f / 9f
                AndroidView(
                    factory = { host -> SurfaceView(host).apply { holder.addCallback(controller) } },
                    modifier = Modifier.aspectRatio(ratio, matchHeightConstraintsFirst = true)
                        .semantics { contentDescription = "本地视频画面" },
                    onRelease = { view ->
                        view.holder.removeCallback(controller)
                        controller.surfaceDestroyed(view.holder)
                    },
                )
            } else if (!state.failed) {
                Text("本地音频", style = MaterialTheme.typography.titleMedium)
            }
            if (state.preparing) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.85f)),
                    contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator()
                        Text("正在准备本地媒体")
                    }
                }
            }
            if (state.failed) Text(LOCAL_PLAYBACK_ERROR, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        }
        if (state.ready) {
            val displayPosition = mediaDisplayPosition(state.position, state.duration, drag)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StudioButton(onClick = controller::toggle) { Text(if (state.playing) "暂停" else "播放") }
                Text("${mediaTime(displayPosition)} / ${mediaTime(state.duration)}",
                    style = MaterialTheme.typography.labelLarge, fontFamily = FontFamily.Monospace)
            }
            if (state.duration > 0) Slider(
                value = displayPosition.toFloat(),
                onValueChange = { drag = it },
                onValueChangeFinished = {
                    drag?.let { controller.seek(it.toInt()) }
                    drag = null
                },
                valueRange = 0f..state.duration.toFloat(),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "播放位置" },
            )
            state.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

private data class LocalPlaybackStatus(
    val preparing: Boolean = false,
    val ready: Boolean = false,
    val failed: Boolean = false,
    val playing: Boolean = false,
    val duration: Int = 0,
    val position: Int = 0,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val notice: String? = null,
)

internal fun mediaDisplayPosition(position: Int, duration: Int, drag: Float?): Int =
    (drag?.toInt() ?: position).coerceIn(0, duration.coerceAtLeast(0))

private fun mediaTime(milliseconds: Int): String {
    val seconds = milliseconds.coerceAtLeast(0) / 1000
    return "%d:%02d".format(Locale.ROOT, seconds / 60, seconds % 60)
}

/** All lifecycle events, MediaPlayer calls and callbacks are serialized on the main thread. */
private class StudioLocalPlayback(context: Context, private val media: StudioLocalMedia) : SurfaceHolder.Callback {
    var state by mutableStateOf(LocalPlaybackStatus())
        private set
    private val playhead = PreviewPlayhead()
    private var current: MediaPlayer? = null
    private var surface: SurfaceHolder? = null
    private var isForeground = false
    private val main = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var focus: AudioFocusRequest? = null
    private var focusVersion = 0L
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(if (media.kind.isVideo) AudioAttributes.CONTENT_TYPE_MOVIE else AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    fun foreground(enabled: Boolean) {
        if (isForeground == enabled) return
        isForeground = enabled
        if (enabled) prepare()
        else {
            // The controller belongs to this open preview, not to the file path or the activity.
            // An explicitly requested seek outranks an older, not-yet-updated decoder position.
            val position = if (state.ready && state.playing && !playhead.seeking) {
                try { current?.currentPosition?.coerceIn(0, state.duration) ?: state.position }
                catch (_: RuntimeException) { state.position }
            } else state.position.takeIf { state.ready }
            playhead.suspendAt(position)
            release()
            state = LocalPlaybackStatus()
        }
    }

    private fun prepare() {
        state = LocalPlaybackStatus(preparing = true)
        try {
            val player = MediaPlayer()
            current = player
            player.setAudioAttributes(attributes)
            player.setOnPreparedListener {
                if (current === it && isForeground) {
                    try {
                        state = state.copy(preparing = false, ready = true, duration = it.duration.coerceAtLeast(0),
                            videoWidth = it.videoWidth, videoHeight = it.videoHeight)
                        if (playhead.bookmark > 0) seek(playhead.bookmark)
                    } catch (_: RuntimeException) { fail() }
                }
            }
            player.setOnVideoSizeChangedListener { candidate, width, height ->
                if (current === candidate) state = state.copy(videoWidth = width, videoHeight = height)
            }
            player.setOnErrorListener { candidate, _, _ ->
                if (current === candidate) fail()
                true
            }
            player.setOnCompletionListener {
                if (current === it) {
                    discardFocus()
                    state = state.copy(playing = false, position = if (playhead.seeking) state.position else state.duration)
                }
            }
            player.setOnSeekCompleteListener {
                if (current === it && state.ready) {
                    val next = playhead.onSeekComplete()
                    if (next != null) issueSeek(it, next) else syncPosition(it)
                }
            }
            player.setDisplay(surface?.takeIf { it.surface.isValid })
            media.setDataSource(player)
            player.prepareAsync()
        } catch (_: IOException) {
            fail()
        } catch (_: RuntimeException) {
            fail()
        }
    }

    fun toggle() {
        val player = current ?: return
        if (!isForeground || !state.ready) return
        if (state.playing) pause()
        else {
            if (media.kind.isVideo && surface?.surface?.isValid != true) {
                state = state.copy(notice = "视频画面尚未准备好，请稍后重试")
                return
            }
            if (!acquireFocus()) {
                state = state.copy(notice = "暂不能播放音频，请稍后重试")
                return
            }
            try {
                if (state.duration > 0 && state.position >= state.duration) seek(0)
                if (current !== player) return // seek can fail and release this player
                player.start()
                state = state.copy(playing = true, notice = null)
            } catch (_: RuntimeException) { fail() }
        }
    }

    fun seek(milliseconds: Int) {
        val player = current ?: return
        if (!state.ready || !isForeground) return
        val target = milliseconds.coerceIn(0, state.duration)
        state = state.copy(position = target)
        playhead.request(target)?.let { issueSeek(player, it) }
    }

    private fun issueSeek(player: MediaPlayer, target: Int) {
        try { player.seekTo(target.toLong(), MediaPlayer.SEEK_CLOSEST) }
        catch (_: RuntimeException) { fail() }
    }

    fun tick(): Boolean {
        val player = current ?: return false
        if (!state.playing || !isForeground) return false
        syncPosition(player)
        return state.playing
    }

    private fun syncPosition(player: MediaPlayer) {
        if (!state.ready || playhead.seeking) return
        try {
            state = state.copy(position = player.currentPosition.coerceIn(0, state.duration))
        } catch (_: RuntimeException) { fail() }
    }

    private fun pause() {
        val player = current ?: return
        try {
            if (state.playing) player.pause()
            state = state.copy(playing = false)
            syncPosition(player)
        } catch (_: RuntimeException) {
            fail()
        } finally {
            discardFocus()
        }
    }

    private fun acquireFocus(): Boolean {
        val manager = audioManager ?: return false
        return try {
            val version = ++focusVersion
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener({ change ->
                    if (version == focusVersion && focus != null && change < 0) pause()
                }, main)
                .build()
            if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) false
            else { focus = request; true }
        } catch (_: RuntimeException) { false }
    }

    private fun discardFocus() {
        val request = focus ?: return
        focus = null
        focusVersion++
        runCatching { audioManager?.abandonAudioFocusRequest(request) }
    }

    private fun fail() {
        playhead.reset()
        release()
        state = LocalPlaybackStatus(failed = true)
    }

    private fun release() {
        discardFocus()
        val player = current ?: return
        current = null // Any posted callback for a released player must be ignored.
        runCatching { player.release() }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder
        updateDisplay(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (surface !== holder) return
        surface = null
        if (state.playing) pause()
        updateDisplay(null)
    }

    private fun updateDisplay(holder: SurfaceHolder?) {
        try {
            current?.setDisplay(holder?.takeIf { it.surface.isValid })
        } catch (_: RuntimeException) { fail() }
    }
}
