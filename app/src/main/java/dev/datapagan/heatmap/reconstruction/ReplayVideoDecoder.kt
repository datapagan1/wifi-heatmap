package dev.datapagan.heatmap.reconstruction

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import dev.datapagan.heatmap.capture.CaptureVideoCodec
import dev.datapagan.heatmap.capture.complete
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

private const val WAIT_US = 10_000L
private const val STALL_MS = 10_000L

/**
 * One borrowed coded image; no display rotation applied. Consume planes and output colour metadata
 * within [accept], not after it returns. Caller reserves the recording, verifies its source before
 * and after decoding, and admits memory for the codec and selected inference windows separately.
 */
@Suppress("LongParameterList") // Explicit limits, cancellation and synchronous consumer.
internal fun decodeReplayVideo(
    index: ReplayVideoIndex,
    configuration: File,
    packets: File,
    maxPixels: Long,
    maxUnitBytes: Int,
    decoderName: String? = null,
    checkpoint: () -> Unit = {},
    accept: (ReplayVideoUnit, Image, MediaFormat) -> Unit,
): String {
    val clip = index.clip
    require(clip.width.toLong() * clip.height <= maxPixels && maxPixels > 0)
    require(maxUnitBytes > 0 && clip.configuration.bytes in 1..maxUnitBytes)
    require(index.units.all { it.payload.bytes in 1..maxUnitBytes })
    checkpoint()
    val config = ByteArray(clip.configuration.bytes)
    RandomAccessFile(configuration, "r").use {
        it.seek(clip.configuration.offset)
        it.readFully(config)
    }
    require(clip.codec.complete(config)) { "Missing video codec parameter sets" }
    val mime =
        if (clip.codec == CaptureVideoCodec.H265) MediaFormat.MIMETYPE_VIDEO_HEVC
        else MediaFormat.MIMETYPE_VIDEO_AVC
    val format =
        MediaFormat.createVideoFormat(mime, clip.width, clip.height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, index.units.maxOf { it.payload.bytes })
            setByteBuffer("csd-0", ByteBuffer.wrap(config))
        }
    val decoder =
        if (decoderName == null) MediaCodec.createDecoderByType(mime)
        else MediaCodec.createByCodecName(decoderName)
    try {
        decoder.configure(format, null, null, 0)
        decoder.start()
        RandomAccessFile(packets, "r").use { file ->
            VideoDecodeLoop(decoder, index, file, checkpoint, accept).run()
        }
        return decoder.name
    } finally {
        decoder.release()
    }
}

private class VideoDecodeLoop(
    private val decoder: MediaCodec,
    private val index: ReplayVideoIndex,
    private val file: RandomAccessFile,
    private val checkpoint: () -> Unit,
    private val accept: (ReplayVideoUnit, Image, MediaFormat) -> Unit,
) {
    private val clock = ReplayVideoClock(index)
    private var fed = 0
    private var inputEnded = false
    private var outputEnded = false
    private val info = MediaCodec.BufferInfo()

    fun run() {
        var lastProgress = SystemClock.elapsedRealtime()
        while (!outputEnded) {
            checkpoint()
            check(SystemClock.elapsedRealtime() - lastProgress < STALL_MS) {
                "Video decoder stopped making progress"
            }
            val sent = feed()
            val received = drain()
            if (sent || received) lastProgress = SystemClock.elapsedRealtime()
        }
        check(inputEnded) { "Decoder ended before input" }
        clock.finish()
    }

    private fun feed(): Boolean {
        val input = if (inputEnded) -1 else decoder.dequeueInputBuffer(WAIT_US)
        if (input < 0) return false
        val unit = index.units.getOrNull(fed)
        if (unit == null) {
            decoder.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputEnded = true
        } else {
            val range = unit.payload
            val buffer = checkNotNull(decoder.getInputBuffer(input)).apply { clear() }
            require(range.bytes <= buffer.remaining()) {
                "Encoded access unit exceeds decoder buffer"
            }
            buffer.limit(range.bytes)
            val channel = file.channel
            channel.position(range.offset)
            while (buffer.hasRemaining()) {
                checkpoint()
                require(channel.read(buffer) > 0) { "Video payload changed during decode" }
            }
            decoder.queueInputBuffer(input, 0, range.bytes, unit.ptsUs, 0)
            clock.submit(unit)
            fed++
        }
        return true
    }

    private fun drain(): Boolean {
        val output = decoder.dequeueOutputBuffer(info, WAIT_US)
        if (output < 0) return output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
        try {
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val unit = clock.resolve(info.presentationTimeUs)
                checkNotNull(decoder.getOutputImage(output)) { "Decoder did not return an image" }
                    .use { image ->
                        val crop = image.cropRect
                        require(
                            image.format == ImageFormat.YUV_420_888 &&
                                crop.width() == index.clip.width &&
                                crop.height() == index.clip.height
                        ) {
                            "Decoded image format or coded crop differs"
                        }
                        checkpoint()
                        accept(unit, image, decoder.getOutputFormat(output))
                    }
            }
            outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        } finally {
            decoder.releaseOutputBuffer(output, false)
        }
        return true
    }
}
