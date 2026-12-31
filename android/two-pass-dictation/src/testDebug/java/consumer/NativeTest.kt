package consumer

import io.github.davidpp.twopassdictation.Pass
import io.github.davidpp.twopassdictation.Preview
import io.github.davidpp.twopassdictation.PreviewIssue
import io.github.davidpp.twopassdictation.Recordings
import io.github.davidpp.twopassdictation.Transcript
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class NativeTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun utf16CorrectionsAndFrozenFinal() {
        val take = Transcript()
        val preview = Preview.Words("🚀 café open on moon")
        check(take.update(preview, "", false).text == preview.text)
        val revision = take.update(preview, "🚀 café opens", false)
        check(revision.text == "🚀 café opens on moon")
        check(revision.text.substring(revision.corrected.single()) == "opens")
        val final = take.update(preview, "  🚀 café opens on 🌕 ", true)
        check(final.text == "🚀 café opens on 🌕")
        check(final.text.substring(final.corrected.single()) == "🌕")
        check(take.update(Preview.Words("late"), "", true) === final)
    }

    @Test
    fun fallbackRecoversWithoutLightingUpWholeSource() {
        val take = Transcript()
        val missing = Preview.Unavailable(PreviewIssue.MissingLanguage)
        check(take.update(missing, "test", false).issue == PreviewIssue.MissingLanguage)
        val preview = Preview.Words("red dawn")
        check(take.update(preview, "blue sky", false).issue == PreviewIssue.NoAlignment)
        val recovered = take.update(preview, "Red", false)
        check(recovered.text == "Red dawn" && recovered.issue == null && recovered.corrected.isEmpty())
        check(take.update(preview, "", true).text.isEmpty())
    }

    @Test(timeout = 5000)
    fun copiesLiveFramesDrainsFullQueueAndRunsOnlyOnce() {
        val revisions = mutableListOf<Pair<String, Boolean>>()
        val pass =
            Pass({
                check(it.first() == 900.toShort())
                "cloud ☁️"
            }) { text, final -> revisions.add(text to final) }
        val samples = ShortArray(320) { 900 }
        pass.feed(samples, 0)
        repeat(750) { pass.feed(samples, samples.size) }
        samples.fill(0)
        pass.finish()
        pass.finish()
        pass.run()
        check(revisions.last() == ("cloud ☁️" to true))
        check(revisions.count { it.second } == 1)
        assertThrows(IllegalStateException::class.java) { pass.run() }
    }

    @Test(timeout = 5000)
    fun overflowFailsOnInferenceWorkerNotProducer() {
        val pass = Pass({ error("late decode") }) { _, _ -> error("late result") }
        repeat(1000) { pass.feed(shortArrayOf(7), 1) }
        pass.finish()
        val error = assertThrows(IllegalStateException::class.java) { pass.run() }
        check(error.message == "Speech recognition fell behind")
    }

    @Test(timeout = 5000)
    fun cancellationDuringDecodeSuppressesResult() {
        lateinit var pass: Pass
        pass =
            Pass({
                pass.close()
                "discard"
            }) { _, _ -> error("late result") }
        pass.feed(ShortArray(3200) { 500 }, 3200)
        pass.finish()
        pass.run()
    }

    @Test(timeout = 5000)
    fun decoderFailurePropagatesAndReleasesReplay() {
        val saved = Recordings(temp.newFolder()).begin("en")
        saved.use {
            val frame = ShortArray(640) { 900 }
            repeat(2000) { saved.append(frame, frame.size) }
        }
        val failure = IllegalArgumentException("decoder stopped")
        val pass = Pass({ throw failure }) { _, _ -> error("unexpected result") }
        val replay = FutureTask { pass.replay(saved.recording) }
        thread(isDaemon = true) { replay.run() }
        try {
            check(assertThrows(IllegalArgumentException::class.java) { pass.run() } === failure)
            replay.get(2, TimeUnit.SECONDS)
        } finally {
            pass.close()
        }
    }

    @Test(timeout = 5000)
    fun cancellationReleasesReplayEvenWithoutAnInferenceWorker() {
        val saved = Recordings(temp.newFolder()).begin("en")
        saved.use { writer ->
            val frame = ShortArray(640)
            repeat(1000) { writer.append(frame, frame.size) }
        }
        val pass = Pass({ error("late decode") }) { _, _ -> error("late result") }
        val replay = FutureTask { pass.replay(saved.recording) }
        val producer = thread(isDaemon = true) { replay.run() }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (producer.state != Thread.State.WAITING) {
                check(producer.isAlive && System.nanoTime() < deadline)
                Thread.sleep(1)
            }
        } finally {
            pass.close()
        }
        replay.get(2, TimeUnit.SECONDS)
        pass.run()
    }

    @Test(timeout = 5000)
    fun unreadableRecordingCancelsWorker() {
        val saved = Recordings(temp.newFolder()).begin("en")
        saved.close()
        val pass = Pass({ error("late decode") }) { _, _ -> error("late result") }
        assertThrows(java.io.IOException::class.java) { pass.replay(saved.recording) }
        pass.run()
    }
}
