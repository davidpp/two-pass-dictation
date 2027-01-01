package io.github.davidpp.twopassdictation.nano

import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class NanoProfileTest {
    @get:Rule val temp = TemporaryFolder()

    private val small =
        NanoProfile(
            encoder = NanoFile("entrée.onnx", 3),
            decoder = NanoFile("out.onnx", 4),
            tokens = NanoFile("words.txt", 5),
        )
    private val external =
        small.copy(
            encoder = NanoFile("in.onnx", 1),
            decoder = NanoFile("out.onnx", 2),
            encoderData = NanoFile("in.data", 6),
            decoderData = NanoFile("out.data", 7),
        )

    private fun install(profile: NanoProfile): File {
        val dir = temp.newFolder()
        for (file in listOfNotNull(profile.encoder, profile.decoder, profile.tokens, profile.encoderData, profile.decoderData)) {
            dir.resolve(file.name).writeBytes(ByteArray(file.bytes.toInt()))
        }
        return dir
    }

    @Test fun builtInLayouts() {
        val tokens = NanoFile("tokens.txt", 207_432)
        val upstream =
            NanoProfile(
                NanoFile("cohere-encoder.int8.onnx", 754_558_826),
                NanoFile("cohere-decoder.int8.onnx", 199_935_724),
                tokens,
            )
        check(NanoProfile.UPSTREAM_INT8 == upstream)
        check(
            NanoProfile.COMPACT ==
                upstream.copy(
                    encoder = upstream.encoder.copy(bytes = 372_844_274),
                    decoder = upstream.decoder.copy(bytes = 93_117_188),
                ),
        )
        check(
            NanoProfile.EXTERNAL_DATA ==
                NanoProfile(
                    NanoFile("encoder.onnx", 1_234_856),
                    NanoFile("decoder.onnx", 255_009),
                    tokens,
                    NanoFile("encoder.data", 387_615_408),
                    NanoFile("decoder.data", 115_527_680),
                ),
        )
    }

    @Test fun resolvesEachCompleteProfileToGraphAndTokenPaths() {
        val candidates = listOf(small, external)
        for (profile in candidates) {
            val dir = install(profile)
            dir.resolve("notes").writeText("not part of the model")
            check(NanoProfile.detect(dir, candidates) == profile)
            check(NanoProfile.detect(dir) == null)
            val config = profile.modelConfig(dir)
            check(config.cohereTranscribe.encoder == dir.resolve(profile.encoder.name).absolutePath)
            check(config.cohereTranscribe.decoder == dir.resolve(profile.decoder.name).absolutePath)
            check(config.tokens == dir.resolve(profile.tokens.name).absolutePath)
            check(config.numThreads == 2)
        }
    }

    @Test fun missingOrWrongLengthFailsBeforeNativeConstruction() {
        val dir = install(external)
        for (name in listOf("in.onnx", "out.onnx", "words.txt", "in.data", "out.data")) {
            val file = dir.resolve(name)
            val bytes = file.readBytes()
            check(file.delete())
            check(!external.matches(dir))
            assertThrows(IllegalArgumentException::class.java) { Nano(dir, external) }
            file.writeBytes(bytes.copyOf(bytes.size - 1))
            check(!external.matches(dir))
            file.writeBytes(bytes.copyOf(bytes.size + 1))
            check(!external.matches(dir))
            file.writeBytes(bytes)
        }
        assertThrows(IllegalArgumentException::class.java) { Nano(dir) }
    }

    @Test fun neverSplicesProfilesOrGuessesBetweenTwoMatches() {
        val dir = install(small)
        val other =
            small.copy(
                encoder = small.encoder.copy(bytes = 8),
                decoder = small.decoder.copy(bytes = 9),
            )
        dir.resolve(other.decoder.name).writeBytes(ByteArray(9))
        check(NanoProfile.detect(dir, listOf(small, other)) == null)
        val alternative = small.copy(decoder = NanoFile("second.onnx", 2))
        dir.resolve("second.onnx").writeBytes(ByteArray(2))
        dir.resolve(small.decoder.name).writeBytes(ByteArray(4))
        check(NanoProfile.detect(dir, listOf(small, alternative)) == null)
        check(alternative.modelConfig(dir).cohereTranscribe.decoder == dir.resolve("second.onnx").absolutePath)
    }

    @Test fun rejectsDirectoryOrSymlinkInPlaceOfAFile() {
        val dir = install(small)
        val file = dir.resolve(small.tokens.name)
        check(file.delete() && file.mkdir())
        check(!small.matches(dir))
        check(file.delete())
        val target = temp.newFile().apply { writeBytes(ByteArray(5)) }
        Files.createSymbolicLink(file.toPath(), target.toPath())
        check(!small.matches(dir))
    }

    @Test fun malformedProfilesFailAtDeclaration() {
        for (name in listOf("", " ", ".", "..", "/model", "../x", "a/b", "a\\b", "C:x", "a\u0000b")) {
            assertThrows(IllegalArgumentException::class.java) { NanoFile(name, 1) }
        }
        assertThrows(IllegalArgumentException::class.java) { NanoFile("model", 0) }
        assertThrows(IllegalArgumentException::class.java) { NanoFile("model", -1) }
        assertThrows(IllegalArgumentException::class.java) { small.copy(tokens = small.decoder.copy(bytes = 8)) }
        assertThrows(IllegalArgumentException::class.java) { external.copy(encoderData = null) }
        assertThrows(IllegalArgumentException::class.java) { external.copy(decoderData = null) }
        assertThrows(IllegalArgumentException::class.java) { external.copy(decoderData = external.encoderData) }
    }
}
