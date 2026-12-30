package dev.datapagan.heatmap.capture

import com.google.ar.core.Camera
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.TreeMap
import kotlin.math.abs

private const val NS_PER_US = 1_000
// Past this the encoder is not keeping up. Frames are then left out instead of blocking the GL
// thread in eglSwapBuffers.
private const val MAX_IN_FLIGHT = 16
private const val PREFIX = 4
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

    fun requestKeyFrame()

    /** Ends the stream, delivers what is left and frees everything. */
    fun close()
}

/** What an encoder delivers, in decode order, from its own thread. */
internal interface VideoOutput {
    fun config(bytes: ByteArray)

    fun unit(bytes: ByteArray, ptsUs: Long, keyFrame: Boolean)

    fun failed()
}

internal typealias VideoEncoderFactory =
    (width: Int, height: Int, output: VideoOutput) -> VideoEncoder

private fun startsWithCode(bytes: ByteArray): Boolean {
    val zeros = bytes.takeWhile { it == 0.toByte() }.size
    return zeros in 2 until PREFIX && bytes.size > zeros + 1 && bytes[zeros] == 1.toByte()
}

/** [bytes] in Annex B framing, converted from 4-byte length prefixes if needed, else null. */
internal fun annexB(bytes: ByteArray): ByteArray? {
    val out = bytes.copyOf()
    var at = 0
    while (at + PREFIX <= bytes.size) {
        val length = ByteBuffer.wrap(bytes, at, PREFIX).int
        // A length of 1 is an Annex B start code.
        if (length !in 2..bytes.size - at - PREFIX) break
        ByteBuffer.wrap(out, at, PREFIX).putInt(1)
        at += PREFIX + length
    }
    return if (at > 0 && at == bytes.size) out else bytes.takeIf(::startsWithCode)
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
    private val drawing = Any() // Held while a frame is drawn. Taken before the monitor.
    // The centre and the top of the view, and where they are in the texture.
    private val view = floats(0f, 0f, 0f, 1f)
    private val upright = floats(0f, 0f, 0f, 0f)
    private var encoder: VideoEncoder? = null
    private val submitted = TreeMap<Long, VideoFrame>() // By presentation time in microseconds.
    private var last: VideoFrame? = null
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
    ) =
        synchronized(drawing) {
            if (recording.stopped) return@synchronized
            val encoder = if (broken) null else encoder ?: start(camera)
            // Without an encoder every further frame is missing from the video.
            if (encoder == null) recording.fail(CaptureStream.VIDEO)
            else if (submit(encoder, frame, camera, elapsedNs, segment))
                runCatching { encoder.draw(frame.timestamp, paint) }.onFailure { failed() }
        }

    /** Notes what the encoder is about to be given, so that its output can be matched. */
    private fun submit(
        encoder: VideoEncoder,
        frame: Frame,
        camera: Camera,
        elapsedNs: Long,
        segment: Int,
    ): Boolean =
        synchronized(recording) {
            val fits = submitted.size < MAX_IN_FLIGHT
            if (!fits) recording.fail(CaptureStream.VIDEO)
            else {
                val rotation = rotation(frame)
                // A new clip has to start with a keyframe.
                last?.let {
                    if (it.segment != segment || it.rotation != rotation) encoder.requestKeyFrame()
                }
                val next =
                    VideoFrame(
                        frame.timestamp,
                        elapsedNs,
                        segment,
                        rotation,
                        runCatching { camera.depthIntrinsics(encoder.width, encoder.height) }
                            .getOrNull(),
                    )
                last = next
                submitted[frame.timestamp / NS_PER_US] = next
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
            recording.onStop(::close)
        }
        return made
    }

    private fun close() {
        // Waits for a frame being drawn; none starts once the recording is stopped.
        synchronized(drawing) {}
        // Without the monitor: the last units arrive through it while the encoder drains.
        encoder?.close()
        synchronized(recording) {
            done = true
            repeat(submitted.size) { recording.fail(CaptureStream.VIDEO) }
            submitted.clear()
        }
    }

    override fun config(bytes: ByteArray) {
        synchronized(recording) {
            val next = annexB(bytes)
            if (next == null) failed()
            else if (!next.contentEquals(config)) {
                config = next
                configs++
                if (clip != null) encoder?.requestKeyFrame()
            }
        }
    }

    override fun unit(bytes: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        synchronized(recording) {
            if (done || broken) return
            // There are no B-frames, so output is in order: what was passed over never comes.
            val passed = submitted.headMap(ptsUs)
            if (passed.isNotEmpty()) {
                repeat(passed.size) { recording.fail(CaptureStream.VIDEO) }
                passed.clear()
                gap()
            }
            val frame = submitted.remove(ptsUs)
            val data = annexB(bytes)
            if (frame == null || data == null) {
                recording.fail(CaptureStream.VIDEO)
                gap()
            } else append(frame, data, ptsUs, keyFrame)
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
            recording.fail(CaptureStream.VIDEO)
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
        val size = data.size + (header?.bytes?.size ?: 0)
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
