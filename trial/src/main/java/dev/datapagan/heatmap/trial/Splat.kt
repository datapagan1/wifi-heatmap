package dev.datapagan.heatmap.trial

import android.annotation.SuppressLint
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.system.Os
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/** The one Brush build this app loads. README.md says how it is made. */
internal const val SPLAT_SHA = "460eabef85e14685629e1887a1d48fa7beb207f6006fb836e2740c7fff39ae35"
internal const val SPLAT_FILE = 164_494_456L

/** Brush, in the chosen library. The folder with the data is passed in BRUSH_DIR. */
internal object Splat {
    /** Work of any screen in this process. */
    val working = AtomicBoolean()

    /** Brush sets up the graphics chip once per process, so a process trains once. */
    @Volatile var used = false

    /** 0 if every step ran. Blocks, and only the end of the process stops it. */
    external fun train(steps: Int, maxSplats: Int): Int

    external fun step(): Int

    /** Keeps [source] as [library] only if it is the expected build. */
    fun keep(source: InputStream, temporary: File, library: File): String =
        try {
            if (copyWithSha(source, temporary, SPLAT_FILE) {} != SPLAT_SHA)
                "Not the expected library"
            else {
                // Android loads no library that can still be changed.
                check(temporary.setReadOnly() && temporary.renameTo(library)) {
                    "Could not keep the library"
                }
                "The library is right"
            }
        } finally {
            temporary.delete()
        }

    /** This is code, so it is checked each time before it is loaded. */
    @SuppressLint("UnsafeDynamicallyLoadedCode")
    fun load(library: File, folder: File) {
        check(library.sha256() == SPLAT_SHA) { "The library changed. Choose it again" }
        Os.setenv("BRUSH_DIR", folder.path, true)
        used = true
        System.load(library.path)
    }
}

/** Brush's own score did not describe the saved splat on the S24+. README.md has the numbers. */
internal fun String.withoutTrust() =
    replace(Regex("(?m)^Unseen pictures:.*")) {
        it.value
            .replace("Unseen pictures:", "Score made on this phone, not reliable:")
            .replace(Regex("[-+]?\\b(NaN|inf)\\b"), "invalid")
    }

/** Writes the bundled home as a COLMAP folder: pictures, cameras and start points in metres. */
internal fun AssetManager.writeDataset(folder: File) {
    val images = File(folder, "images").apply { mkdirs() }
    val sparse = File(folder, "sparse/0").apply { mkdirs() }
    checkNotNull(list("sparse")).forEach { name ->
        open("sparse/$name").use { from ->
            File(sparse, name).outputStream().use { from.copyTo(it) }
        }
    }
    val options = BitmapFactory.Options().apply { inScaled = false }
    val all =
        checkNotNull(open("pictures.png").use { BitmapFactory.decodeStream(it, null, options) })
    repeat(all.height / HEIGHT) { i ->
        val one = Bitmap.createBitmap(all, 0, i * HEIGHT, WIDTH, HEIGHT)
        File(images, "%02d.png".format(i + 1)).outputStream().use {
            check(one.compress(Bitmap.CompressFormat.PNG, 0, it))
        }
    }
}
