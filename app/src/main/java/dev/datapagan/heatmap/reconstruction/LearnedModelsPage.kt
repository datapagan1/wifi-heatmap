package dev.datapagan.heatmap.reconstruction

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.datapagan.heatmap.Header
import dev.datapagan.heatmap.PageColumn
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Model files are user imported, private, and not part of recording or floor backups. */
internal fun learnedModelsDirectory(context: Context) =
    File(context.noBackupFilesDir, "learned-depth-models")

internal fun NetworkPart.label() =
    when (this) {
        NetworkPart.SIDEWAYS_FIRST -> "Landscape · first part"
        NetworkPart.SIDEWAYS_SECOND -> "Landscape · second part"
        NetworkPart.UPRIGHT_FIRST -> "Portrait · first part"
        NetworkPart.UPRIGHT_SECOND -> "Portrait · second part"
    }

private suspend fun importChosenModels(
    context: Context,
    folder: File,
    files: List<Uri>,
): String =
    withContext(Dispatchers.IO) {
        var imported = 0
        var rejected = 0
        for (uri in files) {
            ensureActive()
            try {
                val source = checkNotNull(context.contentResolver.openInputStream(uri))
                source.use { importNetwork(it, folder) { ensureActive() } }
                imported++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                rejected++
            }
        }
        "$imported recognized model files · $rejected rejected. Only exact known hashes are accepted."
    }

/** The document picker is deliberately outside an active recording reservation. */
@Suppress("FunctionNaming", "LongMethod")
@Composable
internal fun LearnedModelsPage(back: () -> Unit) {
    val context = LocalContext.current
    val folder = remember(context) { learnedModelsDirectory(context) }
    val supported = remember { learnedDepthSupported() }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var present by remember(folder) { mutableStateOf(importedNetworks(folder)) }
    var worker by remember(folder) { mutableStateOf<Job?>(null) }
    var busy by remember(folder) { mutableStateOf(false) }
    var message by remember(folder) { mutableStateOf("") }
    val picker =
        rememberLauncherForActivityResult(OpenMultipleDocuments()) { files ->
            if (supported && files.isNotEmpty() && !busy) {
                busy = true
                message = "Checking model fingerprints and copying recognized files…"
                worker = scope.launch {
                    try {
                        message = importChosenModels(context, folder, files)
                    } catch (_: CancellationException) {
                        message = "Import cancelled."
                    } catch (_: OutOfMemoryError) {
                        message = "Not enough memory to import the model files."
                    } finally {
                        present = importedNetworks(folder)
                        busy = false
                        worker = null
                    }
                }
            }
        }
    DisposableEffect(lifecycle, folder) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) worker?.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            worker?.cancel()
        }
    }
    val leave: () -> Unit = { if (busy) worker?.cancel() else back() }
    BackHandler(onBack = leave)
    PageColumn {
        Header("Learned depth models", leave)
        Text("Optional, local learned depth experiments. No model is downloaded or run here.")
        if (!supported)
            Text(
                "Learned depth requires a 64-bit ARM phone. " +
                    "Manual and measured depth remain available."
            )
        NetworkPart.entries.forEach { part ->
            Text(part.label() + ": " + if (part in present) "Present" else "Not imported")
        }
        Text(
            "Present files are checked against their exact fingerprints again before a comparison. " +
                "Landscape and portrait pairs are independent."
        )
        FilledTonalButton(
            { picker.launch(arrayOf("*/*")) },
            enabled = supported && !busy,
        ) {
            Text("Import model files")
        }
        Text("Choose the known model files. Their names or extensions do not matter.")
        if (busy) {
            LinearProgressIndicator()
            FilledTonalButton({ worker?.cancel() }) { Text("Cancel import") }
        }
        if (message.isNotEmpty()) Text(message)
    }
}
