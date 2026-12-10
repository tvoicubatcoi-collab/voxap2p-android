package org.voxap2p.android

import android.annotation.SuppressLint
import android.media.*
import android.media.projection.MediaProjection
import android.os.Process
import kotlinx.coroutines.*

class ScreenAudioBridge {
    companion object {
        private const val SAMPLE_RATE = 24_000
        private const val FRAME_BYTES = (SAMPLE_RATE / 50) * 2
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var captureJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var playbackTrack: AudioTrack? = null

    @SuppressLint("MissingPermission")
    fun startCapture(projection: MediaProjection, onPcmFrame: (ByteArray) -> Unit): Boolean {
        stopCapture()
        return try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .excludeUid(Process.myUid())
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 4)

            val record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            audioRecord = record
            record.startRecording()

            captureJob = scope.launch {
                val buf = ByteArray(FRAME_BYTES)
                while (isActive && record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    val read = record.read(buf, 0, buf.size)
                    if (read > 0) {
                        onPcmFrame(if (read == buf.size) buf.copyOf() else buf.copyOf(read))
                    }
                }
            }
            true
        } catch (_: Exception) {
            stopCapture()
            false
        }
    }

    fun stopCapture() {
        captureJob?.cancel()
        captureJob = null
        audioRecord?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        audioRecord = null
    }

    fun playRemotePcm(pcm: ByteArray) {
        if (playbackTrack == null) {
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 4)

            playbackTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .also { it.play() }
        }
        runCatching { playbackTrack?.write(pcm, 0, pcm.size) }
    }

    fun release() {
        stopCapture()
        playbackTrack?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        playbackTrack = null
    }
}
