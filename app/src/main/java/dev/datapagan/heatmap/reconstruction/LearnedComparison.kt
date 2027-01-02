package dev.datapagan.heatmap.reconstruction

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.os.Build
import android.os.Process
import android.system.Os
import dev.datapagan.heatmap.capture.CandidateModel
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.time.measureTimedValue

private const val MIB = 1024L * 1024
private const val SMALL_GROUP = 16
private const val LARGE_GROUP = 25
private const val GROUP_OVERLAP = 8
// The whole app's peak on a Galaxy S24+ was 2.3 and 3.2 GB for sideways pictures. Upright ones have
// as many pixels but were not measured there, so this leaves some room.
private const val SMALL_GROUP_BYTES = 2560 * MIB
private const val LARGE_GROUP_BYTES = 3584 * MIB
private const val FRAME_BYTES = MIB // One depth picture of the network in both forms.
private const val LEARNED_WEIGHT = .7f
private const val HALF_TURN = 180
private const val ROUTE_VALUES = 3

/**
 * The runtime without the telemetry of its official build. Use nothing else of it before this. The
 * manifest already leaves out what the telemetry needs; the variable holds for the whole process.
 */
private fun quietRuntime(): OrtEnvironment {
    Os.setenv("ORT_DISABLE_TELEMETRY", "1", true)
    return OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
}

/** Learned depth runs on 64-bit ARM only. */
internal fun learnedDepthSupported() = Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS

/** The two parts of the network for one shape of picture, both with their checked hashes. */
internal class NetworkFiles(val files: Pair<File, File>, val models: List<CandidateModel>)

internal enum class LearnedStage {
    PICTURES,
    NETWORK,
    SURFACE,
}

/** How many pictures the network may compare at once with the memory there is now. */
internal fun learnedGroupSize(available: MeasuredMemoryAvailable): Int {
    check(!available.systemLowMemory && available.systemHeadroomBytes >= SMALL_GROUP_BYTES) {
        "Not enough available memory for the network"
    }
    return if (available.systemHeadroomBytes >= LARGE_GROUP_BYTES) LARGE_GROUP else SMALL_GROUP
}

/** Whether this picture stands upright for the network, as in [forNetwork]. */
internal fun isUpright(width: Int, height: Int, degrees: Int) =
    if (degrees % HALF_TURN == 0) height > width else width > height

/**
 * Holds more than the app's memory can. Its file has no name from the start, so that Android drops
 * the pictures even if the app is killed.
 */
private class Spool(folder: File) : Closeable {
    private val file =
        File.createTempFile("learned", null, folder).let { name ->
            RandomAccessFile(name, "rw").also { check(name.delete()) { "Temporary file" } }
        }

    fun add(bytes: ByteArray): Long {
        val at = file.length()
        file.seek(at)
        file.write(bytes)
        return at
    }

    fun read(at: Long, size: Int): ByteArray {
        file.seek(at)
        return ByteArray(size).also(file::readFully)
    }

    override fun close() = file.close()
}

private class Lazily<T>(override val size: Int, private val read: (Int) -> T) : AbstractList<T>() {
    override fun get(index: Int) = read(index)
}

/** A picture as the network needs it. Its colours are [at] this place in the spool. */
private class Kept(from: ColourFrame, small: ColourPicture, private val at: Long) {
    val frameNs = from.frameNs
    val stretch = from.clipId to from.stretch
    val encoding = from.encoding
    val width = small.width
    val height = small.height
    val intrinsics = small.intrinsics
    val pose = small.anchorToCamera
    private val bytes = small.rgb.size

    fun picture(spool: Spool) =
        ColourPicture(width, height, spool.read(at, bytes), intrinsics, pose)
}

private fun ColourFrame.keep(spool: Spool): Kept {
    val small =
        ColourPicture(width, height, rgb, intrinsics, anchorToCamera).forNetwork(rotationDegrees)
    return Kept(this, small, spool.add(small.rgb))
}

private fun Spool.depths(depths: List<FloatArray>): List<FloatArray> {
    val size = depths[0].size
    val places = depths.map { depth ->
        val bytes = ByteBuffer.allocate(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        bytes.asFloatBuffer().put(depth)
        add(bytes.array())
    }
    return Lazily(places.size) { i ->
        val bytes = ByteBuffer.wrap(read(places[i], size * Float.SIZE_BYTES))
        FloatArray(size).also { bytes.order(ByteOrder.nativeOrder()).asFloatBuffer().get(it) }
    }
}

/** [frames] are the pictures that got a real size. */
internal class LearnedFrames(
    val frames: List<DepthFrame>,
    val models: List<CandidateModel>,
    val assumedMatrix: Int,
    val assumedRange: Int,
    val selected: Int,
    val settings: Map<String, String>,
)

/**
 * Every picture of [input] through the network, with real sizes from the recorded path.
 *
 * @param networks gives the network for upright pictures or for the others, and throws if it is
 *   missing. [network] runs it for one group.
 * @param folder is private to the app. Nothing stays there.
 * @param step gets the number of pictures or groups done. To cancel, throw from it.
 */
@Suppress("LongParameterList") // The choices of one run, and its two ways out.
internal fun learnedFrames(
    input: PictureInput,
    networks: (Boolean) -> NetworkFiles,
    most: Int,
    folder: File,
    step: (LearnedStage, Int) -> Unit,
    network: (NetworkFiles, List<ColourPicture>) -> NetworkDepth,
): LearnedFrames =
    Spool(folder).use { spool ->
        val used = linkedMapOf<Boolean, NetworkFiles>()
        val kept = mutableListOf<Kept>()
        input.frames { frame ->
            // Before the long part, so that a missing network shows at once.
            val upright = isUpright(frame.width, frame.height, frame.rotationDegrees)
            used.getOrPut(upright) { networks(upright) }
            kept += frame.keep(spool)
            step(LearnedStage.PICTURES, kept.size)
        }
        kept.sortBy { it.frameNs } // They come in the order of the video file.
        val pictures = Lazily(kept.size) { kept[it].picture(spool) }
        var groups = 0
        val sized =
            learnedDepth(pictures, kept.map { it.stretch }, most, GROUP_OVERLAP) { part ->
                val files = used.getValue(part[0].height > part[0].width)
                val found = network(files, part)
                step(LearnedStage.NETWORK, ++groups)
                NetworkDepth(spool.depths(found.depths), found.cameras)
            }
        val frames =
            kept.zip(sized.depths).mapNotNull { (from, depth) ->
                depth?.let {
                    DepthFrame(from.width, from.height, it, null, from.intrinsics, from.pose)
                }
            }
        check(frames.isNotEmpty()) { "Too little movement to give the pictures a real size" }
        LearnedFrames(
            frames,
            used.values.flatMap { it.models },
            kept.count { it.encoding.assumedMatrix },
            kept.count { it.encoding.assumedRange },
            kept.size,
            mapOf(
                "groups" to sized.groups.joinToString(" ") { "${it.first}-${it.last}" },
                "group_log_sizes" to sized.logSizes.joinToString(" "),
                "group_path_error_m" to sized.fits.joinToString(" ") { "${it?.leftOverM}" },
            ),
        )
    }

private fun memoryFor(bounds: FloatArray, route: FloatArray) =
    estimateMeasuredMemory(
        MeasuredMemoryInput(
            bounds,
            VOXEL_M,
            MAX_CELLS,
            MAX_POINTS,
            route.size / ROUTE_VALUES,
            FRAME_BYTES,
        )
    )

/**
 * Depth from the recorded pictures, then the same surface and walls as from measured depth. Writes
 * only a new comparison. The caller reserves the recording.
 *
 * @param running gets the handle whose `setTerminate` ends a running network from another thread.
 *   It is closed when the network is done and then throws. Everything else ends when [step] throws.
 */
@Suppress("LongParameterList") // As in runMeasuredComparison.
internal fun runLearnedComparison(
    index: ReplayColourIndex,
    input: PictureInput,
    networks: (Boolean) -> NetworkFiles,
    threads: Int,
    folder: File,
    outputParent: File,
    engineVersion: String,
    available: () -> MeasuredMemoryAvailable,
    running: (OrtSession.RunOptions) -> Unit,
    step: (LearnedStage, Int) -> Unit,
): File {
    check(learnedDepthSupported()) { "Learned depth needs a 64-bit ARM phone" }
    val most = learnedGroupSize(available())
    val runtime = quietRuntime()
    val (learned, depthTime) =
        measureTimedValue {
            OrtSession.RunOptions().use { stop ->
                running(stop)
                learnedFrames(input, networks, most, folder, step) { network, pictures ->
                    learnedGroupSize(available()) // Refuses if the memory is gone by now.
                    networkDepth(network.files, pictures, threads, stop)
                }
            }
        }
    val (result, surfaceTime) =
        measureTimedValue {
            measuredDepth(
                EngineInput({ learned.frames.asSequence() }, input.floorY, input.route),
                LEARNED_WEIGHT,
                { requireMeasuredMemory(memoryFor(it, input.route), available()) },
            ) {
                step(LearnedStage.SURFACE, it)
            }
        }
    val settings =
        result.settings +
            learned.settings +
            mapOf(
                "runtime" to "onnxruntime ${runtime.version}",
                "threads" to "$threads",
                "depth_ms" to "${depthTime.inWholeMilliseconds}",
                "surface_ms" to "${surfaceTime.inWholeMilliseconds}",
            )
    val run =
        LearnedPackageResult(
            EngineResult(result.walls, result.surface, settings),
            input.floorY,
            engineVersion,
        )
    return publishLearnedPackage(learned.provenance(index, most), run, outputParent) {
        step(LearnedStage.SURFACE, 2 * learned.frames.size)
    }
}

private fun LearnedFrames.provenance(index: ReplayColourIndex, most: Int) =
    LearnedPackageProvenance(
        index.root,
        index.source,
        index.basis,
        index.sampling,
        index.floorObservations,
        models,
        selected,
        frames.size,
        most,
        GROUP_OVERLAP,
        assumedMatrix,
        assumedRange,
    )
