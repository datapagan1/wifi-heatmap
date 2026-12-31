package dev.datapagan.heatmap.trial

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

internal const val WIDTH = 364
internal const val HEIGHT = 252
internal const val FIRST_SHA = "4e3262e3649c89f803bb48e75274939ec4fbadd54f040fcdb41f1b678b651d45"
internal const val SECOND_SHA = "8c01fb353402cd5551a7ebff93b62d21b42a64dc02027e1496c0222cf1962b06"
private const val COLORS = 3
private const val FEATURES = 4
private const val PATCHES = 468
private const val CHANNELS = 1536
private const val ROWS = 3L
private const val HOMOGENEOUS = 4L
private const val POSE = 16
private const val INTRINSICS = 9
private const val BYTE = 255
private const val GRID = 8
// The colour scaling the network was trained with.
@Suppress("MagicNumber") private val mean = floatArrayOf(.485f, .456f, .406f)
@Suppress("MagicNumber") private val deviation = floatArrayOf(.229f, .224f, .225f)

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

private fun FloatArray.direct(start: Int, size: Int): FloatBuffer =
    floats(size).also {
        it.put(this, start, size)
        it.rewind()
    }

/** The bundled synthetic home, and the depth a computer found for every eighth pixel of it. */
internal class Scene(private val rgb: ByteArray, cameras: ByteArray, reference: ByteArray) {
    private val cameras = cameras.floats()
    private val reference = reference.floats()
    val pictures = this.cameras.size / (POSE + INTRINSICS)

    init {
        require(pictures > 0 && rgb.size == pictures * COLORS * WIDTH * HEIGHT)
        require(this.cameras.size == pictures * (POSE + INTRINSICS))
        require(this.reference.size == pictures * (HEIGHT / GRID) * (WIDTH / GRID))
    }

    private fun ByteArray.floats() =
        ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().run {
            FloatArray(remaining()).also { get(it) }
        }

    fun image(): FloatBuffer {
        val out = floats(rgb.size)
        val size = WIDTH * HEIGHT
        for (i in rgb.indices) {
            val pixel = i / COLORS
            val c = i % COLORS
            val value = ((rgb[i].toInt() and BYTE) / BYTE.toFloat() - mean[c]) / deviation[c]
            out.put((pixel / size * COLORS + c) * size + pixel % size, value)
        }
        return out
    }

    fun poses(): FloatBuffer = cameras.direct(0, pictures * POSE)

    fun intrinsics(): FloatBuffer = cameras.direct(pictures * POSE, pictures * INTRINSICS)

    /** Sorted relative differences from the computer's depth. Anything not finite counts as 1. */
    fun differences(depth: List<FloatBuffer>): List<Float> {
        require(depth.size == pictures)
        val columns = WIDTH / GRID
        return reference.indices
            .map { i ->
                val y = i / columns % (HEIGHT / GRID) * GRID + GRID / 2
                val x = i % columns * GRID + GRID / 2
                val found = depth[i / (HEIGHT / GRID * columns)].get(y * WIDTH + x)
                (abs(found - reference[i]) / reference[i]).takeIf { it.isFinite() } ?: 1f
            }
            .sorted()
    }
}

/**
 * Runs the two exported parts of the network on the processor. The first sees all pictures at once.
 * The second takes one picture at a time, which keeps memory down. Terminating [stop] from another
 * thread ends the run with an OrtException.
 */
internal fun depth(
    files: Pair<File, File>,
    scene: Scene,
    threads: Int,
    stop: OrtSession.RunOptions,
    step: (String) -> Unit,
): List<FloatBuffer> {
    val env = OrtEnvironment.getEnvironment()
    val n = scene.pictures.toLong()
    val size = PATCHES * CHANNELS
    val features = List(FEATURES) { floats(scene.pictures * size) }
    OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(threads)
        options.setMemoryPatternOptimization(false)
        options.setCPUArenaAllocator(false)
        val open = mutableListOf<OnnxTensor>()
        fun tensor(data: FloatBuffer, vararg shape: Long) =
            OnnxTensor.createTensor(env, data, shape).also { open += it }
        try {
            step("Loading the first part")
            env.createSession(files.first.path, options).use { session ->
                val inputs =
                    mapOf(
                        "image" to
                            tensor(scene.image(), 1, n, ROWS, HEIGHT.toLong(), WIDTH.toLong()),
                        "extrinsics" to tensor(scene.poses(), 1, n, HOMOGENEOUS, HOMOGENEOUS),
                        "intrinsics" to tensor(scene.intrinsics(), 1, n, ROWS, ROWS),
                    )
                val outputs =
                    features.withIndex().associate { (i, data) ->
                        "f$i" to tensor(data, 1, n, PATCHES.toLong(), CHANNELS.toLong())
                    }
                step("Comparing all ${scene.pictures} pictures")
                session.run(inputs, emptySet(), outputs, stop).close()
            }
            step("Loading the second part")
            env.createSession(files.second.path, options).use { session ->
                step("Working out depth, one picture at a time")
                return List(scene.pictures) { i ->
                    val inputs =
                        features.withIndex().associate { (j, data) ->
                            val part = data.part(i * size, size)
                            "f$j" to tensor(part, 1, 1, PATCHES.toLong(), CHANNELS.toLong())
                        }
                    session.run(inputs, setOf("depth"), stop).use {
                        (it[0] as OnnxTensor).floatBuffer
                    }
                }
            }
        } finally {
            open.forEach { it.close() }
        }
    }
}
