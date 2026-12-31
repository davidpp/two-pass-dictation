package io.github.davidpp.twopassdictation

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import java.io.OutputStream
import kotlin.math.abs

const val MIC_RATE = 16_000
private const val RATE = MIC_RATE
private const val STALL_MS = 3_000L
private const val PAGE = 32 * 1024

/** One explicit capture. Only the recording worker touches AudioRecord. */
class PhoneMic(
    private val context: Context,
) : Mic {
    @Volatile private var stopped = false

    @Volatile private var cancelled = false

    override fun stop() {
        stopped = true
    }

    override fun close() {
        cancelled = true
    }

    override fun record(
        ready: () -> Unit,
        level: (Float) -> Unit,
        heard: (ShortArray, Int) -> Unit,
    ): AudioClip {
        val clip = PcmClip()
        try {
            recordTo(ready, level, heard, clip::append)
            return clip
        } catch (error: Throwable) {
            clip.close()
            throw error
        }
    }

    /** Disk-backed mode is opt-in. The host owns the writer's lifetime and retention. */
    fun recordTo(
        writer: Recordings.Writer,
        level: (Float) -> Unit,
        heard: (ShortArray, Int) -> Unit,
    ) = recordTo({}, level, heard) { frame, count ->
        try {
            writer.append(frame, count)
        } catch (_: java.io.IOException) {
            throw MicFailure("Couldn’t keep saving audio. Check free space.")
        }
    }

    private fun recordTo(
        ready: () -> Unit,
        level: (Float) -> Unit,
        heard: (ShortArray, Int) -> Unit,
        store: (ShortArray, Int) -> Unit,
    ) {
        try {
            if (cancelled || stopped) throw MicFailure("Recording cancelled.")
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw MicFailure("Allow microphone access to record.")
            }
            val manager = checkNotNull(context.getSystemService(AudioManager::class.java))
            if (manager.isMicrophoneMute) throw MicFailure("Your microphone is muted.")
            val minimum =
                AudioRecord.getMinBufferSize(
                    RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            check(minimum > 0)
            // Hosts using only text need not declare RECORD_AUDIO. Permission checked above.
            @android.annotation.SuppressLint("MissingPermission")
            val recorder =
                AudioRecord
                    .Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setPrivacySensitive(true)
                    .setAudioFormat(
                        AudioFormat
                            .Builder()
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build(),
                    ).setBufferSizeInBytes(maxOf(minimum * 2, RATE / 2))
                    .build()
            try {
                if (cancelled || stopped) throw MicFailure("Recording cancelled.")
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                try {
                    capture(recorder, manager, ready, CaptureObservers(level, heard), store)
                } finally {
                    recorder.stop()
                }
            } finally {
                recorder.release()
            }
            if (cancelled) throw MicFailure("Recording cancelled.")
        } catch (error: MicFailure) {
            throw error
        } catch (_: Exception) {
            throw MicFailure("Couldn’t record. Check microphone access and try again.")
        }
    }

    private fun capture(
        recorder: AudioRecord,
        manager: AudioManager,
        ready: () -> Unit,
        observers: CaptureObservers,
        store: (ShortArray, Int) -> Unit,
    ) {
        fun checkInput() {
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING ||
                manager.isMicrophoneMute || recorder.activeRecordingConfiguration?.isClientSilenced != false
            ) {
                throw MicFailure("Microphone access was interrupted. Try again.")
            }
        }

        val frame = ShortArray(RATE / 25)
        var lastFrame = SystemClock.elapsedRealtime()
        var hasSignal = false
        var first = true
        var samples = 0
        var peak = 0
        try {
            while (!stopped && !cancelled) {
                val count = recorder.read(frame, 0, frame.size, AudioRecord.READ_NON_BLOCKING)
                check(count >= 0)
                val now = SystemClock.elapsedRealtime()
                if (count == 0) {
                    if (now - lastFrame >= STALL_MS) throw MicFailure("Microphone stalled. Try again.")
                    Thread.sleep(10)
                    continue
                }
                lastFrame = now
                checkInput()
                for (i in 0 until count) peak = maxOf(peak, abs(frame[i].toInt()))
                store(frame, count)
                observers.frame(frame, count)
                if (peak != 0) hasSignal = true
                if (first && !cancelled && !stopped) ready()
                first = false
                samples += count
                if (samples >= frame.size) {
                    observers.level(peak / 32768f)
                    samples = 0
                    peak = 0
                }
            }
            if (!cancelled) {
                checkInput()
                if (!hasSignal) throw MicFailure("No audio recorded. Try again.")
            }
        } finally {
            frame.fill(0)
        }
    }
}

// Recording is authoritative. A failed preview or level meter must not end it.
internal class CaptureObservers(
    private var meter: ((Float) -> Unit)?,
    private var heard: ((ShortArray, Int) -> Unit)?,
) {
    fun frame(
        samples: ShortArray,
        count: Int,
    ) {
        try {
            heard?.invoke(samples, count)
        } catch (error: Exception) {
            if (error is InterruptedException) throw error
            heard = null
        }
    }

    fun level(peak: Float) {
        try {
            meter?.invoke(peak)
        } catch (error: Exception) {
            if (error is InterruptedException) throw error
            meter = null
        }
    }
}

private class PcmClip : AudioClip {
    private val pages = ArrayList<ByteArray>()
    override var size = 0
        private set

    fun append(
        frame: ShortArray,
        count: Int,
    ) {
        for (i in 0 until count) {
            val offset = size % PAGE
            if (offset == 0) {
                val heap = Runtime.getRuntime()
                val available = heap.maxMemory() - heap.totalMemory() + heap.freeMemory()
                if (size >= MAX_PCM_BYTES || available < heap.maxMemory() / 4 + PAGE) {
                    throw MicFailure("Recording too long. Try a shorter message.")
                }
                pages.add(ByteArray(PAGE))
            }
            val value = frame[i].toInt()
            val page = pages.last()
            page[offset] = value.toByte()
            page[offset + 1] = (value shr 8).toByte()
            size += 2
        }
    }

    override fun writeTo(output: OutputStream) {
        for ((index, page) in pages.withIndex()) {
            output.write(page, 0, minOf(PAGE, size - index * PAGE))
        }
    }

    override fun close() {
        for (page in pages) page.fill(0)
        pages.clear()
        size = 0
    }
}
