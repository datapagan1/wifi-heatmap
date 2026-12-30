package dev.datapagan.heatmap.plan

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.datapagan.heatmap.Prefs
import dev.datapagan.heatmap.Pt

private const val NUDGE = .05f // metres

/** Size and actions of the selected wall or room, so nothing here needs a drag. */
@Suppress("FunctionNaming")
@Composable
internal fun SelectionPanel(editor: PlanEditor, prefs: Prefs, message: (String) -> Unit) {
    val corners = editor.picked
    if (corners.isEmpty()) return
    var sizing by remember(corners) { mutableStateOf(false) }
    val kind = if (editor.isRoom) "Room" else "Wall"
    Text(
        "$kind selected · ${editor.describe()}",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!editor.isRoom || corners.isRectangle())
            FilledTonalButton({ sizing = true }) { Text("Set size") }
        if (editor.estimated) FilledTonalButton(editor::confirm) { Text("Mark as correct") }
        TextButton(editor::remove) { Text("Delete ${kind.lowercase()}") }
    }
    FlowRow {
        for ((name, way) in
            listOf(
                "Left" to Pt(-1f, 0f),
                "Right" to Pt(1f, 0f),
                "Up" to Pt(0f, -1f),
                "Down" to Pt(0f, 1f),
            )) TextButton(
            { if (!editor.nudge(way * NUDGE)) message("It cannot move that way.") },
            Modifier.semantics {
                contentDescription = "Move ${name.lowercase()} ${prefs.distance(NUDGE)}"
            },
        ) {
            Text(name)
        }
    }
    if (sizing)
        SizeDialog(editor, prefs) { fits ->
            sizing = false
            if (!fits) message("That size does not fit.")
        }
}

@Suppress("FunctionNaming")
@Composable
private fun SizeDialog(editor: PlanEditor, prefs: Prefs, close: (fits: Boolean) -> Unit) {
    val (a, b) = editor.picked
    val room = editor.isRoom
    fun length(p: Pt, q: Pt) = "%.2f".format((q - p).length() * prefs.conversion)
    var first by rememberSaveable { mutableStateOf(length(a, b)) }
    var second by rememberSaveable {
        mutableStateOf(if (room) length(b, editor.picked[2]) else PlanEditor.angle(a, b).toString())
    }
    fun String.number() = replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() }
    val x = first.number()?.takeIf { it > 0 }?.div(prefs.conversion)
    val y = second.number()?.let { if (room) it / prefs.conversion else it }
    AlertDialog(
        onDismissRequest = { close(true) },
        title = { Text(if (room) "Room size" else "Wall size") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val labels =
                    if (room) listOf("First side (${prefs.unit})", "Second side (${prefs.unit})")
                    else listOf("Length (${prefs.unit})", "Angle (degrees)")
                val keys = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                OutlinedTextField(
                    first,
                    { first = it },
                    label = { Text(labels[0]) },
                    keyboardOptions = keys,
                    singleLine = true,
                )
                OutlinedTextField(
                    second,
                    { second = it },
                    label = { Text(labels[1]) },
                    keyboardOptions = keys,
                    singleLine = true,
                )
                if (!room) Text("0 points right, 90 points up.")
            }
        },
        confirmButton = {
            Button(
                { close(editor.resize(x!!, y!!)) },
                enabled = x != null && y != null && (!room || y > 0),
            ) {
                Text("Apply")
            }
        },
        dismissButton = { TextButton({ close(true) }) { Text("Cancel") } },
    )
}
