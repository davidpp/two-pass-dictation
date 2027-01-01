package io.github.davidpp.twopassdictation.nano

import com.k2fsa.sherpa.onnx.OfflineCohereTranscribeModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** One required file directly inside the model directory, with its exact length in bytes. */
data class NanoFile(
    val name: String,
    val bytes: Long,
) {
    init {
        require(name.isNotBlank() && name != "." && name != ".." && name.none { it in "/\\:\u0000" }) {
            "Expected a model file name, not a path"
        }
        require(bytes > 0) { "Expected a positive file size" }
    }
}

/**
 * A complete Cohere v2 file set. For external weights, use the data names embedded in the graphs.
 * Size checks catch incomplete installs, not corruption. The host must verify and keep files stable.
 */
data class NanoProfile(
    val encoder: NanoFile,
    val decoder: NanoFile,
    val tokens: NanoFile,
    val encoderData: NanoFile? = null,
    val decoderData: NanoFile? = null,
) {
    private val files = listOfNotNull(encoder, decoder, tokens, encoderData, decoderData)

    init {
        require((encoderData == null) == (decoderData == null)) { "Expected both external data files or neither" }
        require(files.distinctBy { it.name }.size == files.size) { "Duplicate model file name" }
    }

    private fun mismatch(dir: File): NanoFile? =
        files.firstOrNull { part ->
            val file = dir.resolve(part.name)
            !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || !file.canRead() || file.length() != part.bytes
        }

    /** Check all required files without loading the recognizer. Unrelated files are ignored. */
    fun matches(dir: File): Boolean = mismatch(dir) == null

    internal fun modelConfig(dir: File): OfflineModelConfig {
        val invalid = mismatch(dir)
        require(invalid == null) { "Missing or invalid model file: ${invalid?.name}" }
        // ONNX Runtime opens external data relative to the graphs, not via separate config fields.
        return OfflineModelConfig(
            cohereTranscribe =
                OfflineCohereTranscribeModelConfig(
                    encoder = dir.resolve(encoder.name).absolutePath,
                    decoder = dir.resolve(decoder.name).absolutePath,
                ),
            tokens = dir.resolve(tokens.name).absolutePath,
            numThreads = 2,
        )
    }

    companion object {
        private val vocabulary = NanoFile("tokens.txt", 207_432)

        val UPSTREAM_INT8 =
            NanoProfile(
                encoder = NanoFile("cohere-encoder.int8.onnx", 754_558_826),
                decoder = NanoFile("cohere-decoder.int8.onnx", 199_935_724),
                tokens = vocabulary,
            )

        val COMPACT =
            NanoProfile(
                encoder = NanoFile("cohere-encoder.int8.onnx", 372_844_274),
                decoder = NanoFile("cohere-decoder.int8.onnx", 93_117_188),
                tokens = vocabulary,
            )

        val EXTERNAL_DATA =
            NanoProfile(
                encoder = NanoFile("encoder.onnx", 1_234_856),
                decoder = NanoFile("decoder.onnx", 255_009),
                tokens = vocabulary,
                encoderData = NanoFile("encoder.data", 387_615_408),
                decoderData = NanoFile("decoder.data", 115_527_680),
            )

        /** Return the only complete profile, or null if none or multiple match. */
        fun detect(
            dir: File,
            profiles: Iterable<NanoProfile> = listOf(UPSTREAM_INT8, COMPACT, EXTERNAL_DATA),
        ): NanoProfile? = profiles.singleOrNull { it.matches(dir) }
    }
}

/** Construct, decode and close on the same worker. Requires sherpa-onnx with Cohere v2 support. */
class Nano(
    dir: File,
    profile: NanoProfile,
) : AutoCloseable {
    /** Auto-detect a single complete built-in profile. Pass a profile explicitly to pin a model. */
    constructor(dir: File) : this(
        dir,
        requireNotNull(NanoProfile.detect(dir)) { "Expected one complete Nano model profile" },
    )

    private var recognizer: OfflineRecognizer?

    init {
        val model = profile.modelConfig(dir)
        recognizer = OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = model))
    }

    /**
     * One utterance of signed 16-bit mono PCM at 16 kHz. Set [language] to
     * "auto" for multilingual transcription. Nano v2 returns text, not a detected tag.
     */
    fun decode(
        samples: ShortArray,
        language: String = "en",
    ): String {
        val engine = checkNotNull(recognizer) { "Nano is closed" }
        if (samples.isEmpty()) return ""

        val waveform = FloatArray(samples.size) { samples[it] / 32768f }
        val stream = engine.createStream()
        return try {
            stream.setOption("language", language)
            stream.acceptWaveform(waveform, 16_000)
            engine.decode(stream)
            engine.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    override fun close() {
        recognizer?.release()
        recognizer = null
    }
}
