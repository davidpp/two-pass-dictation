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

/** Advisory mismatch/recovery, or a terminal missing/unsupported language. */
enum class LanguageIssue { NotInstalled, Unsupported, Mismatch, Recovered }

/** Null when this phone can't recognize piped audio locally. Never the default, possibly remote, recognizer. */
fun phoneSpeech(
    context: Context,
    language: String? = null,
    onLanguageIssue: ((LanguageIssue) -> Unit)? = null,
): Speech? =
    if (Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
        PhoneSpeech(context, language, onLanguageIssue, adaptive = false, onDetectedLanguage = null)
    } else {
        null
    }

/**
 * Like [phoneSpeech], but also check the detected language against this service.
 * Use with a second pass. A confirmed missing/unsupported language stops only
 * this preview with the corresponding issue and [Heard.Failed]. Otherwise the
 * existing Android mismatch/recovery callbacks remain advisory. [onDetectedLanguage]
 * receives confident device detections on main, even when a refinement tag
 * takes precedence. It need not be supplied and some services never report tags.
 */
fun adaptivePhoneSpeech(
    context: Context,
    language: String? = null,
    onDetectedLanguage: ((String) -> Unit)? = null,
    onLanguageIssue: (LanguageIssue) -> Unit,
): LanguageAwareSpeech? =
    if (Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
        PhoneSpeech(context, language, onLanguageIssue, adaptive = true, onDetectedLanguage = onDetectedLanguage)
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
    private val adaptive: Boolean,
    private val onDetectedLanguage: ((String) -> Unit)?,
) : LanguageAwareSpeech,
    RecognitionListener {
    private val main = Handler(Looper.getMainLooper())
    private val timeout = Runnable { tell(Heard.Failed) }
    private val frames = ArrayBlockingQueue<ByteArray>(BACKLOG)
    private val phrases = mutableListOf<String>()
    private var phrase = ""
    private var mismatched = false
    private var listening: String? = null
    private var signals = LanguageSignals()
    private var checkedTag: String? = null
    private var probe = 0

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
                    val supported = installedLanguage(locales, installed)
                    when {
                        supported != null -> listen(supported)
                        support.availability(first).canTry -> listen(first)
                        else -> failLanguage(LanguageIssue.NotInstalled)
                    }
                }

                // Not every service can answer. Listening reports a missing language too.
                override fun onError(error: Int) {
                    val issue = languageError(error)
                    if (issue == null) listen(first) else failLanguage(issue)
                }
            },
        )
    }

    private fun RecognitionSupport.availability(tag: String): LanguageSupport {
        val wanted = listOf(Locale.forLanguageTag(tag))
        return when {
            installedLanguage(wanted, installedOnDeviceLanguages) != null -> LanguageSupport.Available
            installedOnDeviceLanguages.any { languageTag(it) != null } -> LanguageSupport.NotInstalled
            installedLanguage(wanted, pendingOnDeviceLanguages + supportedOnDeviceLanguages) != null -> LanguageSupport.NotInstalled
            else -> LanguageSupport.Unknown
        }
    }

    private fun languageError(error: Int): LanguageIssue? =
        when (error) {
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> LanguageIssue.NotInstalled
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> LanguageIssue.Unsupported
            else -> null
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
        listening = language
        checkLanguage()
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
        if (!adaptive && language == null) return
        if (onLanguageIssue == null || hear == null) return
        val confidence = results.getInt(SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL)
        if (confidence < SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_CONFIDENT) return
        val tag = languageTag(results.getString(SpeechRecognizer.DETECTED_LANGUAGE)) ?: return
        signals = signals.copy(preview = tag)
        onDetectedLanguage?.invoke(tag)
        checkLanguage()
    }

    override fun refinementLanguage(tag: String?) {
        check(main.looper.isCurrentThread)
        if (!adaptive || hear == null) return
        val detected = if (tag == null) null else languageTag(tag) ?: return
        signals = signals.copy(refinement = detected)
        checkLanguage()
    }

    private fun checkLanguage() {
        val local = recognizer ?: return
        val active = listening ?: return
        val tag = signals.language
        val detected = tag?.let { Locale.forLanguageTag(it).language }
        val different = detected != null && detected != Locale.forLanguageTag(active).language
        // Preserve Android's existing advisory mismatch. A backend tag alone
        // isn't proof that the local engine can't handle that language.
        val mismatch = different && signals.preview?.let { Locale.forLanguageTag(it).language } == detected
        if (mismatch != mismatched) {
            mismatched = mismatch
            onLanguageIssue?.invoke(if (mismatch) LanguageIssue.Mismatch else LanguageIssue.Recovered)
        }
        if (!adaptive || checkedTag == tag || hear == null || signals.language != tag) return
        checkedTag = tag
        val current = ++probe
        if (!different) return

        // Support is scoped to the request. An English query might list only
        // English, so ask about French before treating its absence as evidence.
        val callback =
            object : RecognitionSupportCallback {
                override fun onSupportResult(support: RecognitionSupport) {
                    if (!support.availability(tag).canTry) {
                        onError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
                    }
                }

                override fun onError(error: Int) {
                    if (probe == current && recognizer === local) languageError(error)?.let(::failLanguage)
                }
            }
        try {
            local.checkRecognitionSupport(request(tag), context.mainExecutor, callback)
        } catch (_: RuntimeException) {
            // A service that can't answer has unknown support.
        }
    }

    override fun onError(error: Int) {
        languageError(error)?.let { return failLanguage(it) }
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
