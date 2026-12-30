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
private const val RECORD_BYTES = 512L // Charged for each small queued observation.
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

private class Job(val stream: CaptureStream?, val bytes: Long, val write: (CaptureWriter) -> Unit)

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
    private val poses = ArrayDeque<PoseRef>() // At most RECENT_POSE_LINKS, writer thread only.
    private var clipId = -1L // Writer thread only.
    private var videoCut = false // Writer thread only. The next unit has to be a keyframe.
    private var drain: (() -> Unit)? = null // Not null until the encoder has been drained.
    private var ended = false // Whether the writer thread has taken [end].

    @Volatile
    var stopped = false
        private set

    private val writer =
        thread(name = "capture") {
            activeRecordings.update { it + directory.name }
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

    /** The encoder did not deliver a frame it had accepted, perhaps before the stop. */
    @Synchronized
    fun videoLost() {
        if (!stopped || drain != null) drop(CaptureStream.VIDEO)
    }

    fun pose(event: CapturePose) =
        offer(CaptureStream.POSES, RECORD_BYTES) {
            val id = it.pose(event)
            poses.addLast(PoseRef(id, event))
            // Video comes out later than its pose; the writer cannot link further back than this.
            if (poses.size > RECENT_POSE_LINKS) poses.removeFirst()
        }

    /** Links the frame to its pose if that was recorded; [event] carries no pose ID. */
    fun depth(event: CaptureDepth) {
        val stream =
            if (event.kind == CaptureDepthKind.RAW) CaptureStream.RAW_DEPTH
            else CaptureStream.SMOOTHED_DEPTH
        offer(stream, event.depth.size.toLong() + (event.confidence?.size ?: 0)) { out ->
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

    /**
     * One encoded access unit, preceded by [clip] if it is the first of one. [bytes] is the size of
     * both payloads. Returns false if it was not queued. The encoder may still deliver here after
     * the stop, until it is drained.
     */
    @Synchronized
    fun video(
        clip: CaptureVideo.Clip?,
        bytes: Long,
        frameNs: Long,
        segment: Int,
        unit: (clipId: Long, poseId: Long?) -> CaptureVideo.AccessUnit,
    ) =
        offer(CaptureStream.VIDEO, bytes + RECORD_BYTES, !stopped || drain != null) {
            val cut = videoCut
            videoCut = true // Until this unit is written: the ones after it depend on it.
            if (clip != null) {
                clipId = -1 // A clip that fails to write must not leave its units in the last one.
                clipId = it.video(clip)
            }
            val next = unit(clipId, poseOf(frameNs, segment))
            require(next.keyFrame || !cut) { "The unit before it was not written" }
            it.video(next)
            videoCut = false
        }

    // Writer thread only: the recorded pose of this very frame, if there is one.
    private fun poseOf(frameNs: Long, segment: Int) =
        poses
            .lastOrNull {
                it.event.frameNs == frameNs &&
                    it.event.segment == segment &&
                    it.event.camera != null
            }
            ?.id

    fun aux(event: CaptureAux) =
        offer(event.stream, RECORD_BYTES) {
            it.auxiliary(event)
        }

    /**
     * Holds the observation until [complete], or until the recording stops. Its place in the queue
     * is taken now, so that waiting observations are bounded too.
     */
    @Synchronized
    fun wifi(event: CaptureWifi): PendingWifi {
        val row = PendingWifi(event)
        if (!stopped && on(CaptureStream.WIFI) && reserve(CaptureStream.WIFI, RECORD_BYTES)) {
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
            queue.add(
                Job(CaptureStream.WIFI, RECORD_BYTES) {
                    // The pose may have become too old to link while the ping ran.
                    it.wifi(event.copy(poseId = row.poseId?.takeIf(it::remembers)))
                }
            )
    }

    /** [action] runs when the recording stops, the latest one first, or now if it has. */
    fun onStop(action: () -> Unit) {
        val late = synchronized(this) { stopped.also { if (!it) cleanup.add(action) } }
        if (late) action()
    }

    /**
     * [action] makes the video encoder deliver its last frames. It runs on the writer thread after
     * the stop, since it may take a while. Returns false if the recording has already stopped.
     */
    @Synchronized
    fun onDrain(action: () -> Unit): Boolean {
        if (!stopped) drain = action
        return !stopped
    }

    fun stop() {
        synchronized(this) {
            if (stopped) return
            stopped = true
        }
        // Nothing new is accepted from here on. Without the monitor, as this calls the system.
        cleanup.asReversed().forEach { runCatching(it) }
        synchronized(this) {
            pending.toList().forEach { complete(it) }
            queue.add(end)
        }
    }

    /** Waits until the files are closed. */
    fun await() = writer.join()

    @Synchronized
    private fun offer(
        stream: CaptureStream,
        bytes: Long,
        open: Boolean = !stopped,
        write: (CaptureWriter) -> Unit,
    ) =
        (open && on(stream) && reserve(stream, bytes)).also {
            if (it) queue.add(Job(stream, bytes, write))
        }

    /** Takes [bytes] of the queue, or counts a drop. Call with the monitor held. */
    private fun reserve(stream: CaptureStream, bytes: Long): Boolean {
        val fits = queued + bytes <= maxQueued
        if (fits) queued += bytes else drop(stream)
        return fits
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
        discard()
        return RecordingResult(outcome, elapsedMs(), bytes(), drops.toMap())
    }

    private fun pump(out: CaptureWriter): CaptureEnd {
        try {
            var synced = SystemClock.elapsedRealtime()
            while (true) {
                val job = queue.poll(CHECKPOINT_MS, TimeUnit.MILLISECONDS)
                if (job === end && drained()) {
                    ended = true
                    return CaptureEnd.STOPPED
                }
                if (job != null) write(out, job)
                if (SystemClock.elapsedRealtime() - synced >= CHECKPOINT_MS) {
                    out.checkpoint()
                    synced = SystemClock.elapsedRealtime()
                }
            }
        } catch (_: CaptureStorageFullException) {
            discard()
            return CaptureEnd.STORAGE_FULL
        }
    }

    /** Counts what is still queued and can no longer be written. Nothing is left after [end]. */
    private fun discard() {
        stop()
        while (!ended) {
            val job = queue.take()
            if (job === end) ended = drained()
            job.stream?.let(::drop)
        }
    }

    /** Writer thread, at [end]. After draining, [end] comes again behind the last frames. */
    private fun drained(): Boolean {
        val action = synchronized(this) { drain } ?: return true
        runCatching(action)
        synchronized(this) {
            drain = null
            queue.add(end)
        }
        return false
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
            drops[CaptureStream.VIDEO] ?: 0,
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
