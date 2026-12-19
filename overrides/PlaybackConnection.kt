package com.aurora.player.playback

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.aurora.player.domain.model.Song
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.concurrent.Executor

/**
 * App-wide client bridge. PlaybackService owns the player; this class owns only
 * the UI's MediaController connection. All mutable connection state is serialized
 * onto the main looper to avoid races between Activity recreation and async callbacks.
 */
class PlaybackConnection(context: Context) {
    private val appContext = context.applicationContext
    private val mainExecutor: Executor = ContextCompat.getMainExecutor(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))

    private var future: ListenableFuture<MediaController>? = null
    private var connecting = false
    @Volatile private var released = false
    private val pendingCommands = ArrayDeque<(MediaController) -> Unit>()
    private val retryHandler = Handler(Looper.getMainLooper())
    private var retryDelayMs = INITIAL_RETRY_DELAY_MS
    private val retryRunnable = Runnable { connectOnMain() }

    private val _controller = MutableStateFlow<MediaController?>(null)
    val controller = _controller.asStateFlow()
    private val _connectionError = MutableStateFlow<String?>(null)
    val connectionError = _connectionError.asStateFlow()

    private val controllerListener = object : MediaController.Listener {
        override fun onDisconnected(controller: MediaController) {
            runOnMain {
                if (released || _controller.value !== controller) return@runOnMain
                android.util.Log.w(TAG, "MediaController disconnected")
                _controller.value = null
                releaseCurrentFuture()
                connecting = false
                scheduleReconnect()
            }
        }
    }

    init {
        connect()
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private fun scheduleReconnect() {
        if (released) return
        retryHandler.removeCallbacks(retryRunnable)
        retryHandler.postDelayed(retryRunnable, retryDelayMs)
        retryDelayMs = (retryDelayMs * 2L).coerceAtMost(MAX_RETRY_DELAY_MS)
        android.util.Log.i(TAG, "Reconnect scheduled in $retryDelayMs ms (capped backoff)")
    }

    fun retryConnection() = connect()

    private fun connect() = runOnMain { connectOnMain() }

    private fun connectOnMain() {
        if (released || connecting || _controller.value != null) return
        retryHandler.removeCallbacks(retryRunnable)
        connecting = true

        val attempt = MediaController.Builder(appContext, token)
            .setListener(controllerListener)
            .buildAsync()
        future = attempt

        attempt.addListener({
            // A late completion from an obsolete attempt must never replace a newer controller.
            if (released || future !== attempt) {
                MediaController.releaseFuture(attempt)
                return@addListener
            }

            connecting = false
            try {
                val connected = attempt.get()
                _controller.value = connected
                retryDelayMs = INITIAL_RETRY_DELAY_MS
                _connectionError.value = null
                android.util.Log.i(TAG, "MediaController connected; pending=${pendingCommands.size}")

                while (pendingCommands.isNotEmpty() && !released && _controller.value === connected) {
                    val command = pendingCommands.removeFirst()
                    try {
                        command(connected)
                    } catch (error: Exception) {
                        android.util.Log.e(TAG, "Queued playback command failed", error)
                        pendingCommands.addFirst(command)
                        disconnectAndRetry(connected, error)
                        break
                    }
                }
            } catch (error: Exception) {
                _connectionError.value = error.message ?: "تعذر الاتصال بخدمة تشغيل الصوت"
                android.util.Log.e(TAG, "MediaController connection failed", error)
                if (future === attempt) future = null
                MediaController.releaseFuture(attempt)
                scheduleReconnect()
            }
        }, mainExecutor)
    }

    private fun disconnectAndRetry(controller: MediaController, error: Exception) {
        if (_controller.value !== controller) return
        android.util.Log.w(TAG, "Controller command failed; reconnecting", error)
        _controller.value = null
        releaseCurrentFuture()
        connecting = false
        _connectionError.value = error.message ?: "انقطع الاتصال بخدمة تشغيل الصوت"
        scheduleReconnect()
    }

    private fun releaseCurrentFuture() {
        val current = future
        future = null
        if (current != null) {
            try {
                MediaController.releaseFuture(current)
            } catch (error: Exception) {
                android.util.Log.w(TAG, "Unable to release MediaController future", error)
            }
        }
    }

    private fun dispatch(command: (MediaController) -> Unit) = runOnMain {
        if (released) return@runOnMain
        val connected = _controller.value
        if (connected == null) {
            // Preserve explicit user requests during service startup/disconnection.
            if (pendingCommands.size >= MAX_PENDING_COMMANDS) {
                pendingCommands.removeFirst()
                android.util.Log.w(TAG, "Pending command queue full; discarded oldest command")
            }
            pendingCommands.addLast(command)
            connectOnMain()
            return@runOnMain
        }

        try {
            command(connected)
        } catch (error: Exception) {
            if (pendingCommands.size < MAX_PENDING_COMMANDS) pendingCommands.addFirst(command)
            disconnectAndRetry(connected, error)
        }
    }

    fun playQueue(songs: List<Song>, startIndex: Int = 0) {
        if (songs.isEmpty()) return
        val items: List<MediaItem> = songs.map(PlaybackService::mediaItem)
        val index = startIndex.coerceIn(items.indices)
        dispatch { controller ->
            controller.setMediaItems(items, index, 0L)
            controller.prepare()
            controller.play()
        }
    }

    fun play(song: Song, library: List<Song>) {
        val index = library.indexOfFirst { it.id == song.id }
        playQueue(if (index >= 0) library else listOf(song), if (index >= 0) index else 0)
    }

    fun release() = runOnMain {
        if (released) return@runOnMain
        released = true
        retryHandler.removeCallbacks(retryRunnable)
        pendingCommands.clear()
        _controller.value = null
        connecting = false
        releaseCurrentFuture()
        android.util.Log.i(TAG, "PlaybackConnection released; service playback is not stopped")
    }

    private companion object {
        const val TAG = "WhisperPlayback"
        const val INITIAL_RETRY_DELAY_MS = 500L
        const val MAX_RETRY_DELAY_MS = 30_000L
        const val MAX_PENDING_COMMANDS = 64
    }
}
