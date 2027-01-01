package io.github.davidpp.twopassdictation

import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** The caller owns [clip] and any saved [recording]. A failed take has no sendable revision. */
data class DictationResult(
    val outcome: LiveOutcome,
    val revision: Revision?,
    val clip: AudioClip?,
    val recording: Recordings.Recording?,
    val error: Throwable?,
)

/**
 * One foreground take. Call start, finish and close on main. Callbacks run on main.
 * The worker must run off main. Optional persistence writes each frame before recognition;
 * the host decides when to delete it, including after cancellation.
 */
class DictationSession(
    private val mic: Mic,
    private val speech: LiveSpeech,
    private val worker: Executor = serialCapture,
    private val recordings: Recordings? = null,
    private val language: String = "und",
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private var started = false

    @Volatile private var stopped = false

    @Volatile private var closed = false
    private var clip: AudioClip? = null
    private var saved: Recordings.Recording? = null
    private var complete: ((DictationResult) -> Unit)? = null

    fun start(
        ready: () -> Unit = {},
        level: (Float) -> Unit = {},
        update: (LiveUpdate) -> Unit = {},
        done: (DictationResult) -> Unit,
    ) {
        check(main.looper.isCurrentThread && !started && !closed)
        started = true
        complete = done
        speech.start { event ->
            if (event.outcome == LiveOutcome.Pending) {
                update(event)
            } else {
                deliver(event.outcome, event.revision.takeUnless { event.outcome == LiveOutcome.Failed })
            }
        }
        if (closed) return
        try {
            worker.execute { capture(ready, level) }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            deliver(error = error)
        }
    }

    private fun capture(
        ready: () -> Unit,
        level: (Float) -> Unit,
    ) {
        if (closed) return
        var recording: Recordings.Recording? = null
        var audio: AudioClip? = null
        var observed = 0L
        val failure =
            try {
                recordings?.begin(language).use { writer ->
                    recording = writer?.recording
                    audio =
                        mic.record(
                            { main.post { if (!closed && !stopped) ready() } },
                            { peak -> main.post { if (!closed && !stopped) level(peak) } },
                        ) { frame, count ->
                            writer?.append(frame, count)
                            speech.write(frame, count)
                            observed += count * 2L
                        }
                    val bytes = checkNotNull(audio).size
                    when {
                        !stopped -> IOException("Microphone ended before finish")
                        bytes <= 0 || observed != bytes.toLong() -> IOException("Incomplete audio delivery")
                        else -> null
                    }
                }
            } catch (error: Exception) {
                error
            }
        val persisted = recording?.takeIf { it.byteCount > 0 }
        main.post {
            if (closed) {
                audio?.close()
            } else {
                clip = audio
                saved = persisted
                if (failure == null) speech.finish() else deliver(error = failure)
            }
        }
    }

    /** Stop capture and drain recognizers without blocking the caller. */
    fun finish() {
        check(main.looper.isCurrentThread)
        if (closed || stopped) return
        check(started)
        stopped = true
        mic.stop()
    }

    private fun deliver(
        outcome: LiveOutcome = LiveOutcome.Failed,
        revision: Revision? = null,
        error: Throwable? = null,
    ) {
        val callback = complete ?: return
        val result = DictationResult(outcome, revision, clip, saved, error)
        clip = null
        close()
        callback(result)
    }

    /** Cancel silently, disposing undelivered audio. Saved recordings remain host-owned. */
    override fun close() {
        check(main.looper.isCurrentThread)
        if (closed) return
        closed = true
        complete = null
        speech.close()
        try {
            mic.close()
        } finally {
            clip?.close()
            clip = null
        }
    }

    private companion object {
        val serialCapture =
            Executors.newSingleThreadExecutor { task ->
                Thread(task, "Dictation capture").apply { isDaemon = true }
            }
    }
}
