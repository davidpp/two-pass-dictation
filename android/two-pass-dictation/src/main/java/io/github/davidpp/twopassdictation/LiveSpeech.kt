package io.github.davidpp.twopassdictation

import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Constructs and releases one decoder on the inference worker. Call [consume]
 * exactly once, synchronously, inside the lifetime of the decoder.
 */
fun interface DecoderSession {
    fun use(consume: ((ShortArray) -> String) -> Unit)
}

/** Only [Preview] and [Refined] are successful, including an explicit empty result. */
enum class LiveOutcome { Pending, Preview, Refined, Failed }

/** An ordered replacement for the current display, never a delta. */
data class LiveUpdate(
    val revision: Revision,
    val outcome: LiveOutcome,
    /** At least one recognizer can still produce a complete result. */
    val available: Boolean,
    /** The supplied second pass failed, rather than being disabled. */
    val refinementFailed: Boolean,
)

/**
 * One foreground take. Start, finish and close on main; write from the capture
 * worker. The host owns capture, storage and any delivery decision. Neither
 * recognizer can stop the microphone. No microphone or model is opened here
 * unless explicitly supplied by the host.
 *
 * Results arrive on main. After successful capture, [finish] drains both
 * observers. A successful refinement wins, even when empty. Otherwise only
 * a complete, issue-free preview final is eligible. [close] cancels without
 * reporting a result. Closing cannot interrupt a decoder already running.
 */
class LiveSpeech(
    private val preview: ((onLanguageIssue: (LanguageIssue) -> Unit) -> Speech?)? = null,
    private val decoder: DecoderSession? = null,
    private val timeoutMillis: Long = 15_000L,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private var listener: ((LiveUpdate) -> Unit)? = null
    private var started = false

    @Volatile private var closed = false

    @Volatile private var finishing = false

    @Volatile private var speech: Speech? = null

    @Volatile private var pass: Pass? = null

    @Volatile private var previewWriteFailed = false

    private var issue: PreviewIssue? = null
    private var words = ""
    private var previewFinal: String? = null
    private var refined = ""
    private var modelFinal: String? = null
    private var modelFailed = false
    private var transcript: Transcript? = null
    private var previous: LiveUpdate? = null

    init {
        require(timeoutMillis > 0)
    }

    fun start(update: (LiveUpdate) -> Unit) {
        check(main.looper.isCurrentThread)
        check(!started && !closed)
        started = true
        listener = update
        decoder?.let(::startModel)
        val opened =
            attempt {
                speech = preview?.invoke(::language)
                speech?.start(::hear)
            }
        if (!opened || (speech == null && previewFinal == null)) losePreview()
        render()
    }

    /** Copies the valid samples independently for each observer; never waits for inference. */
    fun write(
        frame: ShortArray,
        count: Int,
    ) {
        require(count in 0..frame.size)
        if (closed || finishing || count == 0) return
        val local = speech
        if (local != null && !previewWriteFailed && !attempt { local.write(frame, count) }) {
            previewWriteFailed = true
            main.post {
                if (!closed && speech === local) {
                    losePreview()
                    render()
                }
            }
        }
        pass?.feed(frame, count)
    }

    /** Call after the last frame, never after an interrupted or failed capture. */
    fun finish() {
        check(main.looper.isCurrentThread)
        if (closed || finishing) return
        check(started)
        finishing = true
        main.postDelayed(timeout, timeoutMillis)
        pass?.finish()
        if (previewWriteFailed || !attempt { speech?.finish() }) losePreview()
        render()
    }

    private fun startModel(engine: DecoderSession) {
        lateinit var decode: (ShortArray) -> String
        var final: String? = null
        val worker =
            Pass({ decode(it) }) { text, done ->
                if (done) {
                    final = text
                } else {
                    main.post {
                        if (!closed && pass != null) {
                            refined = text
                            render()
                        }
                    }
                }
            }
        pass = worker
        inference.execute {
            var success = false
            try {
                if (closed) return@execute
                success =
                    attempt {
                        val merger = Transcript()
                        main.post {
                            if (!closed && pass === worker) {
                                transcript = merger
                                render()
                            }
                        }
                        if (!closed) {
                            engine.use {
                                decode = it
                                worker.run()
                            }
                        }
                    }
            } finally {
                worker.close()
                val answer = final.takeIf { success }
                main.post {
                    if (!closed && pass === worker) {
                        pass = null
                        if (answer != null && finishing) {
                            modelFinal = answer
                        } else {
                            modelFailed = true
                            refined = ""
                            transcript = null
                        }
                        render()
                    }
                }
            }
        }
    }

    private fun language(event: LanguageIssue) {
        if (closed || speech == null) return
        issue =
            when (event) {
                LanguageIssue.NotInstalled -> PreviewIssue.MissingLanguage
                LanguageIssue.Unsupported -> PreviewIssue.UnsupportedLanguage
                LanguageIssue.Mismatch -> PreviewIssue.LanguageMismatch
                LanguageIssue.Recovered -> null
            }
        // A confident mismatch suppresses words, not the audio pipe.
        render()
    }

    private fun hear(result: Heard) {
        if (closed || speech == null) return
        if (previewWriteFailed) {
            losePreview()
        } else {
            when (result) {
                is Heard.Partial -> {
                    words = result.text
                }

                is Heard.Final -> {
                    if (finishing && issue == null) {
                        words = result.text
                        previewFinal = result.text
                        closePreview()
                    } else {
                        losePreview()
                    }
                }

                Heard.Failed -> {
                    losePreview()
                }
            }
        }
        render()
    }

    private fun closePreview() {
        val local = speech
        speech = null
        attempt { local?.close() }
    }

    private fun losePreview() {
        closePreview()
        words = ""
        previewFinal = null
        if (issue == null) issue = PreviewIssue.Unavailable
    }

    private val timeout =
        Runnable {
            if (!closed) {
                if (speech != null) losePreview()
                if (pass != null) {
                    pass?.close()
                    pass = null
                    modelFailed = true
                    transcript = null
                    refined = ""
                }
                render()
            }
        }

    private fun render() {
        val emit = listener ?: return
        val outcome =
            when {
                !finishing || pass != null -> LiveOutcome.Pending
                modelFinal != null -> LiveOutcome.Refined
                speech != null -> LiveOutcome.Pending
                previewFinal != null -> LiveOutcome.Preview
                else -> LiveOutcome.Failed
            }
        val source = issue?.let { Preview.Unavailable(it) } ?: Preview.Words(words)
        val completed = modelFinal ?: previewFinal.takeIf { outcome == LiveOutcome.Preview }
        val display =
            transcript?.update(source, completed ?: refined, completed != null)
                ?: Revision(completed?.trim() ?: if (issue == null) words else "", emptyList(), issue)
        val next =
            LiveUpdate(
                revision = display,
                outcome = outcome,
                available = speech != null || pass != null || completed != null,
                refinementFailed = modelFailed,
            )
        if (next == previous) return
        previous = next
        if (outcome != LiveOutcome.Pending) close()
        emit(next)
    }

    override fun close() {
        check(main.looper.isCurrentThread)
        if (closed) return
        closed = true
        listener = null
        closePreview()
        pass?.close()
        pass = null
        main.removeCallbacksAndMessages(null)
    }

    private companion object {
        // Serialize model lifetimes, including after cancellation and activity recreation.
        val inference =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "Two-Pass Dictation inference").apply { isDaemon = true }
            }

        inline fun attempt(action: () -> Unit): Boolean =
            try {
                action()
                true
            } catch (error: Exception) {
                if (error is InterruptedException) throw error
                false
            } catch (_: LinkageError) {
                false
            }
    }
}
