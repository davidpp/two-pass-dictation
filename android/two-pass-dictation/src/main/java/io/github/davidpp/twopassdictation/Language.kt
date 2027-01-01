package io.github.davidpp.twopassdictation

import java.util.IllformedLocaleException
import java.util.Locale

/** Capability for one language on one pass. Unknown is not a negative answer. */
enum class LanguageSupport {
    Unknown,
    Available,
    NotInstalled,
    Unsupported,
    ;

    val canTry: Boolean get() = this == Unknown || this == Available

    val previewIssue: PreviewIssue?
        get() =
            when (this) {
                Unknown, Available -> null
                NotInstalled -> PreviewIssue.MissingLanguage
                Unsupported -> PreviewIssue.UnsupportedLanguage
            }
}

/**
 * Current, trusted spoken-language tags, not decoder prompts or translation targets.
 * Use null for absent or stale reports. Refinement wins over preview, then the
 * explicit user selection. Do not substitute the device locale for detection.
 */
data class LanguageSignals(
    val requested: String? = null,
    val preview: String? = null,
    val refinement: String? = null,
) {
    val language: String?
        get() = sequenceOf(refinement, preview, requested).firstNotNullOfOrNull(::languageTag)

    /** Query each pass independently. The host defines locale and script compatibility. */
    fun support(lookup: (String) -> LanguageSupport): LanguageSupport = language?.let(lookup) ?: LanguageSupport.Unknown
}

internal fun languageTag(value: String?): String? {
    if (value.isNullOrBlank()) return null
    val locale =
        try {
            Locale.Builder().setLanguageTag(value.trim()).build()
        } catch (_: IllformedLocaleException) {
            return null
        }
    return when (locale.language) {
        "", "auto", "und", "mul", "zxx" -> null
        else -> locale.toLanguageTag()
    }
}

/** A one-take preview that can also receive optional second-pass language detections. */
interface LanguageAwareSpeech : Speech {
    /**
     * On main, after start, report a trusted BCP 47 tag for the current speech.
     * Pass null to withdraw a previous detection. A provider without a detector
     * need never call this. Reports after close are ignored.
     */
    fun refinementLanguage(tag: String?)
}
