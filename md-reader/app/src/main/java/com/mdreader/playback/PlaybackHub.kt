package com.mdreader.playback

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.mdreader.core.ReadableDocument
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class VoiceOption(val name: String, val label: String)

/** An installed TTS engine, such as Samsung TTS (com.samsung.SMT) or Google (com.google.android.tts). */
data class EngineOption(val packageName: String, val label: String)

data class PlaybackState(
    val document: ReadableDocument? = null,
    /** Identifies the open file (its URI) so the reading position can be saved. */
    val documentKey: String? = null,
    /** Set while reading a playlist item: the service moves on to the next item when this one ends. */
    val playlistItemId: String? = null,
    /** Where the document's text came from (a content URI), so it can be read again for the latest version. */
    val sourceUri: String? = null,
    val index: Int = 0,
    val isPlaying: Boolean = false,
    val ttsReady: Boolean = false,
    val ttsProblem: String? = null,
    val voices: List<VoiceOption> = emptyList(),
    /** Every TTS engine installed on the phone. */
    val engines: List<EngineOption> = emptyList(),
    /** The engine the phone's settings name as default. */
    val defaultEngine: String? = null,
    /** The engine the user picked in the app; null follows the phone's default. */
    val enginePackage: String? = null,
    val speed: Float = 1f,
    val pitch: Float = 1f,
    val voiceName: String? = null,
    val sleepAtMillis: Long? = null,
) {
    val segmentCount: Int get() = document?.segments?.size ?: 0
}

/**
 * Process-wide playback state shared by the UI and [PlaybackService].
 * The UI reads [state]; commands that need speech go to the service as intents.
 */
object PlaybackHub {

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    internal fun update(transform: (PlaybackState) -> PlaybackState) = _state.update(transform)

    fun load(
        context: Context,
        document: ReadableDocument,
        key: String,
        startIndex: Int,
        playlistItemId: String? = null,
        sourceUri: String? = null,
    ) {
        if (PlaybackService.isRunning) send(context, PlaybackService.ACTION_PAUSE)
        val last = (document.segments.size - 1).coerceAtLeast(0)
        update {
            it.copy(
                document = document,
                documentKey = key,
                playlistItemId = playlistItemId,
                sourceUri = sourceUri,
                index = startIndex.coerceIn(0, last),
                isPlaying = false,
            )
        }
    }

    /**
     * Swaps in a newer version of the open document (identified by [key]) while keeping the reading
     * position and whether it is playing. Returns false if another document was opened meanwhile.
     */
    fun replaceDocument(key: String, document: ReadableDocument): Boolean {
        var replaced = false
        update {
            if (it.documentKey != key) {
                it
            } else {
                replaced = true
                it.copy(document = document, index = it.index.coerceIn(0, (document.segments.size - 1).coerceAtLeast(0)))
            }
        }
        return replaced
    }

    fun close(context: Context) {
        if (PlaybackService.isRunning) send(context, PlaybackService.ACTION_STOP)
        update { it.copy(document = null, documentKey = null, playlistItemId = null, sourceUri = null, index = 0, isPlaying = false) }
    }

    fun play(context: Context) {
        if (state.value.segmentCount == 0) return
        send(context, PlaybackService.ACTION_PLAY, foreground = true)
    }

    fun pause(context: Context) {
        if (PlaybackService.isRunning) send(context, PlaybackService.ACTION_PAUSE)
        else update { it.copy(isPlaying = false) }
    }

    fun togglePlay(context: Context) {
        if (state.value.isPlaying) pause(context) else play(context)
    }

    fun next(context: Context) = seek(context, state.value.index + 1)

    fun previous(context: Context) = seek(context, state.value.index - 1)

    fun seek(context: Context, index: Int) {
        val count = state.value.segmentCount
        if (count == 0) return
        val target = index.coerceIn(0, count - 1)
        if (PlaybackService.isRunning) {
            send(context, PlaybackService.ACTION_SEEK) { putExtra(PlaybackService.EXTRA_INDEX, target) }
        } else {
            update { it.copy(index = target) }
        }
    }

    fun stop(context: Context) {
        if (PlaybackService.isRunning) send(context, PlaybackService.ACTION_STOP)
        update { it.copy(isPlaying = false, index = 0) }
    }

    /** Speed, pitch and voice live in the state; a playing service restarts the sentence to apply them. */
    fun setVoiceSettings(context: Context, speed: Float, pitch: Float, voiceName: String?, enginePackage: String?) {
        val before = state.value
        update { it.copy(speed = speed, pitch = pitch, voiceName = voiceName, enginePackage = enginePackage) }
        if (before.enginePackage != enginePackage) {
            // A different engine needs a new TextToSpeech; a running service rebuilds it (and keeps
            // reading if it was), otherwise the next start picks the engine up from the state.
            if (PlaybackService.isRunning) {
                send(context, PlaybackService.ACTION_SWITCH_ENGINE)
            } else {
                // The voice list belongs to the old engine: list the new engine's voices.
                update { it.copy(ttsReady = false, voices = emptyList()) }
                send(context, PlaybackService.ACTION_WARM_UP)
            }
            return
        }
        val changed = before.speed != speed || before.pitch != pitch || before.voiceName != voiceName
        if (changed && before.isPlaying && PlaybackService.isRunning) {
            send(context, PlaybackService.ACTION_APPLY_SETTINGS)
        }
    }

    /** Stops reading after [minutes]; 0 cancels the timer. */
    fun setSleepTimer(context: Context, minutes: Int) {
        if (minutes <= 0 && !PlaybackService.isRunning) {
            update { it.copy(sleepAtMillis = null) }
            return
        }
        send(context, PlaybackService.ACTION_SLEEP, foreground = minutes > 0) {
            putExtra(PlaybackService.EXTRA_MINUTES, minutes)
        }
    }

    /** Lets the UI list voices and show problems before anything is played. */
    fun warmUp(context: Context) {
        if (!PlaybackService.isRunning && !state.value.ttsReady) {
            send(context, PlaybackService.ACTION_WARM_UP)
        }
    }

    /**
     * Only commands that start audible playback promote the service to the foreground;
     * the rest are sent while the UI is visible, where a plain startService() is allowed.
     */
    private fun send(
        context: Context,
        action: String,
        foreground: Boolean = false,
        extras: Intent.() -> Unit = {},
    ) {
        val intent = Intent(context, PlaybackService::class.java).setAction(action).apply(extras)
        if (foreground) {
            ContextCompat.startForegroundService(context, intent)
        } else {
            try {
                context.startService(intent)
            } catch (e: IllegalStateException) {
                // App is in the background; the command is dropped rather than crashing.
            }
        }
    }
}
