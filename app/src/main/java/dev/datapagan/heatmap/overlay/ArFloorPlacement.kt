package dev.datapagan.heatmap.overlay

import com.google.ar.core.Plane
import com.google.ar.core.Pose
import kotlin.math.abs
import kotlin.math.max

private const val RELOCATE_MARGIN_METRES = 1.5f

internal enum class TilePosition {
    Center,
    Margin,
    Outside,
}

// Evaluate the phone's horizontal position in the actual (possibly rotated) anchor frame.
internal fun Pose.tilePosition(camera: Pose): TilePosition {
    val local = inverse().compose(camera)
    val distance = max(abs(local.tx()), abs(local.tz()))
    return when {
        distance > AR_TILE_HALF_METRES -> TilePosition.Outside
        distance > AR_TILE_HALF_METRES - RELOCATE_MARGIN_METRES -> TilePosition.Margin
        else -> TilePosition.Center
    }
}

// Orthogonally project the camera onto the tracked plane in that plane's own coordinates.
internal fun Pose.projectedFloorPose(camera: Pose): Pose {
    val local = inverse().compose(camera)
    return compose(Pose.makeTranslation(local.tx(), 0f, local.tz()))
}

internal fun Plane.anchorUnder(camera: Pose): Pose? =
    centerPose.projectedFloorPose(camera).takeIf { isPoseInPolygon(it) }

internal fun Pose.sameFloor(plane: Pose) =
    abs(inverse().compose(plane).ty()) <= FLOOR_LEVEL_TOLERANCE

// Recenter only on a same-level, tracked polygon containing the projected phone position.
internal fun relocationTarget(ground: List<Plane>, floor: Pose, camera: Pose): Pair<Plane, Pose>? =
    ground
        .filter { floor.sameFloor(it.centerPose) }
        .mapNotNull { plane -> plane.anchorUnder(camera)?.let { plane to it } }
        .minByOrNull { (_, pose) -> abs(floor.inverse().compose(pose).ty()) }
