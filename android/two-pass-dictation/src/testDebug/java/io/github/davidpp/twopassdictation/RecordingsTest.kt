package io.github.davidpp.twopassdictation

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest

class RecordingsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun fiveMinutesSurviveReopenRepeatedReplayAndExport() {
        val expected = MessageDigest.getInstance("SHA-256")
        val dir = temp.newFolder()
        val saved = Recordings(dir).begin("fr")
        saved.use {
            val frame = ShortArray(640)
            repeat(300 * 25) { tick ->
                for (i in frame.indices) frame[i] = (tick * 640 + i).toShort()
                it.append(frame, frame.size)
                expected.update(
                    ByteBuffer
                        .allocate(1280)
                        .order(LITTLE_ENDIAN)
                        .apply {
                            asShortBuffer().put(frame)
                        }.array(),
                )
            }
        }
        val hash = expected.digest()
        val clip = Recordings(dir).saved().single()
        check(clip.durationMillis == 300_000L && clip.language == "fr")
        clip.replay { _, _ -> false } // Cancelled retry must not consume the original.
        var total = 0
        clip.replay { samples, count ->
            for (i in 0 until count) check(samples[i] == total++.toShort())
            true
        }
        check(total == 4_800_000)
        val wav = ByteArrayOutputStream().also(clip::writeWav).toByteArray()
        val header = ByteBuffer.wrap(wav).order(LITTLE_ENDIAN)
        check(String(wav, 0, 4) == "RIFF" && String(wav, 8, 4) == "WAVE")
        check(header.getInt(4) == wav.size - 8 && header.getInt(24) == 16000)
        check(header.getShort(22).toInt() == 1 && header.getShort(34).toInt() == 16)
        check(header.getInt(40) == 9_600_000 && wav.size == 9_600_044)
        expected.update(wav, 44, wav.size - 44)
        check(expected.digest().contentEquals(hash))
        clip.delete()
        check(Recordings(dir).saved().isEmpty())
    }

    @Test fun unfinishedTakeIsReadableWithoutClosingOrRepairing() {
        val dir = temp.newFolder()
        val store = Recordings(dir)
        store.begin("en").close()
        check(dir.listFiles()!!.isEmpty())
        store.begin("en").use { writer ->
            writer.append(shortArrayOf(13, -17, 222), 2)
            val recovered = Recordings(dir).saved().single()
            check(recovered.id == writer.recording.id)
            recovered.replay { samples, n ->
                check(n == 2 && samples[0].toInt() == 13 && samples[1].toInt() == -17)
                true
            }
        }
        dir.listFiles()!!.single().appendBytes(byteArrayOf(0x22))
        val first = store.saved().single()
        check(ByteArrayOutputStream().also(first::writeWav).size() == 48)
        store.begin("fr").use { it.append(shortArrayOf(2), 1) }
        check(store.saved().size == 2)
        first.delete()
        check(store.saved().single().language == "fr")
        File(dir, "not-a-recording").writeText("untouched")
        check(store.saved().size == 1)
    }
}
