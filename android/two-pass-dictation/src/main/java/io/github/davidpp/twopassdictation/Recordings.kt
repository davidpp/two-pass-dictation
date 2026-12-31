package io.github.davidpp.twopassdictation

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.UUID

/** Host-owned private directory. No transcript, transport, retention or model dependency.
 * Raw PCM16LE needs no header repair after a crash. List only between takes. */
class Recordings(
    private val dir: File,
) {
    fun begin(language: String): Writer {
        require(language.matches(Regex("[a-zA-Z-]{2,35}")))
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create recording directory")
        val file = File(dir, "${UUID.randomUUID()}_$language.pcm")
        if (!file.createNewFile()) throw IOException("Cannot create recording")
        return Writer(Recording(file), FileOutputStream(file))
    }

    fun saved(): List<Recording> =
        dir
            .listFiles()
            .orEmpty()
            .filter { it.isFile && NAME.matches(it.name) && it.length() >= 2 }
            .map { Recording(it) }
            .sortedByDescending { it.modified }

    class Writer internal constructor(
        val recording: Recording,
        private val stream: FileOutputStream,
    ) : AutoCloseable {
        private var bytes = ByteBuffer.allocate(2048).order(LITTLE_ENDIAN)
        private var pending = 0

        /** Called on the capture worker before offering this frame to any models. */
        fun append(
            samples: ShortArray,
            count: Int,
        ) {
            require(count in 0..samples.size)
            val n = count * 2
            if (bytes.capacity() < n) bytes = ByteBuffer.allocate(n).order(LITTLE_ENDIAN)
            bytes.clear()
            bytes.asShortBuffer().put(samples, 0, count)
            stream.write(bytes.array(), 0, n)
            pending += n
            if (pending >= BYTES_PER_SECOND) {
                stream.fd.sync()
                pending = 0
            }
        }

        override fun close() {
            try {
                stream.fd.sync()
            } finally {
                stream.close()
                bytes.array().fill(0)
                if (recording.byteCount == 0L) recording.delete()
            }
        }
    }

    class Recording internal constructor(
        private val file: File,
    ) {
        val id = file.nameWithoutExtension
        val language = id.substringAfter('_')
        val modified get() = file.lastModified()
        internal val byteCount get() = file.length() and -2L
        val durationMillis get() = byteCount * 1000 / BYTES_PER_SECOND

        /** Reuses one frame. Return false to stop replay early. */
        fun replay(consume: (ShortArray, Int) -> Boolean) {
            val frame = ShortArray(640)
            val buffer = ByteBuffer.allocate(frame.size * 2).order(LITTLE_ENDIAN)
            file.inputStream().use { stream ->
                val input = java.io.DataInputStream(stream)
                var left = byteCount
                while (left > 0) {
                    val n = minOf(left, buffer.capacity().toLong()).toInt()
                    input.readFully(buffer.array(), 0, n)
                    buffer.asShortBuffer().get(frame, 0, n / 2)
                    if (!consume(frame, n / 2)) break
                    left -= n
                }
            }
        }

        fun writeWav(output: OutputStream) {
            val size = byteCount
            require(size in 2..(0xffffffffL - 36))
            val header =
                ByteBuffer
                    .allocate(44)
                    .order(LITTLE_ENDIAN)
                    .put("RIFF".toByteArray())
                    .putInt((size + 36).toInt())
                    .put("WAVEfmt ".toByteArray())
                    .putInt(16)
                    .putShort(1)
                    .putShort(1)
                    .putInt(RATE)
                    .putInt(BYTES_PER_SECOND)
                    .putShort(2)
                    .putShort(16)
                    .put("data".toByteArray())
                    .putInt(size.toInt())
            output.write(header.array())
            file.inputStream().use { input ->
                val buffer = ByteArray(32 * 1024)
                var left = size
                while (left > 0) {
                    val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                    if (n < 0) throw java.io.EOFException()
                    output.write(buffer, 0, n)
                    left -= n
                }
            }
        }

        fun delete() {
            if (!file.delete() && file.exists()) throw IOException("Cannot remove recording")
        }
    }

    private companion object {
        const val RATE = 16_000
        const val BYTES_PER_SECOND = RATE * 2
        val NAME = Regex("[0-9a-f-]{36}_[a-zA-Z-]{2,35}[.]pcm")
    }
}
