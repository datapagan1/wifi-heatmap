package dev.datapagan.heatmap.overlay

import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.TrackingState
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall

private const val MIN_CAMERA_HEIGHT = .55f
private const val MAX_CAMERA_HEIGHT = 2.5f
private const val MIN_GROUND_AREA = .35f
internal const val FLOOR_LEVEL_TOLERANCE = .20f
private const val MAX_PLANES = 256
private const val MAX_VERTICES = 2048
private const val MIN_VERTICAL_EXTENT = .5f
private const val MIN_UP = .95f

internal fun Plane.tracked() = trackingState == TrackingState.TRACKING && subsumedBy == null

internal fun Plane.groundBelow(camera: Pose) =
    type == Plane.Type.HORIZONTAL_UPWARD_FACING &&
        camera.ty() - centerPose.ty() in MIN_CAMERA_HEIGHT..MAX_CAMERA_HEIGHT &&
        extentX * extentZ > MIN_GROUND_AREA

internal fun Pose.horizontal() = yAxis[1] >= MIN_UP

internal fun floorPoint(transform: Pose, x: Float, y: Float, z: Float): Pt {
    val p = transform.transformPoint(floatArrayOf(x, y, z))
    return Pt(p[0], p[2])
}

// This first tile is one floor, not stacked storeys. Only phone-height readings support it.
internal fun floorReadingPosition(transform: Pose, x: Float, y: Float, z: Float): Pt? {
    val p = transform.transformPoint(floatArrayOf(x, y, z))
    return Pt(p[0], p[2]).takeIf { p[1] in MIN_CAMERA_HEIGHT..MAX_CAMERA_HEIGHT }
}

internal fun Pose.cameraAboveFloor(camera: Pose) =
    inverse().compose(camera).ty() in MIN_CAMERA_HEIGHT..MAX_CAMERA_HEIGHT

private fun Plane.floorPolygon(relative: Pose): List<Pt> {
    val data = polygon.duplicate()
    return buildList {
        while (data.remaining() >= 2) add(floorPoint(relative, data.get(), 0f, data.get()))
    }
}

private fun Plane.wallLine(inverse: Pose): Wall {
    val center = centerPose
    val p = center.translation
    val normal = center.yAxis
    val x = normal[2] * extentX / 2f
    val z = -normal[0] * extentX / 2f
    return Wall(
        floorPoint(inverse, p[0] - x, p[1], p[2] - z),
        floorPoint(inverse, p[0] + x, p[1], p[2] + z),
        estimated = true,
    )
}

// Immutable snapshots of current ARCore geometry only, not previously cached world-space walls.
internal fun floorInput(
    anchor: Pose,
    planes: List<Plane>,
    camera: Pose,
    readings: List<FloorSignalReading>,
    radius: Float,
): FloorInput? {
    if (!anchor.horizontal() || planes.size > MAX_PLANES) return null
    val inverse = anchor.inverse()
    val ground = planes.filter {
        it.groundBelow(camera) && anchor.sameFloor(it.centerPose)
    }
    return if (
        ground.isEmpty() || ground.sumOf { it.polygon.remaining().toLong() / 2L } > MAX_VERTICES
    )
        null
    else {
        val floors = ground.map { it.floorPolygon(inverse.compose(it.centerPose)) }
        val walls =
            planes
                .filter { it.type == Plane.Type.VERTICAL && it.extentZ >= MIN_VERTICAL_EXTENT }
                .map { it.wallLine(inverse) }
        FloorInput(floors, walls, readings, radius)
    }
}
