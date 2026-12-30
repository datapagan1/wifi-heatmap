package dev.datapagan.heatmap.capture

import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val POINT_VALUES = 4
private const val CONFIDENCE_INDEX = POINT_VALUES - 1
private const val POINT_BYTES = POINT_VALUES * Float.SIZE_BYTES + Int.SIZE_BYTES
private const val POLYGON_COORDS = 2
private const val POLYGON_VERTEX_BYTES = POLYGON_COORDS * Float.SIZE_BYTES
private const val TRANSFORM_VALUES = 7
private const val GEOMETRY_BATCH = 4096

internal val GEOMETRY_STREAMS = setOf(CaptureStream.FEATURE_POINTS, CaptureStream.PLANES)
internal const val GEOMETRY_PREFIX = "id,elapsed_ns,frame_ns,segment,pose_id,"
internal const val POINT_HEADER = GEOMETRY_PREFIX + "point_ns,count,offset\n"
internal const val PLANE_HEADER =
    GEOMETRY_PREFIX +
        "plane_id,type,tracking,subsumed_by,x,y,z,qx,qy,qz,qw,extent_x,extent_z,count,offset\n"

/** AR acquisition frame. A missing pose does not prevent preserving what ARCore returned. */
internal data class GeometryFrame(
    val elapsedNs: Long,
    val frameNs: Long,
    val segment: Int,
    val poseId: Long?,
) {
    init {
        require(elapsedNs >= 0 && frameNs >= 0 && segment >= 0)
        require(poseId == null || poseId >= 0)
    }
}

internal enum class CapturePlaneType {
    HORIZONTAL_UPWARD_FACING,
    HORIZONTAL_DOWNWARD_FACING,
    VERTICAL,
}

/** The arrays are copied by acquisition and owned by the writer until the append returns. */
internal sealed class CaptureGeometry(val stream: CaptureStream, val frame: GeometryFrame) {
    abstract val count: Int
    abstract val size: Long

    abstract fun metadata(): List<Any?>

    abstract fun writePayload(sink: FileOutputStream)

    /** ARCore world XYZ metres and per-point confidence; point IDs are native signed int32. */
    class Points(
        frame: GeometryFrame,
        val pointNs: Long,
        private val xyzw: FloatArray,
        private val ids: IntArray,
    ) : CaptureGeometry(CaptureStream.FEATURE_POINTS, frame) {
        override val count = ids.size
        override val size = count.toLong() * POINT_BYTES

        init {
            require(pointNs >= 0 && xyzw.size.toLong() == count.toLong() * POINT_VALUES)
            require(xyzw.all(Float::isFinite))
            require(ids.indices.all { xyzw[POINT_VALUES * it + CONFIDENCE_INDEX] in 0f..1f })
        }

        override fun metadata() = listOf(pointNs)

        override fun writePayload(sink: FileOutputStream) =
            writeElements(sink, count, POINT_BYTES) { i, b ->
                for (j in 0 until POINT_VALUES) b.putFloat(xyzw[POINT_VALUES * i + j])
                b.putInt(ids[i])
            }
    }

    /** Plane-local polygon X/Z pairs, in metres relative to the observed world center pose. */
    @Suppress("LongParameterList") // One record of the documented capture schema.
    class Plane(
        frame: GeometryFrame,
        val planeId: Long,
        val type: CapturePlaneType,
        val tracking: CaptureTracking,
        val subsumedBy: Long?,
        val center: CaptureTransform?,
        val extentX: Float?,
        val extentZ: Float?,
        private val polygon: FloatArray,
    ) : CaptureGeometry(CaptureStream.PLANES, frame) {
        override val count = polygon.size / POLYGON_COORDS
        override val size = count.toLong() * POLYGON_VERTEX_BYTES

        init {
            require(
                planeId >= 0 && (subsumedBy == null || subsumedBy >= 0 && subsumedBy != planeId)
            )
            require(polygon.size % POLYGON_COORDS == 0 && polygon.all(Float::isFinite))
            require((extentX == null) == (extentZ == null))
            require(listOfNotNull(extentX, extentZ).all { it.isFinite() && it >= 0 })
            require(center != null || polygon.isEmpty() && extentX == null)
            require(tracking != CaptureTracking.TRACKING || center != null && extentX != null)
        }

        override fun metadata() =
            listOf(planeId, type, tracking, subsumedBy) +
                (center?.values() ?: List(TRANSFORM_VALUES) { null }) +
                listOf(extentX, extentZ)

        override fun writePayload(sink: FileOutputStream) =
            writeElements(sink, count, POLYGON_VERTEX_BYTES) { i, b ->
                b.putFloat(polygon[POLYGON_COORDS * i])
                b.putFloat(polygon[POLYGON_COORDS * i + 1])
            }
    }
}

/** Fixed working buffer, not a limit on the number of observations. */
private inline fun writeElements(
    sink: FileOutputStream,
    count: Int,
    stride: Int,
    put: (Int, ByteBuffer) -> Unit,
) {
    if (count == 0) return
    val batch = minOf(GEOMETRY_BATCH, count)
    val buffer = ByteBuffer.allocate(batch * stride).order(ByteOrder.LITTLE_ENDIAN)
    var start = 0
    while (start < count) {
        val n = minOf(batch, count - start)
        buffer.clear()
        for (i in start until start + n) put(i, buffer)
        sink.write(buffer.array(), 0, n * stride)
        start += n
    }
}
