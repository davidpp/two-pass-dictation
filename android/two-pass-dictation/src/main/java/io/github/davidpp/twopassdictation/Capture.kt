package io.github.davidpp.twopassdictation

const val MAX_PCM_BYTES = 64 * 1024 * 1024

interface AudioClip : AutoCloseable {
    val size: Int

    fun writeTo(output: java.io.OutputStream)
}

interface Mic : AutoCloseable {
    /** Invoke on a worker; callbacks are from that worker. The heard frame is reused: copy it. */
    fun record(
        ready: () -> Unit,
        level: (Float) -> Unit,
        heard: (ShortArray, Int) -> Unit,
    ): AudioClip

    /** Request an orderly stop. close() cancels without sending. Both callable from the UI. */
    fun stop()
}

class MicFailure(
    val messageForUser: String,
) : Exception(messageForUser)

sealed interface Heard {
    /** Everything recognized so far, not just the latest phrase. */
    class Partial(
        val text: String,
    ) : Heard

    class Final(
        val text: String,
    ) : Heard

    data object Failed : Heard
}

/** Recognizes one recording on this phone. Call on the main thread, except write. */
interface Speech : AutoCloseable {
    /** Results arrive on the main thread. */
    fun start(hear: (Heard) -> Unit)

    /** From the recording worker. Copies the frame and never waits for the recognizer. */
    fun write(
        frame: ShortArray,
        count: Int,
    )

    /** No more audio. A Final or Failed should follow. */
    fun finish()
}
