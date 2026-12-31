package dev.datapagan.heatmap.trial

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics as Camera
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Size
import android.util.SizeF
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowCameraCharacteristics
import org.robolectric.shadows.StreamConfigurationMapBuilder

/** Robolectric has no joined cameras and no hidden values. */
@Implements(Camera::class)
class JoinedCamera : ShadowCameraCharacteristics() {
    var lenses = emptySet<String>()
    var hidden = emptyList<Camera.Key<*>>()

    @Implementation fun getPhysicalCameraIds() = lenses

    @Implementation fun getKeysNeedingPermission() = hidden
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [JoinedCamera::class])
class CamerasTest {
    private val manager =
        RuntimeEnvironment.getApplication().getSystemService(Context.CAMERA_SERVICE)
            as CameraManager

    private fun add(id: String, facing: Int, vararg sizes: Size, more: JoinedCamera.() -> Unit) {
        val camera = ShadowCameraCharacteristics.newCameraCharacteristics()
        val streams = StreamConfigurationMapBuilder.newBuilder()
        sizes.forEach { streams.addOutputSize(ImageFormat.YUV_420_888, it) }
        Shadow.extract<JoinedCamera>(camera).apply {
            set(Camera.LENS_FACING, facing)
            set(Camera.LENS_INFO_AVAILABLE_FOCAL_LENGTHS, floatArrayOf(5f))
            set(Camera.SENSOR_INFO_PHYSICAL_SIZE, SizeF(10f, 7.5f))
            set(Camera.SCALER_STREAM_CONFIGURATION_MAP, streams.build())
            more()
        }
        shadowOf(manager).addCamera(id, camera)
    }

    @Test
    fun `names lenses, hidden calibration and sizes in common, but no front camera`() {
        val small = Size(640, 480)
        val medium = Size(1280, 960)
        val back = CameraMetadata.LENS_FACING_BACK
        add("0", back, small, medium, Size(4000, 3000)) {
            lenses = setOf("5", "2")
            set(
                Camera.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE,
                CameraMetadata.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_APPROXIMATE,
            )
        }
        add("1", CameraMetadata.LENS_FACING_FRONT, small) {}
        add("2", back, small, medium) { hidden = listOf(Camera.LENS_POSE_TRANSLATION) }
        add("5", back, small, medium, Size(4000, 3000)) {
            set(Camera.LENS_DISTORTION, FloatArray(5))
        }
        fun camera(id: Int, known: String) =
            "Camera $id: focal length 5.0 mm, view 90 degrees, stabilised lens false, " +
                "calibration: $known"
        assertEquals(
            listOf(
                camera(0, "none"),
                "  Joins lenses 2, 5. Timing: approximate",
                "  Lenses 2 and 5, sizes in common: 2, largest: 1280x960",
                camera(2, "position"),
                camera(5, "distortion"),
            ),
            manager.report().lines().drop(1).take(5),
        )
    }
}
