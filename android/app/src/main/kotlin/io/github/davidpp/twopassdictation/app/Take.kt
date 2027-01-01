package io.github.davidpp.twopassdictation.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.davidpp.twopassdictation.DecodedWindow
import io.github.davidpp.twopassdictation.Heard
import io.github.davidpp.twopassdictation.LanguageAwareSpeech
import io.github.davidpp.twopassdictation.LanguageIssue
import io.github.davidpp.twopassdictation.MicFailure
import io.github.davidpp.twopassdictation.Pass
import io.github.davidpp.twopassdictation.PhoneMic
import io.github.davidpp.twopassdictation.Preview
import io.github.davidpp.twopassdictation.PreviewIssue
import io.github.davidpp.twopassdictation.Recordings
import io.github.davidpp.twopassdictation.Revision
import io.github.davidpp.twopassdictation.Speech
import io.github.davidpp.twopassdictation.Transcript
import io.github.davidpp.twopassdictation.adaptivePhoneSpeech
import io.github.davidpp.twopassdictation.phoneSpeech
import java.io.File
import java.util.concurrent.Executors

// Serialize model lifetimes and file access, including across activity recreation.
internal val files = Executors.newSingleThreadExecutor()
private val models = Executors.newSingleThreadExecutor()

internal fun interface Decoder {
    fun use(
        directory: File,
        language: String,
        consume: ((ShortArray) -> DecodedWindow) -> Unit,
    )
}

/** A stopped recognizer can leave useful words without a complete transcript. */
internal class TakeText(
    hasModel: Boolean,
) {
    var issue: PreviewIssue? = null
    private var preview = ""
    private var previewEnd: Heard? = null
    private var modelDone = !hasModel
    var refined = ""
        private set
    var modelFinal = false
        private set

    fun heard(result: Heard) {
        when (result) {
            is Heard.Partial -> preview = result.text
            is Heard.Final -> preview = result.text
            Heard.Failed -> if (preview.isBlank() && issue == null) issue = PreviewIssue.Unavailable
        }
        if (result !is Heard.Partial) previewEnd = result
    }

    fun refinement(
        text: String,
        final: Boolean,
    ) {
        refined = text
        modelFinal = final
        modelDone = final
    }

    fun modelFailed() {
        modelDone = true
    }

    val source: Preview
        get() = issue?.let { Preview.Unavailable(it) } ?: Preview.Words(preview)

    val previewIncomplete: Boolean
        get() = previewEnd == Heard.Failed && issue == null

    val complete: Boolean
        get() = modelFinal || (modelDone && previewEnd != null)

    // null means no successful result. An empty final is an explicit answer.
    val finalText: String?
        get() =
            when {
                modelFinal -> refined
                modelDone && issue == null -> (previewEnd as? Heard.Final)?.text
                else -> null
            }
}

/** Main-thread session. Audio goes to the writer before either optional observer. */
internal class Take(
    private val context: Context,
    private val store: Recordings,
    private val language: String,
    private val level: (Float) -> Unit,
    private val display: (Revision, String) -> Unit,
    private val done: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val mic = PhoneMic(context)
    private val transcript = Transcript()

    @Volatile private var speech: Speech? = null
    private val text = TakeText(decoder != null)
    private var modelStatus = ""
    private var producerDone = false
    private var error: String? = null

    @Volatile private var cancelled = false
    private var ended = false
    private var recording: Recordings.Recording? = null

    private val pass =
        decoder?.let { engine ->
            // Pass.run() is synchronous: decode is invoked only inside engine.use.
            lateinit var decode: (ShortArray) -> DecodedWindow
            val worker =
                Pass.withLanguage({ decode(it) }, { tag ->
                    main.post {
                        if (!cancelled && !ended) (speech as? LanguageAwareSpeech)?.refinementLanguage(tag)
                    }
                }) { words, final ->
                    main.post {
                        if (!cancelled && !ended) {
                            text.refinement(words, final)
                            modelStatus =
                                if (!final) {
                                    "Refining…"
                                } else if (words.isBlank()) {
                                    "No speech detected"
                                } else {
                                    "Refined"
                                }
                            render()
                        }
                    }
                }
            modelStatus = "Loading model…"
            models.execute {
                try {
                    if (cancelled) return@execute
                    engine.use(context.noBackupFilesDir.resolve("nano"), language) {
                        decode = it
                        main.post {
                            modelStatus = "Listening for speech…"
                            render()
                        }
                        worker.run()
                    }
                } catch (_: Exception) {
                    // Unavailable model or failed decode. Keep capture running.
                } catch (_: LinkageError) {
                    // Missing or incompatible optional native libraries.
                } finally {
                    worker.close()
                    main.post {
                        if (!cancelled && !ended && !text.modelFinal) {
                            modelStatus = "Refinement unavailable · Check model or retry"
                            text.modelFailed()
                            render()
                        }
                    }
                }
            }
            worker
        }

    fun start(retry: Recordings.Recording?) {
        if (retry == null) startPreview() else text.heard(Heard.Failed)
        render()
        files.execute {
            var take: Recordings.Recording? = null
            var failure: String? = null
            try {
                if (retry == null) {
                    store.begin(language).use { writer ->
                        take = writer.recording
                        record(writer)
                    }
                    pass?.finish()
                } else {
                    checkNotNull(pass).replay(retry)
                }
            } catch (e: Exception) {
                pass?.close()
                failure = (e as? MicFailure)?.messageForUser ?: "Audio interrupted · Check available storage"
            } finally {
                main.post {
                    recording = take
                    producerDone = true
                    error = failure
                    if (cancelled || failure != null) {
                        close()
                    } else {
                        // PhoneSpeech bounds the wait for a terminal callback.
                        speech?.finish()
                        render()
                    }
                }
            }
        }
    }

    private fun startPreview() {
        try {
            val report: (LanguageIssue) -> Unit = {
                text.issue =
                    when (it) {
                        LanguageIssue.NotInstalled -> PreviewIssue.MissingLanguage
                        LanguageIssue.Unsupported -> PreviewIssue.UnsupportedLanguage
                        LanguageIssue.Mismatch -> PreviewIssue.LanguageMismatch
                        LanguageIssue.Recovered -> null
                    }
                render()
            }
            speech =
                if (decoder == null) {
                    phoneSpeech(context, language, report)
                } else {
                    adaptivePhoneSpeech(context, language.takeUnless { it == "auto" }, onLanguageIssue = report)
                }
            speech?.start(::heard) ?: heard(Heard.Failed)
        } catch (_: Exception) {
            heard(Heard.Failed)
        }
    }

    private fun heard(result: Heard) {
        text.heard(result)
        if (result !is Heard.Partial) closePreview()
        render()
    }

    private fun closePreview() {
        speech?.close()
        speech = null
    }

    private fun record(writer: Recordings.Writer) {
        var local = speech
        var model = pass
        mic.recordTo(writer, { peak ->
            main.post { if (!cancelled) level(peak) }
        }) { frame, count ->
            try {
                local?.write(frame, count)
            } catch (_: Exception) {
                local = null
                main.post { heard(Heard.Failed) }
            }
            try {
                model?.feed(frame, count)
            } catch (_: Exception) {
                model?.close()
                model = null
            }
        }
    }

    private fun render() {
        if (ended || cancelled) return
        val complete = producerDone && text.complete
        val finalText = if (complete) text.finalText else null
        val revision = transcript.update(text.source, finalText ?: text.refined, finished = finalText != null)
        val status =
            when {
                !text.previewIncomplete -> modelStatus
                modelStatus.isEmpty() -> "Preview incomplete"
                else -> "Preview incomplete · $modelStatus"
            }
        display(revision, status)
        if (complete) close()
    }

    fun finish() = mic.stop()

    private var discard = false

    fun cancel(delete: Boolean) {
        if (cancelled || ended) return
        cancelled = true
        discard = delete
        close()
    }

    private fun close() {
        if (ended) return
        mic.close()
        pass?.close()
        closePreview()
        if (!producerDone) return
        ended = true
        main.removeCallbacksAndMessages(null)
        val take = recording
        if (discard && take != null) {
            files.execute {
                val result = runCatching { take.delete() }
                main.post { done(if (result.isSuccess) "Discarded" else "Could not delete recording") }
            }
        } else {
            done(
                when {
                    cancelled -> "Stopped"
                    error != null -> checkNotNull(error)
                    take == null && !text.modelFinal -> "Retry failed · Recording unchanged"
                    text.finalText == null -> "Saved on device · Transcript incomplete"
                    take == null -> "Review"
                    else -> "Saved on device"
                },
            )
        }
    }
}
