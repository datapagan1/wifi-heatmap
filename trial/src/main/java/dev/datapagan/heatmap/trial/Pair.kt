package dev.datapagan.heatmap.trial

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics as Camera
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs
import kotlin.math.hypot

internal const val PAIR_SECONDS = 20L
private const val WAIT_SECONDS = 5L
private const val IMAGES = 4
private const val AXES = 3
private const val GYRO_PERIOD_US = 5000
private const val FOCUS_DIOPTRE = 0.5f
private const val NANOS_PER_MS = 1e6

/** What arrived during one run. Written on the camera thread, read after it has ended. */
private class Heard(ids: List<String>) :
    CameraCaptureSession.CaptureCallback(), SensorEventListener {
    val images = ids.associateWith { mutableListOf<Long>() }
    val shots = ids.associateWith { mutableListOf<Shot>() }
    val gyro = mutableListOf<Long>()
    var fastest = 0.0
    val axes = DoubleArray(AXES)
    var failed = 0
    var lost = 0

    override fun onCaptureCompleted(
        session: CameraCaptureSession,
        request: CaptureRequest,
        result: TotalCaptureResult,
    ) {
        val physical: Map<String, CaptureResult> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) result.physicalCameraTotalResults
            else @Suppress("DEPRECATION") result.physicalCameraResults
        physical.forEach { (id, one) -> shots[id]?.add(shot(one)) }
    }

    override fun onCaptureFailed(
        session: CameraCaptureSession,
        request: CaptureRequest,
        failure: CaptureFailure,
    ) {
        failed++
    }

    override fun onCaptureBufferLost(
        session: CameraCaptureSession,
        request: CaptureRequest,
        target: Surface,
        frameNumber: Long,
    ) {
        lost++
    }

    override fun onSensorChanged(event: SensorEvent) {
        gyro += event.timestamp
        val (x, y, z) = event.values
        for (i in axes.indices) axes[i] = maxOf(axes[i], abs(event.values[i]).toDouble())
        fastest = maxOf(fastest, hypot(hypot(x, y), z).toDouble())
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
}

private fun List<Double>.averageOrNull() = if (isEmpty()) null else average()

private fun shot(result: CaptureResult): Shot {
    fun ms(key: CaptureResult.Key<Long>) = result[key]?.let { it / NANOS_PER_MS }
    val ois = result[CaptureResult.STATISTICS_OIS_SAMPLES]
    // Focal length x and y, centre x and y, skew.
    val centre = result[CaptureResult.LENS_INTRINSIC_CALIBRATION]
    val crop = result[CaptureResult.SCALER_CROP_REGION]
    return Shot(
        result[CaptureResult.SENSOR_TIMESTAMP],
        mapOf(
            "Exposure ms" to ms(CaptureResult.SENSOR_EXPOSURE_TIME),
            "Frame duration ms" to ms(CaptureResult.SENSOR_FRAME_DURATION),
            "Rolling shutter ms" to ms(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
            "Focal length mm" to result[CaptureResult.LENS_FOCAL_LENGTH]?.toDouble(),
            "Focus dioptre" to result[CaptureResult.LENS_FOCUS_DISTANCE]?.toDouble(),
            "Stabiliser samples" to ois?.size?.toDouble(),
            "Stabiliser shift x px" to ois?.map { it.xshift.toDouble() }?.averageOrNull(),
            "Stabiliser shift y px" to ois?.map { it.yshift.toDouble() }?.averageOrNull(),
            "Lens centre x px" to centre?.component3()?.toDouble(),
            "Lens centre y px" to centre?.component4()?.toDouble(),
            "Crop left px" to crop?.left?.toDouble(),
            "Crop top px" to crop?.top?.toDouble(),
            "Crop width px" to crop?.width()?.toDouble(),
            "Video stabilisation mode" to
                result[CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE]?.toDouble(),
        ),
        result[CaptureResult.LENS_OPTICAL_STABILIZATION_MODE],
    )
}

private fun calibration(id: String, camera: Camera): List<String> {
    fun line(name: String, value: Any?) = "  $name: ${value ?: "missing"}"
    return listOf(
        "Calibration of lens $id",
        line("Position m", camera[Camera.LENS_POSE_TRANSLATION]?.contentToString()),
        line("Rotation", camera[Camera.LENS_POSE_ROTATION]?.contentToString()),
        line("Position reference", camera[Camera.LENS_POSE_REFERENCE]),
        line("Lens values", camera[Camera.LENS_INTRINSIC_CALIBRATION]?.contentToString()),
        line("Distortion", camera[Camera.LENS_DISTORTION]?.contentToString()),
        line("Active array", camera[Camera.SENSOR_INFO_ACTIVE_ARRAY_SIZE]?.flattenToString()),
        line(
            "Array before correction",
            camera[Camera.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE]?.flattenToString(),
        ),
        line("Time source", if (camera.realtime) "realtime" else "unknown"),
        line("Minimum focus dioptre", camera[Camera.LENS_INFO_MINIMUM_FOCUS_DISTANCE]),
        line(
            "Stabiliser modes",
            camera[Camera.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]?.contentToString(),
        ),
        line(
            "Stabiliser data modes",
            camera[Camera.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES]?.contentToString(),
        ),
    )
}

private val Camera.realtime
    get() =
        get(Camera.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME

private fun <T> CompletableFuture<T>.await(doing: String): T =
    try {
        get(WAIT_SECONDS, TimeUnit.SECONDS)
    } catch (e: TimeoutException) {
        throw IllegalStateException("Timed out while $doing", e)
    }

/**
 * One run of two lenses of one rear camera together. Only the time of each picture is read, and the
 * picture is closed at once.
 */
internal class PairRun(
    private val cameras: CameraManager,
    private val sensors: SensorManager?,
    private val steady: Boolean,
    private val say: (String) -> Unit,
) {
    private val opened = CompletableFuture<CameraDevice>()
    private val configured = CompletableFuture<CameraCaptureSession>()
    private val ended = CompletableFuture<Unit>()

    /** May be called from any thread. */
    fun stop(reason: String) {
        val why = IllegalStateException(reason)
        configured.completeExceptionally(why)
        ended.completeExceptionally(why)
    }

    /** Blocks until the run is over and everything is closed. */
    fun run() {
        val joined =
            cameras.cameraIdList.filter {
                val camera = cameras.getCameraCharacteristics(it)
                camera[Camera.LENS_FACING] == CameraMetadata.LENS_FACING_BACK &&
                    camera.physicalCameraIds.size >= 2
            }
        val found = joined.firstNotNullOfOrNull { id ->
            val lenses = cameras.getCameraCharacteristics(id).physicalCameraIds.sorted()
            choosePair(
                    lenses.map {
                        Lens(it, cameras.getCameraCharacteristics(it).view(), cameras.sizes(it))
                    }
                )
                ?.let { id to it }
        }
        if (found != null) record(found.first, found.second)
        else if (joined.isEmpty()) say("No rear camera joins two lenses. Nothing was measured.")
        else say("No two joined lenses have a picture size in common. Nothing was measured.")
    }

    private fun record(id: String, choice: Choice) {
        val ids = listOf(choice.first, choice.second)
        say("Camera $id, lenses ${ids.joinToString(" and ")} at ${choice.size}")
        val lenses = ids.map { cameras.getCameraCharacteristics(it) }
        ids.zip(lenses).forEach { (lens, camera) -> calibration(lens, camera).forEach(say) }
        val (a, b) = lenses.map { it[Camera.LENS_POSE_TRANSLATION] }
        say(
            "Distance between the lenses: ${distanceMm(a, b)?.let { "%.2f mm".format(it) } ?: "missing"}"
        )

        val thread = HandlerThread("pair").apply { start() }
        val handler = Handler(thread.looper)
        val heard = Heard(ids)
        val readers = ids.map { lens ->
            val size = choice.size
            ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, IMAGES)
                .apply {
                    val times = heard.images.getValue(lens)
                    setOnImageAvailableListener(
                        { reader -> reader.acquireNextImage()?.use { times += it.timestamp } },
                        handler,
                    )
                }
        }
        try {
            val device = open(id, handler)
            val request = request(device, cameras.getCameraCharacteristics(id), readers)
            val session = configure(device, ids.zip(readers), request, handler)
            measure(session, request, heard, handler)
        } finally {
            sensors?.unregisterListener(heard)
            // A camera that opens after a timeout is closed too, and only then the thread ends.
            opened.whenComplete { device, _ ->
                device?.close()
                thread.quitSafely()
            }
            if (opened.isDone) thread.join()
            readers.forEach { it.close() }
        }
        ids.forEach { lens ->
            lensText(lens, heard.images.getValue(lens), heard.shots.getValue(lens)).forEach(say)
        }
        matchText(heard.images.getValue(ids[0]), heard.images.getValue(ids[1])).forEach(say)
        say("Failed captures: ${heard.failed}. Lost pictures: ${heard.lost}")
        val shared = (lenses + cameras.getCameraCharacteristics(id)).all { it.realtime }
        gyroText(heard.gyro, heard.fastest, heard.axes, shared).forEach(say)
    }

    // PairActivity asks for the permission before a run starts.
    @SuppressLint("MissingPermission")
    private fun open(id: String, handler: Handler): CameraDevice {
        val state =
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!opened.complete(camera)) camera.close()
                }

                override fun onDisconnected(camera: CameraDevice) =
                    gone(camera, "Camera disconnected")

                override fun onError(camera: CameraDevice, error: Int) =
                    gone(camera, "Camera error $error")

                private fun gone(camera: CameraDevice, reason: String) {
                    camera.close()
                    opened.completeExceptionally(IllegalStateException(reason))
                    stop(reason)
                }
            }
        runCatching { cameras.openCamera(id, state, handler) }
            .onFailure { opened.completeExceptionally(it) }
        val device = opened.await("opening the camera")
        if (ended.isDone) ended.get()
        return device
    }

    private fun request(
        device: CameraDevice,
        camera: Camera,
        readers: List<ImageReader>,
    ): CaptureRequest {
        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        readers.forEach { request.addTarget(it.surface) }
        request.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
        )
        val ois =
            if (steady) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
        val wanted = if (steady) "on" else "off"
        if (camera[Camera.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]?.contains(ois) == true) {
            request.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, ois)
            say("Stabiliser requested $wanted")
        } else say("Stabiliser $wanted cannot be requested from this camera")
        val manual =
            camera[Camera.CONTROL_AF_AVAILABLE_MODES]?.contains(
                CameraMetadata.CONTROL_AF_MODE_OFF
            ) == true && (camera[Camera.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f) > 0f
        if (manual) {
            request.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            request.set(CaptureRequest.LENS_FOCUS_DISTANCE, FOCUS_DIOPTRE)
            say("Focus requested fixed at $FOCUS_DIOPTRE dioptre")
        } else say("Focus is automatic")
        val data = CameraMetadata.STATISTICS_OIS_DATA_MODE_ON
        if (camera[Camera.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES]?.contains(data) == true)
            request.set(CaptureRequest.STATISTICS_OIS_DATA_MODE, data)
        return request.build()
    }

    private fun configure(
        device: CameraDevice,
        streams: List<kotlin.Pair<String, ImageReader>>,
        request: CaptureRequest,
        handler: Handler,
    ): CameraCaptureSession {
        val outputs = streams.map { (lens, reader) ->
            OutputConfiguration(reader.surface).apply { setPhysicalCameraId(lens) }
        }
        val state =
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!configured.complete(session)) session.close()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) =
                    stop("The camera could not set up the two streams")
            }
        val config =
            SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                { handler.post(it) },
                state,
            )
        config.sessionParameters = request
        val supported =
            try {
                device.isSessionConfigurationSupported(config)
            } catch (e: UnsupportedOperationException) {
                say("Android cannot say in advance whether this is supported, trying: $e")
                true
            }
        check(supported) { "Android says these two streams together are not supported" }
        device.createCaptureSession(config)
        return configured.await("setting up the streams")
    }

    private fun measure(
        session: CameraCaptureSession,
        request: CaptureRequest,
        heard: Heard,
        handler: Handler,
    ) {
        val gyro =
            sensors?.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
                ?: sensors?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val listening =
            gyro != null && sensors?.registerListener(heard, gyro, GYRO_PERIOD_US, handler) == true
        if (!listening) say("No gyroscope to read")
        session.setRepeatingRequest(request, heard, handler)
        say("Measuring for $PAIR_SECONDS seconds")
        try {
            ended.get(PAIR_SECONDS, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            // The time is up, which is the normal end.
        } catch (e: ExecutionException) {
            say("Ended early: ${e.cause?.message}. The numbers cover only the part that ran.")
        }
    }
}
