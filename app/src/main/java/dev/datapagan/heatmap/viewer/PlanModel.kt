package dev.datapagan.heatmap.viewer

import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.resolveOpenings
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val ASSUMED_ROOM_HEIGHT = 2.5f
internal const val MIN_ROOM_HEIGHT = 1f
internal const val MAX_ROOM_HEIGHT = 8f
// Rendering limits only: never truncate the editable plan or its saved cloud.
private const val MAX_MODEL_WALLS = 4096
private const val MAX_DISPLAY_POINTS = 180_000
private const val POINT_BYTES = 12L
private const val VERTEX_COMPONENTS = 3
private const val WALL_COMPONENTS = 18
private const val POINT_CHECK_INTERVAL = 1024
private const val HALF = .5f
private const val MIN_MODEL_RADIUS = .5f

/** Plan metres, centred for rendering; Y is up, and positive Z follows plan Y. */
internal data class ModelBounds(val lo: Pt, val hi: Pt, val height: Float) {
    val center = (lo + hi) * HALF
    val radius = max(MIN_MODEL_RADIUS, hypot(hypot(hi.x - lo.x, hi.y - lo.y), height) * HALF)

    fun x(p: Pt) = p.x - center.x

    fun z(p: Pt) = p.y - center.y

    // Texture row zero corresponds to lo.y (the same orientation as the saved heat raster).
    fun floorVertices(): FloatArray =
        floatArrayOf(
            x(lo),
            0f,
            z(lo),
            0f,
            0f,
            x(hi),
            0f,
            z(lo),
            1f,
            0f,
            x(lo),
            0f,
            z(hi),
            0f,
            1f,
            x(hi),
            0f,
            z(hi),
            1f,
            1f,
        )
}

internal data class PlanModel(
    val bounds: ModelBounds,
    val confirmed: FloatArray,
    val estimated: FloatArray,
    val openings: Int,
) {
    val confirmedCount = confirmed.size / WALL_COMPONENTS
    val estimatedCount = estimated.size / WALL_COMPONENTS
}

private fun List<Wall>.vertices(bounds: ModelBounds): FloatArray =
    FloatArray(size * WALL_COMPONENTS).also { result ->
        forEachIndexed { index, wall ->
            val ax = bounds.x(wall.a)
            val az = bounds.z(wall.a)
            val bx = bounds.x(wall.b)
            val bz = bounds.z(wall.b)
            // Two triangles, one vertical face. Doors have already been removed.
            floatArrayOf(
                    ax,
                    0f,
                    az,
                    bx,
                    0f,
                    bz,
                    ax,
                    bounds.height,
                    az,
                    ax,
                    bounds.height,
                    az,
                    bx,
                    0f,
                    bz,
                    bx,
                    bounds.height,
                    bz,
                )
                .copyInto(result, index * WALL_COMPONENTS)
        }
    }

private fun Pt.validModelPoint() = x.isFinite() && y.isFinite()

/** Read-only, finite geometry from exactly the selected plan; no inferred wall or room closure. */
internal fun planModel(floor: Floor, survey: Survey, height: Float): PlanModel {
    require(height in MIN_ROOM_HEIGHT..MAX_ROOM_HEIGHT)
    require(floor.walls.size <= MAX_MODEL_WALLS) { "Too many walls to display in 3D." }
    require(floor.walls.all { it.a.validModelPoint() && it.b.validModelPoint() })
    val (lo, hi) = floor.bounds(survey)
    require(lo.validModelPoint() && hi.validModelPoint() && hi.x > lo.x && hi.y > lo.y)
    val bounds = ModelBounds(lo, hi, height)
    require(bounds.center.validModelPoint() && bounds.radius.isFinite())
    val resolved = floor.walls.resolveOpenings(MAX_MODEL_WALLS)
    // An identical confirmed segment takes precedence over an estimated duplicate.
    val solids =
        resolved
            .filterNot(Wall::door)
            .sortedBy(Wall::estimated)
            .distinctBy { setOf(it.a, it.b) }
            .filter { it.a != it.b }
    return PlanModel(
        bounds,
        solids.filterNot(Wall::estimated).vertices(bounds),
        solids.filter(Wall::estimated).vertices(bounds),
        resolved.filter(Wall::door).distinctBy { setOf(it.a, it.b) }.size,
    )
}

internal data class ModelPoints(val vertices: FloatArray, val total: Long) {
    val displayed = vertices.size / VERTEX_COMPONENTS
}

/** Decode saved big-endian XYZ records, projecting only the display copy into model coordinates. */
internal suspend fun modelPoints(file: File, bounds: ModelBounds): ModelPoints =
    withContext(Dispatchers.IO) {
        require(file.isFile && file.length() % POINT_BYTES == 0L) { "Invalid saved point cloud." }
        val count = file.length() / POINT_BYTES
        val stride = max(1L, ceil(count.toDouble() / MAX_DISPLAY_POINTS).toLong())
        val displayed = if (count == 0L) 0 else ((count - 1) / stride + 1).toInt()
        val vertices = FloatArray(displayed * VERTEX_COMPONENTS)
        RandomAccessFile(file, "r").use { input ->
            repeat(displayed) { i ->
                if (i % POINT_CHECK_INTERVAL == 0) currentCoroutineContext().ensureActive()
                if (stride > 1L) input.seek(i * stride * POINT_BYTES)
                val p = Pt(input.readFloat(), input.readFloat())
                val height = input.readFloat()
                require(p.validModelPoint() && height.isFinite()) { "Invalid saved point." }
                val x = bounds.x(p)
                val z = bounds.z(p)
                require(x.isFinite() && z.isFinite())
                vertices[i * VERTEX_COMPONENTS] = x
                vertices[i * VERTEX_COMPONENTS + 1] = height
                vertices[i * VERTEX_COMPONENTS + 2] = z
            }
        }
        ModelPoints(vertices, count)
    }

private const val MIN_ELEVATION = 10f
private const val MAX_ELEVATION = 80f
private const val MIN_ZOOM = .4f
private const val MAX_ZOOM = 5f
private const val MAX_PAN = 2f
private const val FULL_TURN = 360f

/** Model camera input only; orbit, pan and zoom never edit the floor. */
internal data class ModelOrbit(
    val azimuth: Float = 40f,
    val elevation: Float = 35f,
    val zoom: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
) {
    fun rotate(dx: Float, dy: Float) =
        copy(
            azimuth = (azimuth + dx).mod(FULL_TURN),
            elevation = (elevation + dy).coerceIn(MIN_ELEVATION, MAX_ELEVATION),
        )

    fun magnify(factor: Float) = copy(zoom = (zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM))

    fun pan(dx: Float, dy: Float) =
        copy(
            panX = (panX + dx).coerceIn(-MAX_PAN, MAX_PAN),
            panY = (panY + dy).coerceIn(-MAX_PAN, MAX_PAN),
        )
}
