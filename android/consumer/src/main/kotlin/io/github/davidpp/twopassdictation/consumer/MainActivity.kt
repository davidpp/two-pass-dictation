package io.github.davidpp.twopassdictation.consumer

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import io.github.davidpp.twopassdictation.Pass
import io.github.davidpp.twopassdictation.Preview
import io.github.davidpp.twopassdictation.Transcript
import kotlin.concurrent.thread

/** Synthetic inputs only. Both JNI entry points must survive shrinking. */
class MainActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val output = TextView(this)
        setContentView(output)
        thread {
            val take = Transcript()
            val fast = Preview.Words("🚀 café open on moon")
            check(take.update(fast, "", false).text == fast.text)
            val next = take.update(fast, "🚀 café opens", false)
            check(next.text == "🚀 café opens on moon")
            check(next.text.substring(next.corrected.single()) == "opens")

            var final: String? = null
            val decoder = { samples: ShortArray ->
                check(samples.isNotEmpty())
                "🚀 café opens on 🌕"
            }
            val pass = Pass(decoder) { text, done -> if (done) final = text }
            val frame = ShortArray(640) { 900 }
            repeat(25) { pass.feed(frame, frame.size) }
            pass.finish()
            pass.run()
            val last = take.update(fast, checkNotNull(final), true)
            check(last.text == "🚀 café opens on 🌕")
            runOnUiThread { output.text = "Passed: " + last.text }
        }
    }
}
