package com.locketx.module.video

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import com.locketx.module.ModuleEntry
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Adds an audio track to a CameraX-recorded MP4 without re-encoding either stream.
 *
 * Both files are demuxed with [MediaExtractor], every sample is copied verbatim into a
 * fresh [MediaMuxer] file, and the result replaces [videoFile]. The video track's rotation
 * metadata is preserved. Any failure leaves the original video untouched.
 */
internal object VideoAudioMuxer {

    private data class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int)

    fun merge(videoFile: File, audioFile: File): Boolean {
        if (!videoFile.isFile || !audioFile.isFile || audioFile.length() <= 0L) return false
        val temporary = File(videoFile.parentFile, videoFile.name + ".mux.mp4")
        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        return try {
            videoExtractor = MediaExtractor().apply { setDataSource(videoFile.absolutePath) }
            audioExtractor = MediaExtractor().apply { setDataSource(audioFile.absolutePath) }
            val videoTrack = firstTrack(videoExtractor, "video/")
            val audioTrack = firstTrack(audioExtractor, "audio/")
            if (videoTrack < 0 || audioTrack < 0) return false
            videoExtractor.selectTrack(videoTrack)
            audioExtractor.selectTrack(audioTrack)
            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            val audioFormat = audioExtractor.getTrackFormat(audioTrack)
            val rotation = if (videoFormat.containsKey(KEY_ROTATION)) videoFormat.getInteger(KEY_ROTATION) else 0
            muxer = MediaMuxer(temporary.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(rotation)
            val outVideo = muxer.addTrack(videoFormat)
            val outAudio = muxer.addTrack(audioFormat)
            muxer.start()
            var videoSamples = 0
            var audioSamples = 0
            var videoSample = readSample(videoExtractor)
            var audioSample = readSample(audioExtractor)
            while (videoSample != null || audioSample != null) {
                val takeVideo = when {
                    videoSample == null -> false
                    audioSample == null -> true
                    else -> videoSample.ptsUs <= audioSample.ptsUs
                }
                if (takeVideo) {
                    val sample = videoSample!!
                    writeSample(muxer, outVideo, sample)
                    videoSamples++
                    videoSample = readSample(videoExtractor)
                } else {
                    val sample = audioSample!!
                    writeSample(muxer, outAudio, sample)
                    audioSamples++
                    audioSample = readSample(audioExtractor)
                }
            }
            muxer.stop()
            muxer.release()
            muxer = null
            replace(videoFile, temporary)
            Log.i(
                ModuleEntry.TAG,
                "video: mux tracks video=$outVideo audio=$outAudio samples=$videoSamples/$audioSamples " +
                    "bytes=${temporary.length()} -> ${videoFile.length()}",
            )
            true
        } catch (t: Throwable) {
            Log.w(ModuleEntry.TAG, "video: mux failed", t)
            false
        } finally {
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { videoExtractor?.release() }
            runCatching { audioExtractor?.release() }
            temporary.delete()
        }
    }

    private fun firstTrack(extractor: MediaExtractor, prefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            if (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) return i
        }
        return -1
    }

    private fun readSample(extractor: MediaExtractor): Sample? {
        val size = extractor.sampleSize
        if (size <= 0L) return null
        val buffer = ByteBuffer.allocate(size.toInt())
        val read = extractor.readSampleData(buffer, 0)
        if (read <= 0) return null
        val sample = Sample(
            data = ByteArray(read).also { buffer.position(0); buffer.get(it) },
            ptsUs = extractor.sampleTime,
            flags = extractor.sampleFlags,
        )
        extractor.advance()
        return sample
    }

    private fun writeSample(muxer: MediaMuxer, track: Int, sample: Sample) {
        val info = MediaCodec.BufferInfo()
        info.set(0, sample.data.size, sample.ptsUs, sample.flags)
        muxer.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
    }

    private fun replace(target: File, replacement: File) {
        FileOutputStream(target).use { output ->
            replacement.inputStream().use { input -> input.copyTo(output) }
            output.fd.sync()
        }
    }

    private const val KEY_ROTATION = "rotation-degrees"
}
