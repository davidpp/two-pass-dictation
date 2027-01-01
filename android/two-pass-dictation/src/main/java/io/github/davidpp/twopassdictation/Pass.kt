package io.github.davidpp.twopassdictation

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One window, not a cumulative transcript. Only report a trusted spoken language, never the prompt. */
data class DecodedWindow(
    val text: String,
    val detectedLanguage: String? = null,
)

/**
 * One producer and one inference worker per take. The decoder and revision
 * callback run synchronously on the thread calling [run]. Replace the entire
 * refined transcript on each revision; the boolean indicates the final one.
 */
class Pass private constructor(
    private val decode: (ShortArray) -> DecodedWindow,
    private val detection: ((String?) -> Unit)?,
    private val revision: (String, Boolean) -> Unit,
) : AutoCloseable {
    constructor(
        decode: (ShortArray) -> String,
        revision: (String, Boolean) -> Unit,
    ) : this({ DecodedWindow(decode(it)) }, null, revision)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val frames = ArrayDeque<ShortArray>()
    private var started = false
    private var finished = false
    private var overflow = false

    @Volatile private var cancelled = false

    /** Call once on a dedicated worker. Decoder, callback and backlog errors surface here. */
    fun run() {
        lock.withLock {
            check(!started)
            started = true
            if (cancelled && !overflow) return
        }
        try {
            System.loadLibrary("two_pass_dictation_jni")
            stream()
            check(!overflow) { "Speech recognition fell behind" }
        } finally {
            close()
        }
    }

    /** Copy live audio without waiting for inference. A backlog cancels this pass, not capture. */
    fun feed(
        pcm: ShortArray,
        count: Int,
    ) {
        require(count in 0..pcm.size)
        if (count == 0) return
        lock.withLock {
            if (finished || cancelled) return
            if (frames.size == CAPACITY) {
                overflow = true
                close()
                return
            }
            enqueue(pcm, count)
        }
    }

    private fun enqueue(
        pcm: ShortArray,
        count: Int,
    ) {
        frames.addLast(pcm.copyOf(count))
        changed.signalAll()
    }

    /** Instead of feed/finish, call on a separate producer thread. Waits for queue space. */
    fun replay(recording: Recordings.Recording) {
        try {
            recording.replay consume@{ samples, count ->
                lock.withLock {
                    while (!cancelled && !finished && frames.size == CAPACITY) changed.await()
                    if (cancelled || finished) return@consume false
                    enqueue(samples, count)
                    true
                }
            }
            finish()
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    /** Drain and publish a final revision. Does not join the worker. */
    fun finish() {
        lock.withLock {
            finished = true
            changed.signalAll()
        }
    }

    /** Discard pending frames. Does not interrupt a decoder or callback already running. */
    override fun close() {
        lock.withLock {
            cancelled = true
            frames.clear()
            changed.signalAll()
        }
    }

    private external fun stream()

    // JNI callbacks. Null cancels; only a drained stream returns an empty frame.
    private fun next(): ShortArray? =
        lock.withLock {
            while (frames.isEmpty() && !finished && !cancelled) changed.await()
            if (cancelled) return null
            if (frames.isEmpty()) return ShortArray(0)
            frames.removeFirst().also { changed.signalAll() }
        }

    private fun caughtUp() = lock.withLock { frames.size < 5 }

    private fun decode(samples: ShortArray): String {
        if (cancelled) return ""
        val window = decode.invoke(samples)
        if (!cancelled) detection?.invoke(window.detectedLanguage)
        return window.text
    }

    private fun publish(
        text: String,
        final: Boolean,
    ) {
        if (!cancelled) revision(text, final)
    }

    companion object {
        private const val CAPACITY = 750

        /**
         * Like [Pass], with an independent language report for each decoded
         * window, even if text did not change. Both callbacks run on the worker.
         * Forward [detection] to main in order; null withdraws a prior label.
         */
        fun withLanguage(
            decode: (ShortArray) -> DecodedWindow,
            detection: (String?) -> Unit,
            revision: (String, Boolean) -> Unit,
        ): Pass = Pass(decode, detection, revision)
    }
}
