package dev.datapagan.heatmap.capture

import android.os.SystemClock
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

private const val MAX_QUEUED_BYTES = 32L * 1024 * 1024
private const val RECORD_BYTES = 512 // Charged for each small queued observation.
private const val CHECKPOINT_MS = 5_000L
private const val NS_PER_MS = 1_000_000

internal enum class RecordingOutcome {
    SAVED,
    STORAGE_FULL,
    INCOMPLETE,
    NOT_STARTED,
}

internal data class RecordingResult(
    val outcome: RecordingOutcome,
    val durationMs: Long,
    val bytes: Long,
    val drops: Map<CaptureStream, Long>,
)

/** Directory names of runs whose files are still being written. */
internal val activeRecordings = MutableStateFlow(emptySet<String>())

/** A Wi-Fi observation waiting for its ping result. */
internal class PendingWifi(val event: CaptureWifi) {
    var poseId: Long? = null // Writer thread only.
}

private class Job(val stream: CaptureStream?, val bytes: Int, val write: (CaptureWriter) -> Unit)

private class PoseRef(val id: Long, val event: CapturePose)

/**
 * Feeds one [CaptureWriter] from any thread through a queue bounded by bytes. What does not fit is
 * counted as dropped. Only [stop] or running out of storage ends it.
 */
// One method per stream and one per step of the single writer thread that they all share.
@Suppress("TooManyFunctions")
internal class Recording(
    val directory: File,
    private val info: CaptureInfo,
    availableSpace: () -> Long = { directory.usableSpace },
    private val maxQueued: Long = MAX_QUEUED_BYTES,
    private val onEnd: (RecordingResult) -> Unit,
) {
    private val queue = LinkedBlockingQueue<Job>()
    private val end = Job(null, 0) {}
    private var queued = 0L
    private val drops = ConcurrentHashMap<CaptureStream, Long>()
    private val cleanup = mutableListOf<() -> Unit>()
    private val pending = mutableSetOf<PendingWifi>()
    private var poses = emptyList<PoseRef>() // The last two, writer thread only.

    @Volatile
    var stopped = false
        private set

    init {
        activeRecordings.update { it + directory.name }
    }

    private val writer =
        thread(name = "capture") {
            val result = record(availableSpace)
            activeRecordings.update { it - directory.name }
            onEnd(result)
        }

    fun on(stream: CaptureStream) = info.streams[stream] == CaptureStreamState.ENABLED

    fun elapsedMs() = (SystemClock.elapsedRealtimeNanos() - info.startElapsedNs) / NS_PER_MS

    fun bytes() = directory.listFiles()?.sumOf { it.length() } ?: 0L

    /** A source could not deliver an observation. */
    @Synchronized
    fun fail(stream: CaptureStream) {
        if (!stopped && on(stream)) drop(stream)
    }

    fun pose(event: CapturePose) =
        offer(CaptureStream.POSES, RECORD_BYTES) {
            val id = it.pose(event)
            poses = poses.takeLast(1) + PoseRef(id, event)
        }

    /** Links the frame to its pose if that was recorded; [event] carries no pose ID. */
    fun depth(event: CaptureDepth) {
        val stream =
            if (event.kind == CaptureDepthKind.RAW) CaptureStream.RAW_DEPTH
            else CaptureStream.SMOOTHED_DEPTH
        offer(stream, event.depth.size + (event.confidence?.size ?: 0)) { out ->
            out.depth(event.linkedTo(poseOf(event.frameNs, event.segment)))
        }
    }

    /**
     * Links like [depth]. [frame] carries no pose ID; [build] makes the record with the linked one.
     * [bytes] is the size of its payload.
     */
    fun geometry(
        stream: CaptureStream,
        frame: GeometryFrame,
        bytes: Int,
        build: (GeometryFrame) -> CaptureGeometry,
    ) =
        // The fixed part keeps empty observations bounded too.
        offer(stream, bytes + RECORD_BYTES) {
            it.geometry(build(frame.copy(poseId = poseOf(frame.frameNs, frame.segment))))
        }

    // Writer thread only: the recorded pose of this very frame, if there is one.
    private fun poseOf(frameNs: Long, segment: Int) =
        poses
            .lastOrNull()
            ?.takeIf {
                it.event.frameNs == frameNs &&
                    it.event.segment == segment &&
                    it.event.camera != null
            }
            ?.id

    fun aux(event: CaptureAux) =
        offer(event.stream, RECORD_BYTES) {
            it.auxiliary(event)
        }

    /** Holds the observation until [complete], or until the recording stops. */
    @Synchronized
    fun wifi(event: CaptureWifi): PendingWifi {
        val row = PendingWifi(event)
        if (!stopped && on(CaptureStream.WIFI)) {
            pending.add(row)
            // Runs in order with the poses, so it sees those recorded before this observation.
            queue.add(
                Job(null, 0) {
                    val pose = poses.lastOrNull { it.event.elapsedNs <= event.elapsedNs }
                    row.poseId = pose?.takeIf { it.event.camera != null }?.id
                }
            )
        }
        return row
    }

    @Synchronized
    fun complete(row: PendingWifi, event: CaptureWifi = row.event) {
        if (pending.remove(row))
            offer(CaptureStream.WIFI, RECORD_BYTES) { it.wifi(event.copy(poseId = row.poseId)) }
    }

    /** [action] runs when the recording stops. */
    @Synchronized
    fun onStop(action: () -> Unit) {
        if (stopped) action() else cleanup.add(action)
    }

    @Synchronized
    fun stop() {
        if (stopped) return
        cleanup.forEach { runCatching(it) }
        pending.toList().forEach { complete(it) }
        stopped = true
        queue.add(end)
    }

    /** Waits until the files are closed. */
    fun await() = writer.join()

    @Synchronized
    private fun offer(stream: CaptureStream, bytes: Int, write: (CaptureWriter) -> Unit) {
        if (stopped || !on(stream)) return
        if (queued + bytes > maxQueued) drop(stream)
        else {
            queued += bytes
            queue.add(Job(stream, bytes, write))
        }
    }

    private fun drop(stream: CaptureStream) {
        drops.merge(stream, 1L, Long::plus)
    }

    private fun record(availableSpace: () -> Long): RecordingResult {
        var outcome = RecordingOutcome.NOT_STARTED
        runCatching {
            directory.parentFile?.mkdirs()
            CaptureWriter.create(directory, info, availableSpace).use { out ->
                outcome = RecordingOutcome.INCOMPLETE
                val reason = pump(out)
                out.finish(SystemClock.elapsedRealtimeNanos(), dropped(), reason)
                outcome =
                    if (reason == CaptureEnd.STORAGE_FULL) RecordingOutcome.STORAGE_FULL
                    else RecordingOutcome.SAVED
            }
        }
        stop()
        return RecordingResult(outcome, elapsedMs(), bytes(), drops.toMap())
    }

    private fun pump(out: CaptureWriter): CaptureEnd {
        try {
            var synced = SystemClock.elapsedRealtime()
            while (true) {
                val job = queue.poll(CHECKPOINT_MS, TimeUnit.MILLISECONDS)
                if (job === end) return CaptureEnd.STOPPED
                if (job != null) write(out, job)
                if (SystemClock.elapsedRealtime() - synced >= CHECKPOINT_MS) {
                    out.checkpoint()
                    synced = SystemClock.elapsedRealtime()
                }
            }
        } catch (_: CaptureStorageFullException) {
            stop()
            // Whatever is still queued cannot be written.
            generateSequence { queue.poll() }.forEach { job -> job.stream?.let(::drop) }
            return CaptureEnd.STORAGE_FULL
        }
    }

    private fun write(out: CaptureWriter, job: Job) {
        val failure = runCatching { job.write(out) }.exceptionOrNull()
        synchronized(this) { queued -= job.bytes }
        if (failure != null) {
            job.stream?.let(::drop)
            // An invalid record leaves the writer usable; anything else does not.
            if (failure !is IllegalArgumentException) throw failure
        }
    }

    private fun dropped() =
        CaptureDrops(
            drops[CaptureStream.POSES] ?: 0,
            drops[CaptureStream.WIFI] ?: 0,
            drops[CaptureStream.RAW_DEPTH] ?: 0,
            drops[CaptureStream.SMOOTHED_DEPTH] ?: 0,
            drops.filterKeys { it in AUXILIARY_STREAMS },
            drops.filterKeys { it in GEOMETRY_STREAMS },
        )
}

private fun CaptureDepth.linkedTo(pose: Long?) =
    CaptureDepth(
        elapsedNs,
        frameNs,
        depthNs,
        pose,
        kind,
        width,
        height,
        intrinsics,
        depth,
        confidence,
        segment,
    )
