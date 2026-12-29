package dev.datapagan.heatmap

import android.util.Log
import com.google.ar.core.Anchor
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingState

private const val UPDATE_MS = 750L
private const val DEFAULT_FIELD_RADIUS = 3f

/**
 * One local tracked floor anchor and an optional translucent estimated field. GL owns AR objects.
 */
internal class ArFloorOverlay(private val dots: SignalOverlay) {
    private val work = ArFloorWork()
    private val quad = FloorQuad()
    private var anchor: Anchor? = null
    private var lastUpdate = 0L
    private var lastTimestamp = 0L
    private var lastFrameAt = 0L
    private var wasTracking = false
    private var trackedMask = 0
    private val guard = SignalRenderGuard { Log.w("ArFloorOverlay", "Floor field disabled", it) }
    @Volatile var radius = DEFAULT_FIELD_RADIUS
    @Volatile
    var enabled = true
        set(value) {
            val changed = field != value
            field = value
            if (changed) invalidate()
        }

    @Volatile
    var visible = false
        private set

    val failed: Boolean
        get() = guard.status == SignalRenderStatus.Failed || work.failed

    val available: Boolean
        get() = guard.status == SignalRenderStatus.Ready && !work.failed

    fun create() = guard.initialize {
        invalidate()
        quad.create()
    }

    // Can also be called from the UI during pause/toggle; no ARCore or GL state is touched.
    fun invalidate() {
        work.invalidate()
        visible = false
    }

    private fun resetTracking() {
        if (wasTracking) invalidate()
        wasTracking = false
        lastUpdate = 0L
    }

    private fun replaceAnchor(new: Plane?) {
        invalidate()
        anchor?.detach()
        anchor = new?.createAnchor(new.centerPose)
    }

    private fun snapshot(ar: Session, camera: Camera, now: Long) {
        var generation = work.generation
        val planes = ar.getAllTrackables(Plane::class.java).filter(Plane::tracked)
        val ground =
            planes.filter { it.groundBelow(camera.pose) }.minByOrNull { it.centerPose.ty() }
        val existing = anchor
        if (existing == null || existing.trackingState == TrackingState.STOPPED) {
            replaceAnchor(ground)
            generation = work.generation
        } else if (
            existing.trackingState == TrackingState.TRACKING &&
                ground != null &&
                ground.centerPose.ty() < existing.pose.ty() - FLOOR_LEVEL_TOLERANCE
        ) {
            // A lower observed surface supersedes a likely table. Never jump up to furniture.
            replaceAnchor(ground)
            generation = work.generation
        }
        val floor = anchor?.takeIf { it.trackingState == TrackingState.TRACKING }?.pose
        val input = floor?.let {
            floorInput(it, planes, camera.pose, dots.floorReadings(it), radius)
        }
        if (input == null || input.readings.isEmpty()) invalidate()
        else work.submit(generation, now, input)
    }

    private fun currentFrame(frame: Frame, now: Long): Boolean {
        if (frame.timestamp > lastTimestamp) {
            lastTimestamp = frame.timestamp
            lastFrameAt = now
        }
        return frame.camera.trackingState == TrackingState.TRACKING &&
            now - lastFrameAt in 0..MAX_TRACKING_AGE_MS
    }

    private fun drawCurrent(camera: Camera, now: Long) {
        val floor = anchor?.takeIf { it.trackingState == TrackingState.TRACKING }?.pose
        if (floor == null || !floor.horizontal() || !floor.cameraAboveFloor(camera.pose)) {
            invalidate()
            return
        }
        val result = work.current(now) ?: return
        val tile = result.tile
        if (tile != null && result.generation == work.generation && enabled) {
            quad.draw(camera, floor, tile)
            visible = true
        }
    }

    fun draw(ar: Session, frame: Frame, now: Long, collecting: Boolean) {
        visible = false
        if (!enabled || !collecting || !available) {
            resetTracking()
            return
        }
        guard.render {
            if (!currentFrame(frame, now)) {
                resetTracking()
                return@render
            }
            wasTracking = true
            val mask = dots.trackedAnchorMask()
            if (mask != trackedMask) {
                trackedMask = mask
                invalidate()
                lastUpdate = 0L
            }
            val camera = frame.camera
            if (now - lastUpdate >= UPDATE_MS) {
                lastUpdate = now
                snapshot(ar, camera, now)
            }
            drawCurrent(camera, now)
        }
        if (failed) resetTracking()
    }

    fun release() {
        work.close()
        anchor?.let { runCatching { it.detach() } }
        anchor = null
        visible = false
    }
}
