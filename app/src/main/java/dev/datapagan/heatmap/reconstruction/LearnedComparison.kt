package dev.datapagan.heatmap.reconstruction

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.os.Build
import android.os.Process
import android.system.Os
import dev.datapagan.heatmap.capture.CandidateModel
import java.io.File
import kotlin.time.TimeSource

private const val GROUP_OVERLAP = 8
private const val LEARNED_WEIGHT = .7f
private const val HALF_TURN = 180

/**
 * The runtime without the telemetry of its official build. Use nothing else of it before this. The
 * manifest already leaves out what the telemetry needs; the variable holds for the whole process.
 */
private fun quietRuntime(): OrtEnvironment =
    try {
        Os.setenv("ORT_DISABLE_TELEMETRY", "1", true)
        OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
    } catch (e: LinkageError) {
        throw IllegalStateException("The network cannot run on this phone", e)
    }

/**
 * The library is packaged for 64-bit ARM only. A translating emulator has it second in its list.
 */
internal fun learnedDepthSupported() =
    Process.is64Bit() && Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

/** The two parts of the network for one shape of picture, both with their checked hashes. */
internal class NetworkFiles(val files: Pair<File, File>, val models: List<CandidateModel>)

internal enum class LearnedStage {
    PICTURES,
    NETWORK,
    SURFACE,
}

/** Whether this picture stands upright for the network, as in [forNetwork]. */
internal fun isUpright(width: Int, height: Int, degrees: Int) =
    if (degrees % HALF_TURN == 0) height > width else width > height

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
 * Every picture of [input] through the network, with real sizes from the recorded path, for [use].
 * The frames are read from a temporary file, so they end with it.
 *
 * @param networks gives the network for upright pictures or for the others, and throws if it is
 *   missing. [network] runs it for one group.
 * @param folder is private to the app. Nothing stays there.
 * @param admit gets the bytes the last step needs, before the network starts and after it.
 * @param step gets the number of pictures or groups done. To cancel, throw from it.
 */
@Suppress("LongParameterList") // The choices of one run, and its ways out.
internal fun <T> learnedFrames(
    input: PictureInput,
    networks: (Boolean) -> NetworkFiles,
    most: Int,
    folder: File,
    admit: (Long) -> Unit,
    step: (LearnedStage, Int) -> Unit,
    network: (NetworkFiles, List<ColourPicture>) -> NetworkDepth,
    use: (LearnedFrames) -> T,
): T =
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
        val groups = learnedGroups(kept.map { it.stretch }, most, GROUP_OVERLAP)
        val needed = sizingBytes(groups.size, kept[0].width * kept[0].height)
        admit(needed)
        var done = 0
        val pictures = Lazily(kept.size) { kept[it].picture(spool) }
        val sized =
            learnedDepth(pictures, groups, { step(LearnedStage.NETWORK, done) }) { part ->
                val found = network(used.getValue(part[0].height > part[0].width), part)
                step(LearnedStage.NETWORK, ++done)
                if (done == groups.count { it.first < it.last }) admit(needed)
                NetworkDepth(spool.depths(found.depths), found.cameras)
            }
        check(sized.sized.isNotEmpty()) { "Too little movement to give the pictures a real size" }
        use(kept.frames(sized, used.values.flatMap { it.models }))
    }

private fun List<Kept>.frames(sized: SizedDepth, models: List<CandidateModel>) =
    LearnedFrames(
        Lazily(sized.sized.size) {
            val from = get(sized.sized[it])
            val depth = requireNotNull(sized.depths[sized.sized[it]])
            DepthFrame(from.width, from.height, depth, null, from.intrinsics, from.pose)
        },
        models,
        count { it.encoding.assumedMatrix },
        count { it.encoding.assumedRange },
        size,
        mapOf(
            "groups" to sized.groups.joinToString(" ") { "${it.first}-${it.last}" },
            "group_log_sizes" to sized.logSizes.joinToString(" "),
            "group_path_error_m" to sized.fits.joinToString(" ") { "${it?.leftOverM}" },
        ),
    )

/** Limits for reading the video, from the memory there is. Not limits on the recording. */
internal class PictureLimits(val pixels: Long, val unitBytes: Int, val rgbBytes: Long)

/** The choices of one run. [networks] is the folder of [importNetwork], [work] any private one. */
internal class LearnedRun(
    val floorY: Float,
    val limits: PictureLimits,
    val networks: File,
    val work: File,
    val threads: Int,
    val engineVersion: String,
)

/**
 * Publishes [handle] via [running] for the duration of [block] and always clears it with `null` in
 * `finally` before [handle] is closed, including when [running] or [block] throws.
 */
internal fun <R : AutoCloseable, T> withRunningHandle(
    handle: R,
    running: (R?) -> Unit,
    block: (R) -> T,
): T =
    handle.use { stop ->
        try {
            running(stop)
            block(stop)
        } finally {
            running(null)
        }
    }

/**
 * Depth from the recorded pictures, then the same surface and walls as from measured depth. Writes
 * only a new comparison. The caller reserves the recording.
 *
 * @param running gets the handle whose `setTerminate` ends a running network from another thread.
 *   It is always cleared with `null` in `finally` before the handle is closed, including on
 *   exceptions, so callers can serialize `setTerminate` against clearing under a lock without
 *   holding the lock during inference. Everything else ends when [step] or [checkpoint] throws.
 */
@Suppress("LongParameterList") // As in runMeasuredComparison.
internal fun runLearnedComparison(
    index: ReplayColourIndex,
    run: LearnedRun,
    outputParent: File,
    available: () -> MeasuredMemoryAvailable,
    running: (OrtSession.RunOptions?) -> Unit,
    checkpoint: () -> Unit,
    step: (LearnedStage, Int) -> Unit,
): File {
    check(learnedDepthSupported()) { "Learned depth needs a 64-bit ARM phone" }
    val most = available().let { now -> learnedGroupSize(now).also { requireGroupMemory(it, now) } }
    val runtime = quietRuntime()
    val limits = run.limits
    val input =
        index.pictureInput(
            run.floorY,
            limits.pixels,
            limits.unitBytes,
            limits.rgbBytes,
            checkpoint,
        )
    val start = TimeSource.Monotonic.markNow()
    return withRunningHandle(OrtSession.RunOptions(), running) { stop ->
        learnedFrames(
            input,
            { networkFiles(run.networks, it, checkpoint) },
            most,
            run.work,
            { requireSizingMemory(it, available()) },
            step,
            { network, pictures ->
                requireGroupMemory(most, available())
                networkDepth(network.files, pictures, run.threads, stop)
            },
        ) { learned ->
            val depthTime = start.elapsedNow()
            val result =
                measuredDepth(
                    EngineInput({ learned.frames.asSequence() }, input.floorY, input.route),
                    LEARNED_WEIGHT,
                    { requireMeasuredMemory(memoryFor(it, input.route), available()) },
                ) {
                    step(LearnedStage.SURFACE, it)
                }
            val settings =
                result.settings +
                    learned.settings +
                    mapOf(
                        "runtime" to "onnxruntime ${runtime.version}",
                        "threads" to "${run.threads}",
                        "depth_ms" to "${depthTime.inWholeMilliseconds}",
                        "total_ms" to "${start.elapsedNow().inWholeMilliseconds}",
                    )
            publishLearnedPackage(
                learned.provenance(index, most),
                LearnedPackageResult(
                    EngineResult(result.walls, result.surface, settings),
                    input.floorY,
                    run.engineVersion,
                ),
                outputParent,
                checkpoint,
            )
        }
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
