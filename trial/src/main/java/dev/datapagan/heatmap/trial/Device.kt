package dev.datapagan.heatmap.trial

import android.app.ActivityManager
import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Debug
import android.os.PowerManager
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.concurrent.thread

private const val HALF_SECOND = 500L
private const val MB = 1024
private const val BUFFER = 1 shl 20

private val thermal =
    listOf("none", "light", "moderate", "severe", "critical", "emergency", "shutdown")

internal val PowerManager.heat
    get() = thermal[currentThermalStatus]

/** A value in kB from the system's own record of this process, or null if it is not there. */
private fun status(name: String): Long? = runCatching {
    File("/proc/self/status")
        .useLines { lines -> lines.firstOrNull { it.startsWith("$name:") } }
        ?.filter(Char::isDigit)
        ?.toLong()
}
    .getOrNull()

internal fun ActivityManager.freeMemory(): String {
    val info = ActivityManager.MemoryInfo().also(::getMemoryInfo)
    return "Free memory: ${(info.availMem / MB).mb()} of ${(info.totalMem / MB).mb()}"
}

private fun Long?.mb() = if (this == null) "unknown" else "${this / MB} MB"

/** Memory and heat of one run, read twice a second. */
internal class Meter(private val power: PowerManager) {
    @Volatile private var running = true
    private val startPss = Debug.getPss()
    private val startRss = status("VmRSS")
    private var pss = startPss
    private var rss = startRss
    private var heat = power.currentThermalStatus
    private val sampler = thread {
        while (running) {
            read()
            Thread.sleep(HALF_SECOND)
        }
    }

    private fun read() {
        pss = maxOf(pss, Debug.getPss())
        status("VmRSS")?.let { rss = maxOf(rss ?: 0, it) }
        heat = maxOf(heat, power.currentThermalStatus)
    }

    fun stop(): String {
        running = false
        sampler.join()
        read()
        return "Memory before: PSS ${startPss.mb()}, RSS ${startRss.mb()}\n" +
            "Highest in this run, sampled: PSS ${pss.mb()}, RSS ${rss.mb()}\n" +
            "Highest RSS since the app started: ${status("VmHWM").mb()}\n" +
            "Highest heat level: ${thermal[heat]}"
    }
}

/** Copies at most [limit] bytes, so that a wrong or endless source cannot fill the phone. */
internal fun copyWithSha(
    source: InputStream,
    to: File,
    limit: Long,
    checkpoint: () -> Unit,
): String {
    if (checkNotNull(to.parentFile).usableSpace < 2 * limit) throw IOException("Not enough storage")
    val sha = MessageDigest.getInstance("SHA-256")
    var size = 0L
    to.outputStream().use { output ->
        val buffer = ByteArray(BUFFER)
        generateSequence { source.read(buffer).takeIf { it >= 0 } }
            .forEach { read ->
                checkpoint()
                size += read
                if (read == 0 || size > limit) throw IOException("Broken source or wrong file")
                sha.update(buffer, 0, read)
                output.write(buffer, 0, read)
            }
    }
    return sha.hex()
}

private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }

internal fun File.sha256(): String {
    val sha = MessageDigest.getInstance("SHA-256")
    forEachBlock(BUFFER) { block, size -> sha.update(block, 0, size) }
    return sha.hex()
}

/** The first [count] pictures of the bundled home. */
internal fun AssetManager.scene(count: Int): Scene {
    // Decode to exact colours, whatever the screen density.
    val options = BitmapFactory.Options().apply { inScaled = false }
    val picture = open("pictures.png").use { BitmapFactory.decodeStream(it, null, options) }
    val pixels =
        checkNotNull(picture).run {
            IntArray(width * height).also {
                getPixels(it, 0, width, 0, 0, width, height)
                recycle()
            }
        }
    val channels = listOf(Color::red, Color::green, Color::blue)
    val rgb =
        ByteArray(pixels.size * channels.size) {
            channels[it % channels.size](pixels[it / channels.size]).toByte()
        }
    fun bytes(name: String) = open(name).use { it.readBytes() }
    return Scene(rgb, bytes("cameras.f32"), bytes("reference-depth.f32"), count)
}
