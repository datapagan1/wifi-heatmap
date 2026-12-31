package dev.datapagan.heatmap

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.viewModelScope
import dev.datapagan.heatmap.rendering.png
import java.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Everything one export writes, fixed when the destination is picked. */
internal data class ExportRequest(
    val kind: String,
    val floor: Floor,
    val survey: Survey,
    val bitmap: Bitmap?,
    val layer: Layer,
    val prefs: Prefs,
    val alpha: Float,
    val band: String? = null,
) {
    val label
        get() = if (kind == "Wi-Fi" || kind == "Geometry") "$kind PLY" else kind
}

// Runs in viewModelScope and reports through vm.error, so the outcome outlives the activity.
internal fun Maps.export(uri: Uri, request: ExportRequest) = viewModelScope.launch {
    var outcome = "${request.label} export saved."
    try {
        withContext(Dispatchers.IO) {
            app.contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                with(request) {
                    when (kind) {
                        "PNG" -> png(floor, survey, bitmap, layer, prefs.radius, alpha, out, band)
                        "CSV" -> out.bufferedWriter().use { csv(survey, prefs.identifiers, it) }
                        else ->
                            out.bufferedWriter().use {
                                ply(survey, if (kind == "Geometry") cloud(survey) else null, it)
                            }
                    }
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        outcome = "Could not save the ${request.label} export. The file may be incomplete."
    }
    report(outcome)
}

// Waits for the UI to clear the previous message instead of overwriting it.
internal suspend fun Maps.report(outcome: String) {
    while (!error.compareAndSet(null, outcome)) error.first { it == null }
}

// Some spreadsheets run cells starting with these characters as formulas. A leading ' asks
// them to keep text, but does not guarantee safety in every program.
private fun text(v: String?): String {
    var s = v.orEmpty()
    if (s.isNotEmpty() && s[0] in "=+-@\t\r\n\uFF1D\uFF0B\uFF0D\uFF20") s = "'$s"
    return if (s.any { it in ",\"\r\n" }) "\"${s.replace("\"", "\"\"")}\"" else s
}

fun csv(s: Survey, ids: Boolean, out: Writer) {
    out.appendLine(
        "time_ms,x_m,y_m,height_m,rssi_dbm,frequency_mhz,link_mbps,ping_ms,loss_pct,download_mbps,upload_mbps,automatic" +
            (if (ids) ",bssid,target" else "") +
            ",rssi_unchanged_ms,ap_identity_available,ping_outcome"
    )
    s.samples.forEach {
        val fields =
            listOf(
                it.time,
                it.p.x,
                it.p.y,
                it.height,
                it.rssi,
                it.frequency,
                it.link,
                it.ping,
                it.loss,
                it.down,
                it.up,
                it.automatic,
            )
        out.appendLine(
            fields.joinToString(",") { v -> v?.toString().orEmpty() } +
                (if (ids) ",${text(it.bssid)},${text(it.target)}" else "") +
                ",${it.rssiUnchangedMs?.toString().orEmpty()}" +
                ",${it.apIdentityAvailable?.toString().orEmpty()},${it.pingOutcome?.name.orEmpty()}"
        )
    }
}

data class Point3(val p: Pt, val z: Float)

fun writeCloud(file: File, points: Collection<Point3>) {
    DataOutputStream(file.outputStream().buffered()).use { out ->
        points.forEach {
            out.writeFloat(it.p.x)
            out.writeFloat(it.p.y)
            out.writeFloat(it.z)
        }
    }
}

// Plan y points down. Negating it keeps x, y and z-up right-handed, so viewers do not mirror it.
fun ply(s: Survey, geometry: File?, out: Writer) {
    val readings = s.samples.filter { it.rssi != null }
    val count =
        if (geometry == null) readings.size.toLong()
        else {
            require(geometry.isFile && geometry.length() % 12 == 0L)
            geometry.length() / 12
        }
    out.appendLine(
        "ply\nformat ascii 1.0\ncomment meters, z up, manual heights projected onto floor\n" +
            "comment right-handed, y has the opposite sign to the plan and CSV"
    )
    out.appendLine("element vertex $count\nproperty float x\nproperty float y\nproperty float z")
    if (geometry == null)
        out.appendLine(
            "property int rssi\nproperty uchar red\nproperty uchar green\nproperty uchar blue"
        )
    out.appendLine("end_header")
    if (geometry != null) {
        DataInputStream(geometry.inputStream().buffered()).use { input ->
            repeat(count.toInt()) {
                out.appendLine(
                    "${input.readFloat()} ${0f - input.readFloat()} ${input.readFloat()}"
                )
            }
        }
    } else
        for (r in readings) {
            val rgb = Layer.Signal.rgb(r.rssi!!.toFloat())
            out.appendLine(
                "${r.p.x} ${0f - r.p.y} ${r.height ?: 0f} ${r.rssi} ${rgb shr 16} ${rgb shr 8 and 255} ${rgb and 255}"
            )
        }
}
