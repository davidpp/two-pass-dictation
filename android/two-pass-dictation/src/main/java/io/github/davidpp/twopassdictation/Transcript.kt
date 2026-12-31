package io.github.davidpp.twopassdictation

sealed interface Preview {
    data class Words(
        val text: String,
    ) : Preview

    data class Unavailable(
        val issue: PreviewIssue,
    ) : Preview
}

enum class PreviewIssue {
    MissingLanguage,
    UnsupportedLanguage,
    LanguageMismatch,
    Unavailable,
    NoAlignment,
}

/** Replace the display with [text]. Each corrected range indexes this string in UTF-16 code units. */
data class Revision(
    val text: String,
    val corrected: List<IntRange>,
    val issue: PreviewIssue?,
)

/** One take. Submit cumulative snapshots in order, not individual words. */
class Transcript {
    private var previousPreview: String? = ""
    private var previousRefined = ""
    private var final: Revision? = null

    init {
        System.loadLibrary("two_pass_dictation_jni")
    }

    /** On the first finished update the trimmed refinement wins, even when empty. Later calls return that revision. */
    @Synchronized
    fun update(
        preview: Preview,
        refined: String,
        finished: Boolean,
    ): Revision {
        final?.let { return it }
        val words = (preview as? Preview.Words)?.text
        val result = combine(previousPreview, previousRefined, words, refined, finished)
        val ranges =
            result.offsets
                .asList()
                .chunked(2)
                .map { (start, end) -> start until end }
        val issue = (preview as? Preview.Unavailable)?.issue ?: if (result.noAlignment) PreviewIssue.NoAlignment else null
        val revision = Revision(result.text, ranges, issue)
        if (finished) final = revision
        previousPreview = words
        previousRefined = refined
        return revision
    }

    private external fun combine(
        oldWords: String?,
        oldRefined: String,
        words: String?,
        refined: String,
        finished: Boolean,
    ): Snapshot

    private class Snapshot(
        val text: String,
        val offsets: IntArray,
        val noAlignment: Boolean,
    )
}
