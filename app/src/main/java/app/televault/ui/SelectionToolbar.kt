package app.televault.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * One action in a selection toolbar. [label] is always the
 * contentDescription, and is shown as a small caption in the expanded
 * grid, so an icon is never a mystery button.
 */
internal data class SelectionAction(
    val label: String,
    val icon: ImageVector,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * Compact selection panel (0.5.5): long-pressing a photo used to open a
 * card of full-width text buttons covering more than half the screen, so
 * the photos being selected were barely visible. Now selection shows one
 * slim row — "N selected" plus small round icon buttons for the main
 * actions — and the rest live behind the expand chevron as an
 * icon + label grid. Scrolling the list folds the grid back to the slim
 * row ([collapseSignal] = the list's isScrollInProgress), so the panel
 * never keeps eating photo space.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SelectionToolbar(
    title: String,
    primary: List<SelectionAction>,
    more: List<SelectionAction> = emptyList(),
    busy: Boolean = false,
    collapseSignal: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(collapseSignal) {
        if (collapseSignal) expanded = false
    }
    // Nothing left to expand (e.g. the last "more" action went away):
    // fold back instead of showing an empty grid.
    LaunchedEffect(more.isEmpty()) {
        if (more.isEmpty()) expanded = false
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
    ) {
        Column(Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 4.dp),
                )
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                }
                primary.forEach { action ->
                    SelectionIconButton(action)
                }
                if (more.isNotEmpty()) {
                    SelectionIconButton(
                        SelectionAction(
                            label = if (expanded) {
                                "Hide more options"
                            } else {
                                "More options"
                            },
                            icon = if (expanded) {
                                Icons.Filled.KeyboardArrowUp
                            } else {
                                Icons.Filled.KeyboardArrowDown
                            },
                            onClick = { expanded = !expanded },
                        ),
                    )
                }
            }
            AnimatedVisibility(
                visible = expanded && more.isNotEmpty(),
                enter = expandVertically(),
                exit = shrinkVertically(),
            ) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    more.forEach { action ->
                        SelectionGridItem(action)
                    }
                }
            }
        }
    }
}

/** Round 38dp icon button; destructive actions are red-tinted. */
@Composable
private fun SelectionIconButton(action: SelectionAction) {
    val container = if (action.destructive) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val tint = if (action.destructive) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Box(
        modifier = Modifier
            .size(38.dp)
            .alpha(if (action.enabled) 1f else 0.38f)
            .clip(CircleShape)
            .background(container)
            .clickable(enabled = action.enabled, onClick = action.onClick)
            .semantics {
                contentDescription = action.label
                role = Role.Button
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            action.icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** Expanded-grid cell: round icon with a small label under it. */
@Composable
private fun SelectionGridItem(action: SelectionAction) {
    val container = if (action.destructive) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val tint = if (action.destructive) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Column(
        modifier = Modifier
            .width(68.dp)
            .alpha(if (action.enabled) 1f else 0.38f)
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = action.enabled, onClick = action.onClick)
            .semantics {
                contentDescription = action.label
                role = Role.Button
            }
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(container),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                action.icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(21.dp),
            )
        }
        Text(
            action.label,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            color = if (action.destructive) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        )
    }
}

// ---------------------------------------------------------------------
// Icons the bundled material-icons-core set does not carry, drawn as
// simple 24dp vectors so no extra icon dependency (and APK size) is
// needed. Filled shapes match the filled core icons beside them.
// ---------------------------------------------------------------------

private fun filledIcon(name: String, block: PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).path(fill = SolidColor(Color.Black)) { block() }.build()

private fun strokedIcon(name: String, block: PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).path(
        fill = null,
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ) { block() }.build()

internal val DownloadSelectionIcon: ImageVector by lazy {
    filledIcon("Download") {
        moveTo(9f, 3f); lineTo(15f, 3f); lineTo(15f, 9f); lineTo(19f, 9f)
        lineTo(12f, 16f); lineTo(5f, 9f); lineTo(9f, 9f); close()
        moveTo(5f, 18f); lineTo(19f, 18f); lineTo(19f, 20f); lineTo(5f, 20f)
        close()
    }
}

internal val UploadSelectionIcon: ImageVector by lazy {
    filledIcon("Upload") {
        moveTo(9f, 16f); lineTo(15f, 16f); lineTo(15f, 10f); lineTo(19f, 10f)
        lineTo(12f, 3f); lineTo(5f, 10f); lineTo(9f, 10f); close()
        moveTo(5f, 18f); lineTo(19f, 18f); lineTo(19f, 20f); lineTo(5f, 20f)
        close()
    }
}

internal val SelectAllSelectionIcon: ImageVector by lazy {
    filledIcon("SelectAll") {
        listOf(3f to 3f, 13f to 3f, 3f to 13f, 13f to 13f).forEach { (x, y) ->
            moveTo(x, y); lineTo(x + 8f, y); lineTo(x + 8f, y + 8f)
            lineTo(x, y + 8f); close()
        }
    }
}

internal val OpenSelectionIcon: ImageVector by lazy {
    strokedIcon("Open") {
        moveTo(10f, 5f); lineTo(5f, 5f); lineTo(5f, 19f); lineTo(19f, 19f)
        lineTo(19f, 14f)
        moveTo(14f, 5f); lineTo(19f, 5f); lineTo(19f, 10f)
        moveTo(19f, 5f); lineTo(11f, 13f)
    }
}

/** Circle with a down arrow: saved on the phone for offline use. */
internal val OfflineSelectionIcon: ImageVector by lazy {
    strokedIcon("Offline") {
        moveTo(21f, 12f)
        arcTo(9f, 9f, 0f, true, true, 3f, 12f)
        arcTo(9f, 9f, 0f, true, true, 21f, 12f)
        moveTo(12f, 7f); lineTo(12f, 15f)
        moveTo(8.5f, 11.5f); lineTo(12f, 15f); lineTo(15.5f, 11.5f)
    }
}

internal val RestoreSelectionIcon: ImageVector by lazy {
    strokedIcon("Restore") {
        moveTo(12f, 5f)
        arcTo(7f, 7f, 0f, true, true, 5f, 12f)
        moveTo(12f, 2f); lineTo(7f, 6f); lineTo(12f, 10f)
    }
}

internal val CopySelectionIcon: ImageVector by lazy {
    strokedIcon("Copy") {
        moveTo(9f, 9f); lineTo(20f, 9f); lineTo(20f, 20f); lineTo(9f, 20f)
        close()
        moveTo(5f, 15f); lineTo(5f, 4f); lineTo(16f, 4f)
    }
}

internal val CutSelectionIcon: ImageVector by lazy {
    strokedIcon("Cut") {
        moveTo(9f, 7f)
        arcTo(2.5f, 2.5f, 0f, true, true, 4f, 7f)
        arcTo(2.5f, 2.5f, 0f, true, true, 9f, 7f)
        moveTo(9f, 17f)
        arcTo(2.5f, 2.5f, 0f, true, true, 4f, 17f)
        arcTo(2.5f, 2.5f, 0f, true, true, 9f, 17f)
        moveTo(8f, 8.5f); lineTo(20f, 19f)
        moveTo(8f, 15.5f); lineTo(20f, 5f)
    }
}
