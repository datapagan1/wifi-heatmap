package dev.datapagan.heatmap.capture

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put

private const val VECTOR_COMPONENTS = 3
private const val UNCALIBRATED_COMPONENTS = 6
private const val COLOR_CORRECTION_CHANNELS = 4

internal val UNCALIBRATED_STREAMS =
    setOf(
        CaptureStream.ACCELEROMETER_UNCALIBRATED,
        CaptureStream.GYROSCOPE_UNCALIBRATED,
        CaptureStream.MAGNETOMETER_UNCALIBRATED,
    )

internal val MOTION_STREAMS =
    setOf(
        CaptureStream.ACCELEROMETER,
        CaptureStream.GYROSCOPE,
        CaptureStream.MAGNETOMETER,
        CaptureStream.BAROMETER,
    ) + UNCALIBRATED_STREAMS

internal val AUXILIARY_STREAMS =
    MOTION_STREAMS +
        setOf(
            CaptureStream.CONNECTED_IDENTITY,
            CaptureStream.WIFI_SCAN,
            CaptureStream.TRACKING,
            CaptureStream.LIGHT,
            CaptureStream.CAMERA_INTRINSICS,
        )

/** One small observation; variable-sized images/geometry use independent indexed streams. */
internal sealed interface CaptureAux {
    val stream: CaptureStream
    val elapsedNs: Long

    fun fields(target: JsonObjectBuilder)
}

/** SensorEvent native elapsed-realtime nanoseconds; keep delivery timestamp separately. */
internal data class CaptureMotion(
    override val stream: CaptureStream,
    override val elapsedNs: Long,
    val sensorNs: Long,
    val values: List<Float>,
    val accuracy: Int?,
) : CaptureAux {
    init {
        require(stream in MOTION_STREAMS && elapsedNs >= 0 && sensorNs >= 0)
        val expected =
            when (stream) {
                CaptureStream.BAROMETER -> 1
                in UNCALIBRATED_STREAMS -> UNCALIBRATED_COMPONENTS
                else -> VECTOR_COMPONENTS
            }
        require(values.size == expected)
        require(values.all(Float::isFinite))
    }

    override fun fields(target: JsonObjectBuilder) {
        target.put("sensor_ns", sensorNs)
        target.put("values", buildJsonArray { values.forEach { add(it) } })
        target.put("accuracy", accuracy)
    }
}

internal enum class CaptureConnectionState {
    CONNECTED,
    DISCONNECTED,
    UNKNOWN,
}

internal enum class CaptureSsidEncoding {
    TEXT,
    HEX,
}

private fun requireSsidEncoding(ssid: String?, encoding: CaptureSsidEncoding?) {
    require((ssid == null) == (encoding == null))
    if (encoding == CaptureSsidEncoding.HEX) {
        require(
            ssid != null &&
                ssid.isNotEmpty() &&
                ssid.length % 2 == 0 &&
                ssid.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }
        )
    }
}

/**
 * Dedicated capture only. Null means not accessible/known; never emit redacted placeholders as IDs.
 */
internal data class CaptureConnectedIdentity(
    override val elapsedNs: Long,
    val ssid: String?,
    val bssid: String?,
    val frequencyMhz: Int?,
    val rssiDbm: Int?,
    val state: CaptureConnectionState,
    val ssidEncoding: CaptureSsidEncoding? = ssid?.let { CaptureSsidEncoding.TEXT },
) : CaptureAux {
    override val stream = CaptureStream.CONNECTED_IDENTITY

    init {
        require(elapsedNs >= 0)
        requireSsidEncoding(ssid, ssidEncoding)
        require(
            state != CaptureConnectionState.DISCONNECTED ||
                listOf(ssid, bssid, frequencyMhz, rssiDbm).all { it == null }
        )
    }

    override fun fields(target: JsonObjectBuilder) {
        target.put("state", state.name)
        target.put("ssid", ssid)
        target.put("ssid_encoding", ssidEncoding?.name)
        target.put("bssid", bssid)
        target.put("frequency_mhz", frequencyMhz)
        target.put("rssi_dbm", rssiDbm)
    }
}

/** Native Android ScanResult constants, with center frequencies in MHz. */
internal data class CaptureScanDetails(
    val channelWidth: Int?,
    val centerFreq0Mhz: Int?,
    val centerFreq1Mhz: Int?,
    val wifiStandard: Int?,
)

/** One AP observation with Android ScanResult's native microsecond timestamp since boot. */
@Suppress("LongParameterList")
internal data class CaptureScan(
    override val elapsedNs: Long,
    val batchId: Long,
    val observedUs: Long?,
    val ssid: String?,
    val bssid: String?,
    val frequencyMhz: Int?,
    val rssiDbm: Int?,
    val capabilities: String?,
    val details: CaptureScanDetails? = null,
    val ssidEncoding: CaptureSsidEncoding? = ssid?.let { CaptureSsidEncoding.TEXT },
) : CaptureAux {
    override val stream = CaptureStream.WIFI_SCAN

    init {
        require(elapsedNs >= 0 && batchId >= 0 && (observedUs == null || observedUs >= 0))
        requireSsidEncoding(ssid, ssidEncoding)
        // Null native timestamp represents an empty scan result, not a fictional AP.
        require(
            observedUs != null ||
                listOf(ssid, bssid, frequencyMhz, rssiDbm, capabilities, details).all { it == null }
        )
    }

    override fun fields(target: JsonObjectBuilder) {
        target.put("batch_id", batchId)
        target.put("observed_us", observedUs)
        target.put("ssid", ssid)
        target.put("ssid_encoding", ssidEncoding?.name)
        target.put("bssid", bssid)
        target.put("frequency_mhz", frequencyMhz)
        target.put("rssi_dbm", rssiDbm)
        target.put("capabilities", capabilities)
        target.put("channel_width", details?.channelWidth)
        target.put("center_freq0_mhz", details?.centerFreq0Mhz)
        target.put("center_freq1_mhz", details?.centerFreq1Mhz)
        target.put("wifi_standard", details?.wifiStandard)
    }
}

internal data class CaptureTrackingEvent(
    override val elapsedNs: Long,
    val frameNs: Long,
    val segment: Int,
    val tracking: CaptureTracking,
    val failureReason: String?,
) : CaptureAux {
    override val stream = CaptureStream.TRACKING

    init {
        require(elapsedNs >= 0 && frameNs >= 0 && segment >= 0)
    }

    override fun fields(target: JsonObjectBuilder) {
        target.put("frame_ns", frameNs)
        target.put("segment", segment)
        target.put("tracking", tracking.name)
        target.put("failure_reason", failureReason)
    }
}

internal data class CaptureLight(
    override val elapsedNs: Long,
    val frameNs: Long,
    val segment: Int,
    val valid: Boolean,
    val pixelIntensity: Float?,
    val colorCorrection: List<Float>?,
) : CaptureAux {
    override val stream = CaptureStream.LIGHT

    init {
        require(elapsedNs >= 0 && frameNs >= 0 && segment >= 0)
        require(pixelIntensity == null || pixelIntensity.isFinite())
        require(
            colorCorrection == null ||
                colorCorrection.size == COLOR_CORRECTION_CHANNELS &&
                    colorCorrection.all(Float::isFinite)
        )
        require(valid || pixelIntensity == null && colorCorrection == null)
    }

    override fun fields(target: JsonObjectBuilder) {
        target.put("frame_ns", frameNs)
        target.put("segment", segment)
        target.put("valid", valid)
        target.put("pixel_intensity", pixelIntensity)
        colorCorrection?.let { values ->
            target.put("color_correction", buildJsonArray { values.forEach { add(it) } })
        }
    }
}

internal data class CaptureCameraIntrinsics(
    override val elapsedNs: Long,
    val frameNs: Long,
    val segment: Int,
    val width: Int,
    val height: Int,
    val intrinsics: CaptureIntrinsics,
) : CaptureAux {
    override val stream = CaptureStream.CAMERA_INTRINSICS

    init {
        require(elapsedNs >= 0 && frameNs >= 0 && segment >= 0 && width > 0 && height > 0)
    }

    override fun fields(target: JsonObjectBuilder) {
        target.put("frame_ns", frameNs)
        target.put("segment", segment)
        target.put("width", width)
        target.put("height", height)
        target.put("fx", intrinsics.fx)
        target.put("fy", intrinsics.fy)
        target.put("cx", intrinsics.cx)
        target.put("cy", intrinsics.cy)
    }
}
