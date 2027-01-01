package io.github.davidpp.twopassdictation.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.text.Spannable
import android.text.SpannableString
import android.text.style.UnderlineSpan
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import io.github.davidpp.twopassdictation.PreviewIssue
import io.github.davidpp.twopassdictation.Recordings
import io.github.davidpp.twopassdictation.Revision
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

private const val AUDIO = Manifest.permission.RECORD_AUDIO
private const val REQUEST_MIC = 1
private const val EXPORT = 2
private const val INK = 0xff102e32.toInt()
private const val ACCENT = 0xff00685e.toInt()

class MainActivity : Activity() {
    private val store by lazy { Recordings(noBackupFilesDir.resolve("recordings")) }
    private var current: Take? = null
    private var playing: AtomicBoolean? = null
    private var exporting: String? = null
    private var language = "en"
    private var busy = false
    private lateinit var record: Button
    private lateinit var cancel: Button
    private lateinit var locale: Button
    private lateinit var status: TextView
    private lateinit var engines: TextView
    private lateinit var words: TextView
    private lateinit var saved: LinearLayout
    private lateinit var meter: ProgressBar
    private lateinit var scroll: ScrollView

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun LinearLayout.label(
        value: String,
        size: Float,
    ) = TextView(context).also {
        it.textSize = size
        it.text = value
        it.setTextColor(INK)
        it.setPadding(0, dp(8), 0, dp(8))
        addView(it)
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun LinearLayout.action(
        title: String,
        click: () -> Unit,
    ) = Button(context).also {
        it.isAllCaps = false
        it.text = title
        it.setOnClickListener { click() }
        addView(it)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        exporting = state?.getString("export")
        val page = column()
        page.setBackgroundColor(0xfff5f8f6.toInt())
        page.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(safe.left + dp(20), safe.top + dp(12), safe.right + dp(20), safe.bottom)
            insets
        }
        page.label(getString(R.string.app_name), 30f).setTypeface(null, Typeface.BOLD)
        status = page.label("Ready · Audio stays here until you export", 16f)
        val controls = LinearLayout(this)
        page.addView(controls)
        record = controls.action(getString(R.string.record)) { toggle() }
        record.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        record.setTextColor(0xffffffff.toInt())
        record.backgroundTintList = ColorStateList.valueOf(ACCENT)
        locale =
            controls.action("English") {
                language =
                    when (language) {
                        "en" -> "fr"
                        "fr" -> if (decoder != null) "auto" else "en"
                        else -> "en"
                    }
                locale.text =
                    when (language) {
                        "fr" -> "French"
                        "auto" -> "Auto"
                        else -> "English"
                    }
            }
        cancel = controls.action("Discard") { stop(delete = true) }
        cancel.visibility = View.GONE
        meter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        meter.progressTintList = ColorStateList.valueOf(ACCENT)
        page.addView(meter)
        scroll = ScrollView(this)
        page.addView(scroll)
        val body = column()
        scroll.addView(body)
        engines = body.label(if (decoder == null) "On-device preview when available" else "On-device preview + Nano", 15f)
        engines.setTextColor(ACCENT)
        words = body.label("", 22f)
        words.setLineSpacing(0f, 1.12f)
        saved = column()
        body.addView(saved)
        setContentView(page)
        list()
    }

    private fun toggle() {
        val take = current
        when {
            playing != null -> {
                playing?.set(true)
            }

            take != null -> {
                take.finish()
                status.text = getString(R.string.finishing)
                record.isEnabled = false
            }

            checkSelfPermission(AUDIO) == PackageManager.PERMISSION_GRANTED -> {
                start(null)
            }

            else -> {
                requestPermissions(arrayOf(AUDIO), REQUEST_MIC)
            }
        }
    }

    override fun onRequestPermissionsResult(
        code: Int,
        permissions: Array<out String>,
        grants: IntArray,
    ) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code != REQUEST_MIC) return
        if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            status.text = getString(R.string.permission_granted)
        } else {
            status.text = getString(R.string.permission_denied)
        }
    }

    private fun start(retry: Recordings.Recording?) {
        busy(if (retry == null) "Recording" else "Transcribing saved audio")
        record.text = if (retry == null) "Finish" else "Retry"
        record.isEnabled = retry == null
        cancel.text = if (retry == null) "Discard" else "Cancel"
        cancel.visibility = View.VISIBLE
        words.text = ""
        current =
            Take(applicationContext, store, retry?.language ?: language, { peak ->
                meter.progress = (100 * sqrt(peak)).toInt()
            }, ::display, ::idle)
        current?.start(retry)
    }

    private fun display(
        revision: Revision,
        model: String,
    ) {
        val preview =
            when (revision.issue) {
                PreviewIssue.MissingLanguage -> "Install a local language pack for preview"
                PreviewIssue.UnsupportedLanguage -> "Preview language unsupported"
                PreviewIssue.LanguageMismatch -> "Preview language mismatch"
                PreviewIssue.NoAlignment -> "Sources disagree · Showing refinement"
                PreviewIssue.Unavailable -> "No local preview"
                null -> "On-device preview"
            }
        engines.text = listOf(preview, model).filter { it.isNotBlank() }.joinToString("  /  ")
        words.text =
            SpannableString(revision.text).apply {
                for (range in revision.corrected) {
                    setSpan(UnderlineSpan(), range.first, range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        if (current != null) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun stop(delete: Boolean) {
        playing?.set(true)
        if (current == null) return
        record.isEnabled = false
        cancel.isEnabled = false
        words.text = ""
        engines.text = ""
        current?.cancel(delete)
    }

    override fun onPause() {
        stop(delete = false)
        super.onPause()
    }

    private fun busy(message: String) {
        busy = true
        status.text = message
        saved.visibility = View.GONE
        locale.visibility = View.GONE
        record.isEnabled = false
        scroll.scrollTo(0, 0)
    }

    private fun idle(message: String) {
        if (isDestroyed) return
        current = null
        busy = false
        playing = null
        status.text = message
        meter.progress = 0
        record.text = getString(R.string.record)
        record.isEnabled = true
        cancel.visibility = View.GONE
        cancel.isEnabled = true
        locale.visibility = View.VISIBLE
        list()
    }

    private fun list() {
        files.execute {
            val items =
                store.saved().map { take ->
                    val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(take.modified))
                    val seconds = take.durationMillis / 1000
                    take to "%s  ·  %s  ·  %d:%02d".format(date, take.language, seconds / 60, seconds % 60)
                }
            runOnUiThread {
                if (!isDestroyed && !busy) {
                    saved.removeAllViews()
                    saved.label("Recordings · ${items.size}", 19f).setTypeface(null, Typeface.BOLD)
                    saved.label("Tap a recording to play, export or delete it.", 14f)
                    for ((take, name) in items) saved.action(name) { review(take, name) }
                    saved.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun review(
        take: Recordings.Recording,
        name: String,
    ) {
        val actions = mutableListOf("Play", "Export WAV…", "Delete…")
        if (decoder != null) actions.add("Retry transcription")
        AlertDialog
            .Builder(this)
            .setTitle(name)
            .setItems(actions.toTypedArray()) { _, index ->
                when (index) {
                    0 -> {
                        busy("Playing · $name")
                        record.text = getString(R.string.stop_playback)
                        record.isEnabled = true
                        val stopped = AtomicBoolean(false)
                        playing = stopped
                        work("Playback stopped", "Could not play") { play(take, stopped) }
                    }

                    1 -> {
                        export(take)
                    }

                    2 -> {
                        AlertDialog
                            .Builder(this)
                            .setTitle("Delete recording?")
                            .setMessage("This removes the private copy, not any exports.")
                            .setNegativeButton("Keep", null)
                            .setPositiveButton("Delete") { _, _ ->
                                busy("Deleting…")
                                words.text = ""
                                engines.text = ""
                                work("Deleted", "Could not delete", take::delete)
                            }.show()
                    }

                    else -> {
                        start(take)
                    }
                }
            }.show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("export", exporting)
        super.onSaveInstanceState(outState)
    }

    private fun export(take: Recordings.Recording) {
        exporting = take.id
        val intent =
            Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("audio/wav")
                .putExtra(Intent.EXTRA_TITLE, "recording.wav")
        try {
            startActivityForResult(intent, EXPORT)
        } catch (_: ActivityNotFoundException) {
            exporting = null
            status.text = getString(R.string.no_picker)
        }
    }

    override fun onActivityResult(
        code: Int,
        result: Int,
        data: Intent?,
    ) {
        super.onActivityResult(code, result, data)
        if (code != EXPORT) return
        val id = exporting
        exporting = null
        val uri = data?.data ?: return
        if (result != RESULT_OK || uri.scheme != "content") return
        busy("Exporting…")
        work("WAV exported", "Export failed · Check destination") {
            val take = store.saved().single { it.id == id }
            checkNotNull(contentResolver.openOutputStream(uri)).use(take::writeWav)
        }
    }

    private fun work(
        ok: String,
        failure: String,
        block: () -> Unit,
    ) {
        files.execute {
            val result = runCatching(block)
            runOnUiThread { idle(if (result.isSuccess) ok else failure) }
        }
    }
}
