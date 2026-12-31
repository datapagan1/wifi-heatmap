package dev.datapagan.heatmap.backup

import android.net.Uri
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.datapagan.heatmap.Floor
import dev.datapagan.heatmap.Header
import dev.datapagan.heatmap.MIN_PASSPHRASE
import dev.datapagan.heatmap.Maps
import dev.datapagan.heatmap.PageColumn

// Passphrases are held with remember only, never in saved state, so that they are not written to
// disk. Rotation keeps them: the activity handles it itself.

// Keeps a shown or typed passphrase out of screenshots and the recent apps list.
@Suppress("FunctionNaming") // Compose UI entry points use PascalCase.
@Composable
private fun SecureScreen() {
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        window?.addFlags(FLAG_SECURE)
        onDispose { window?.clearFlags(FLAG_SECURE) }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun Tick(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = change),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, null)
        Text(label, Modifier.weight(1f).padding(vertical = 12.dp))
    }
}

// Not OutlinedSecureTextField: it hands the hidden text to screen readers, which this one masks.
@Suppress("FunctionNaming")
@Composable
private fun PassphraseField(
    value: String,
    change: (String) -> Unit,
    label: String,
    show: Boolean,
    error: String? = null,
) {
    OutlinedTextField(
        value,
        change,
        Modifier.fillMaxWidth(),
        label = { Text(label) },
        isError = error != null,
        supportingText = error?.let { { Announced(it) } },
        visualTransformation =
            if (show) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions =
            KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        singleLine = true,
    )
}

@Suppress("FunctionNaming")
@Composable
private fun Announced(text: String) {
    Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Suppress("FunctionNaming")
@Composable
private fun Generated(passphrase: String) {
    Text("Write it down. Capitals, spaces and hyphens do not matter.")
    val groups = passphrase.split('-')
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        groups.forEachIndexed { i, group ->
            // Read out letter by letter, not as a word.
            val spelled = group.toList().joinToString(" ")
            Text(
                group,
                Modifier.semantics {
                    contentDescription = "Group ${i + 1} of ${groups.size}: $spelled"
                },
                style = MaterialTheme.typography.headlineSmall,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun OwnFields(
    typed: String,
    type: (String) -> Unit,
    again: String,
    typeAgain: (String) -> Unit,
) {
    var show by remember { mutableStateOf(false) }
    Text(
        "Use at least $MIN_PASSPHRASE characters. Length alone does not make a passphrase " +
            "strong: avoid names, quotes and common phrases."
    )
    PassphraseField(
        typed,
        type,
        "Passphrase",
        show,
        if (typed.isEmpty()) null else passphraseProblem(typed),
    )
    PassphraseField(
        again,
        typeAgain,
        "Passphrase again",
        show,
        "The passphrases differ".takeIf { again.isNotEmpty() && typed != again },
    )
    Tick("Show passphrase", show) { show = it }
}

@Suppress("FunctionNaming", "LongMethod")
@Composable
internal fun BackupPage(vm: Maps, floor: Floor, done: () -> Unit) {
    SecureScreen()
    val busy by vm.archiving.collectAsStateWithLifecycle()
    var own by remember { mutableStateOf(false) }
    val generated = remember { generatedPassphrase() }
    var typed by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val phrase = if (own) typed else generated
    // Ticked for one passphrase only, so that any change asks again.
    var savedFor by remember { mutableStateOf<String?>(null) }
    val ready = savedFor == phrase && (!own || acceptable(typed, again)) && !busy
    // A location chosen before the screen restarted. It is not secret.
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    var shownBefore by rememberSaveable { mutableStateOf(false) }
    val restarted = remember { shownBefore }
    SideEffect { shownBefore = true }
    // What was confirmed when the picker was opened.
    var confirmed by remember { mutableStateOf<String?>(null) }
    fun save(uri: Uri, passphrase: String) {
        vm.backup(uri, floor, passphrase)
        done()
    }
    val pick =
        rememberLauncherForActivityResult(CreateDocument("application/octet-stream")) { uri ->
            val passphrase = confirmed
            // No passphrase means the screen restarted while the picker was open.
            if (passphrase == null) picked = uri?.toString() else uri?.let { save(it, passphrase) }
        }
    fun leave() {
        picked?.let { vm.abandonBackup(it.toUri()) }
        done()
    }
    BackHandler { leave() }
    PageColumn {
        Header("Back up floor", ::leave)
        if (restarted)
            Announced(
                "The screen restarted and cleared the passphrase. A generated passphrase shown " +
                    "before is no longer used."
            )
        Text(
            "The backup is encrypted with a passphrase. If you lose the passphrase, nobody can " +
                "open the backup, and it cannot be reset."
        )
        Text("Network names, access point IDs, test destinations and settings are left out.")
        // Not Choices: its row scrolls sideways, which cuts a chip off at large text.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!own, { own = false }, { Text("Generated") })
            FilterChip(own, { own = true }, { Text("My own") })
        }
        if (own) OwnFields(typed, { typed = it }, again, { again = it }) else Generated(generated)
        Tick("I have saved this passphrase", savedFor == phrase) {
            savedFor = phrase.takeIf { _ -> it }
        }
        Text("Encrypting can take a few seconds.")
        Button(
            {
                val uri = picked
                if (uri != null) save(uri.toUri(), phrase)
                else {
                    confirmed = phrase
                    pick.launch(backupName())
                }
            },
            Modifier.fillMaxWidth(),
            enabled = ready,
        ) {
            Text(if (picked == null) "Choose location" else "Save backup")
        }
    }
}

@Suppress("FunctionNaming")
@Composable
internal fun UnlockPage(vm: Maps, locked: Locked) {
    SecureScreen()
    val busy by vm.archiving.collectAsStateWithLifecycle()
    var show by remember { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    // A restore that has started cannot be cancelled, so the page stays until it ends.
    fun leave() {
        if (!busy) vm.locked.value = null
    }
    BackHandler { leave() }
    PageColumn {
        Header("Restore backup", ::leave)
        Text("This backup is encrypted. Enter its passphrase.")
        PassphraseField(passphrase, { passphrase = it }, "Passphrase", show)
        Tick("Show passphrase", show) { show = it }
        locked.error?.let {
            Text(
                it,
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
            )
        }
        Text("Opening it can take a few seconds.")
        Button(
            { vm.restore(locked.uri, passphrase) },
            Modifier.fillMaxWidth(),
            enabled = !busy && passphrase.isNotEmpty(),
        ) {
            Text(if (busy) "Working…" else "Restore")
        }
    }
}

@Suppress("FunctionNaming") // Compose UI entry points use PascalCase.
@Composable
internal fun BackupButton(vm: Maps, open: () -> Unit) {
    val busy by vm.archiving.collectAsStateWithLifecycle()
    FilledTonalButton(open, enabled = !busy) {
        Text(if (busy) "Working…" else "Back up floor")
    }
}

@Suppress("FunctionNaming")
@Composable
internal fun RestoreButton(vm: Maps) {
    val busy by vm.archiving.collectAsStateWithLifecycle()
    val pick =
        rememberLauncherForActivityResult(OpenDocument()) { uri ->
            if (uri != null) vm.restore(uri)
        }
    // Providers disagree on the type of a backup file; the contents are checked instead.
    OutlinedButton({ pick.launch(arrayOf("*/*")) }, enabled = !busy) {
        Text(if (busy) "Working…" else "Restore floor from backup")
    }
}
