package dev.datapagan.heatmap.walk

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Survey
import dev.datapagan.heatmap.Wall
import dev.datapagan.heatmap.evidence.WallCandidate
import dev.datapagan.heatmap.evidence.estimatedWalls
import dev.datapagan.heatmap.evidence.wallCandidates
import dev.datapagan.heatmap.walkDraft
import java.util.Locale

/** All candidates are frozen in the same plan coordinates before showing this dialog. */
internal data class WalkWallChoice(val label: String, val walls: List<Wall>, val sources: String)

internal data class FinishedWalk(
    val survey: Survey,
    val alignment: Registration,
    val ground: Float?,
    val route: List<Pt>,
    val choices: List<WalkWallChoice>,
) {
    fun draft(choice: WalkWallChoice, preservePlan: Boolean) =
        walkDraft(survey, choice.walls, route, preservePlan)

    /** Combined is the recovery estimate, not the chosen plan. The cloud has not been written. */
    fun recoveryDraft() =
        walkDraft(survey.copy(geometry = false), choices.first().walls, route, false)
}

internal fun WallCandidate.choice(label: String, alignment: Registration) =
    WalkWallChoice(
        label,
        walls.map { it.copy(a = alignment.map(it.a), b = alignment.map(it.b)) },
        toString(),
    )

internal fun Walk.finishChoices(
    planes: List<Wall>?,
    alignment: Registration,
): List<WalkWallChoice> {
    val candidates = if (planes != null && !light && depth) wallCandidates(planes) else null
    return if (candidates != null)
        listOf(
            candidates.combined.choice("Combined", alignment),
            candidates.surfaces.choice("Surfaces", alignment),
            candidates.depth.choice("Depth", alignment),
        )
    else
        listOf(
            WalkWallChoice(
                "Estimates",
                estimatedWalls(planes).map {
                    it.copy(a = alignment.map(it.a), b = alignment.map(it.b))
                },
                "",
            )
        )
}

private const val MIN_EXTENT = .1f

internal data class WalkComparisonBounds(val lo: Pt, val hi: Pt) {
    val width
        get() = (hi.x - lo.x).coerceAtLeast(MIN_EXTENT)

    val height
        get() = (hi.y - lo.y).coerceAtLeast(MIN_EXTENT)

    val centre
        get() = (lo + hi) * (1f / 2)

    fun scale(w: Float, h: Float) = minOf(w / width, h / height)
}

/** The union, not the current choice, determines the viewport. */
internal fun comparisonBounds(
    choices: List<WalkWallChoice>,
    route: List<Pt>,
): WalkComparisonBounds? {
    val points = choices.flatMap { choice -> choice.walls.flatMap { listOf(it.a, it.b) } } + route
    if (points.isEmpty()) return null
    return WalkComparisonBounds(
        Pt(points.minOf { it.x }, points.minOf { it.y }),
        Pt(points.maxOf { it.x }, points.maxOf { it.y }),
    )
}

internal enum class ComparisonStatus {
    READY,
    SAVING,
    FAILED,
    RECOVERY_FAILED,
}

@Suppress("FunctionNaming")
@Composable
internal fun WallComparisonDialog(
    choices: List<WalkWallChoice>,
    route: List<Pt>,
    status: ComparisonStatus,
    onSave: (WalkWallChoice) -> Unit,
    onContinue: () -> Unit,
) {
    val saving = status == ComparisonStatus.SAVING
    var selected by remember(choices) { mutableIntStateOf(0) }
    val candidate = choices[selected]
    val bounds = remember(choices, route) { comparisonBounds(choices, route) }
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Compare wall estimates") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Same walk, same scale. None of these walls has been confirmed.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    choices.forEachIndexed { index, choice ->
                        FilterChip(
                            selected = selected == index,
                            enabled = !saving,
                            onClick = { selected = index },
                            label = { Text(choice.label) },
                        )
                    }
                }
                ComparisonNotice(status)
                Text(candidate.sources)
                if (candidate.walls.isEmpty()) Text("No wall estimates in this option.")
                if (bounds != null) {
                    ComparisonDrawing(candidate, route, bounds)
                    Text(
                        String.format(
                            Locale.ROOT,
                            "Shared view extent: %.1f × %.1f m",
                            bounds.width,
                            bounds.height,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text("Dashed lines: wall estimates. Solid line: estimated path. Blank is unknown.")
                Text("You can save the readings even without walls, then edit estimates later.")
                Text("Finishing stops any recording. Continuing starts without recording.")
                if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton({ onSave(candidate) }, enabled = !saving) { Text("Save selected plan") }
        },
        dismissButton = {
            TextButton(onContinue, enabled = !saving) { Text("Continue scanning") }
        },
    )
}

@Suppress("FunctionNaming")
@Composable
private fun ComparisonNotice(status: ComparisonStatus) {
    when (status) {
        ComparisonStatus.FAILED ->
            Text(
                "Could not save walk. Your selection is kept. Check free space and retry.",
                color = MaterialTheme.colorScheme.error,
            )
        ComparisonStatus.RECOVERY_FAILED ->
            Text(
                "Could not checkpoint these estimates. Keep the app open and save or continue.",
                color = MaterialTheme.colorScheme.error,
            )
        else -> Text("If interrupted, recovery offers Combined, not the current choice.")
    }
}

@Suppress("FunctionNaming")
@Composable
private fun ComparisonDrawing(
    candidate: WalkWallChoice,
    route: List<Pt>,
    bounds: WalkComparisonBounds,
) {
    val pathInk = MaterialTheme.colorScheme.onSurface
    val wallInk = MaterialTheme.colorScheme.tertiary
    Canvas(
        Modifier.fillMaxWidth().aspectRatio(1f).padding(12.dp).semantics {
            contentDescription = "Estimated walls and walking path, shared metric scale"
        }
    ) {
        val scale = bounds.scale(size.width, size.height)
        val middle = bounds.centre
        fun point(p: Pt) = center + Offset((p.x - middle.x) * scale, (p.y - middle.y) * scale)
        val dash = PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 4.dp.toPx()))
        for (wall in candidate.walls) drawLine(
            wallInk,
            point(wall.a),
            point(wall.b),
            3.dp.toPx(),
            pathEffect = dash,
        )
        route.zipWithNext { a, b -> drawLine(pathInk, point(a), point(b), 1.5.dp.toPx()) }
        if (route.size == 1) drawCircle(pathInk, 3.dp.toPx(), point(route.single()))
    }
}
