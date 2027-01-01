package dev.datapagan.heatmap

import android.graphics.BitmapFactory
import dev.datapagan.heatmap.network.withIdentifiers
import dev.datapagan.heatmap.rendering.MAX_PLAN_EDGE
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlin.math.abs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// The format is described in docs/developer/data-model.md.
internal const val LEGACY_BACKUP_VERSION = 1
internal const val PROVENANCE_BACKUP_VERSION = 2
internal const val BACKUP_VERSION = 3
internal const val MANIFEST_ENTRY = "floor.json"
internal const val PLAN_ENTRY = "plan.png"

internal fun geometryEntry(survey: Int) = "geometry-$survey.xyz"

// Limits on decompressed bytes. Backup applies them too, so it never writes what restore rejects.
internal const val MAX_MANIFEST_BYTES = 16 shl 20
internal const val MAX_PLAN_BYTES = 32 shl 20 // an imported plan is at most 2400 x 2400 ARGB
private const val POINT_BYTES = 12 // x, y and z floats
internal const val MAX_GEOMETRY_BYTES = 180_000 * POINT_BYTES // Voxels keeps at most 180000 points
// ponytail: entries are held in memory until all are validated. Stage them in cacheDir if floors
// with more than about twenty full depth scans need backing up.
internal const val MAX_BACKUP_BYTES = 64 shl 20
internal const val MAX_BACKUP_ENTRIES = 256

// Far beyond real floors, but enough to keep drawing and gap finding responsive.
internal const val MAX_WALLS = 2_000
private const val MAX_SAMPLES = 100_000
private const val MAX_SURVEYS = 1_000
private const val MAX_NAME = 500
private const val MIN_SIZE = .001f
private const val MAX_METERS = 100_000f

private val expectedName = Regex("""floor\.json|plan\.png|geometry-\d{1,4}\.xyz""")

@Serializable internal data class Manifest(val version: Int, val floor: Floor)

@Serializable private data class Header(val version: Int)

private val headerJson = Json { ignoreUnknownKeys = true }

/** A reason that can be shown to the person. */
internal open class Rejected(message: String) : Exception(message)

internal fun accept(valid: Boolean, reason: String = "This is not a valid floor backup.") {
    if (!valid) throw Rejected(reason)
}

internal fun limit(name: String) =
    when (name) {
        MANIFEST_ENTRY -> MAX_MANIFEST_BYTES
        PLAN_ENTRY -> MAX_PLAN_BYTES
        else -> MAX_GEOMETRY_BYTES
    }

// Counts the bytes actually produced. Sizes declared in the archive are never trusted.
internal fun InputStream.readAtMost(limit: Int, keep: Boolean): Pair<Int, ByteArray> {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var size = 0
    while (true) {
        val n = read(buffer)
        if (n < 0) return size to out.toByteArray()
        accept(n <= limit - size, "The backup is too large.")
        size += n
        if (keep) out.write(buffer, 0, n)
    }
}

// Entry names are only compared, never used as file paths. Unknown entries are read and dropped.
internal fun readEntries(input: InputStream): Map<String, ByteArray> {
    val entries = mutableMapOf<String, ByteArray>()
    val seen = mutableSetOf<String>()
    var total = 0
    ZipInputStream(input).use { zip ->
        while (true) {
            val name = zip.nextEntry?.name ?: break
            accept(seen.add(name) && seen.size <= MAX_BACKUP_ENTRIES)
            accept(!name.startsWith('/') && '\\' !in name && ".." !in name.split('/'))
            val known = expectedName.matches(name)
            val room = MAX_BACKUP_BYTES - total
            val (size, bytes) =
                zip.readAtMost(if (known) minOf(limit(name), room) else room, keep = known)
            total += size
            if (known) entries[name] = bytes
        }
    }
    return entries
}

internal fun checkFloor(f: Floor) {
    fun size(v: Float) = v in MIN_SIZE..MAX_METERS
    fun near(p: Pt) = abs(p.x) <= MAX_METERS && abs(p.y) <= MAX_METERS // false for NaN
    val large = "The floor is too large."
    accept(f.surveys.isNotEmpty())
    accept(f.surveys.size <= MAX_SURVEYS && f.walls.size <= MAX_WALLS, large)
    accept(f.surveys.sumOf { it.samples.size } <= MAX_SAMPLES, large)
    accept(f.property.length <= MAX_NAME && f.name.length <= MAX_NAME)
    accept(f.reconstructionOrigin?.valid() != false, "Invalid reconstructed floor provenance.")
    accept(size(f.width) && size(f.height) && near(f.origin))
    accept(f.walls.all { near(it.a) && near(it.b) })
    accept(f.surveys.all { s -> s.samples.all { near(it.p) } })
}

private fun checkPlan(png: ByteArray) {
    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(png, 0, png.size, info)
    accept(info.outMimeType == "image/png")
    accept(info.outWidth in 1..MAX_PLAN_EDGE && info.outHeight in 1..MAX_PLAN_EDGE)
    val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
    accept(bitmap != null)
    bitmap?.recycle()
}

private fun checkGeometry(bytes: ByteArray) {
    accept(bytes.isNotEmpty() && bytes.size % POINT_BYTES == 0)
    val floats = java.nio.ByteBuffer.wrap(bytes).asFloatBuffer()
    accept((0 until floats.limit()).all { floats[it].isFinite() })
}

// Everything that must hold before any file or record is written.
internal fun validate(entries: Map<String, ByteArray>): Floor {
    val manifest = entries[MANIFEST_ENTRY]
    accept(manifest != null)
    val text = manifest!!.decodeToString()
    val version = headerJson.decodeFromString<Header>(text).version
    accept(version <= BACKUP_VERSION, "This backup needs a newer version of the app.")
    accept(version in LEGACY_BACKUP_VERSION..BACKUP_VERSION)
    val floor = Json.decodeFromString<Manifest>(text).floor
    accept(version != LEGACY_BACKUP_VERSION || floor.reconstructionOrigin == null)
    accept((version == BACKUP_VERSION) == (floor.reconstructionOrigin?.coordinateFrame != null))
    checkFloor(floor)
    val scans = floor.surveys.indices.filter { floor.surveys[it].geometry }.map(::geometryEntry)
    val plan = listOfNotNull(PLAN_ENTRY.takeIf { floor.image })
    accept(entries.keys == (scans + plan + MANIFEST_ENTRY).toSet())
    entries[PLAN_ENTRY]?.let(::checkPlan)
    scans.forEach { checkGeometry(entries.getValue(it)) }
    // An edited file may still hold private fields. Openings are cut as they are on every load.
    return floor.forBackup().copy(walls = floor.walls.resolveOpenings(MAX_WALLS))
}

// Identifiers and the network name stay on this phone. A survey with readings stays unverified.
internal fun Floor.forBackup() =
    copy(
        walkDraft = null,
        surveys =
            surveys.map { s ->
                s.copy(
                    ssid = null,
                    hasUnverifiedReadings = s.hasUnverifiedReadings || s.samples.isNotEmpty(),
                    samples = s.samples.map { it.withIdentifiers(false) },
                )
            },
    )
