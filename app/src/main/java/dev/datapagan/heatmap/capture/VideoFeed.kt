package dev.datapagan.heatmap.capture

import com.google.ar.core.Camera
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

private const val NS_PER_US = 1_000
// Past this the encoder is not keeping up. Frames are then left out instead of blocking the GL
// thread in eglSwapBuffers.
private const val MAX_IN_FLIGHT = 16
private const val DRAW_MS = 500L
private const val H264_TYPE = 0x1f
private const val H265_TYPE = 0x3f
private val START_CODE = byteArrayOf(0, 0, 1)
private const val H264_SPS = 7
private const val H264_PPS = 8
private const val H265_VPS = 32
private const val H265_SPS = 33
private const val H265_PPS = 34
private val H264_SETS = setOf(H264_SPS, H264_PPS)
private val H265_SETS = setOf(H265_VPS, H265_SPS, H265_PPS)
private const val TOP_V = 3 // Where the top of the view has its v.
private const val QUARTER = 90
private const val HALF = 180
private const val THREE_QUARTERS = 270

/**
 * Texture coordinates for the corners bottom-left, bottom-right, top-left, top-right of the encoder
 * surface. The encoder takes the top of the surface as row 0 of the coded image. Texture v = 0 is
 * row 0 of the camera image, so the top corners sample v = 0 and the coded image is the texture,
 * uncropped, with the same pixel rows as the texture intrinsics.
 */
internal val CODED_UV = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)

/** An encoder fed through its own input surface. */
internal interface VideoEncoder {
    val codec: CaptureVideoCodec
    val width: Int
    val height: Int

    /** GL thread. [paint] draws the camera image to fill the current viewport. */
    fun draw(timestampNs: Long, paint: () -> Unit)

    /** Returns at once: the caller holds the monitor that the output needs. */
    fun requestKeyFrame()

    /** Ends the stream, delivers what is left and frees everything. */
    fun close()
}

/** What an encoder delivers, in decode order, from its own thread. */
internal interface VideoOutput {
    fun config(codec: CaptureVideoCodec, bytes: ByteArray)

    fun unit(bytes: ByteArray, ptsUs: Long, keyFrame: Boolean)

    fun failed()
}

internal typealias VideoEncoderFactory =
    (width: Int, height: Int, output: VideoOutput) -> VideoEncoder

/** The NAL units of an Annex B stream without their start codes, or null if it is not one. */
internal fun nalUnits(bytes: ByteArray): List<ByteArray>? {
    if (!hasAnnexBStart(bytes)) return null
    val codes =
        (0..bytes.size - START_CODE.size).filter { at ->
            START_CODE.indices.all { bytes[at + it] == START_CODE[it] }
        }
    val units = codes.mapIndexed { i, code ->
        val from = code + START_CODE.size
        var to = codes.getOrElse(i + 1) { bytes.size }
        while (to > from && bytes[to - 1] == 0.toByte()) to-- // Padding, or a longer code.
        bytes.copyOfRange(from, to)
    }
    // The first bit of a unit is always 0.
    return units.takeIf { all -> all.all { it.isNotEmpty() && it[0] >= 0 } }
}

private fun CaptureVideoCodec.type(unit: ByteArray) =
    if (this == CaptureVideoCodec.H264) unit[0].toInt() and H264_TYPE
    else unit[0].toInt() shr 1 and H265_TYPE

/** Whether [config] has every kind of parameter set that a decoder needs. */
internal fun CaptureVideoCodec.complete(config: ByteArray) =
    nalUnits(config)
        .orEmpty()
        .map(::type)
        .containsAll(if (this == CaptureVideoCodec.H264) H264_SETS else H265_SETS)

/**
 * [old] updated with [new], which an encoder may deliver in parts or repeat. A complete [new] is
 * kept as it is. Null if [new] is not Annex B, which MediaCodec promises.
 */
internal fun CaptureVideoCodec.merge(old: ByteArray?, new: ByteArray): ByteArray? {
    val next = nalUnits(new) ?: return null
    val known = old?.let(::nalUnits).orEmpty()
    val replaced = next.map(::type)
    return when {
        next.all { unit -> known.any(unit::contentEquals) } -> old
        complete(new) -> new
        else ->
            (known.filter { type(it) !in replaced } + next).sortedBy(::type).fold(ByteArray(0)) {
                all,
                unit ->
                all + 0 + START_CODE + unit
            }
    }
}

/**
 * The clockwise rotation that shows the coded image upright, from the texture direction ([u] right,
 * [v] down) that points up on screen.
 */
internal fun presentationRotation(u: Float, v: Float) =
    when {
        abs(v) >= abs(u) -> if (v < 0) 0 else HALF
        u > 0 -> THREE_QUARTERS
        else -> QUARTER
    }

private fun floats(vararg values: Float): FloatBuffer =
    ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(values).rewind() }

private data class VideoFrame(
    val frameNs: Long,
    val elapsedNs: Long,
    val segment: Int,
    val rotation: Int,
    val intrinsics: CaptureIntrinsics?,
)

private data class ClipKey(val segment: Int, val rotation: Int, val config: Int)

/**
 * Matches encoder output to the camera frames it was given and records it. The monitor of
 * [recording] guards the matching state.
 */
// The path of one frame, one function per step and encoder callback.
@Suppress("TooManyFunctions")
internal class VideoFeed(
    private val recording: Recording,
    private val create: VideoEncoderFactory,
) : VideoOutput {
    private val drawing = ReentrantLock() // Held while drawing. Taken before the monitor.
    // The centre and the top of the view, and where they are in the texture.
    private val view = floats(0f, 0f, 0f, 1f)
    private val upright = floats(0f, 0f, 0f, 0f)
    private var encoder: VideoEncoder? = null
    private val submitted = TreeMap<Long, VideoFrame>() // By presentation time in microseconds.
    private var last: VideoFrame? = null
    private var sets: ByteArray? = null // Perhaps not complete yet.
    private var config: ByteArray? = null
    private var configs = 0
    private var clip: ClipKey? = null
    private var waiting = false // Frames were lost: nothing decodes until the next keyframe.
    @Volatile private var broken = false
    private var done = false

    /**
     * GL thread. The monitor is not held while drawing: the swap may wait for the encoder, which
     * may wait for its output thread, which needs the monitor.
     */
    fun frame(
        frame: Frame,
        camera: Camera,
        elapsedNs: Long,
        segment: Int,
        paint: () -> Unit,
    ): Unit = drawing.withLock {
        if (recording.stopped) return
        val encoder = if (broken) null else encoder ?: start(camera)
        // Without an encoder every further frame is missing from the video.
        if (encoder == null) recording.fail(CaptureStream.VIDEO)
        else if (submit(encoder, describe(encoder, frame, camera, elapsedNs, segment)))
            runCatching { encoder.draw(frame.timestamp, paint) }.onFailure { failed() }
    }

    private fun describe(
        encoder: VideoEncoder,
        frame: Frame,
        camera: Camera,
        elapsedNs: Long,
        segment: Int,
    ) =
        VideoFrame(
            frame.timestamp,
            elapsedNs,
            segment,
            rotation(frame),
            runCatching { camera.depthIntrinsics(encoder.width, encoder.height) }.getOrNull(),
        )

    /**
     * Notes what the encoder is about to be given, so that its output can be matched. With the
     * monitor held, so that no frame is accepted once the recording has stopped.
     */
    private fun submit(encoder: VideoEncoder, next: VideoFrame): Boolean =
        synchronized(recording) {
            val fits = !recording.stopped && !broken && submitted.size < MAX_IN_FLIGHT
            if (!fits) recording.fail(CaptureStream.VIDEO)
            else {
                // A new clip has to start with a keyframe.
                last?.let {
                    if (it.segment != next.segment || it.rotation != next.rotation)
                        encoder.requestKeyFrame()
                }
                last = next
                submitted[next.frameNs / NS_PER_US] = next
            }
            fits
        }

    private fun rotation(frame: Frame): Int {
        frame.transformCoordinates2d(
            Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
            view,
            Coordinates2d.TEXTURE_NORMALIZED,
            upright,
        )
        return presentationRotation(upright[2] - upright[0], upright[TOP_V] - upright[1])
    }

    private fun start(camera: Camera): VideoEncoder? {
        val made = runCatching {
            val (width, height) = camera.textureIntrinsics.imageDimensions
            create(width, height, this)
        }
            .getOrNull()
        if (made == null) failed()
        else {
            encoder = made
            if (!recording.onDrain(::close)) made.close()
        }
        return made
    }

    /** Writer thread. No frame is accepted any more, but one may still be being drawn. */
    private fun close() {
        // If it is stuck waiting for the encoder, closing the encoder frees it.
        runCatching { if (drawing.tryLock(DRAW_MS, TimeUnit.MILLISECONDS)) drawing.unlock() }
        // Without the monitor: the last units arrive through it. Whatever happens, the frames that
        // did not come out are counted.
        runCatching { encoder?.close() }
        synchronized(recording) {
            done = true
            repeat(submitted.size) { recording.videoLost() }
            submitted.clear()
        }
    }

    override fun config(codec: CaptureVideoCodec, bytes: ByteArray) {
        synchronized(recording) {
            val next = codec.merge(sets, bytes)
            if (next == null) failed()
            else if (next !== sets) {
                sets = next
                if (codec.complete(next)) {
                    config = next
                    configs++
                    if (clip != null) encoder?.requestKeyFrame()
                }
            }
        }
    }

    override fun unit(bytes: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        synchronized(recording) {
            if (done || broken) return
            // Output in input order was asked for. What is passed over counts as missing, also if
            // it comes later.
            val passed = submitted.headMap(ptsUs)
            if (passed.isNotEmpty()) {
                repeat(passed.size) { recording.videoLost() }
                passed.clear()
                gap()
            }
            val frame = submitted.remove(ptsUs)
            if (frame == null || !hasAnnexBStart(bytes)) {
                // One that matches no frame is late or repeated, and already counted.
                if (frame != null) recording.videoLost()
                gap()
            } else append(frame, bytes, ptsUs, keyFrame)
        }
    }

    override fun failed() {
        // Frames still with the encoder are counted when it closes, later ones as they arrive.
        broken = true
    }

    private fun gap() {
        waiting = true
        encoder?.requestKeyFrame()
    }

    private fun append(frame: VideoFrame, data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        val encoder = encoder ?: return
        val config = config
        val key = ClipKey(frame.segment, frame.rotation, configs)
        val fresh = key != clip
        val undecodable = (fresh || waiting) && !keyFrame
        if (config == null || undecodable) {
            recording.videoLost()
            return
        }
        val header =
            if (!fresh) null
            else
                CaptureVideo.Clip(
                    frame.elapsedNs,
                    frame.segment,
                    encoder.codec,
                    encoder.width,
                    encoder.height,
                    frame.rotation,
                    config,
                )
        val size = data.size.toLong() + (header?.bytes?.size ?: 0)
        val queued =
            recording.video(header, size, frame.frameNs, frame.segment) { clipId, poseId ->
                CaptureVideo.AccessUnit(
                    frame.elapsedNs,
                    frame.segment,
                    clipId,
                    frame.frameNs,
                    poseId,
                    ptsUs,
                    keyFrame,
                    frame.intrinsics,
                    data,
                )
            }
        if (queued) {
            clip = key
            waiting = false
        } else gap()
    }
}
