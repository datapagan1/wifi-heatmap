package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.CandidateSource
import dev.datapagan.heatmap.capture.checkCandidateSourceFingerprints
import dev.datapagan.heatmap.capture.deriveCompleteCandidateSource
import java.io.File

private const val COLOUR_TRANSLATION_M = .20
private const val COLOUR_ROTATION_DEG = 15.0
private val COLOUR_SAMPLING = ReplaySampling(COLOUR_TRANSLATION_M, COLOUR_ROTATION_DEG)

/** Exact metadata of a kept coded image, before any crop/rotation or RGB conversion. */
internal data class ReplayColourView(
    val unit: ReplayVideoUnit,
    val clipId: Long,
    val stretch: Int,
    val anchorToCamera: FloatArray,
)

internal data class ColourExclusions(
    val missingPose: Int,
    val missingIntrinsics: Int,
    val invalidRoute: Int,
    val nonIncreasingFrame: Int,
    val thinned: Int,
)

@Suppress("LongParameterList") // Explicit immutable source, choices and coordinate evidence.
internal class ReplayColourIndex(
    val root: File,
    val source: CandidateSource,
    val clips: List<ReplayVideoIndex>,
    val selected: Map<Long, ReplayColourView>,
    val route: FloatArray,
    val basis: ReplayBasis,
    val floorObservations: FloorObservations?,
    val exclusions: ColourExclusions,
    val sampling: ReplaySampling,
) {
    /**
     * Mandatory before/after actual decoding and before publication; original source is reserved.
     */
    fun verify(checkpoint: () -> Unit) {
        checkCandidateSourceFingerprints(source, root, source.segment, checkpoint)
        require(root.listFiles()?.map { it.name }?.toSet() == source.files.keys)
    }
}

/**
 * One complete recording segment, all clips. Same levelled route and gravity as measured replay;
 * exact pose linkage only. Selected frames are retained as metadata, never decoded pixels.
 */
internal fun prepareColourReplay(
    root: File,
    segment: Long,
    maxIndexRecords: Int,
    maxUnitBytes: Int,
    checkpoint: () -> Unit = {},
): ReplayColourIndex {
    val source = deriveCompleteCandidateSource(root, segment, listOf("poses", "video"), checkpoint)
    return readColourReplay(root, source, maxIndexRecords, maxUnitBytes, checkpoint)
}

internal fun readColourReplay(
    root: File,
    source: CandidateSource,
    maxIndexRecords: Int,
    maxUnitBytes: Int,
    checkpoint: () -> Unit = {},
): ReplayColourIndex {
    val clips =
        readReplayVideoIndices(root, source, null, maxIndexRecords, maxUnitBytes, checkpoint)
    val videoRecords = clips.sumOf { it.units.size.toLong() + 1 }
    val poses = LinkedHashMap<Long, LinkedPose>()
    readReplayPoses(root, source, poses, checkpoint) {
        require(videoRecords + poses.size < maxIndexRecords) {
            "Colour replay exceeds working memory budget"
        }
    }
    val route = ReplayRoute()
    val basis = levelReplayRoute(poses, route, checkpoint)
    val selection = ColourSelection(poses, basis, maxIndexRecords - videoRecords - poses.size)
    for (clip in clips) selection.clip(clip, checkpoint)
    require(selection.views.isNotEmpty()) { "No exact registered camera pictures" }
    return ReplayColourIndex(
        root,
        source,
        clips,
        selection.views,
        route.toFloatArray(),
        basis,
        replayFloorObservations(poses, checkpoint),
        selection.exclusions(),
        COLOUR_SAMPLING,
    )
}

private class ColourSelection(
    private val poses: Map<Long, LinkedPose>,
    private val basis: ReplayBasis,
    private val remainingViews: Long,
) {
    val views = LinkedHashMap<Long, ReplayColourView>()
    private var missingPose = 0
    private var missingIntrinsics = 0
    private var invalidRoute = 0
    private var nonIncreasingFrame = 0
    private var thinned = 0
    private var lastTime = 0L
    private var kept: KeptView? = null

    // Decoding stays in packet order; selection sorts references only, bounded by charged units.
    // The per-record byte allowance must cover this temporary reference list too.
    fun clip(index: ReplayVideoIndex, checkpoint: () -> Unit) {
        kept =
            null // Even continuous recorded routes must never form an inference group across clips.
        for (unit in index.units.sortedBy { it.ptsUs }) {
            checkpoint()
            val pose =
                unit.poseId?.let {
                    requireNotNull(poses[it]) { "Video pose outside selected segment" }
                }
            if (pose != null)
                require(
                    pose.tracked &&
                        pose.camera != null &&
                        pose.frameNs == unit.frameNs &&
                        unit.frameNs > 0
                ) {
                    "Video frame does not match exact recorded pose"
                }
            if (unit.frameNs <= lastTime) {
                nonIncreasingFrame++
                continue
            }
            lastTime = unit.frameNs
            when {
                pose == null -> missingPose++
                unit.intrinsics == null -> missingIntrinsics++
                pose.anchor == null || pose.stretch == null -> invalidRoute++
                else -> add(index.clip.id, unit, pose)
            }
        }
    }

    private fun add(clipId: Long, unit: ReplayVideoUnit, pose: LinkedPose) {
        val camera = requireNotNull(pose.camera)
        val anchor = requireNotNull(pose.anchor)
        val stretch = requireNotNull(pose.stretch)
        val matrix = camera.anchorToPinhole(anchor, basis)
        val current = KeptView(stretch, basis.level(camera.positionIn(anchor)), matrix)
        if (kept?.let { !current.differs(it, COLOUR_SAMPLING) } == true) {
            thinned++
            return
        }
        require(views.size < remainingViews) { "Colour replay exceeds working memory budget" }
        kept = current
        views[unit.id] = ReplayColourView(unit, clipId, stretch, matrix)
    }

    fun exclusions() =
        ColourExclusions(missingPose, missingIntrinsics, invalidRoute, nonIncreasingFrame, thinned)
}
