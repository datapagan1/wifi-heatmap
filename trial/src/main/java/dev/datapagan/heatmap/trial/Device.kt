package dev.datapagan.heatmap.trial

import android.content.ContentResolver
import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Debug
import android.os.PowerManager
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.concurrent.thread

private const val HALF_SECOND = 500L
private const val MB = 1024
private const val BUFFER = 1 shl 20

private val thermal =
    listOf("none", "light", "moderate", "severe", "critical", "emergency", "shutdown")

internal val PowerManager.heat
    get() = thermal[currentThermalStatus]

/** Highest memory use and heat level, read twice a second while the network runs. */
internal class Meter(private val power: PowerManager) {
    @Volatile private var running = true
    private var pss = 0L
    private var heat = 0
    private val sampler = thread {
        while (running) {
            read()
            Thread.sleep(HALF_SECOND)
        }
    }

    private fun read() {
        pss = maxOf(pss, Debug.getPss())
        heat = maxOf(heat, power.currentThermalStatus)
    }

    fun stop(): String {
        running = false
        sampler.join()
        read()
        // The highest resident memory of this process, kept by the system.
        val rss = File("/proc/self/status").readLines().first { it.startsWith("VmHWM") }
        val peak = rss.filter(Char::isDigit).toLong() / MB
        return "Highest memory: PSS ${pss / MB} MB, RSS $peak MB\n" +
            "Highest heat level: ${thermal[heat]}"
    }
}

internal fun ContentResolver.copyWithSha(uri: Uri, to: File, checkpoint: () -> Unit): String {
    val sha = MessageDigest.getInstance("SHA-256")
    val source = openInputStream(uri) ?: throw IOException("No access to the file")
    source.use { input ->
        to.outputStream().use { output ->
            val buffer = ByteArray(BUFFER)
            generateSequence { input.read(buffer).takeIf { it >= 0 } }
                .forEach { size ->
                    checkpoint()
                    sha.update(buffer, 0, size)
                    output.write(buffer, 0, size)
                }
        }
    }
    return sha.digest().joinToString("") { "%02x".format(it) }
}

internal fun AssetManager.scene(): Scene {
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
    return Scene(rgb, bytes("cameras.f32"), bytes("reference-depth.f32"))
}
