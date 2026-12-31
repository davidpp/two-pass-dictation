package io.github.davidpp.twopassdictation.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import io.github.davidpp.twopassdictation.MIC_RATE
import io.github.davidpp.twopassdictation.Recordings
import java.util.concurrent.atomic.AtomicBoolean

/** Stream PCM without creating a second copy on disk. */
internal fun play(
    recording: Recordings.Recording,
    stopped: AtomicBoolean,
) {
    val format =
        AudioFormat
            .Builder()
            .setSampleRate(MIC_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
    val track =
        AudioTrack
            .Builder()
            .setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(4096, AudioTrack.getMinBufferSize(MIC_RATE, format.channelMask, format.encoding)))
            .build()
    try {
        var written = 0L
        // A recovered take can be shorter than the output buffer.
        track.setStartThresholdInFrames(1)
        track.play()
        recording.replay { frame, count ->
            var offset = 0
            while (offset < count && !stopped.get()) {
                val n = track.write(frame, offset, count - offset, AudioTrack.WRITE_NON_BLOCKING)
                check(n >= 0)
                if (n == 0) Thread.sleep(10)
                offset += n
                written += n
            }
            !stopped.get()
        }
        while (!stopped.get() && track.playbackHeadPosition.toLong() < written) Thread.sleep(20)
    } finally {
        try {
            track.pause()
            track.flush()
        } finally {
            track.release()
        }
    }
}
