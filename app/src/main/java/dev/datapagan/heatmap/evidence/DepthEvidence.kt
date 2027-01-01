package dev.datapagan.heatmap.evidence

import dev.datapagan.heatmap.tracking.MAX_TRACKING_AGE_MS
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val CELL = .05f
private const val BAND = .25f
private const val BANDS = 8
private const val WEIGHTS = BANDS + 1
private const val MIN_FREE_HEIGHT = .3f
private const val MAX_FREE_HEIGHT = 2.35f
internal const val EVIDENCE_MIN_CONFIDENCE = 128
private const val MAX_CONFIDENCE = 255f
private const val MIN_RANGE = .25f
private const val MAX_RANGE = 3f
private const val MAX_CELLS = 200_000
private const val MAX_COORDINATE = 999f
private const val MAX_PATH = 100_000
private const val FLOOR_TOLERANCE = BAND / 2
private const val FLOOR_RESTART_DROP = .3f
private const val MIN_CAMERA_HEIGHT = 1f
private const val MAX_CAMERA_HEIGHT = 2f
private const val FLOOR_OBSERVATIONS = 3
private const val END_MARGIN = .15f
private const val RANGE_MARGIN = .05f
private const val CELL_MASK = 0xffffffffL
private const val RANGE_SCALE_SQUARED = 4f
private const val PATH_STRIDE = 3
private const val PERCENT = 100L
private const val CM_PER_METRE = 100f
private const val AREA_DECIMAL_SCALE = 100f

internal const val SQUARE = .25f
private const val CELLS_PER_SQUARE = 5

/** The square of [DepthEvidence.seen] at these indices, each [SQUARE] metres wide. */
internal fun square(x: Int, z: Int) = key(x, z)

private fun squareOf(cell: Long) =
    square(
        (cell shr Int.SIZE_BITS).toInt().floorDiv(CELLS_PER_SQUARE),
        cell.toInt().floorDiv(CELLS_PER_SQUARE),
    )

/** AR X/Z plus height Y, in metres. Only used while integrating a fresh depth image. */
internal data class EvidencePoint(val x: Float, val y: Float, val z: Float) {
    fun inBounds() =
        x.isFinite() && y.isFinite() && z.isFinite() && max(abs(x), abs(z)) < MAX_COORDINATE

    fun at(other: EvidencePoint, t: Float) =
        EvidencePoint(x + (other.x - x) * t, y + (other.y - y) * t, z + (other.z - z) * t)

    fun range(other: EvidencePoint): Float {
        val dx = x - other.x
        val dy = y - other.y
        val dz = z - other.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }
}

/** Camera-height prior for evidence bands, independent of the survey's export floor estimate. */
internal fun plausibleEvidenceFloor(cameraY: Float, floorY: Float) =
    cameraY.isFinite() &&
        floorY.isFinite() &&
        cameraY - floorY in MIN_CAMERA_HEIGHT..MAX_CAMERA_HEIGHT

private fun cell(v: Float) = floor(v / CELL).toInt()

private fun key(x: Int, z: Int) = (x.toLong() shl Int.SIZE_BITS) or (z.toLong() and CELL_MASK)

private fun weight(confidence: Float, range: Float) =
    confidence / (1 + range * range / RANGE_SCALE_SQUARED)

/**
 * Fresh-frame maxima, summed across frames. No image, identity, pose or point list is retained. The
 * JNI input is stride 11 (signed X/Z cell indices, eight hit bands and free-space evidence). A
 * locally stable floor reference keeps height bands relative to the observed floor. Confirmed large
 * downward changes restart evidence; other changes and final mismatches are reported. Integration
 * runs on one worker; snapshot only after the walk stops and that worker drains.
 */
internal class DepthEvidence(private val limit: Int = MAX_CELLS) {
    private val cells = HashMap<Long, FloatArray>()
    val cellCount: Int
        get() = cells.size

    private val frame = HashMap<Long, FloatArray>()
    private var ground: Float? = null
    private var candidate: Float? = null
    private var floorObservations = 0
    private var floorChanges = 0
    private var floorRestarts = 0
    private var largestRise = 0f
    private var largestDrop = 0f
    private var finalFloorMismatch = false
    private var saturated = false
    private var frames = 0L
    private var sampled = 0L
    private var accepted = 0L
    private var qualified = 0L
    private var frameSampled = 0L
    private var frameAccepted = 0L
    private var frameQualified = 0L
    private var missingPixels = 0L
    private var lowConfidence = 0L
    private var invalidRange = 0L
    private var outsideBand = 0L
    private var freeOnly = 0L
    private var frameMissingPixels = 0L
    private var frameLowConfidence = 0L
    private var frameInvalidRange = 0L
    private var frameOutsideBand = 0L
    private var frameFreeOnly = 0L
    private var errors = 0L
    @Volatile
    var report = "depth evidence: no fresh images"
        private set

    /**
     * Every [square] with at least one retained hit or free cell. Marks for a map, not an area. Any
     * other square is unknown: depth may have been missing, rejected or over the cell limit.
     */
    @Volatile
    var seen: Set<Long> = emptySet()
        private set

    val usable
        get() = cells.isNotEmpty()

    fun updateFloor(y: Float?) {
        if (y == null || !y.isFinite()) return
        val old = ground
        if (old != null && abs(y - old) < FLOOR_TOLERANCE) {
            candidate = null
            floorObservations = 0
            return
        }
        val previous = candidate
        if (previous == null || abs(y - previous) >= FLOOR_TOLERANCE) {
            candidate = y
            floorObservations = 1
        } else if (++floorObservations >= FLOOR_OBSERVATIONS) {
            if (old != null) {
                floorChanges++
                largestRise = max(largestRise, y - old)
                largestDrop = max(largestDrop, old - y)
            }
            if (old != null && old - y >= FLOOR_RESTART_DROP) {
                // A much lower sustained plane may be the true floor under a mistaken table.
                cells.clear()
                seen = emptySet()
                frame.clear()
                saturated = false
                floorRestarts++
            }
            ground = y
            candidate = null
            floorObservations = 0
            finalFloorMismatch = false
            updateReport()
        }
    }

    /** The caller passes each depth image once, with the pose of the frame it was acquired from. */
    fun add(origin: EvidencePoint, surface: EvidencePoint, confidence: Int) {
        frameSampled++
        val range = origin.range(surface)
        val validRay = origin.inBounds() && surface.inBounds() && range in MIN_RANGE..MAX_RANGE
        if (!validRay || confidence !in EVIDENCE_MIN_CONFIDENCE..MAX_CONFIDENCE.toInt()) {
            if (!validRay) frameInvalidRange++ else frameLowConfidence++
            return
        }
        frameQualified++
        val floor = ground
        if (floor == null) return
        frameAccepted++
        val c = confidence / MAX_CONFIDENCE
        val height = surface.y - floor
        val inBand = height >= 0f && height < BANDS * BAND
        if (inBand) {
            mark(cell(surface.x), cell(surface.z), (height / BAND).toInt(), weight(c, range))
        } else frameOutsideBand++
        val traversed = free(origin, surface, range, c, floor)
        if (!inBand && traversed) frameFreeOnly++
    }

    /** Invalid/no-measurement pixels count toward the sampled fraction but never carve space. */
    fun reject(count: Int = 1, lowConfidence: Int = 0) {
        frameSampled += count + lowConfidence
        frameMissingPixels += count
        frameLowConfidence += lowConfidence
    }

    private fun mark(x: Int, z: Int, band: Int, w: Float) {
        val key = key(x, z)
        val values =
            frame[key]
                ?: run {
                    if (frame.size >= limit || (cells.size >= limit && key !in cells)) {
                        saturated = true
                        return
                    }
                    FloatArray(WEIGHTS).also { frame[key] = it }
                }
        values[band] = max(values[band], w)
    }

    private fun free(
        origin: EvidencePoint,
        surface: EvidencePoint,
        range: Float,
        c: Float,
        floor: Float,
    ): Boolean {
        val tEnd = 1 - (END_MARGIN + RANGE_MARGIN * range) / range
        val h0 = origin.y - floor
        val dy = surface.y - origin.y
        val interval = (if (tEnd <= 0f) null else heightInterval(h0, dy, tEnd)) ?: return false
        var traversed = false
        trace(origin, surface, interval.first, interval.second) { x, z, t ->
            traversed = true
            mark(x, z, BANDS, weight(c, range * t))
        }
        return traversed
    }

    fun finishFrame(): Boolean {
        val contributed = frame.isNotEmpty()
        frames++
        sampled += frameSampled
        accepted += frameAccepted
        qualified += frameQualified
        missingPixels += frameMissingPixels
        lowConfidence += frameLowConfidence
        invalidRange += frameInvalidRange
        outsideBand += frameOutsideBand
        freeOnly += frameFreeOnly
        val added = HashSet<Long>()
        for ((key, weights) in frame) {
            if (key !in cells && cells.size >= limit) {
                saturated = true
                continue
            }
            val total = cells.getOrPut(key) { FloatArray(WEIGHTS) }
            for (i in weights.indices) total[i] += weights[i]
            squareOf(key).let { if (it !in seen) added.add(it) }
        }
        if (added.isNotEmpty()) seen = seen + added // A new set, as the map reads the old one.
        clearFrame()
        updateReport()
        return contributed
    }

    fun discardFrame() {
        errors++
        clearFrame()
        updateReport()
    }

    private fun clearFrame() {
        frame.clear()
        frameSampled = 0
        frameAccepted = 0
        frameQualified = 0
        frameMissingPixels = 0
        frameLowConfidence = 0
        frameInvalidRange = 0
        frameOutsideBand = 0
        frameFreeOnly = 0
    }

    private fun updateReport() {
        val percent = if (sampled == 0L) "n/a" else "${qualified * PERCENT / sampled}%"
        val area = (cells.size * CELL * CELL * AREA_DECIMAL_SCALE).roundToInt() / AREA_DECIMAL_SCALE
        val rise = (largestRise * CM_PER_METRE).roundToInt()
        val drop = (largestDrop * CM_PER_METRE).roundToInt()
        report =
            "depth evidence: $frames fresh images · $qualified/$sampled depth pixels qualified ($percent) · " +
                "$accepted integrated · " +
                "${cells.size} cells · $errors invalid images" +
                (if (ground == null) " · no floor reference" else "") +
                " · $floorChanges floor changes · $floorRestarts floor restarts" +
                (if (floorRestarts > 0) " (earlier evidence discarded)" else "") +
                (if (finalFloorMismatch) " · final floor reference differs" else "") +
                (if (saturated) " · memory budget reached; evidence partial" else "") +
                "\nEvidence-cell area: $area m² (any hit or free, not floor area)" +
                "\nRejected: $missingPixels no depth · $lowConfidence low confidence · $invalidRange invalid/range" +
                " · $outsideBand outside hit height (of these $freeOnly free-only rays)" +
                " · ${qualified - accepted} no stable floor" +
                "\nLargest floor rise/drop: $rise/$drop cm"
    }

    fun snapshot(finalFloor: Float? = null): FloatArray {
        val reference = ground
        finalFloorMismatch =
            reference != null &&
                finalFloor != null &&
                abs(finalFloor - reference) >= FLOOR_TOLERANCE
        updateReport()
        if (!usable) return FloatArray(0)
        val out = FloatArray(cells.size * (WEIGHTS + 2))
        var at = 0
        for ((key, weights) in cells) {
            out[at++] = (key shr Int.SIZE_BITS).toInt().toFloat()
            out[at++] = key.toInt().toFloat()
            for (w in weights) out[at++] = w
        }
        return out
    }
}

/** Clip the actual ray in height before tracing its plan projection. */
private fun heightInterval(start: Float, dy: Float, end: Float): Pair<Float, Float>? {
    if (dy == 0f) return if (start in MIN_FREE_HEIGHT..MAX_FREE_HEIGHT) 0f to end else null
    val a = (MIN_FREE_HEIGHT - start) / dy
    val b = (MAX_FREE_HEIGHT - start) / dy
    val low = max(0f, min(a, b))
    val high = min(end, max(a, b))
    return if (low < high) low to high else null
}

/** Grid DDA, one contribution per traversed positive-length cell; corner ties step both axes. */
private fun trace(
    origin: EvidencePoint,
    surface: EvidencePoint,
    start: Float,
    end: Float,
    visit: (Int, Int, Float) -> Unit,
) {
    val p = origin.at(surface, start)
    val dx = surface.x - origin.x
    val dz = surface.z - origin.z
    var x = cell(p.x)
    var z = cell(p.z)
    val sx = if (dx == 0f) 0 else dx.compareTo(0f)
    val sz = if (dz == 0f) 0 else dz.compareTo(0f)
    fun edge(i: Int, s: Int, from: Float, delta: Float) =
        if (s == 0) Float.POSITIVE_INFINITY else ((i + if (s > 0) 1 else 0) * CELL - from) / delta
    var t = start
    while (t < end) {
        val tx = edge(x, sx, origin.x, dx)
        val tz = edge(z, sz, origin.z, dz)
        val next = min(end, min(tx, tz))
        if (next > t) visit(x, z, (next + t) / 2)
        if (next >= end) break
        if (tx <= tz) x += sx
        if (tz <= tx) z += sz
        t = max(t, next)
    }
}

/** No joins across gaps, including deliberate pauses. Each row is segment, X, Z. */
internal class EvidencePath(private val limit: Int = MAX_PATH) {
    private val path = ArrayList<Float>()
    private var segment = 0
    private var active = false
    private var lastTime: Long? = null
    @Volatile
    var saturated = false
        private set

    @Synchronized
    fun gap() {
        if (active) segment++
        active = false
        lastTime = null
    }

    @Synchronized
    fun add(x: Float, z: Float, now: Long) {
        if (lastTime?.let { now - it !in 0..MAX_TRACKING_AGE_MS } == true) gap()
        if (path.size / PATH_STRIDE >= limit) saturated = true
        if (!x.isFinite() || !z.isFinite() || saturated) {
            gap()
            return
        }
        active = true
        lastTime = now
        path.add(segment.toFloat())
        path.add(x)
        path.add(z)
    }

    @Synchronized fun snapshot() = path.toFloatArray()
}
