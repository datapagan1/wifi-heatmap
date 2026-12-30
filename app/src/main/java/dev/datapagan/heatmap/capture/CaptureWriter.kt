package dev.datapagan.heatmap.capture

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val POSE_HEADER =
    "id,elapsed_ns,frame_ns,segment,tracking,x,y,z,qx,qy,qz,qw," +
        "anchor_x,anchor_y,anchor_z,anchor_qx,anchor_qy,anchor_qz,anchor_qw," +
        "ground_y_m,plan_tx_m,plan_ty_m,plan_cos,plan_sin\n"
private const val WIFI_HEADER =
    "id,elapsed_ns,wall_ms,pose_id,pose_age_ns,network,rssi_dbm,frequency_mhz,link_mbps," +
        "unchanged_ms,ap_identity_available,ping_ms,loss_pct,down_mbps,up_mbps,ping_outcome," +
        "ping_start_ns,ping_end_ns,speed_start_ns,speed_end_ns,plan_x_m,plan_y_m,height_m\n"
private const val DEPTH_HEADER =
    "id,elapsed_ns,frame_ns,depth_ns,pose_id,segment,kind,width,height,fx,fy,cx,cy," +
        "offset,depth_bytes,confidence_bytes\n"
private const val TRANSFORM_FIELDS = 7
private const val MAX_AUX_RECORD_BYTES = 16_384
private const val COMPLETION_RESERVE = 65_536L // Space for final marker and filesystem overhead.
internal const val RECENT_POSE_LINKS = 4096

/**
 * Single background-writer contract. The caller must not call concurrently or mutate frame bytes.
 */
@Suppress("TooManyFunctions") // One serial facade for the independent source streams.
internal class CaptureWriter
private constructor(
    private val directory: File,
    private val info: CaptureInfo,
    private val sinks: CaptureSinks,
    private val availableSpace: () -> Long,
) : Closeable {
    private var poseCount = 0L
    private var wifiCount = 0L
    private var depthCount = 0L
    private val auxCounts = AUXILIARY_STREAMS.associateWith { 0L }.toMutableMap()
    private var depthOffset = 0L
    private val video = VideoTracker()
    private val geometryCounts = GEOMETRY_STREAMS.associateWith { 0L }.toMutableMap()
    private val geometryOffsets = GEOMETRY_STREAMS.associateWith { 0L }.toMutableMap()
    private var latestElapsedNs = info.startElapsedNs
    private val poseLinks = arrayOfNulls<PoseLink>(RECENT_POSE_LINKS)
    private var closed = false
    private var failed = false

    companion object {
        /** Creates a new directory only. A partial failure is never marked complete. */
        fun create(
            directory: File,
            info: CaptureInfo,
            availableSpace: () -> Long = { directory.usableSpace },
        ): CaptureWriter {
            val fixed = info.copy(streams = info.streams.toMap())
            val metadata = captureManifest(fixed).encodeToByteArray()
            val initial =
                metadata.size.toLong() +
                    POSE_HEADER.length +
                    WIFI_HEADER.length +
                    DEPTH_HEADER.length +
                    POINT_HEADER.length +
                    PLANE_HEADER.length +
                    VIDEO_CLIP_HEADER.length +
                    VIDEO_HEADER.length
            require((directory.parentFile?.usableSpace ?: 0L) >= initial + COMPLETION_RESERVE) {
                "Insufficient space to create capture"
            }
            require(directory.mkdir()) { "Capture directory must be new" }
            val sinks = CaptureSinks.open(directory)
            var opened = false
            try {
                sinks.poses.write(POSE_HEADER.encodeToByteArray())
                sinks.wifi.write(WIFI_HEADER.encodeToByteArray())
                sinks.depthIndex.write(DEPTH_HEADER.encodeToByteArray())
                sinks.binary
                    .getValue(CaptureStream.FEATURE_POINTS.wire)
                    .index
                    .write(POINT_HEADER.encodeToByteArray())
                sinks.binary
                    .getValue(CaptureStream.PLANES.wire)
                    .index
                    .write(PLANE_HEADER.encodeToByteArray())
                sinks.binary
                    .getValue("video_clips")
                    .index
                    .write(VIDEO_CLIP_HEADER.encodeToByteArray())
                sinks.binary.getValue("video").index.write(VIDEO_HEADER.encodeToByteArray())
                FileOutputStream(File(directory, "manifest.json")).use {
                    it.write(metadata)
                    it.fd.sync()
                }
                val writer = CaptureWriter(directory, fixed, sinks, availableSpace)
                opened = true
                return writer
            } finally {
                if (!opened) sinks.close()
            }
        }
    }

    fun pose(event: CapturePose): Long {
        info.requireEnabled(CaptureStream.POSES)
        require(event.elapsedNs >= info.startElapsedNs)
        val fields =
            listOf(poseCount, event.elapsedNs, event.frameNs, event.segment, event.tracking) +
                transformFields(event.camera) +
                transformFields(event.anchor) +
                listOf(
                    event.groundY,
                    event.planAlignment?.tx,
                    event.planAlignment?.ty,
                    event.planAlignment?.cosine,
                    event.planAlignment?.sine,
                )
        val row = csv(fields)
        writing(row.size.toLong()) { sinks.poses.write(row) }
        poseLinks[poseSlot(poseCount)] =
            PoseLink(poseCount, event.elapsedNs, event.frameNs, event.segment, event.camera != null)
        latestElapsedNs = maxOf(latestElapsedNs, event.elapsedNs)
        return poseCount++
    }

    fun wifi(event: CaptureWifi): Long {
        info.requireEnabled(CaptureStream.WIFI)
        require(event.elapsedNs >= info.startElapsedNs)
        val age =
            event.poseId?.let {
                val pose = requireTrackedPose(it)
                require(event.elapsedNs >= pose.elapsedNs) { "Wi-Fi event predates its pose" }
                event.elapsedNs - pose.elapsedNs
            }
        val row = csv(wifiFields(wifiCount, event, age))
        writing(row.size.toLong()) { sinks.wifi.write(row) }
        latestElapsedNs =
            maxOf(latestElapsedNs, event.elapsedNs, event.pingEndNs ?: 0, event.speedEndNs ?: 0)
        return wifiCount++
    }

    fun depth(event: CaptureDepth): Long {
        require(event.elapsedNs >= info.startElapsedNs)
        info.requireEnabled(
            if (event.kind == CaptureDepthKind.RAW) CaptureStream.RAW_DEPTH
            else CaptureStream.SMOOTHED_DEPTH
        )
        event.poseId?.let {
            val pose = requireTrackedPose(it)
            require(pose.frameNs == event.frameNs && pose.segment == event.segment) {
                "Depth frame does not match its pose"
            }
        }
        val row = csv(depthFields(depthCount, depthOffset, event))
        val size = event.depth.size.toLong() + (event.confidence?.size ?: 0)
        writing(size + row.size) {
            // Payload precedes the index. A torn/unindexed tail is not a completed frame.
            sinks.depth.write(event.depth)
            event.confidence?.let(sinks.depth::write)
            sinks.depthIndex.write(row)
        }
        depthOffset += size
        latestElapsedNs = maxOf(latestElapsedNs, event.elapsedNs)
        return depthCount++
    }

    /** Append one complete auxiliary observation. JSON escaping preserves arbitrary SSID text. */
    fun auxiliary(event: CaptureAux): Long {
        info.requireEnabled(event.stream)
        require(event.elapsedNs >= info.startElapsedNs)
        val id = auxCounts.getValue(event.stream)
        val row =
            (buildJsonObject {
                    put("id", id)
                    put("elapsed_ns", event.elapsedNs)
                    event.fields(this)
                }
                    .toString() + "\n")
                .encodeToByteArray()
        require(row.size <= MAX_AUX_RECORD_BYTES) { "Invalid auxiliary metadata record length" }
        writing(row.size.toLong()) { sinks.auxiliary.getValue(event.stream).write(row) }
        auxCounts[event.stream] = id + 1
        latestElapsedNs = maxOf(latestElapsedNs, event.elapsedNs)
        return id
    }

    /** Payload first, then its frame index; interruption keeps the preceding whole records. */
    fun geometry(event: CaptureGeometry): Long {
        val key = event.stream
        val frame = event.frame
        info.requireEnabled(key)
        require(frame.elapsedNs >= info.startElapsedNs)
        frame.poseId?.let {
            val pose = requireTrackedPose(it)
            require(pose.frameNs == frame.frameNs && pose.segment == frame.segment)
        }
        val id = geometryCounts.getValue(key)
        val offset = geometryOffsets.getValue(key)
        val row =
            csv(
                listOf(id, frame.elapsedNs, frame.frameNs, frame.segment, frame.poseId) +
                    event.metadata() +
                    listOf(event.count, offset)
            )
        writing(event.size + row.size) {
            val sink = sinks.binary.getValue(key.wire)
            event.writePayload(sink.payload)
            sink.index.write(row)
        }
        geometryOffsets[key] = offset + event.size
        geometryCounts[key] = id + 1
        latestElapsedNs = maxOf(latestElapsedNs, frame.elapsedNs)
        return id
    }

    /** Returns clip ID or access-unit ID, each contiguous in its own index. */
    fun video(event: CaptureVideo): Long {
        info.requireEnabled(CaptureStream.VIDEO)
        require(event.elapsedNs >= info.startElapsedNs)
        if (event is CaptureVideo.AccessUnit) {
            event.poseId?.let {
                val pose = requireTrackedPose(it)
                require(pose.frameNs == event.frameNs && pose.segment == event.segment)
            }
        }
        val id =
            video.append(event) { config, fields, bytes ->
                val sink = sinks.binary.getValue(if (config) "video_clips" else "video")
                val row = csv(fields)
                writing(bytes.size.toLong() + row.size) {
                    sink.payload.write(bytes)
                    sink.index.write(row)
                }
            }
        latestElapsedNs = maxOf(latestElapsedNs, event.elapsedNs)
        return id
    }

    /** Flushes durable records in dependency order; actual scheduling belongs to the caller. */
    fun checkpoint() {
        writing(0) { sinks.sync() }
    }

    /**
     * Only an atomic final marker indicates completion. Closing without this leaves a partial run.
     */
    fun finish(endElapsedNs: Long, drops: CaptureDrops, reason: CaptureEnd = CaptureEnd.STOPPED) {
        require(endElapsedNs >= latestElapsedNs)
        val marker = buildJsonObject {
            put("end_elapsed_ns", endElapsedNs)
            put("reason", reason.name)
            put("pose_count", poseCount)
            put("wifi_count", wifiCount)
            put("depth_count", depthCount)
            put("dropped_poses", drops.poses)
            put("dropped_wifi", drops.wifi)
            put("dropped_depth", drops.rawDepth + drops.smoothedDepth)
            put("dropped_raw_depth", drops.rawDepth)
            put("dropped_smoothed_depth", drops.smoothedDepth)
            put(
                "aux_counts",
                buildJsonObject {
                    AUXILIARY_STREAMS.forEach { put(it.wire, auxCounts.getValue(it)) }
                },
            )
            put("video_clip_count", video.clipCount)
            put("video_count", video.frameCount)
            put("dropped_video", drops.video)
            put("geometry_counts", streamCounts(GEOMETRY_STREAMS, geometryCounts))
            put("geometry_drops", streamCounts(GEOMETRY_STREAMS, drops.geometry))
            put(
                "aux_drops",
                buildJsonObject {
                    AUXILIARY_STREAMS.forEach { put(it.wire, drops.auxiliary[it] ?: 0L) }
                },
            )
        }
            .toString()
            .encodeToByteArray()
        writing(marker.size.toLong(), final = true) {
            sinks.sync()
            val temporary = File(directory, "complete.tmp")
            FileOutputStream(temporary).use {
                it.write(marker)
                it.fd.sync()
            }
            check(temporary.renameTo(File(directory, "complete.json")))
        }
        close()
    }

    override fun close() {
        if (!closed) {
            closed = true
            sinks.close()
        }
    }

    /** Whether pose [id] is recent enough to link to. */
    fun remembers(id: Long) = poseLinks[poseSlot(id)]?.id == id

    private fun requireTrackedPose(id: Long): PoseLink {
        val link = poseLinks[poseSlot(id)]
        require(link != null && link.id == id && link.tracked) {
            "Pose unavailable or too old to link"
        }
        return link
    }

    private inline fun writing(size: Long, final: Boolean = false, action: () -> Unit) {
        check(!closed && !failed)
        val reserve = if (final) 0 else COMPLETION_RESERVE
        if (size > availableSpace() - reserve) throw CaptureStorageFullException()
        var success = false
        try {
            action()
            success = true
        } finally {
            if (!success) failed = true
        }
    }
}

private fun streamCounts(keys: Set<CaptureStream>, counts: Map<CaptureStream, Long>) =
    buildJsonObject {
        keys.forEach { put(it.wire, counts[it] ?: 0L) }
    }

private fun CaptureInfo.requireEnabled(stream: CaptureStream) {
    require(streams[stream] == CaptureStreamState.ENABLED) {
        "Source not enabled: ${stream.wire}"
    }
}

internal class CaptureStorageFullException : IOException("Not enough storage to continue recording")

private data class PoseLink(
    val id: Long,
    val elapsedNs: Long,
    val frameNs: Long?,
    val segment: Int,
    val tracked: Boolean,
)

private fun poseSlot(id: Long) = (id % RECENT_POSE_LINKS).toInt()

private fun captureManifest(info: CaptureInfo) = buildJsonObject {
    put("schema_version", CAPTURE_VERSION)
    put("run_id", info.runId)
    put("start_elapsed_ns", info.startElapsedNs)
    put("start_wall_ms", info.startWallMs)
    put("app_version", info.appVersion)
    put("device_model", info.deviceModel)
    put("android_version", info.androidVersion)
    put("mode", info.mode.name)
    put(
        "streams",
        buildJsonObject {
            CaptureStream.entries.forEach { put(it.wire, info.streams.getValue(it).name) }
        },
    )
    info.poseIntervalNs?.let { put("pose_interval_ns", it) }
    info.depthIntervalNs?.let { put("depth_interval_ns", it) }
    info.arcoreVersion?.let { put("arcore_version", it) }
}
    .toString()

private fun csv(fields: List<Any?>) =
    fields.joinToString(",", postfix = "\n") { it?.toString().orEmpty() }.encodeToByteArray()

private fun transformFields(pose: CaptureTransform?) =
    pose?.values() ?: List(TRANSFORM_FIELDS) { null }

private fun wifiFields(id: Long, event: CaptureWifi, age: Long?) =
    listOf(
        id,
        event.elapsedNs,
        event.wallMs,
        event.poseId,
        age,
        event.network,
        event.rssi,
        event.frequency,
        event.link,
        event.unchangedMs,
        event.apIdentityAvailable,
        event.ping,
        event.loss,
        event.down,
        event.up,
        event.pingOutcome,
        event.pingStartNs,
        event.pingEndNs,
        event.speedStartNs,
        event.speedEndNs,
        event.planX,
        event.planY,
        event.height,
    )

private fun depthFields(id: Long, offset: Long, event: CaptureDepth) =
    listOf(
        id,
        event.elapsedNs,
        event.frameNs,
        event.depthNs,
        event.poseId,
        event.segment,
        event.kind,
        event.width,
        event.height,
        event.intrinsics.fx,
        event.intrinsics.fy,
        event.intrinsics.cx,
        event.intrinsics.cy,
        offset,
        event.depth.size,
        event.confidence?.size ?: 0,
    )

private data class IndexedSink(val payload: FileOutputStream, val index: FileOutputStream)

private class CaptureSinks
private constructor(
    val poses: FileOutputStream,
    val wifi: FileOutputStream,
    val depth: FileOutputStream,
    val depthIndex: FileOutputStream,
    val auxiliary: Map<CaptureStream, FileOutputStream>,
    val binary: Map<String, IndexedSink>,
) : Closeable {
    companion object {
        fun open(directory: File): CaptureSinks {
            val files = mutableListOf<FileOutputStream>()
            fun stream(name: String) = FileOutputStream(File(directory, name)).also(files::add)
            var opened = false
            try {
                val sinks =
                    CaptureSinks(
                        stream("poses.csv"),
                        stream("wifi.csv"),
                        stream("depth.bin"),
                        stream("depth.csv"),
                        AUXILIARY_STREAMS.associateWith { stream("${it.wire}.jsonl") },
                        GEOMETRY_STREAMS.associate {
                            it.wire to
                                IndexedSink(stream("${it.wire}.bin"), stream("${it.wire}.csv"))
                        } +
                            mapOf(
                                "video_clips" to
                                    IndexedSink(
                                        stream("video_config.bin"),
                                        stream("video_clips.csv"),
                                    ),
                                "video" to IndexedSink(stream("video.bin"), stream("video.csv")),
                            ),
                    )
                opened = true
                return sinks
            } finally {
                if (!opened) files.forEach { runCatching { it.close() } }
            }
        }
    }

    private fun files() =
        listOf(poses, wifi, depth, depthIndex) +
            auxiliary.values +
            binary.values.flatMap { listOf(it.payload, it.index) }

    fun sync() = files().forEach { it.fd.sync() }

    override fun close() {
        // Attempt to close every descriptor even if one fails.
        files().forEach {
            runCatching { it.close() }
        }
    }
}
