package dev.datapagan.heatmap

import java.io.*

// Spreadsheets execute cells starting with these characters as formulas; ' keeps them as text.
private fun text(v: String?): String {
    var s = v.orEmpty()
    if (s.isNotEmpty() && s[0] in "=+-@\t\r") s = "'$s"
    return if (s.any { it in ",\"\r\n" }) "\"${s.replace("\"", "\"\"")}\"" else s
}

fun csv(s: Survey, ids: Boolean, out: Writer) {
    out.appendLine(
        "time_ms,x_m,y_m,height_m,rssi_dbm,frequency_mhz,link_mbps,ping_ms,loss_pct,download_mbps,upload_mbps,automatic" +
            (if (ids) ",bssid,target" else "") +
            ",rssi_unchanged_ms"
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
                ",${it.rssiUnchangedMs?.toString().orEmpty()}"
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

fun ply(s: Survey, geometry: File?, out: Writer) {
    val readings = s.samples.filter { it.rssi != null }
    val count =
        if (geometry == null) readings.size.toLong()
        else {
            require(geometry.isFile && geometry.length() % 12 == 0L)
            geometry.length() / 12
        }
    out.appendLine(
        "ply\nformat ascii 1.0\ncomment meters, z up, manual heights projected onto floor"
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
                out.appendLine("${input.readFloat()} ${input.readFloat()} ${input.readFloat()}")
            }
        }
    } else
        for (r in readings) {
            val rgb = Layer.Signal.rgb(r.rssi!!.toFloat())
            out.appendLine(
                "${r.p.x} ${r.p.y} ${r.height ?: 0f} ${r.rssi} ${rgb shr 16} ${rgb shr 8 and 255} ${rgb and 255}"
            )
        }
}
