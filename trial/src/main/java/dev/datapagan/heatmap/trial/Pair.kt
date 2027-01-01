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
import android.os.Looper
import android.view.Surface
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.hypot

internal const val PAIR_SECONDS = 20L
private const val THREAD_MILLIS = 5000L
private const val IMAGES = 4
private const val GYRO_PERIOD_US = 5000
private const val FOCUS_DIOPTRE = 0.5f
private const val NANOS_PER_MS = 1e6
private const val MM_PER_METRE = 1000.0

/** What arrived during one run. Written on the camera thread, read after it has ended. */
private class Heard(ids: List<String>) :
    CameraCaptureSession.CaptureCallback(), SensorEventListener {
    val images = ids.associateWith { mutableListOf<Long>() }
    /** One entry per capture, with the results of the lenses that it has. */
    val captures = mutableListOf<Map<String, Shot>>()
    val turns = Turns()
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
        captures += physical.filterKeys { it in images }.mapValues { shot(it.value) }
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

    override fun onSensorChanged(event: SensorEvent) = turns.add(event.timestamp, event.values)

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
            EXPOSURE to ms(CaptureResult.SENSOR_EXPOSURE_TIME),
            "Frame duration ms" to ms(CaptureResult.SENSOR_FRAME_DURATION),
            "Rolling shutter ms" to ms(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
            "Focal length mm" to result[CaptureResult.LENS_FOCAL_LENGTH]?.toDouble(),
            "Focus dioptre" to result[CaptureResult.LENS_FOCUS_DISTANCE]?.toDouble(),
            "Stabiliser samples" to ois?.size?.toDouble(),
            "Stabiliser shift x px" to ois?.map { it.xshift.toDouble() }?.averageOrNull(),
            "Stabiliser shift y px" to ois?.map { it.yshift.toDouble() }?.averageOrNull(),
            "Lens focal length x px" to centre?.component1()?.toDouble(),
            "Lens focal length y px" to centre?.component2()?.toDouble(),
            "Lens skew" to centre?.component5()?.toDouble(),
            "Lens centre x px" to centre?.component3()?.toDouble(),
            "Lens centre y px" to centre?.component4()?.toDouble(),
            "Crop left px" to crop?.left?.toDouble(),
            "Crop top px" to crop?.top?.toDouble(),
            "Crop width px" to crop?.width()?.toDouble(),
            "Crop height px" to crop?.height()?.toDouble(),
            "Distortion correction mode" to
                result[CaptureResult.DISTORTION_CORRECTION_MODE]?.toDouble(),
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

/** The distance between two lens positions, which Android gives in metres from a reference. */
internal fun distanceText(a: FloatArray?, b: FloatArray?, from: Int?, other: Int?): String {
    val unknown =
        when {
            a == null || b == null -> "a position is missing"
            a.size != AXES || b.size != AXES || !(a + b).all { it.isFinite() } ->
                "a position is not three finite numbers"
            from == null || other == null -> "a position reference is missing"
            from != other -> "the position references differ"
            from == CameraMetadata.LENS_POSE_REFERENCE_UNDEFINED ->
                "the position reference is undefined"
            else -> null
        }
    val mm =
        if (unknown != null) unknown
        else {
            val sum = a!!.indices.fold(0.0) { sum, i -> hypot(sum, (b!![i] - a[i]).toDouble()) }
            "%.2f mm".format(sum * MM_PER_METRE)
        }
    return "Distance between the lenses: $mm"
}

private fun reader(choice: Choice, times: MutableList<Long>, handler: Handler): ImageReader {
    val (width, height) = choice.size.width to choice.size.height
    val reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, IMAGES)
    reader.setOnImageAvailableListener(
        { it.acquireNextImage()?.use { image -> times += image.timestamp } },
        handler,
    )
    return reader
}

private fun measured(ids: List<String>, heard: Heard): List<String> {
    val lenses = ids.flatMap { lens ->
        lensText(lens, heard.images.getValue(lens), heard.captures.mapNotNull { it[lens] })
    }
    return lenses +
        captureText(ids[0], ids[1], heard.captures, heard.images) +
        "Failed captures: ${heard.failed}. Lost pictures: ${heard.lost}"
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
    private val opened = Awaited<CameraDevice>()
    private val configured = Awaited<CameraCaptureSession>()
    private val ended = CompletableFuture<Unit>()
    // Camera and session callbacks must arrive even when the run's own thread is gone.
    private val main = Executor { Handler(Looper.getMainLooper()).post(it) }

    /** Ends the run early. May be called from any thread. */
    fun stop() = abort(CancellationException("Left the screen"))

    private fun abort(why: Exception) {
        opened.fail(why)
        configured.fail(why)
        ended.completeExceptionally(why)
    }

    /** Blocks until everything is closed. Returns only after a full run. */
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
        check(joined.isNotEmpty()) { "No rear camera joins two lenses. Nothing was measured." }
        checkNotNull(found) {
            "No two joined lenses have a picture size in common. Nothing was measured."
        }
        record(found.first, found.second)
    }

    private fun record(id: String, choice: Choice) {
        val ids = listOf(choice.first, choice.second)
        val joined = cameras.getCameraCharacteristics(id)
        say("Camera $id, lenses ${ids.joinToString(" and ")} at ${choice.size}")
        say("Timing sync of camera $id: ${joined.sync()}")
        val lenses = ids.map { cameras.getCameraCharacteristics(it) }
        ids.zip(lenses).forEach { (lens, camera) -> calibration(lens, camera).forEach(say) }
        val (a, b) = lenses.map { it[Camera.LENS_POSE_TRANSLATION] }
        val (from, other) = lenses.map { it[Camera.LENS_POSE_REFERENCE] }
        say(distanceText(a, b, from, other))

        val heard = Heard(ids)
        val early = capture(id, choice, heard)
        if (early != null) say("The numbers cover only the part that ran.")
        measured(ids, heard).forEach(say)
        val shared = (lenses + joined).all { it.realtime }
        gyroText(heard.turns, shared).forEach(say)
        if (early != null) throw early
    }

    /** Everything it opens is closed when it returns. Returns what ended the measuring early. */
    private fun capture(id: String, choice: Choice, heard: Heard): Throwable? {
        val thread = HandlerThread("pair").apply { start() }
        val handler = Handler(thread.looper)
        val readers = mutableListOf<ImageReader>()
        val early =
            try {
                heard.images.values.forEach { readers += reader(choice, it, handler) }
                val device = open(id)
                val request = request(device, cameras.getCameraCharacteristics(id), readers)
                val session = configure(device, heard.images.keys.zip(readers), request)
                measure(session, request, heard, handler)
            } finally {
                sensors?.unregisterListener(heard)
                configured.close()
                opened.close()
                // On the camera thread, so never while a picture is being read.
                handler.post { readers.forEach { it.close() } }
                thread.quitSafely()
                thread.join(THREAD_MILLIS)
            }
        check(!thread.isAlive) { "The camera thread did not end" }
        return early
    }

    // PairActivity asks for the permission before a run starts.
    @SuppressLint("MissingPermission")
    private fun open(id: String): CameraDevice {
        val state =
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) = opened.arrive(camera)

                override fun onDisconnected(camera: CameraDevice) =
                    gone(camera, "Camera disconnected")

                override fun onError(camera: CameraDevice, error: Int) =
                    gone(camera, "Camera error $error")

                private fun gone(camera: CameraDevice, reason: String) {
                    camera.close()
                    abort(IllegalStateException(reason))
                }
            }
        // Not after stop().
        if (ended.isDone) ended.get()
        runCatching { cameras.openCamera(id, main, state) }.onFailure { opened.fail(it) }
        return opened.await("opening the camera")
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
    ): CameraCaptureSession {
        val outputs = streams.map { (lens, reader) ->
            OutputConfiguration(reader.surface).apply { setPhysicalCameraId(lens) }
        }
        val state =
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) =
                    configured.arrive(session)

                override fun onConfigureFailed(session: CameraCaptureSession) =
                    abort(IllegalStateException("The camera could not set up the two streams"))
            }
        val config =
            SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                main,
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
    ): Throwable? {
        val uncalibrated = sensors?.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
        val gyro = uncalibrated ?: sensors?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        heard.turns.kind = if (uncalibrated != null) "uncalibrated" else "calibrated"
        val listening =
            gyro != null && sensors?.registerListener(heard, gyro, GYRO_PERIOD_US, handler) == true
        if (!listening) {
            heard.turns.kind = "none"
            say("No gyroscope to read")
        }
        // No capturing after stop().
        if (ended.isDone) ended.get()
        session.setRepeatingRequest(request, heard, handler)
        say("Measuring for $PAIR_SECONDS seconds")
        // Running out of time is the normal end.
        return runCatching { ended.get(PAIR_SECONDS, TimeUnit.SECONDS) }
            .exceptionOrNull()
            ?.takeUnless { it is TimeoutException }
    }
}
