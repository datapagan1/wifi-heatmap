package dev.datapagan.heatmap.reconstruction

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Holds more than the app's memory can. Its file has no name from the start, so that Android drops
 * the pictures even if the app is killed.
 */
internal class Spool(folder: File) : Closeable {
    private val file =
        File.createTempFile("learned", null, folder).let { name ->
            RandomAccessFile(name, "rw").also {
                if (!name.delete()) {
                    it.close()
                    error("Could not hide the temporary file")
                }
            }
        }

    fun add(bytes: ByteArray): Long {
        val at = file.length()
        file.seek(at)
        file.write(bytes)
        return at
    }

    fun read(at: Long, size: Int): ByteArray {
        file.seek(at)
        return ByteArray(size).also(file::readFully)
    }

    override fun close() = file.close()
}

/** A list that reads each item when it is asked for and keeps none. */
internal class Lazily<T>(override val size: Int, private val read: (Int) -> T) : AbstractList<T>() {
    override fun get(index: Int) = read(index)
}

/** Writes the [depths] of one group and returns them as a list that reads them back. */
internal fun Spool.depths(depths: List<FloatArray>): List<FloatArray> {
    val size = depths[0].size
    val places = depths.map { depth ->
        val bytes = ByteBuffer.allocate(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        bytes.asFloatBuffer().put(depth)
        add(bytes.array())
    }
    return Lazily(places.size) { i ->
        val bytes = ByteBuffer.wrap(read(places[i], size * Float.SIZE_BYTES))
        FloatArray(size).also { bytes.order(ByteOrder.nativeOrder()).asFloatBuffer().get(it) }
    }
}
