package io.github.davidpp.twopassdictation.nano

import com.k2fsa.sherpa.onnx.OfflineCohereTranscribeModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File

/** Construct, decode and close on the same worker. Requires sherpa-onnx with Cohere v2 support. */
class Nano(
    dir: File,
) : AutoCloseable {
    private var recognizer: OfflineRecognizer?

    init {
        fun path(
            name: String,
            bytes: Long,
        ): String {
            val file = dir.resolve(name)
            require(file.isFile && file.canRead() && file.length() == bytes) { "Missing or incomplete model file: $name" }
            return file.absolutePath
        }

        // Each profile is a pair. Never pass a partial or mixed update to sherpa.
        val (encoderBytes, decoderBytes) =
            when (dir.resolve("cohere-encoder.int8.onnx").length()) {
                754_558_826L -> 754_558_826L to 199_935_724L
                372_844_274L -> 372_844_274L to 93_117_188L
                else -> throw IllegalArgumentException("Missing or unsupported Nano encoder")
            }
        val model =
            OfflineModelConfig(
                cohereTranscribe =
                    OfflineCohereTranscribeModelConfig(
                        encoder = path("cohere-encoder.int8.onnx", encoderBytes),
                        decoder = path("cohere-decoder.int8.onnx", decoderBytes),
                    ),
                tokens = path("tokens.txt", 207_432),
                numThreads = 2,
            )
        recognizer = OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = model))
    }

    /** One utterance of signed 16-bit mono PCM at 16 kHz. */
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
