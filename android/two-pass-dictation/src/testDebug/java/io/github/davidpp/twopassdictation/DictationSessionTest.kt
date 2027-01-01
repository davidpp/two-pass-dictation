package io.github.davidpp.twopassdictation

import android.os.Looper
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.OutputStream
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DictationSessionTest {
    @get:Rule val folder = TemporaryFolder()
    private val main = shadowOf(Looper.getMainLooper())
    private val results = mutableListOf<DictationResult>()
    private val tasks = ArrayDeque<Runnable>()
    private val worker = Executor { tasks.addLast(it) }
    private val clip =
        object : AudioClip {
            override var size = 4

            override fun writeTo(output: OutputStream) = output.write(byteArrayOf(1, 0, 2, 0))

            override fun close() {
                size = 0
            }
        }
    private var interrupted = false
    private var stopped = false
    private var closed = false
    private var answer = "hello"
    private val mic =
        object : Mic {
            override fun stop() {
                stopped = true
            }

            override fun close() {
                closed = true
            }

            override fun record(
                ready: () -> Unit,
                level: (Float) -> Unit,
                heard: (ShortArray, Int) -> Unit,
            ): AudioClip {
                ready()
                level(0.5f)
                heard(shortArrayOf(1, 2, 3), 2)
                if (interrupted) throw MicFailure("interrupted")
                return clip
            }
        }
    private val recognizer =
        object : Speech {
            lateinit var send: (Heard) -> Unit

            override fun start(hear: (Heard) -> Unit) {
                send = hear
            }

            override fun write(
                frame: ShortArray,
                count: Int,
            ) {}

            override fun finish() = send(Heard.Final(answer))

            override fun close() {}
        }

    private fun start(
        speech: LiveSpeech = LiveSpeech({ recognizer }),
        store: Recordings? = null,
    ) = DictationSession(mic, speech, worker, store, "fr").also {
        it.start(update = { event -> check(event.outcome == LiveOutcome.Pending) }, done = results::add)
    }

    private fun finish(session: DictationSession): DictationResult {
        session.finish()
        session.finish()
        check(stopped && results.isEmpty())
        tasks.removeFirst().run()
        main.idle()
        check(closed)
        return results.single()
    }

    @Test fun validEmptyFinalIsNotARecognitionFailure() {
        answer = ""
        val result = finish(start())
        check(result.outcome == LiveOutcome.Preview && result.revision?.text == "")
        check(result.clip === clip && clip.size == 4)
        result.clip?.close()
    }

    @Test fun shortObserverCannotFinalizeLongRecording() {
        clip.size = 9_600_000
        val result = finish(start())
        check(result.outcome == LiveOutcome.Failed && result.revision == null)
        check(result.clip?.size == 9_600_000 && result.error != null)
    }

    @Test fun unavailableRecognitionReturnsAudioAndOptionalRecording() {
        val store = Recordings(folder.root)
        val result = finish(start(LiveSpeech(), store))
        check(result.outcome == LiveOutcome.Failed && result.clip === clip)
        check(result.recording?.id == store.saved().single().id)
        check(result.recording?.byteCount == 4L)
    }

    @Test fun interruptedCaptureKeepsSavedFramesWithoutFinalizing() {
        interrupted = true
        val result = finish(start(store = Recordings(folder.root)))
        check(result.error is MicFailure && result.revision == null && result.clip == null)
        check(result.recording?.byteCount == 4L)
    }

    @Test fun cancellationDisposesClipEvenWhenMainCompletionAlreadyQueued() {
        val session = start()
        session.finish()
        tasks.removeFirst().run()
        session.close()
        main.idle()
        check(clip.size == 0 && results.isEmpty() && closed)
    }

    @Test fun prematureReturnNeverBecomesSuccessfulWhenStopRacesMainCallback() {
        val session = start()
        tasks.removeFirst().run()
        session.finish()
        main.idle()
        check(results.single().outcome == LiveOutcome.Failed && results.single().clip === clip)
    }
}
