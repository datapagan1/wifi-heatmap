package dev.datapagan.heatmap.capture

import java.io.File
import java.util.zip.ZipInputStream
import org.junit.rules.TemporaryFolder

internal fun candidateFixture(folder: TemporaryFolder): Pair<File, File> {
    val root = folder.newFolder()
    val resource =
        requireNotNull(
            CandidateManifestTest::class
                .java
                .getResourceAsStream("/reconstruction-candidate-v1.zip")
        )
    ZipInputStream(resource).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            val output = File(root, entry.name)
            require(output.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()))
            output.parentFile?.mkdirs()
            output.outputStream().use { zip.copyTo(it) }
        }
    }
    return File(root, "capture") to File(root, "result")
}
