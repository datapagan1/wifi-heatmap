package dev.datapagan.heatmap.overlay

import android.util.Log
import com.google.ar.core.Anchor
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import dev.datapagan.heatmap.tracking.MAX_TRACKING_AGE_MS

private const val UPDATE_MS = 750L
private const val DEFAULT_FIELD_RADIUS = 3f

internal enum class FloorVisibility {
    Waiting,
    Outside,
    Visible,
}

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
    var visibility = FloorVisibility.Waiting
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
        visibility = FloorVisibility.Waiting
    }

    private fun resetTracking() {
        if (wasTracking) invalidate()
        wasTracking = false
        lastUpdate = 0L
    }

    private fun replaceAnchor(plane: Plane, pose: Pose) {
        // If a trackable is changing or ARCore cannot allocate another anchor, keep the old one.
        val next = runCatching { plane.createAnchor(pose) }.getOrNull() ?: return
        invalidate()
        val previous = anchor
        anchor = next
        previous?.detach()
    }

    private fun updateAnchor(planes: List<Plane>, camera: Pose) {
        val ground = planes.filter { it.groundBelow(camera) }
        val lowest = ground.minByOrNull { it.centerPose.ty() }
        val existing = anchor
        if (existing == null || existing.trackingState == TrackingState.STOPPED) {
            lowest?.let { replaceAnchor(it, it.anchorUnder(camera) ?: it.centerPose) }
        } else if (existing.trackingState == TrackingState.TRACKING) {
            val floor = existing.pose
            if (lowest != null && lowest.centerPose.ty() < floor.ty() - FLOOR_LEVEL_TOLERANCE) {
                // A lower observed surface supersedes a likely table. Never jump up to furniture.
                replaceAnchor(lowest, lowest.anchorUnder(camera) ?: lowest.centerPose)
            } else if (
                floor.horizontal() &&
                    floor.cameraAboveFloor(camera) &&
                    floor.tilePosition(camera) != TilePosition.Center
            ) {
                relocationTarget(ground, floor, camera)?.let { replaceAnchor(it.first, it.second) }
            }
        }
    }

    private fun snapshot(ar: Session, camera: Camera, now: Long) {
        val planes = ar.getAllTrackables(Plane::class.java).filter(Plane::tracked)
        updateAnchor(planes, camera.pose)
        val generation = work.generation
        val floor = anchor?.takeIf { it.trackingState == TrackingState.TRACKING }?.pose
        val input =
            floor
                ?.takeIf { it.tilePosition(camera.pose) != TilePosition.Outside }
                ?.let {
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

    private fun drawCurrent(camera: Camera, now: Long): FloorVisibility {
        val floor = anchor?.takeIf { it.trackingState == TrackingState.TRACKING }?.pose
        if (floor == null || !floor.horizontal() || !floor.cameraAboveFloor(camera.pose)) {
            invalidate()
            return FloorVisibility.Waiting
        }
        val result = work.current(now)
        val tile = result?.tile
        return when {
            floor.tilePosition(camera.pose) == TilePosition.Outside -> FloorVisibility.Outside
            tile != null && result.generation == work.generation && enabled -> {
                quad.draw(camera, floor, tile)
                FloorVisibility.Visible
            }
            else -> FloorVisibility.Waiting
        }
    }

    fun draw(ar: Session, frame: Frame, now: Long, collecting: Boolean) {
        if (!enabled || !collecting || !available) {
            resetTracking()
            visibility = FloorVisibility.Waiting
            return
        }
        var drawn = FloorVisibility.Waiting
        var drawnGeneration = work.generation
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
            drawnGeneration = work.generation
            drawn = drawCurrent(camera, now)
        }
        if (failed) resetTracking()
        // Publish once per frame: do not briefly report Waiting before each successful draw.
        visibility =
            if (!failed && enabled && drawnGeneration == work.generation) drawn
            else FloorVisibility.Waiting
    }

    fun release() {
        work.close()
        anchor?.let { runCatching { it.detach() } }
        anchor = null
        visibility = FloorVisibility.Waiting
    }
}
