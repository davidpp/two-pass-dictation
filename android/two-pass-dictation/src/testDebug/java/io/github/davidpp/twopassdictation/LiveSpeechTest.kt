package io.github.davidpp.twopassdictation

import android.os.Looper
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LiveSpeechTest {
    private val updates = mutableListOf<LiveUpdate>()
    private val main = shadowOf(Looper.getMainLooper())
    private val frame = ShortArray(640) { 700 }

    private class Fast : Speech {
        lateinit var result: (Heard) -> Unit
        lateinit var issue: (LanguageIssue) -> Unit
        var closed = false
        var broken = false
        var final: String? = null

        override fun start(hear: (Heard) -> Unit) {
            result = hear
        }

        override fun write(
            frame: ShortArray,
            count: Int,
        ) {
            check(!broken)
        }

        override fun finish() {
            final?.let { result(Heard.Final(it)) }
        }

        override fun close() {
            closed = true
        }
    }

    private val fast = Fast()

    private fun open(engine: DecoderSession? = null): LiveSpeech =
        LiveSpeech({ report -> fast.apply { issue = report } }, engine, 5_000).also {
            it.start(updates::add)
        }

    private fun waitFor(test: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            main.idle()
            if (test()) return
            check(System.nanoTime() < deadline) { "No expected update: $updates" }
            Thread.sleep(5)
        }
    }

    private fun complete() = waitFor { updates.last().outcome != LiveOutcome.Pending }

    private fun audio(take: LiveSpeech) {
        repeat(25) { take.write(frame, frame.size) }
    }

    @Test fun oneVisibleTranscriptRevisesThePrefixAndOnlySettlesAfterFinish() {
        val take = open(DecoderSession { use -> use { "🚀 café opens" } })
        fast.result(Heard.Partial("🚀 café open on moon"))
        repeat(2) { audio(take) }
        waitFor { updates.last().revision.text == "🚀 café opens on moon" }
        val revision = updates.last().revision
        check(revision.text.substring(revision.corrected.single()) == "opens")
        fast.result(Heard.Partial("🚀 café open on moon today"))
        check(updates.last().revision.text == "🚀 café opens on moon today")
        check(updates.all { it.outcome == LiveOutcome.Pending })
        fast.final = "🚀 café open on moon today"
        take.finish()
        complete()
        check(updates.last().revision.text == "🚀 café opens")
        check(updates.last().outcome == LiveOutcome.Refined)
    }

    @Test fun failingDecoderCannotPromoteItsEarlierWords() {
        var runs = 0
        val take =
            open(
                DecoderSession { use ->
                    use {
                        check(runs++ == 0)
                        "earlier"
                    }
                },
            )
        repeat(2) { audio(take) }
        waitFor { updates.last().revision.text == "earlier" }
        audio(take)
        fast.final = "the full transcript"
        take.finish()
        complete()
        check(updates.last().outcome == LiveOutcome.Preview)
        check(updates.last().revision.text == "the full transcript")
        check(updates.last().refinementFailed)
    }

    @Test fun timeoutAllowsCompletedPreviewButNeverLateRefinement() {
        val release = CountDownLatch(1)
        val loading = CountDownLatch(1)
        val done = CountDownLatch(1)
        val take =
            open(
                DecoderSession { use ->
                    try {
                        loading.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        use { "late" }
                    } finally {
                        done.countDown()
                    }
                },
            )
        try {
            audio(take)
            fast.final = "on time"
            take.finish()
            check(loading.await(5, TimeUnit.SECONDS))
            main.idleFor(6, TimeUnit.SECONDS)
            check(updates.last().outcome == LiveOutcome.Preview)
            check(updates.last().revision.text == "on time")
            check(updates.last().refinementFailed)
            release.countDown()
            check(done.await(5, TimeUnit.SECONDS))
            main.idle()
            check(updates.count { it.outcome != LiveOutcome.Pending } == 1)
        } finally {
            release.countDown()
            take.close()
        }
    }

    @Test fun noRecognizersStillRequiresExplicitFinish() {
        val take = LiveSpeech()
        take.start(updates::add)
        audio(take)
        check(!updates.last().available)
        check(updates.last().outcome == LiveOutcome.Pending)
        take.finish()
        check(updates.last().outcome == LiveOutcome.Failed)
    }

    @Test fun earlyFinalNeverBecomesACompleteRecording() {
        val take = open()
        fast.result(Heard.Partial("only the beginning"))
        fast.result(Heard.Final("only the beginning"))
        check(fast.closed && !updates.last().available)
        audio(take)
        take.finish()
        fast.result(Heard.Final("late response"))
        check(updates.last().outcome == LiveOutcome.Failed)
        check(
            updates
                .last()
                .revision.text
                .isEmpty(),
        )
    }

    @Test fun languageMismatchCanRecoverWithoutReopeningThePipe() {
        val take = open()
        fast.result(Heard.Partial("bonjour"))
        fast.issue(LanguageIssue.Mismatch)
        check(
            !fast.closed &&
                updates
                    .last()
                    .revision.text
                    .isEmpty(),
        )
        check(updates.last().revision.issue == PreviewIssue.LanguageMismatch)
        fast.issue(LanguageIssue.Recovered)
        check(updates.last().revision.text == "bonjour")
        fast.final = "bonjour à tous"
        take.finish()
        check(updates.last().outcome == LiveOutcome.Preview)
        check(updates.last().revision.text == "bonjour à tous")
    }

    @Test fun unresolvedMismatchCannotAuthorizeAPreviewFinal() {
        val take = open()
        fast.issue(LanguageIssue.Mismatch)
        fast.final = "not trustworthy"
        take.finish()
        check(updates.last().outcome == LiveOutcome.Failed)
    }

    @Test fun finalAfterFailedWriteIsNotTrustedEvenBeforeMainDrains() {
        val take = open()
        fast.broken = true
        fast.final = "truncated"
        audio(take)
        take.finish()
        main.idle()
        check(updates.last().outcome == LiveOutcome.Failed)
    }

    @Test fun missingNativeRuntimeFallsBackToCompletePreview() {
        val take = open(DecoderSession { throw UnsatisfiedLinkError("missing optional runtime") })
        audio(take)
        fast.final = "complete"
        take.finish()
        complete()
        check(updates.last().outcome == LiveOutcome.Preview)
        check(updates.last().revision.text == "complete")
        check(updates.last().refinementFailed)
    }

    @Test fun refinementOutlivesAnEarlyPreviewAndIsTheOnlyFinal() {
        val take = open(DecoderSession { use -> use { "🚀 café ouvert" } })
        fast.result(Heard.Partial("café"))
        fast.result(Heard.Failed)
        audio(take)
        take.finish()
        complete()
        val last = updates.last()
        check(last.outcome == LiveOutcome.Refined) { updates }
        check(last.revision.text == "🚀 café ouvert")
        check(updates.count { it.outcome != LiveOutcome.Pending } == 1)
        check(last.revision.corrected.isEmpty())
    }

    @Test fun anExplicitEmptyRefinementWinsOverPreviewWords() {
        val take = open(DecoderSession { use -> use { "" } })
        fast.final = "words from the TV"
        audio(take)
        take.finish()
        complete()
        check(updates.last().outcome == LiveOutcome.Refined) { updates }
        check(
            updates
                .last()
                .revision.text
                .isEmpty(),
        )
    }

    @Test fun blockedModelDoesNotBlockCaptureOrLateCancellation() {
        val decoding = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val released = CountDownLatch(1)
        val take =
            open(
                DecoderSession { use ->
                    try {
                        use {
                            decoding.countDown()
                            check(resume.await(10, TimeUnit.SECONDS))
                            "ignored"
                        }
                    } finally {
                        released.countDown()
                    }
                },
            )
        try {
            audio(take)
            take.finish()
            check(decoding.await(5, TimeUnit.SECONDS))
            take.close()
            val count = updates.size
            resume.countDown()
            check(released.await(5, TimeUnit.SECONDS))
            fast.result(Heard.Final("late"))
            main.idleFor(20, TimeUnit.SECONDS)
            check(updates.size == count && fast.closed)
        } finally {
            resume.countDown()
            take.close()
        }
    }

    @Test fun timeoutCannotPromoteAProvisionalPhrase() {
        val take = open()
        fast.result(Heard.Partial("incomplete"))
        take.finish()
        main.idleFor(6, TimeUnit.SECONDS)
        check(updates.last().outcome == LiveOutcome.Failed)
        check(fast.closed)
        take.finish()
        check(updates.count { it.outcome != LiveOutcome.Pending } == 1)
    }
}
