package dev.datapagan.heatmap.trial

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics as Camera
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Size
import android.util.SizeF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
import org.robolectric.shadows.ShadowCameraManager
import org.robolectric.shadows.StreamConfigurationMapBuilder

/** Robolectric has no joined cameras and no hidden values. */
@Implements(Camera::class)
class JoinedCamera : ShadowCameraCharacteristics() {
    var lenses = emptySet<String>()
    var hidden = emptyList<Camera.Key<*>>()

    @Implementation fun getPhysicalCameraIds() = lenses

    @Implementation fun getKeysNeedingPermission() = hidden
}

/** Android also has lenses that are not in the list, and cameras that cannot be read. */
@Implements(CameraManager::class)
class SomeCameras : ShadowCameraManager() {
    var unlisted = emptySet<String>()
    var broken = emptyMap<String, Exception>()

    @Implementation
    override fun getCameraIdList() =
        super.getCameraIdList().filter { it !in unlisted }.toTypedArray()

    @Implementation
    override fun getCameraCharacteristics(id: String): Camera {
        broken[id]?.let { throw it }
        return super.getCameraCharacteristics(id)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [JoinedCamera::class, SomeCameras::class])
class CamerasTest {
    private val manager =
        RuntimeEnvironment.getApplication().getSystemService(Context.CAMERA_SERVICE)
            as CameraManager
    private val some = Shadow.extract<SomeCameras>(manager)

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

    private fun camera(id: Int, known: String) =
        "Camera $id: focal length 5.0 mm, view 90 degrees, stabilised lens false, " +
            "calibration: $known"

    /** Camera 0 joins lens 2, which is not in Android's list, and lens 5, which is. */
    private fun phone() {
        val small = Size(640, 480)
        val medium = Size(1280, 960)
        val large = Size(4000, 3000)
        val back = CameraMetadata.LENS_FACING_BACK
        add("0", back, small, medium, large) {
            lenses = setOf("5", "2")
            set(
                Camera.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE,
                CameraMetadata.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_APPROXIMATE,
            )
        }
        add("1", CameraMetadata.LENS_FACING_FRONT, small) {}
        add("2", back, small, medium) { hidden = listOf(Camera.LENS_POSE_TRANSLATION) }
        add("5", back, small, medium, large) { set(Camera.LENS_DISTORTION, FloatArray(5)) }
        some.unlisted = setOf("2")
    }

    private fun lines() = manager.report().lines().drop(1).take(5)

    @Test
    fun `names unlisted lenses, hidden calibration and sizes in common, but no front camera`() {
        phone()
        assertEquals(
            listOf(
                camera(0, "none"),
                "  Joins lenses 2, 5. Timing: approximate",
                "  " + camera(2, "position (hidden)"),
                "  Lenses 2 and 5, sizes in common: 640x480, 1280x960",
                camera(5, "distortion"),
            ),
            lines(),
        )
    }

    @Test
    fun `a camera that cannot be read is named and the rest still reported`() {
        phone()
        some.broken =
            mapOf(
                "2" to IllegalArgumentException("gone"),
                "5" to CameraAccessException(CameraAccessException.CAMERA_DISCONNECTED),
            )
        val lines = lines()
        assertEquals(camera(0, "none"), lines[0])
        assertTrue(lines[2].startsWith("  Camera 2: could not be read"))
        assertTrue(lines[3].startsWith("  Lenses 2 and 5: could not be read"))
        assertTrue(lines[4].startsWith("Camera 5: could not be read"))
    }

    @Test
    fun `a phone without rear cameras is not an empty report`() =
        assertEquals("Android names none", lines()[0])
}
