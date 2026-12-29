package dev.datapagan.heatmap

import java.util.UUID
import kotlin.math.*
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class Pt(val x: Float, val y: Float) {
    operator fun plus(p: Pt) = Pt(x + p.x, y + p.y)

    operator fun minus(p: Pt) = Pt(x - p.x, y - p.y)

    operator fun times(f: Float) = Pt(x * f, y * f)

    fun length() = hypot(x, y)

    fun snap() = Pt(round(x * 4) / 4, round(y * 4) / 4)

    fun cross(p: Pt) = x * p.y - y * p.x

    fun dot(p: Pt) = x * p.x + y * p.y
}

@Serializable
data class Wall(val a: Pt, val b: Pt, val door: Boolean = false, val estimated: Boolean = false) {
    fun distance(p: Pt): Float {
        val d = b - a
        val t = ((p - a).dot(d) / d.dot(d).coerceAtLeast(1e-8f)).coerceIn(0f, 1f)
        return (a + d * t - p).length()
    }

    fun blocks(p: Pt, q: Pt): Boolean {
        val d = b - a
        val e = q - p
        return !door && d.cross(p - a) * d.cross(q - a) < 0 && e.cross(a - p) * e.cross(b - p) < 0
    }
}

fun room(a: Pt, b: Pt): List<Wall> {
    if (a.x == b.x || a.y == b.y) return emptyList()
    return listOf(a, Pt(a.x, b.y), b, Pt(b.x, a.y), a).zipWithNext { p, q -> Wall(p, q) }
}

// Allow for rounding after scaling a plan, without grouping nearby parallel walls.
private const val WALL_EPSILON = .001f

private fun Wall.cutOpening(opening: Wall): List<Wall> {
    val length = (b - a).length()
    if (door || length <= WALL_EPSILON) return listOf(this)
    val unit = (b - a) * (1f / length)
    val start = opening.a - a
    val end = opening.b - a
    val aligned = max(abs(unit.cross(start)), abs(unit.cross(end))) <= WALL_EPSILON
    val from = unit.dot(start)
    val to = unit.dot(end)
    val low = min(from, to)
    val high = max(from, to)
    val overlaps = high > WALL_EPSILON && low < length - WALL_EPSILON
    return if (aligned && overlaps) {
        buildList {
            if (low > WALL_EPSILON) add(copy(b = if (from < to) opening.a else opening.b))
            if (high < length - WALL_EPSILON) add(copy(a = if (from < to) opening.b else opening.a))
        }
    } else listOf(this)
}

// Adjacent rooms often describe the same edge in opposite directions. A door takes
// precedence over every overlapping edge, regardless of which room was drawn first.
// Each door can split every wall it overlaps, so the limit applies while cutting.
fun List<Wall>.resolveOpenings(limit: Int = Int.MAX_VALUE): List<Wall> {
    val doors = filter(Wall::door)
    val segments =
        doors.fold(this) { walls, opening ->
            walls.flatMap { it.cutOpening(opening) }.also { require(it.size <= limit) }
        }
    return segments.distinctBy {
        if (it.a.x < it.b.x || (it.a.x == it.b.x && it.a.y <= it.b.y)) it
        else it.copy(a = it.b, b = it.a)
    }
}

fun List<Wall>.insertDoor(p: Pt, width: Float = .9f): List<Wall> {
    val wall = minByOrNull { it.distance(p) } ?: return this
    if (wall.door || wall.distance(p) > .4f) return this
    val length = (wall.b - wall.a).length()
    if (length < width || width <= WALL_EPSILON) return this
    val u = (wall.b - wall.a) * (1f / length)
    val mid = (p - wall.a).dot(u).coerceIn(width / 2, length - width / 2)
    val a = wall.a + u * (mid - width / 2)
    return (this + Wall(a, a + u * width, door = true)).resolveOpenings()
}

@Serializable
enum class PingOutcome {
    Unavailable,
    ConnectionChanged,
    Measured,
}

// Timestamps equal to the clock at encoding time would otherwise be omitted and
// replaced by the current time on the next load.
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Sample(
    val p: Pt,
    @EncodeDefault val time: Long = System.currentTimeMillis(),
    val height: Float? = null,
    val rssi: Int? = null,
    val frequency: Int? = null,
    val link: Int? = null,
    val bssid: String? = null,
    val ping: Float? = null,
    val loss: Float? = null,
    val down: Float? = null,
    val up: Float? = null,
    val target: String? = null,
    val automatic: Boolean = false,
    // Null for surveys recorded before the freshness heuristic was introduced.
    val rssiUnchangedMs: Long? = null,
    // These flags describe uncertainty, not the AP identity itself.
    val apIdentityAvailable: Boolean? = null,
    val pingOutcome: PingOutcome? = null,
) {
    val rssiPossiblyStale: Boolean
        get() = rssiUnchangedMs?.let { it >= RSSI_STALE_AFTER_MS } == true
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Survey(
    val id: String = UUID.randomUUID().toString(),
    @EncodeDefault val started: Long = System.currentTimeMillis(),
    val samples: List<Sample> = emptyList(),
    val geometry: Boolean = false,
    // Survey identity is local metadata, not an exported sample identifier.
    val ssid: String? = null,
    val hasUnverifiedReadings: Boolean = false,
) {
    val networkNotVerified: Boolean
        get() = hasUnverifiedReadings || (ssid == null && samples.isNotEmpty())
}

@Serializable
data class Floor(
    val property: String,
    val name: String,
    val id: String = UUID.randomUUID().toString(),
    val width: Float = 12f,
    val height: Float = 9f,
    val image: Boolean = false,
    val walls: List<Wall> = emptyList(),
    val surveys: List<Survey> = listOf(Survey()),
    val origin: Pt = Pt(0f, 0f),
    val walkDraft: WalkDraft? = null,
) {
    fun scaled(f: Float): Floor {
        require(f.isFinite() && width * f in .1f..1000f && height * f in .1f..1000f)
        require(surveys.none { it.geometry }) // locked to physical meters after depth capture
        return copy(
            width = width * f,
            height = height * f,
            origin = origin * f,
            walls = walls.map { it.copy(a = it.a * f, b = it.b * f) },
            surveys =
                surveys.map { s -> s.copy(samples = s.samples.map { it.copy(p = it.p * f) }) },
        )
    }

    fun bounds(s: Survey): Pair<Pt, Pt> {
        val points =
            walls.flatMap { listOf(it.a, it.b) } +
                s.samples.map { it.p } +
                listOf(origin, origin + Pt(width, height))
        return Pt(points.minOf { it.x }, points.minOf { it.y }) to
            Pt(points.maxOf { it.x }, points.maxOf { it.y })
    }
}

private const val PART_CHARS = 120_000

// The database records of a floor; see Part.
internal fun Floor.parts() =
    Json.encodeToString(this).chunked(PART_CHARS).mapIndexed { i, text -> Part(id, i, text) }

enum class Layer(
    val title: String,
    val unit: String,
    val poor: Float,
    val good: Float,
    val poorWord: String,
    val goodWord: String,
) {
    Signal("Signal", "dBm", -90f, -40f, "Weak", "Strong"),
    Ping("Ping", "ms", 100f, 0f, "Poor", "Good"),
    Loss("Loss", "%", 30f, 0f, "Poor", "Good"),
    Download("Download", "Mbps", 0f, 100f, "Slow", "Fast"),
    Upload("Upload", "Mbps", 0f, 50f, "Slow", "Fast");

    fun read(s: Sample): Float? =
        when (this) {
            Signal -> s.rssi?.toFloat()
            Ping -> s.ping
            Loss -> s.loss
            Download -> s.down
            Upload -> s.up
        }

    // Perceptually ordered blue to yellow, independent of UI theme.
    fun rgb(v: Float) = blend(ramp, (v - poor) / (good - poor))

    // The change between surveys that saturates the scale. Its sign points towards better.
    val fullChange: Float
        get() = FULL_CHANGE * (good - poor)

    // Colour-blind safe: orange-brown is worse, light neutral unchanged, blue better.
    fun changeRgb(delta: Float) = blend(diverging, (delta / fullChange + 1) / 2)

    // Where stripes start is only a display convention. Smaller changes are estimates too.
    fun striped(delta: Float) = delta / fullChange <= -STRIPED_CHANGE

    private fun blend(colors: IntArray, at: Float): Int {
        val t = at.coerceIn(0f, 1f) * 4
        val i = min(3, t.toInt())
        var result = 0
        for (shift in 0..16 step 8) {
            val a = colors[i] shr shift and 255
            val b = colors[i + 1] shr shift and 255
            result = result or ((a + (b - a) * (t - i)).roundToInt() shl shift)
        }
        return result
    }

    companion object {
        private const val FULL_CHANGE = .4f
        const val STRIPED_CHANGE = .1f
        private val ramp = intArrayOf(0x392475, 0x2454ac, 0x11858b, 0x6bbd61, 0xffe252)
        private val diverging = intArrayOf(0x9c4a06, 0xf1a340, 0xf7f7f7, 0x67a9cf, 0x2166ac)
    }
}

// MHz ranges; anything else, including a missing frequency, is an unknown band.
private val bandRanges =
    mapOf(
        "2.4" to IntRange(start = 2400, endInclusive = 2500),
        "5" to IntRange(start = 5150, endInclusive = 5895),
        "6" to IntRange(start = 5925, endInclusive = 7125),
    )

private fun Sample.band() = bandRanges.keys.find { frequency in bandRanges.getValue(it) }

internal fun Sample.bandLabel() = band()?.let { "$it GHz" } ?: "Band unknown"

internal fun Survey.availableBands(): List<String> {
    val present = samples.map { it.band() }.toSet()
    return bandRanges.keys.filter { it in present }.map { "$it GHz" } +
        if (null in present) listOf("Band unknown") else emptyList()
}

internal fun Survey.filteredByBand(band: String?): Survey =
    if (band == null) this else copy(samples = samples.filter { it.bandLabel() == band })

// The one wording for screen and PNG, from the readings that have a value on this layer.
fun bandLabel(layer: Layer, samples: List<Sample>): String? {
    val found = samples.filter { layer.read(it) != null }.map { it.band() }.toSet()
    val known = bandRanges.keys.filter { it in found }
    val bands =
        if (known.size < 2) "${known.firstOrNull()} GHz"
        else "Mixed bands: ${known.dropLast(1).joinToString()} and ${known.last()} GHz"
    return when {
        found.isEmpty() -> null
        known.isEmpty() -> "Band unknown"
        null !in found -> bands
        known.size == 1 -> "$bands and unknown band"
        else -> "$bands, and unknown band"
    }
}

// Reject disjoint bounding boxes before evaluating the original segment-crossing predicate.
// Never extend/merge walls: even a narrow opening changes which samples can contribute.
private class FieldWall(private val wall: Wall) {
    private val left = min(wall.a.x, wall.b.x)
    private val right = max(wall.a.x, wall.b.x)
    private val top = min(wall.a.y, wall.b.y)
    private val bottom = max(wall.a.y, wall.b.y)

    // A crossing segment must reach the wall's box. Use the same squared-distance
    // arithmetic as Field's sample-radius check, including the boundary.
    fun near(p: Pt, radiusSquared: Float): Boolean {
        val dx = max(0f, max(left - p.x, p.x - right))
        val dy = max(0f, max(top - p.y, p.y - bottom))
        return !(dx * dx + dy * dy > radiusSquared)
    }

    fun blocks(p: Pt, q: Pt) =
        !(max(p.x, q.x) < left ||
            min(p.x, q.x) > right ||
            max(p.y, q.y) < top ||
            min(p.y, q.y) > bottom) && wall.blocks(p, q)
}

class Field(layer: Layer, samples: List<Sample>, walls: List<Wall>, val radius: Float) {
    private val blockers = walls.filterNot(Wall::door).map(::FieldWall)
    private val radiusSquared = radius * radius
    private val cells =
        samples.mapNotNull { s -> layer.read(s)?.let { s.p to it } }.groupBy { cell(it.first) }

    private fun cell(p: Pt) = floor(p.x / radius).toInt() to floor(p.y / radius).toInt()

    fun at(p: Pt): Float? {
        val (x, y) = cell(p)
        var weights = 0.0
        var sum = 0.0
        var exact = 0f
        var count = 0
        val nearby = blockers.filter { it.near(p, radiusSquared) }
        for (i in x - 1..x + 1) for (j in y - 1..y + 1) {
            val bucket = cells[i to j] ?: continue
            for ((q, v) in bucket) {
                val d = p - q
                val d2 = d.dot(d)
                if (d2 > radiusSquared) continue
                if (d2 < 1e-8f) {
                    exact += v
                    count++
                    continue
                }
                if (nearby.any { it.blocks(p, q) }) continue
                val weight = 1.0 / d2
                sum += weight * v
                weights += weight
            }
        }
        return when {
            count > 0 -> exact / count
            weights > 0 -> (sum / weights).toFloat()
            else -> null
        }
    }
}
