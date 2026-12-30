package dev.datapagan.heatmap.capture

internal const val CAPTURE_VERSION = 1
private const val BYTES_PER_DEPTH_PIXEL = 2
private const val MAX_METADATA_CHARS = 256

/** A clock pair associates elapsedRealtimeNanos with Unix epoch milliseconds, not AR frame time. */
internal data class CaptureInfo(
    val runId: String,
    val startElapsedNs: Long,
    val startWallMs: Long,
    val appVersion: String,
    val deviceModel: String,
    val androidVersion: String,
    val arcoreVersion: String?,
    val mode: CaptureMode,
    val streams: Map<CaptureStream, CaptureStreamState> =
        CaptureStream.entries.associateWith { CaptureStreamState.ENABLED },
    val poseIntervalNs: Long? = null,
    val depthIntervalNs: Long? = null,
) {
    init {
        require(streams.keys == CaptureStream.entries.toSet())
        require(runId.isNotBlank() && startElapsedNs >= 0 && startWallMs >= 0)
        require(poseIntervalNs == null || poseIntervalNs > 0)
        require(depthIntervalNs == null || depthIntervalNs > 0)
        require(
            listOf(runId, appVersion, deviceModel, androidVersion, arcoreVersion.orEmpty()).all {
                it.length <= MAX_METADATA_CHARS
            }
        )
    }
}

internal enum class CaptureMode {
    MANUAL,
    STANDALONE,
    ALIGNED,
}

internal enum class CaptureStream(val wire: String) {
    POSES("poses"),
    WIFI("wifi"),
    RAW_DEPTH("raw_depth"),
    SMOOTHED_DEPTH("smoothed_depth"),
    ACCELEROMETER("accelerometer"),
    GYROSCOPE("gyroscope"),
    MAGNETOMETER("magnetometer"),
    BAROMETER("barometer"),
    ACCELEROMETER_UNCALIBRATED("accelerometer_uncalibrated"),
    GYROSCOPE_UNCALIBRATED("gyroscope_uncalibrated"),
    MAGNETOMETER_UNCALIBRATED("magnetometer_uncalibrated"),
    CONNECTED_IDENTITY("connected_identity"),
    WIFI_SCAN("wifi_scan"),
    TRACKING("tracking"),
    LIGHT("light"),
    CAMERA_INTRINSICS("camera_intrinsics"),
    FEATURE_POINTS("feature_points"),
    PLANES("planes"),
    VIDEO("video"),
}

/** Initial source availability, not evidence that any samples were actually acquired. */
internal enum class CaptureStreamState {
    ENABLED,
    DISABLED,
    PERMISSION_DENIED,
    UNAVAILABLE,
}

/** Rigid horizontal AR X/Z to plan X/Y mapping; both frames use metres. */
internal data class CapturePlanAlignment(
    val tx: Float,
    val ty: Float,
    val cosine: Float,
    val sine: Float,
) {
    init {
        require(listOf(tx, ty, cosine, sine).all(Float::isFinite))
    }
}

/** ARCore world metres, quaternion x/y/z/w as observed in the corresponding rendering frame. */
internal data class CaptureTransform(
    val x: Float,
    val y: Float,
    val z: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
) {
    init {
        require(values().all(Float::isFinite))
    }

    fun values() = listOf(x, y, z, qx, qy, qz, qw)
}

internal enum class CaptureTracking {
    TRACKING,
    PAUSED,
    STOPPED,
}

/** Camera and anchor transforms are co-observed, not a global pose guarantee. */
internal data class CapturePose(
    val elapsedNs: Long,
    val frameNs: Long?,
    val segment: Int,
    val tracking: CaptureTracking,
    val camera: CaptureTransform?,
    val anchor: CaptureTransform?,
    val groundY: Float? = null,
    val planAlignment: CapturePlanAlignment? = null,
) {
    init {
        require(elapsedNs >= 0 && (frameNs == null || frameNs >= 0) && segment >= 0)
        require((tracking == CaptureTracking.TRACKING) == (camera != null))
        require(camera != null || anchor == null)
        require(groundY == null || groundY.isFinite())
    }
}

internal enum class CaptureNetwork {
    VERIFIED,
    UNVERIFIED,
    CHANGED,
    UNAVAILABLE,
}

/** No SSID, BSSID, host name or device identifier is recorded by this stream. */
internal data class CaptureWifi(
    val elapsedNs: Long,
    val wallMs: Long,
    val poseId: Long? = null,
    val network: CaptureNetwork,
    val rssi: Int? = null,
    val frequency: Int? = null,
    val link: Int? = null,
    val unchangedMs: Long? = null,
    val apIdentityAvailable: Boolean? = null,
    val ping: Float? = null,
    val loss: Float? = null,
    val down: Float? = null,
    val up: Float? = null,
    val pingOutcome: CapturePingOutcome? = null,
    val pingStartNs: Long? = null,
    val pingEndNs: Long? = null,
    val speedStartNs: Long? = null,
    val speedEndNs: Long? = null,
    val planX: Float? = null,
    val planY: Float? = null,
    val height: Float? = null,
) {
    init {
        require(elapsedNs >= 0 && wallMs >= 0)
        require(poseId == null || poseId >= 0)
        require(
            listOf(ping, loss, down, up, planX, planY, height).filterNotNull().all(Float::isFinite)
        )
        require((planX == null) == (planY == null))
        for ((start, end) in listOf(pingStartNs to pingEndNs, speedStartNs to speedEndNs)) {
            require(start == null || start >= elapsedNs)
            require(end == null || (start != null && end >= start))
        }
    }
}

internal enum class CapturePingOutcome {
    Unavailable,
    ConnectionChanged,
    Measured,
}

internal enum class CaptureDepthKind {
    RAW,
    SMOOTHED,
}

/** Intrinsics are expressed in the depth image's own pixel coordinates. */
internal data class CaptureIntrinsics(val fx: Float, val fy: Float, val cx: Float, val cy: Float) {
    init {
        require(listOf(fx, fy, cx, cy).all(Float::isFinite) && fx > 0 && fy > 0)
    }
}

/**
 * Copied pixel bytes, tightly packed row-major uint16 little-endian millimetres and uint8
 * confidence.
 */
@Suppress("LongParameterList") // One record of the documented capture schema.
internal class CaptureDepth(
    val elapsedNs: Long,
    val frameNs: Long,
    val depthNs: Long,
    val poseId: Long?,
    val kind: CaptureDepthKind,
    val width: Int,
    val height: Int,
    val intrinsics: CaptureIntrinsics,
    val depth: ByteArray,
    val confidence: ByteArray?,
    val segment: Int = 0,
) {
    init {
        require(
            elapsedNs >= 0 &&
                frameNs >= 0 &&
                depthNs >= 0 &&
                segment >= 0 &&
                (poseId == null || poseId >= 0)
        )
        val pixels = width.toLong() * height
        require(width > 0 && height > 0)
        require(depth.size.toLong() == pixels * BYTES_PER_DEPTH_PIXEL)
        if (kind == CaptureDepthKind.RAW) require(confidence?.size?.toLong() == pixels)
        else require(confidence == null)
    }
}

internal data class CaptureDrops(
    val poses: Long,
    val wifi: Long,
    val rawDepth: Long,
    val smoothedDepth: Long = 0,
    val auxiliary: Map<CaptureStream, Long> = emptyMap(),
    val geometry: Map<CaptureStream, Long> = emptyMap(),
    val video: Long = 0,
) {
    init {
        require(poses >= 0 && wifi >= 0 && rawDepth >= 0 && smoothedDepth >= 0 && video >= 0)
        require(rawDepth <= Long.MAX_VALUE - smoothedDepth)
        require(auxiliary.keys.all { it in AUXILIARY_STREAMS } && auxiliary.values.all { it >= 0 })
        require(geometry.keys.all { it in GEOMETRY_STREAMS } && geometry.values.all { it >= 0 })
    }
}

internal enum class CaptureEnd {
    STOPPED,
    STORAGE_FULL,
}
