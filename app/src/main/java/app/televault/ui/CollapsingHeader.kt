package app.televault.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Collapsing screen header (0.5.6): the Cloud options (title, folder
 * chips, Photos/Videos/Files, Upload, Upload folder, New folder) used
 * to sit above the photo grid at full height all the time, so pulling
 * the photos up still left a third of the screen covered by options.
 * Now they live in one card: expanded at the top of the grid exactly
 * as before, and once the grid scrolls past a small threshold the
 * card folds to one slim row (small title + current folder/kind +
 * Upload icon + chevron) so the photos get the space. Tapping the
 * slim card brings the full options back; scrolling back to the very
 * top expands it again on its own.
 *
 * The header is plain layout above the grid — it never consumes
 * scroll deltas (no nested-scroll connection), so grid scrolling,
 * flings and the selection toolbar behave exactly as before; the
 * grid simply gets taller when the card folds.
 */
internal class CollapsingHeaderState {
    /** True once the list has scrolled away from the top. */
    var autoCollapsed by mutableStateOf(false)
        internal set

    /** User tapped the slim card open while scrolled down. */
    var manualExpanded by mutableStateOf(false)
        internal set

    val collapsed: Boolean
        get() = autoCollapsed && !manualExpanded

    /** Slim card tap opens; chevron tap while open folds it back. */
    fun toggle() {
        manualExpanded = collapsed
    }

    /** Back to the plain expanded header (e.g. list became empty). */
    fun reset() {
        autoCollapsed = false
        manualExpanded = false
    }
}

/**
 * Watches a lazy list/grid through [position] =
 * (firstVisibleItemIndex, firstVisibleItemScrollOffset,
 * isScrollInProgress) and folds/unfolds [CollapsingHeaderState].
 *
 * Read through snapshotFlow, not composition: the offset changes on
 * every scroll frame, and reading it while composing would recompose
 * the whole screen per frame. Here state only flips when a threshold
 * is crossed. Hysteresis (fold once the first item has scrolled off
 * or ~160px in, unfold only at the exact
 * top once scrolling has stopped) stops the fold/unfold flicker that
 * a barely-scrollable list would otherwise cause when folding makes
 * the whole list fit and the scroll clamps back to zero mid-gesture.
 */
@Composable
internal fun rememberCollapsingHeaderState(
    position: () -> Triple<Int, Int, Boolean>,
): CollapsingHeaderState {
    // Saveable: returning to the tab with a deep scroll position
    // restores the folded header directly instead of showing it
    // expanded for a frame and folding with a flicker.
    val state = rememberSaveable(
        saver = listSaver(
            save = { listOf(it.autoCollapsed, it.manualExpanded) },
            restore = {
                CollapsingHeaderState().apply {
                    autoCollapsed = it[0]
                    manualExpanded = it[1]
                }
            },
        ),
    ) { CollapsingHeaderState() }
    LaunchedEffect(state) {
        snapshotFlow { position() }.collect { (index, offset, scrolling) ->
            when {
                index > 0 || offset > 160 -> state.autoCollapsed = true
                index == 0 && offset == 0 && !scrolling -> state.reset()
            }
        }
    }
    return state
}

/**
 * The header card itself. Expanded: [title] at full size with
 * [expandedContent] below it. Collapsed: one slim row — small title,
 * [slimSubtitle] summary, [slimActions] icon buttons (e.g. Upload,
 * which keeps working without expanding) and a chevron. Tapping
 * anywhere else on the slim card expands it; when the user opened it
 * by hand while scrolled down, the chevron folds it back.
 */
@Composable
internal fun CollapsingHeaderCard(
    state: CollapsingHeaderState,
    title: String,
    slimSubtitle: String,
    expandLabel: String,
    collapseLabel: String,
    modifier: Modifier = Modifier,
    slimActions: @Composable RowScope.() -> Unit = {},
    expandedContent: @Composable ColumnScope.() -> Unit,
) {
    val collapsed = state.collapsed
    Card(
        modifier = modifier
            .fillMaxWidth()
            .clickable(
                enabled = collapsed,
                onClickLabel = expandLabel,
                onClick = { state.toggle() },
            ),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        title,
                        style = if (collapsed) {
                            MaterialTheme.typography.titleMedium
                        } else {
                            MaterialTheme.typography.headlineMedium
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    AnimatedVisibility(
                        visible = collapsed,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        Text(
                            slimSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (collapsed) {
                    slimActions()
                }
                if (state.autoCollapsed) {
                    // Visual chevron; the whole slim card is the tap
                    // target. When opened by hand while scrolled, the
                    // chevron itself is the fold-back button.
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(
                                MaterialTheme.colorScheme
                                    .surfaceContainerHighest,
                            )
                            .then(
                                if (collapsed) {
                                    Modifier
                                } else {
                                    Modifier
                                        .clickable(
                                            onClickLabel = collapseLabel,
                                            onClick = { state.toggle() },
                                        )
                                        .semantics {
                                            contentDescription = collapseLabel
                                            role = Role.Button
                                        }
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (collapsed) {
                                Icons.Filled.KeyboardArrowDown
                            } else {
                                Icons.Filled.KeyboardArrowUp
                            },
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = !collapsed,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column(
                    modifier = Modifier.padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    expandedContent()
                }
            }
        }
    }
}

/** Round primary icon button for the slim row (e.g. Upload). */
@Composable
internal fun HeaderIconButton(
    label: String,
    icon: ImageVector,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .alpha(if (enabled) 1f else 0.38f)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary)
            // Always clickable so a disabled button still consumes
            // the tap instead of letting it expand the slim card.
            .clickable { if (enabled) onClick() }
            .semantics {
                contentDescription = label
                role = Role.Button
                if (!enabled) disabled()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(20.dp),
        )
    }
}
