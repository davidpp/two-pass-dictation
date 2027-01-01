package io.github.davidpp.twopassdictation.models

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException

class ModelStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    private fun store() = ModelStore(temp.root, "v1", listOf(ModelFile("weights", 3, digest)))

    @Test fun installationAndDecoderLease() {
        val store = store()
        check(store.status() == ModelStatus.Missing)
        val progress = mutableListOf<Long>()
        store.install(progress::add) {
            check(it == "weights")
            "abc".byteInputStream()
        }
        check(progress.last() == 3L && store.status() == ModelStatus.Enabled)
        store.useModel { dir ->
            check(dir.resolve("weights").readText() == "abc")
            check(runCatching { store.remove() }.exceptionOrNull() is IOException)
        }
        store.setEnabled(false)
        check(store.status() == ModelStatus.Disabled)
        check(runCatching { store.useModel { error("disabled") } }.exceptionOrNull() is IOException)
        store.setEnabled(true)
        store.install { error("no re-download") }
        store.remove()
        check(store.status() == ModelStatus.Missing)
    }

    @Test fun closesOnFailureAndPreservesHostException() {
        val store = store()
        val problem = IllegalStateException("offline")
        var closed = false
        val stream =
            object : ByteArrayInputStream("abc".toByteArray()) {
                override fun close() {
                    closed = true
                }
            }
        val result = runCatching { store.install(progress = { if (it > 0) throw problem }) { stream } }
        check(result.exceptionOrNull() === problem && closed)
        check(store.status() == ModelStatus.Missing)
        check(runCatching { store.install { "bad".byteInputStream() } }.exceptionOrNull() is IOException)
        check(runCatching { store.install(cancelled = { true }) { error("opened") } }.exceptionOrNull() is IOException)
        check(store.status() == ModelStatus.Missing)
    }

    @Test fun existingFilesAreAdoptedAndLeasesCloseOnException() {
        val store = store()
        temp.newFolder("v1").resolve("weights").writeText("abc")
        store.adopt()
        val error = IllegalArgumentException()
        check(runCatching { store.useModel { throw error } }.exceptionOrNull() === error)
        store.remove()
    }
}
