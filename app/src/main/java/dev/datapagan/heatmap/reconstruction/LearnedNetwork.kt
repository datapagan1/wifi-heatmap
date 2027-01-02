package dev.datapagan.heatmap.reconstruction

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.hypot

private const val AXES = 3
private const val COLUMNS = 4
private const val POSE = AXES * COLUMNS
private const val FEATURES = 4
private const val PATCH = 14
private const val CHANNELS = 1536
private const val BYTE = 255
private const val HALF = .5f
private const val LEAST_SPREAD_M = .1f
// The colour scaling the network was trained with.
@Suppress("MagicNumber") private val mean = floatArrayOf(.485f, .456f, .406f)
@Suppress("MagicNumber") private val deviation = floatArrayOf(.229f, .224f, .225f)

/** What the network found for some pictures: see [DepthGroup]. */
internal class NetworkDepth(val depths: List<FloatArray>, val cameras: List<DoubleArray>)

/** Direct memory: the runtime reads and writes it without a second copy. */
private fun floats(size: Int): FloatBuffer =
    ByteBuffer.allocateDirect(size * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

private fun FloatBuffer.part(start: Int, size: Int): FloatBuffer {
    val part = duplicate()
    part.position(start)
    part.limit(start + size)
    return part.slice()
}

/** Where the camera with this 3x4 pose stands. */
internal fun FloatArray.centre() =
    DoubleArray(AXES) { axis ->
        -(0 until AXES).sumOf {
            this[it * COLUMNS + axis].toDouble() * this[it * COLUMNS + AXES]
        }
    }

private fun colours(pictures: List<ColourPicture>): FloatBuffer {
    val size = pictures[0].width * pictures[0].height
    val out = floats(pictures.size * AXES * size)
    for (picture in pictures) for (c in 0 until AXES) for (i in 0 until size) {
        val value = picture.rgb[i * AXES + c].toInt() and BYTE
        out.put((value / BYTE.toFloat() - mean[c]) / deviation[c])
    }
    out.rewind()
    return out
}

/** Poses relative to the first picture, with the path brought to the size the network knows. */
private fun poses(pictures: List<ColourPicture>): FloatBuffer {
    val centres = pictures.map { it.anchorToCamera.centre() }
    val away =
        centres
            .map { at ->
                val (x, y, z) = DoubleArray(AXES) { at[it] - centres[0][it] }
                hypot(hypot(x, y), z)
            }
            .sorted()
    val scale = maxOf(away[(away.size - 1) / 2], LEAST_SPREAD_M.toDouble())
    val first = pictures[0].anchorToCamera
    val out = floats(pictures.size * COLUMNS * COLUMNS)
    for ((picture, centre) in pictures.zip(centres)) {
        val pose = picture.anchorToCamera
        for (row in 0 until AXES) {
            fun dot(other: (Int) -> Double) =
                (0 until AXES).sumOf { pose[row * COLUMNS + it] * other(it) }
            for (column in 0 until AXES) {
                out.put(dot { first[column * COLUMNS + it].toDouble() }.toFloat())
            }
            out.put((dot { centres[0][it] - centre[it] } / scale).toFloat())
        }
        out.put(floatArrayOf(0f, 0f, 0f, 1f))
    }
    out.rewind()
    return out
}

private fun intrinsics(pictures: List<ColourPicture>): FloatBuffer {
    val out = floats(pictures.size * AXES * AXES)
    for (picture in pictures) {
        val (fx, fy, cx) = picture.intrinsics
        val cy = picture.intrinsics.last()
        // The network counts from the corner of the first pixel, not from its middle.
        out.put(floatArrayOf(fx, 0f, cx + HALF, 0f, fy, cy + HALF, 0f, 0f, 1f))
    }
    out.rewind()
    return out
}

/**
 * Runs the two exported parts of Depth Anything 3 BASE on the processor, as `network_depth` in
 * `tools/reconstruction/learned_recording.py` does. The first part sees all [pictures] at once, the
 * second one at a time, which keeps memory down. All come from [forNetwork], in one shape, and
 * [files] are the two parts for that shape. Terminating [stop] from another thread ends the run
 * with an OrtException.
 */
internal fun networkDepth(
    files: Pair<File, File>,
    pictures: List<ColourPicture>,
    threads: Int,
    stop: OrtSession.RunOptions,
): NetworkDepth {
    val height = pictures[0].height
    val width = pictures[0].width
    require(pictures.size > 1 && pictures.all { it.width == width && it.height == height }) {
        "Pictures for the network"
    }
    val env = OrtEnvironment.getEnvironment()
    val n = pictures.size
    val patches = height / PATCH * (width / PATCH)
    val size = patches * CHANNELS
    val features = List(FEATURES) { floats(pictures.size * size) }
    val open = mutableListOf<OnnxTensor>()
    fun tensor(data: FloatBuffer, vararg shape: Int) =
        OnnxTensor.createTensor(env, data, shape.map { it.toLong() }.toLongArray()).also {
            open += it
        }
    fun <T> session(file: File, use: (OrtSession) -> T) =
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(threads)
            options.setMemoryPatternOptimization(false)
            options.setCPUArenaAllocator(false)
            env.createSession(file.path, options).use(use)
        }
    try {
        val found =
            session(files.first) { session ->
                val inputs =
                    mapOf(
                        "image" to tensor(colours(pictures), 1, n, AXES, height, width),
                        "extrinsics" to tensor(poses(pictures), 1, n, COLUMNS, COLUMNS),
                        "intrinsics" to tensor(intrinsics(pictures), 1, n, AXES, AXES),
                    )
                val outputs =
                    features.withIndex().associate { (i, data) ->
                        "f$i" to tensor(data, 1, n, patches, CHANNELS)
                    }
                session.run(inputs, setOf("pose"), outputs, stop).use { result ->
                    val pose = (result["pose"].get() as OnnxTensor).floatBuffer
                    List(pictures.size) { i ->
                        FloatArray(POSE) { pose.get(i * POSE + it) }.centre()
                    }
                }
            }
        val depths =
            session(files.second) { session ->
                List(pictures.size) { i ->
                    val inputs =
                        features.withIndex().associate { (j, data) ->
                            val part = data.part(i * size, size)
                            "f$j" to tensor(part, 1, 1, patches, CHANNELS)
                        }
                    session.run(inputs, setOf("depth"), stop).use { result ->
                        val depth = (result[0] as OnnxTensor).floatBuffer
                        FloatArray(depth.remaining()).also(depth::get)
                    }
                }
            }
        return NetworkDepth(depths, found)
    } finally {
        open.forEach { it.close() }
    }
}

/**
 * Groups of at most [most] that never reach across two of the [stretches] of unbroken recording.
 */
internal fun learnedGroups(stretches: List<Any>, most: Int, overlap: Int): List<IntRange> {
    require(stretches.isNotEmpty()) { "No pictures" }
    val starts = stretches.indices.filter { it == 0 || stretches[it] != stretches[it - 1] }
    return (starts + stretches.size).zipWithNext().flatMap { (start, end) ->
        depthGroups(end - start, most, overlap, start)
    }
}

/**
 * Real depth for each of the [pictures], null without a size, from the [groups]. Same rules as
 * `learned_depth` in `tools/reconstruction/learned_recording.py`.
 */
internal fun learnedDepth(
    pictures: List<ColourPicture>,
    groups: List<IntRange>,
    checkpoint: () -> Unit = {},
    network: (List<ColourPicture>) -> NetworkDepth,
): SizedDepth {
    val cameras = pictures.map { it.anchorToCamera.centre() }
    val found = groups.map { range ->
        val part = pictures.slice(range)
        if (part.size > 1) network(part).let { DepthGroup(range, it.depths, it.cameras) }
        else { // The network compares pictures.
            val none = FloatArray(part[0].width * part[0].height)
            DepthGroup(range, listOf(none), cameras.slice(range))
        }
    }
    return sizedDepth(found, cameras, checkpoint)
}
