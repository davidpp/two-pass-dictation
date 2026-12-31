package io.github.davidpp.twopassdictation.consumer

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import io.github.davidpp.twopassdictation.DecoderSession
import io.github.davidpp.twopassdictation.LiveOutcome
import io.github.davidpp.twopassdictation.LiveSpeech
import io.github.davidpp.twopassdictation.Preview
import io.github.davidpp.twopassdictation.Transcript

/** Synthetic inputs only. Both JNI entry points must survive shrinking. */
class MainActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val output = TextView(this)
        setContentView(output)
        // Synthetic take, so no microphone, model or speech service is needed.
        val live = LiveSpeech(decoder = DecoderSession { use -> use { "🚀 café opens on 🌕" } })
        live.start { update ->
            if (update.outcome == LiveOutcome.Pending) return@start
            check(update.outcome == LiveOutcome.Refined)
            val take = Transcript()
            val fast = Preview.Words("🚀 café open on moon")
            check(take.update(fast, "", false).text == fast.text)
            val next = take.update(fast, "🚀 café opens", false)
            check(next.text == "🚀 café opens on moon")
            check(next.text.substring(next.corrected.single()) == "opens")

            val last = take.update(fast, update.revision.text, true)
            check(last.text == "🚀 café opens on 🌕")
            output.text = "Passed: " + last.text
        }
        val frame = ShortArray(640) { 900 }
        repeat(25) { live.write(frame, frame.size) }
        live.finish()
    }
}
