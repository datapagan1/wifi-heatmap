package dev.datapagan.heatmap.trial

import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics as Camera
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import kotlin.math.atan

private val calibration =
    mapOf(
        "position" to Camera.LENS_POSE_TRANSLATION,
        "rotation" to Camera.LENS_POSE_ROTATION,
        "lens values" to Camera.LENS_INTRINSIC_CALIBRATION,
        "distortion" to Camera.LENS_DISTORTION,
    )

/**
 * What Android says about the rear cameras, for #331: could two lenses take a picture together? It
 * opens no camera. Without the camera permission Android hides the calibration values, but still
 * names those that exist.
 */
internal fun CameraManager.report(): String {
    val open = cameraIdList.toList()
    val lines = mutableListOf("Rear cameras of ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
    for (id in open) {
        lines +=
            read("Camera $id") {
                if (of(id)[Camera.LENS_FACING] != CameraMetadata.LENS_FACING_BACK) return@read null
                (listOf(describe(id)) + joined(id, open)).joinToString("\n")
            } ?: continue
    }
    if (lines.size == 1) lines += "Android names none"
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        lines +=
            read("Opening together") {
                "Separate cameras, not lenses of one camera, that Android can open together: " +
                    concurrentCameraIds.map { it.sorted() }
            }!!
    return lines.joinToString("\n")
}

/** A camera can disappear at any time. The rest of the report still counts. */
private fun read(what: String, task: () -> String?): String? =
    try {
        task()
    } catch (e: CameraAccessException) {
        "$what: could not be read, $e"
    } catch (e: IllegalArgumentException) {
        "$what: could not be read, $e"
    }

private fun CameraManager.joined(id: String, open: List<String>): List<String> {
    val lenses = of(id).physicalCameraIds.sorted()
    if (lenses.isEmpty()) return emptyList()
    val own = (lenses - open.toSet()).map { read("  Camera $it") { "  " + describe(it) }!! }
    val pairs = lenses.flatMapIndexed { i, a -> lenses.drop(i + 1).map { a to it } }
    return listOf("  Joins lenses ${lenses.joinToString()}. Timing: ${of(id).sync()}") +
        own +
        pairs.map { (a, b) ->
            read("  Lenses $a and $b") {
                // Android replaces a stream of the joined camera by one of the same size per lens.
                val sizes = sizes(id) intersect sizes(a) intersect sizes(b)
                "  Lenses $a and $b, sizes in common: " +
                    sizes.sortedBy { it.width * it.height }.joinToString().ifEmpty { "none" }
            }!!
        }
}

private fun CameraManager.of(id: String) = getCameraCharacteristics(id)

internal fun CameraManager.sizes(id: String) =
    of(id)[Camera.SCALER_STREAM_CONFIGURATION_MAP]
        ?.getOutputSizes(ImageFormat.YUV_420_888)
        .orEmpty()
        .toSet()

internal fun Camera.sync() =
    when (get(Camera.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE)) {
        CameraMetadata.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_CALIBRATED -> "calibrated"
        CameraMetadata.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_APPROXIMATE -> "approximate"
        null -> "missing"
        else -> "unknown"
    }

private val Camera.focal
    get() = get(Camera.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()

/** The horizontal view angle in degrees, if the camera says enough to know it. */
internal fun Camera.view(): Double? {
    val focal = focal
    val width = get(Camera.SENSOR_INFO_PHYSICAL_SIZE)?.width
    return if (focal == null || width == null) null
    else Math.toDegrees(2 * atan(width / (2.0 * focal)))
}

private fun CameraManager.describe(id: String): String {
    val camera = of(id)
    val view = camera.view()?.let { "%.0f degrees".format(it) } ?: "unknown"
    val hidden = camera.keysNeedingPermission
    val known = calibration.mapNotNull { (name, key) ->
        if (camera[key] != null) name else if (key in hidden) "$name (hidden)" else null
    }
    val steady =
        camera[Camera.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]?.contains(
            CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
        ) == true
    return "Camera $id: focal length ${camera.focal} mm, view $view, stabilised lens $steady, " +
        "calibration: ${known.ifEmpty { listOf("none") }.joinToString()}"
}
