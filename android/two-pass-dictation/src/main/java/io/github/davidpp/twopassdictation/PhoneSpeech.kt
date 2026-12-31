package io.github.davidpp.twopassdictation

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.LocaleList
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import kotlin.concurrent.thread

// About 30 seconds of frames while a language model loads. A recognizer further
// behind than that is treated as gone. The recording never waits for it.
private const val BACKLOG = 3_000
private const val FINAL_TIMEOUT_MS = 15_000L
private val END = ByteArray(0)

/** Optional diagnostics for a caller requesting a specific preview language. */
enum class LanguageIssue { NotInstalled, Unsupported, Mismatch, Recovered }

/** Null when this phone can't recognize piped audio locally. Never the default, possibly remote, recognizer. */
fun phoneSpeech(
    context: Context,
    language: String? = null,
    onLanguageIssue: ((LanguageIssue) -> Unit)? = null,
): Speech? =
    if (Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
        PhoneSpeech(context, language, onLanguageIssue)
    } else {
        null
    }

/** Exact locale first, then the same language elsewhere, in the phone's own order. */
internal fun installedLanguage(
    wanted: List<Locale>,
    installed: List<String>,
): String? =
    wanted.firstNotNullOfOrNull { locale ->
        installed.firstOrNull { it.equals(locale.toLanguageTag(), ignoreCase = true) }
            ?: installed.firstOrNull { Locale.forLanguageTag(it).language == locale.language }
    }

/** PhoneMic keeps the microphone. This hears the same samples through a pipe. */
@android.annotation.TargetApi(33)
private class PhoneSpeech(
    private val context: Context,
    private val language: String?,
    private val onLanguageIssue: ((LanguageIssue) -> Unit)?,
) : Speech,
    RecognitionListener {
    private val main = Handler(Looper.getMainLooper())
    private val timeout = Runnable { tell(Heard.Failed) }
    private val frames = ArrayBlockingQueue<ByteArray>(BACKLOG)
    private val phrases = mutableListOf<String>()
    private var phrase = ""
    private var mismatched = false

    @Volatile private var finished = false
    private var hear: ((Heard) -> Unit)? = null
    private var recognizer: SpeechRecognizer? = null
    private var source: ParcelFileDescriptor? = null
    private var sink: ParcelFileDescriptor? = null
    private var feeder: Thread? = null

    @Volatile private var open = true

    override fun start(hear: (Heard) -> Unit) {
        check(main.looper.isCurrentThread)
        check(open && this.hear == null && !finished)
        this.hear = hear
        try {
            connect()
        } catch (_: Exception) {
            tell(Heard.Failed)
        }
    }

    private fun connect() {
        val (read, write) = ParcelFileDescriptor.createPipe()
        source = read
        sink = write
        feeder = thread(name = "Two-Pass Dictation words", isDaemon = true) { feed(write) }
        val local = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        recognizer = local
        local.setRecognitionListener(this)
        val locales =
            language?.let { listOf(Locale.forLanguageTag(it)) }
                ?: LocaleList.getDefault().let { list -> List(list.size()) { list[it] } }
        val first = locales.first().toLanguageTag()
        local.checkRecognitionSupport(
            request(first),
            context.mainExecutor,
            object : RecognitionSupportCallback {
                override fun onSupportResult(support: RecognitionSupport) {
                    val installed = support.installedOnDeviceLanguages
                    val supported = if (installed.isEmpty()) first else installedLanguage(locales, installed)
                    if (supported == null) failLanguage(LanguageIssue.NotInstalled) else listen(supported)
                }

                // Not every service can answer. Listening reports a missing language too.
                override fun onError(error: Int) = listen(first)
            },
        )
    }

    private fun request(language: String) =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .apply {
                if (language.isNotBlank() && onLanguageIssue != null && Build.VERSION.SDK_INT >= 34) {
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                }
            }.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)

    private fun listen(language: String) {
        val local = recognizer ?: return
        val audio = source ?: return
        // The end of the pipe ends the session, not a pause in speech.
        runCatching {
            local.startListening(
                request(language)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audio)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, MIC_RATE)
                    .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE),
            )
        }.onFailure { tell(Heard.Failed) }
    }

    override fun write(
        frame: ShortArray,
        count: Int,
    ) {
        if (!open || finished || count == 0) return
        require(count in 1..frame.size)
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val value = frame[i].toInt()
            bytes[i * 2] = value.toByte()
            bytes[i * 2 + 1] = (value shr 8).toByte()
        }
        if (!frames.offer(bytes)) stalled()
    }

    override fun finish() {
        check(main.looper.isCurrentThread)
        if (!open || finished) return
        finished = true
        main.postDelayed(timeout, FINAL_TIMEOUT_MS)
        if (!frames.offer(END)) tell(Heard.Failed)
    }

    private fun feed(pipe: ParcelFileDescriptor) {
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(pipe).use { output ->
                while (true) {
                    val frame = frames.take()
                    if (frame === END) break
                    output.write(frame)
                    frame.fill(0)
                }
            }
        } catch (_: InterruptedException) {
            // Closed while waiting for the next frame.
        } catch (_: IOException) {
            // Closed while waiting for the recognizer, or it stopped reading.
            stalled()
        }
    }

    private fun stalled() {
        if (!open) return
        open = false
        main.post { tell(Heard.Failed) }
    }

    private fun tell(heard: Heard) {
        val callback = hear ?: return
        if (heard !is Heard.Partial) close()
        callback(heard)
    }

    override fun close() {
        check(main.looper.isCurrentThread)
        main.removeCallbacks(timeout)
        open = false
        hear = null
        val local = recognizer
        recognizer = null
        runCatching { local?.cancel() }
        runCatching { local?.destroy() }
        feeder?.interrupt()
        // Closing either end also releases a write blocked on a full pipe.
        runCatching { source?.close() }
        runCatching { sink?.close() }
        source = null
        sink = null
        feeder = null
        while (true) frames.poll()?.fill(0) ?: break
    }

    private fun best(results: Bundle?) = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()

    private fun words() = (phrases + phrase).filter(String::isNotBlank).joinToString(" ")

    private fun settle(results: Bundle?) {
        phrases.add(best(results))
        phrase = ""
    }

    override fun onReadyForSpeech(params: Bundle?) {
        // The service has its own copy now. Dropping ours lets a dead service break the pipe.
        runCatching { source?.close() }
        source = null
    }

    override fun onPartialResults(partialResults: Bundle?) {
        phrase = best(partialResults)
        tell(Heard.Partial(words()))
    }

    override fun onSegmentResults(segmentResults: Bundle) {
        settle(segmentResults)
        tell(Heard.Partial(words()))
    }

    // A service can stop at a pause even when we requested a piped session.
    // Only an explicit result can settle the last partial, not the end callback.
    private fun complete() {
        tell(if (open && finished && phrase.isBlank()) Heard.Final(words()) else Heard.Failed)
    }

    override fun onEndOfSegmentedSession() = complete()

    override fun onResults(results: Bundle?) {
        settle(results)
        complete()
    }

    private fun failLanguage(issue: LanguageIssue) {
        if (hear == null) return
        onLanguageIssue?.invoke(issue)
        tell(Heard.Failed)
    }

    override fun onLanguageDetection(results: Bundle) {
        if (Build.VERSION.SDK_INT < 34) return
        val expected = language ?: return
        if (onLanguageIssue == null || hear == null) return
        val confidence = results.getInt(SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL)
        if (confidence < SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_CONFIDENT) return
        val tag = results.getString(SpeechRecognizer.DETECTED_LANGUAGE) ?: return
        val detected = Locale.forLanguageTag(tag).language
        // A language guess is not a terminal event. Keep the pipe alive for
        // the next word, even while the host prefers the other transcript.
        if (detected.isBlank()) return
        val different = detected != Locale.forLanguageTag(expected).language
        if (different == mismatched) return
        mismatched = different
        onLanguageIssue.invoke(if (different) LanguageIssue.Mismatch else LanguageIssue.Recovered)
    }

    override fun onError(error: Int) {
        if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) return failLanguage(LanguageIssue.NotInstalled)
        if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED) return failLanguage(LanguageIssue.Unsupported)
        // Silence after the last phrase isn't a failure once the recording has ended.
        val quiet = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
        if (quiet) complete() else tell(Heard.Failed)
    }

    override fun onBeginningOfSpeech() = Unit

    override fun onRmsChanged(rmsdB: Float) = Unit

    override fun onBufferReceived(buffer: ByteArray?) = Unit

    override fun onEndOfSpeech() = Unit

    override fun onEvent(
        eventType: Int,
        params: Bundle?,
    ) = Unit
}
