package io.github.davidpp.twopassdictation

import android.os.Bundle
import android.os.LocaleList
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.util.Locale

/** What Two-Pass Dictation asks of Android's recognizer. Whether a real service accepts it needs a phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class PhoneSpeechTest {
    private val heard = mutableListOf<String>()

    @Before fun language() = LocaleList.setDefault(LocaleList.forLanguageTags("en-CA,fr-CA"))

    private fun open(): Speech {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        val speech = checkNotNull(phoneSpeech(RuntimeEnvironment.getApplication()))
        speech.start {
            heard.add(
                when (it) {
                    is Heard.Partial -> "partial: ${it.text}"
                    is Heard.Final -> "final: ${it.text}"
                    Heard.Failed -> "failed"
                },
            )
        }
        return speech
    }

    private fun recognizer() = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())

    private fun installed(vararg languages: String) {
        val support = RecognitionSupport.Builder().setInstalledOnDeviceLanguages(languages.toList()).build()
        recognizer().triggerSupportResult(support)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun words(text: String) =
        Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
        }

    @Test fun finishTimesOutExactlyOnceWithoutServiceResponse() {
        val speech = open()
        speech.finish()
        speech.finish()
        shadowOf(Looper.getMainLooper()).idleFor(16, java.util.concurrent.TimeUnit.SECONDS)
        (speech as RecognitionListener).onResults(words("late"))
        check(heard == listOf("failed"))
    }

    @Test fun failedFrameObserverIsDetachedWithoutStoppingLevelUpdates() {
        var frames = 0
        var levels = 0
        val observers =
            CaptureObservers({ levels++ }) { _, _ ->
                frames++
                error("preview failed")
            }
        repeat(3) {
            observers.frame(shortArrayOf(1), 1)
            observers.level(0.5f)
        }
        check(frames == 1 && levels == 3)
    }

    @Test fun missingPermissionFailsBeforeOpeningTheMic() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).denyPermissions(android.Manifest.permission.RECORD_AUDIO)
        PhoneMic(context).use { mic ->
            val failure =
                assertThrows(MicFailure::class.java) {
                    mic.record({ error("started without permission") }, {}, { _, _ -> })
                }
            check(failure.messageForUser.contains("Allow microphone"))
        }
    }

    @Test fun terminalErrorStopsThePreviewAndIgnoresLateInput() {
        val speech = open()
        installed("en-CA")
        val service = speech as RecognitionListener
        service.onError(SpeechRecognizer.ERROR_AUDIO)
        speech.write(shortArrayOf(1), 1)
        speech.finish()
        service.onResults(words("late"))
        check(heard == listOf("failed"))
    }

    @Test
    @Config(sdk = [31, 32])
    fun android12CannotSupplyPipedAudio() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        check(phoneSpeech(RuntimeEnvironment.getApplication()) == null)
        check(ShadowSpeechRecognizer.getLatestSpeechRecognizer() == null)
    }

    @Test fun onlyTheOnDeviceRecognizerIsUsed() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false)
        check(phoneSpeech(RuntimeEnvironment.getApplication()) == null)
        check(ShadowSpeechRecognizer.getLatestSpeechRecognizer() == null)
    }

    @Test fun anInstalledVariantOfAPhoneLanguageIsEnough() {
        val wanted = listOf(Locale.CANADA, Locale.CANADA_FRENCH)
        check(installedLanguage(wanted, listOf("en-US", "en-ca")) == "en-ca")
        check(installedLanguage(wanted, listOf("fr-CA", "en-US")) == "en-US")
        check(installedLanguage(wanted, listOf("de-DE", "fr-FR")) == "fr-FR")
        check(installedLanguage(wanted, listOf("de-DE")) == null)

        val speech = open()
        installed("de-DE")
        check(heard == listOf("failed") && recognizer().lastRecognizerIntent == null)
        speech.close()
    }

    @Test fun requestedFrenchCannotFallBackToEnglish() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        val issues = mutableListOf<LanguageIssue>()
        val speech = checkNotNull(phoneSpeech(RuntimeEnvironment.getApplication(), "fr-CA") { issues.add(it) })
        speech.start { check(it == Heard.Failed) }
        installed("en-CA")
        check(issues == listOf(LanguageIssue.NotInstalled))
        check(recognizer().lastRecognizerIntent == null)
        speech.close()
    }

    @Test fun frenchAcceptsRegionalVariantsAndOnlyRejectsConfidentMismatches() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        val issues = mutableListOf<LanguageIssue>()
        val speech = checkNotNull(phoneSpeech(RuntimeEnvironment.getApplication(), "fr-CA") { issues.add(it) })
        speech.start { heard.add((it as Heard.Partial).text) }
        installed("en-US", "fr-FR")
        val intent = recognizer().lastRecognizerIntent
        check(intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE) == "fr-FR")
        check(intent.getBooleanExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, false))

        fun detect(
            tag: String,
            confidence: Int,
        ) = (speech as RecognitionListener).onLanguageDetection(
            Bundle().apply {
                putString(SpeechRecognizer.DETECTED_LANGUAGE, tag)
                putInt(SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL, confidence)
            },
        )
        detect("fr-FR", SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_CONFIDENT)
        detect("en-CA", SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_UNKNOWN)
        check(issues.isEmpty())
        detect("en-US", SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_HIGHLY_CONFIDENT)
        (speech as RecognitionListener).onPartialResults(words("Salut"))
        detect("fr-CA", SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_CONFIDENT)
        speech.onPartialResults(words("Salut Pluton"))
        check(heard == listOf("Salut", "Salut Pluton"))
        speech.close()
        detect("en-US", SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_CONFIDENT)
        check(issues == listOf(LanguageIssue.Mismatch, LanguageIssue.Recovered))
    }

    private val issues = mutableListOf<LanguageIssue>()

    private val detected = mutableListOf<String>()

    private fun adaptive(): LanguageAwareSpeech {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        val speech =
            checkNotNull(
                adaptivePhoneSpeech(RuntimeEnvironment.getApplication(), onDetectedLanguage = { detected.add(it) }) { issues.add(it) },
            )
        speech.start {
            heard.add(
                when (it) {
                    is Heard.Partial -> it.text
                    is Heard.Final -> "final: ${it.text}"
                    Heard.Failed -> "failed"
                },
            )
        }
        return speech
    }

    private fun RecognitionListener.detect(
        tag: String,
        confidence: Int = SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_CONFIDENT,
    ) = onLanguageDetection(
        Bundle().apply {
            putString(SpeechRecognizer.DETECTED_LANGUAGE, tag)
            putInt(SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL, confidence)
        },
    )

    @Test
    @Config(sdk = [33, 35])
    fun backendDetectionBeforeStartupCanRetireOnlyThePreview() {
        val speech = adaptive()
        speech.refinementLanguage("fr-CA")
        installed("en-US")
        check(issues.isEmpty())
        val service = speech as RecognitionListener
        service.onPartialResults(words("Un café and"))
        installed("en-US")
        check(issues == listOf(LanguageIssue.NotInstalled))
        speech.write(shortArrayOf(321), 1)
        speech.finish()
        speech.refinementLanguage("en")
        service.onPartialResults(words("late"))
        service.onResults(words("late"))
        check(heard == listOf("Un café and", "failed"))
    }

    @Test fun androidOnlyDetectionNeedsConfidenceAndCanRecoverBeforeSupportArrives() {
        val speech = adaptive()
        installed("en-US")
        val service = speech as RecognitionListener
        service.detect("fr", SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_NOT_CONFIDENT)
        service.detect("und")
        check(issues.isEmpty() && detected.isEmpty())
        service.detect("fr-CA")
        check(issues == listOf(LanguageIssue.Mismatch))
        service.detect("en-GB")
        installed("en-US") // stale negative answer for French
        service.onPartialResults(words("back"))
        check(issues == listOf(LanguageIssue.Mismatch, LanguageIssue.Recovered))
        check(heard == listOf("back"))
        check(detected == listOf("fr-CA", "en-GB"))
        service.detect("fr")
        recognizer().triggerSupportError(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
        shadowOf(Looper.getMainLooper()).idle()
        check(issues.takeLast(2) == listOf(LanguageIssue.Mismatch, LanguageIssue.Unsupported))
        check(heard.last() == "failed")
    }

    @Test fun uncertainSupportOrAnInstalledVariantCannotDisableThePreview() {
        val speech = adaptive()
        installed("en-US")
        speech.refinementLanguage("fr-CA")
        installed("fr-FR")
        speech.refinementLanguage("de")
        installed()
        speech.refinementLanguage("ja")
        recognizer().triggerSupportError(SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT)
        shadowOf(Looper.getMainLooper()).idle()
        speech.finish()
        (speech as RecognitionListener).onResults(words("🚀 café"))
        check(issues.isEmpty() && heard == listOf("final: 🚀 café"))
    }

    @Test fun currentBackendDetectionWinsAndWithdrawalRestoresDeviceEvidence() {
        val speech = adaptive()
        installed("en-US")
        speech.refinementLanguage("en")
        (speech as RecognitionListener).detect("fr-CA")
        check(issues.isEmpty() && detected == listOf("fr-CA"))
        speech.refinementLanguage(null)
        check(issues == listOf(LanguageIssue.Mismatch))
        recognizer().triggerSupportResult(RecognitionSupport.Builder().setPendingOnDeviceLanguages(listOf("fr-FR")).build())
        shadowOf(Looper.getMainLooper()).idle()
        check(issues.last() == LanguageIssue.NotInstalled && heard == listOf("failed"))
    }

    @Test fun cancelledProbeAndInvalidTagsCannotFailThePreview() {
        val speech = adaptive()
        installed("en-CA")
        speech.refinementLanguage("fr")
        speech.refinementLanguage(null)
        for (invalid in listOf("auto", "und", "", "fr-!", "en-US")) speech.refinementLanguage(invalid)
        installed("en-CA")
        check(issues.isEmpty() && heard.isEmpty())
        speech.refinementLanguage("ja")
        speech.close()
        installed("en-CA")
        check(issues.isEmpty() && heard.isEmpty())
    }

    @Test fun downloadableIsNotInstalledEvenWithAnEmptyInventory() {
        adaptive()
        recognizer().triggerSupportResult(RecognitionSupport.Builder().setSupportedOnDeviceLanguages(listOf("en-GB")).build())
        shadowOf(Looper.getMainLooper()).idle()
        check(issues == listOf(LanguageIssue.NotInstalled) && heard == listOf("failed"))
        check(recognizer().lastRecognizerIntent == null)
    }

    @Test fun theRecognizerHearsTheSameSamplesUntilTheRecordingEnds() {
        val speech = open()
        speech.write(shortArrayOf(1, -2, 99), 2) // Before the recognizer is ready.
        installed("en-US")
        val intent = recognizer().lastRecognizerIntent
        check(intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE) == "en-US")
        check(intent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false))
        check(intent.getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION) == RecognizerIntent.EXTRA_AUDIO_SOURCE)
        check(intent.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 0) == 16_000)
        check(intent.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 0) == 1)
        val pipe =
            checkNotNull(
                intent.getParcelableExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, ParcelFileDescriptor::class.java),
            )
        speech.write(shortArrayOf(256), 1)
        speech.finish()
        val expected = byteArrayOf(1, 0, -2, -1, 0, 1)
        val received = ByteArray(expected.size)
        ParcelFileDescriptor.AutoCloseInputStream(pipe).use { input ->
            var size = 0
            val deadline = System.nanoTime() + 5_000_000_000
            while (size < received.size) {
                size += maxOf(0, input.read(received, size, received.size - size))
                check(System.nanoTime() < deadline)
            }
        }
        check(received.contentEquals(expected)) { received.toList() }
        speech.close()
    }

    @Test fun phrasesJoinAcrossPausesAndNothingArrivesAfterClose() {
        val speech = open()
        installed("en-CA")
        val service = speech as RecognitionListener
        service.onPartialResults(words("Paint"))
        service.onSegmentResults(words("Paint Mars."))
        service.onPartialResults(words("Then Saturn"))
        service.onSegmentResults(words("Then Saturn."))
        speech.finish()
        service.onEndOfSegmentedSession()
        check(
            heard ==
                listOf(
                    "partial: Paint",
                    "partial: Paint Mars.",
                    "partial: Paint Mars. Then Saturn",
                    "partial: Paint Mars. Then Saturn.",
                    "final: Paint Mars. Then Saturn.",
                ),
        ) { heard }
        speech.close()
        heard.clear()
        service.onPartialResults(words("Late"))
        service.onResults(words("Late"))
        service.onError(SpeechRecognizer.ERROR_SERVER_DISCONNECTED)
        check(heard.isEmpty())
    }

    @Test fun resultsAtTheFirstPauseCannotFinalizeALongerRecording() {
        val speech = open()
        installed("en-CA")
        val service = speech as RecognitionListener
        speech.write(shortArrayOf(1, 2), 2)
        service.onPartialResults(words("Paint"))
        service.onResults(words("Paint Mars."))
        speech.write(shortArrayOf(3, 4), 2)
        speech.finish()
        service.onResults(words("Late"))
        check(heard == listOf("partial: Paint", "failed")) { heard }
    }

    @Test fun segmentedEndBeforeFinishIsIncompleteEvenAfterASettledPhrase() {
        val speech = open()
        installed("en-CA")
        val service = speech as RecognitionListener
        service.onSegmentResults(words("Paint Mars."))
        service.onEndOfSegmentedSession()
        speech.finish()
        check(heard == listOf("partial: Paint Mars.", "failed")) { heard }
    }

    @Test fun segmentedEndCannotConfirmAPendingPartial() {
        val speech = open()
        installed("en-CA")
        val service = speech as RecognitionListener
        service.onSegmentResults(words("Paint Mars."))
        service.onPartialResults(words("Then Saturn"))
        speech.finish()
        service.onEndOfSegmentedSession()
        check(heard == listOf("partial: Paint Mars.", "partial: Paint Mars. Then Saturn", "failed")) { heard }
    }

    @Test fun resultsAfterFinishCanReplaceAPartialEvenWithSilence() {
        val speech = open()
        installed("en-CA")
        val service = speech as RecognitionListener
        service.onPartialResults(words("Paint"))
        speech.finish()
        service.onResults(words(""))
        check(heard == listOf("partial: Paint", "final: ")) { heard }
    }

    @Test fun silenceOnlyCountsAsAnAnswerOnceTheRecordingHasEnded() {
        val early = open()
        installed("en-CA")
        (early as RecognitionListener).onError(SpeechRecognizer.ERROR_NO_MATCH)
        check(heard == listOf("failed"))
        early.close()

        heard.clear()
        val late = open()
        installed("en-CA")
        val service = late as RecognitionListener
        service.onSegmentResults(words("Paint Mars."))
        late.finish()
        service.onError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        check(heard.last() == "final: Paint Mars.")
        late.close()
    }
}
