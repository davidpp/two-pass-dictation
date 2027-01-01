package io.github.davidpp.twopassdictation.models

import java.io.File
import java.io.InputStream

/** Trusted manifest entry. Names are single portable filenames, not URLs. */
data class ModelFile(
    val name: String,
    val size: Long,
    val sha256: String,
)

enum class ModelStatus { Missing, Incomplete, Disabled, Enabled }

/**
 * Blocking model operations for one immutable revision under a private directory.
 * Supply a fresh input stream for each file. The store closes it on every exit path.
 * Run install, adopt, remove and useModel on a worker, never the UI thread.
 */
class ModelStore(
    root: File,
    revision: String,
    files: List<ModelFile>,
) {
    private val directory = root.resolve(revision)
    private val manifest =
        buildList {
            add(root.absolutePath)
            add(revision)
            for (file in files) {
                add(file.name)
                add(file.size.toString())
                add(file.sha256)
            }
        }.toTypedArray()

    fun status(): ModelStatus = ModelStatus.entries[runStore(manifest, "status", null)]

    fun install(
        progress: (Long) -> Unit = {},
        cancelled: () -> Boolean = { false },
        open: (String) -> InputStream,
    ) {
        Callbacks(open, progress, cancelled).use { runStore(manifest, "install", it) }
    }

    /** Verify an existing unmanaged installation in place, without downloading it again. */
    fun adopt() {
        runStore(manifest, "adopt", null)
    }

    fun setEnabled(enabled: Boolean) {
        runStore(manifest, if (enabled) "enable" else "disable", null)
    }

    fun remove() {
        runStore(manifest, "remove", null)
    }

    /** Keep all file access, including decoder shutdown, inside the callback. */
    fun useModel(use: (File) -> Unit) {
        runStore(manifest, "use", Callbacks(consume = { use(directory) }))
    }

    private external fun runStore(
        manifest: Array<String>,
        operation: String,
        callbacks: Callbacks?,
    ): Int

    private class Callbacks(
        val source: ((String) -> InputStream)? = null,
        val report: (Long) -> Unit = {},
        val isCancelled: () -> Boolean = { false },
        val consume: () -> Unit = {},
    ) : AutoCloseable {
        private var input: InputStream? = null
        private val buffer = ByteArray(65536)

        fun open(name: String) {
            close()
            input = checkNotNull(source)(name)
        }

        fun read(limit: Int): ByteArray? {
            val size = checkNotNull(input).read(buffer, 0, minOf(limit, buffer.size))
            if (size == -1) {
                close()
                return null
            }
            check(size in 1..limit)
            return if (size == buffer.size) buffer else buffer.copyOf(size)
        }

        fun progress(bytes: Long) = report(bytes)

        fun cancelled(): Boolean = isCancelled()

        fun useDirectory() = consume()

        override fun close() {
            val stream = input
            input = null
            stream?.close()
        }
    }

    private companion object {
        init {
            System.loadLibrary("dictation_models_jni")
        }
    }
}
