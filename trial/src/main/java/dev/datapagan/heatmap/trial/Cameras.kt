package dev.datapagan.heatmap.trial

import android.graphics.ImageFormat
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
    val back = open.filter { of(it)[Camera.LENS_FACING] == CameraMetadata.LENS_FACING_BACK }
    val lines = mutableListOf("Rear cameras of ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
    for (id in back) {
        val lenses = of(id).physicalCameraIds.sorted()
        lines += describe(id)
        if (lenses.isEmpty()) continue
        val sync =
            when (of(id)[Camera.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE]) {
                CameraMetadata.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_CALIBRATED -> "calibrated"
                CameraMetadata.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_APPROXIMATE -> "approximate"
                else -> "unknown"
            }
        lines += "  Joins lenses ${lenses.joinToString()}. Timing: $sync"
        lines += (lenses - open.toSet()).map { "  " + describe(it) }
        for ((i, a) in lenses.withIndex()) for (b in lenses.drop(i + 1)) {
            // Android replaces a stream of the joined camera by one of the same size per lens.
            val sizes = sizes(id) intersect sizes(a) intersect sizes(b)
            val largest = sizes.maxByOrNull { it.width.toLong() * it.height }
            lines += "  Lenses $a and $b, sizes in common: ${sizes.size}, largest: $largest"
        }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        lines += "Cameras Android can open together: ${concurrentCameraIds.map { it.sorted() }}"
    return lines.joinToString("\n")
}

private fun CameraManager.of(id: String) = getCameraCharacteristics(id)

private fun CameraManager.sizes(id: String) =
    of(id)[Camera.SCALER_STREAM_CONFIGURATION_MAP]
        ?.getOutputSizes(ImageFormat.YUV_420_888)
        .orEmpty()
        .toSet()

private fun CameraManager.describe(id: String): String {
    val camera = of(id)
    val focal = camera[Camera.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.minOrNull()
    val width = camera[Camera.SENSOR_INFO_PHYSICAL_SIZE]?.width
    val view =
        if (focal == null || width == null) "unknown"
        else "%.0f degrees".format(Math.toDegrees(2 * atan(width / (2.0 * focal))))
    val hidden = camera.keysNeedingPermission
    val known = calibration.filterValues { it in hidden || camera[it] != null }.keys
    val steady =
        camera[Camera.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]?.contains(
            CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
        ) == true
    return "Camera $id: focal length $focal mm, view $view, stabilised lens $steady, " +
        "calibration: ${known.ifEmpty { listOf("none") }.joinToString()}"
}
