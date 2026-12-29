package app.ttriage.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ttriage.data.Article
import app.ttriage.data.Source

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TriageScreen(
    state: UiState,
    snackbarHostState: SnackbarHostState,
    onDecision: (Article, Decision) -> Boolean,
    onUnsubscribe: (Article) -> Unit,
    onUndo: () -> Unit,
    onSelectSource: (Source) -> Unit,
    onReload: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    var pickerOpen by remember { mutableStateOf(false) }
    val controller = remember { SwipeController() }

    val current = state.queue.firstOrNull()
    var confirm by remember(current) { mutableStateOf(false) }
    if (confirm && current != null) {
        val feed = current.feedTitle.ifBlank { "feed #${current.feedId}" }
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Unsubscribe from this feed?") },
            text = { Text("You’ll stop receiving articles from “$feed” in tt-rss on all devices. This can’t be undone here.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    onUnsubscribe(current)
                }) { Text("Unsubscribe", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
    if (state.unsubscribing) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Unsubscribing…") },
            text = { CircularProgressIndicator() },
            confirmButton = {},
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    TextButton(onClick = { pickerOpen = true }) {
                        Text(
                            state.source.title,
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(Icons.Filled.ArrowDropDown, contentDescription = "Choose feed")
                    }
                },
                actions = {
                    IconButton(onClick = onUndo, enabled = state.canUndo) {
                        Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo")
                    }
                    IconButton(onClick = onReload) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Reload")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { StatusLine(state) }
                if (current != null && current.feedId > 0) {
                    TextButton(onClick = { confirm = true }) { Text("Unsubscribe") }
                }
            }
            if (state.pendingChanges > 0) {
                val error = state.syncError
                Text(
                    text = if (error == null) "Syncing ${state.pendingChanges}…"
                        else "${state.pendingChanges} pending · Retrying automatically · $error",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (error == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(8.dp))

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    state.queue.isNotEmpty() -> SwipeCardStack(
                        articles = state.queue,
                        controller = controller,
                        openRemovesCard = state.prefs.openAlsoMarksRead,
                        onDecision = onDecision,
                        modifier = Modifier.fillMaxSize().padding(bottom = 8.dp),
                    )
                    state.loading || state.sourcesLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                    else -> EmptyPile(state, onReload, onOpenPicker = { pickerOpen = true })
                }
            }

            // The snackbar lives between the pile and the buttons so it never covers them; the slot has a
            // fixed height so the pile does not jump when a snackbar appears.
            Box(Modifier.fillMaxWidth().height(72.dp), contentAlignment = Alignment.BottomCenter) {
                SnackbarHost(snackbarHostState)
            }

            ActionRow(
                enabled = current != null,
                reviewing = state.source == Source.Starred,
                onRead = { controller.request(Decision.MarkRead) },
                onOpen = { controller.request(Decision.Open) },
                onStar = { controller.request(Decision.Star) },
            )
            Spacer(Modifier.height(12.dp))
        }
    }

    if (pickerOpen) {
        FeedPickerSheet(
            current = state.source,
            categories = state.categories,
            feeds = state.feeds,
            loading = state.sourcesLoading,
            onSelect = { pickerOpen = false; onSelectSource(it) },
            onDismiss = { pickerOpen = false },
        )
    }
}

@Composable
private fun StatusLine(state: UiState) {
    val remaining = state.queue.size
    val text = buildString {
        if ((state.loading || state.sourcesLoading) && remaining == 0) append("Loading…")
        else {
            append(remaining)
            append(if (state.exhausted) " left" else "+ left")
        }
        if (state.processedCount > 0) {
            append("  ·  ")
            append(state.processedCount)
            append(if (state.source == Source.Starred) " reviewed" else " triaged")
            if (state.starredCount > 0) {
                append(", ")
                append(state.starredCount)
                append(" starred")
            }
        }
    }
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth(),
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun EmptyPile(state: UiState, onReload: () -> Unit, onOpenPicker: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val failed = state.loadError != null && !state.exhausted
        Text(
            when {
                failed -> "Couldn't load articles"
                state.pendingChanges > 0 -> "Changes pending"
                state.processedCount > 0 -> "All caught up!"
                else -> "Nothing to triage"
            },
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            when {
                failed -> state.loadError.orEmpty()
                state.processedCount > 0 ->
                    "You went through ${state.processedCount} article${if (state.processedCount == 1) "" else "s"} in “${state.source.title}”."
                state.source == Source.Starred -> "There are no starred articles."
                else -> "There are no unread articles in “${state.source.title}”."
            },
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = onOpenPicker) { Text("Choose another feed") }
            Button(onClick = onReload) { Text("Reload") }
        }
    }
}

@Composable
private fun ActionRow(
    enabled: Boolean,
    reviewing: Boolean,
    onRead: () -> Unit,
    onOpen: () -> Unit,
    onStar: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ActionButton(
            label = "Read",
            onClick = onRead,
            enabled = enabled,
            tint = TriageColors.Read,
        ) { Icon(Icons.Outlined.CheckCircle, contentDescription = "Mark as read", modifier = Modifier.size(28.dp)) }
        ActionButton(
            label = "Open",
            onClick = onOpen,
            enabled = enabled,
            tint = TriageColors.Open,
            small = true,
        ) { Icon(Icons.Outlined.OpenInNew, contentDescription = "Open in browser", modifier = Modifier.size(22.dp)) }
        ActionButton(
            label = if (reviewing) "Keep" else "Star",
            onClick = onStar,
            enabled = enabled,
            tint = TriageColors.Star,
        ) { Icon(Icons.Filled.Star, contentDescription = if (reviewing) "Keep starred" else "Star for later", modifier = Modifier.size(28.dp)) }
    }
}

@Composable
private fun ActionButton(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean,
    tint: Color,
    small: Boolean = false,
    icon: @Composable () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (small) {
            FilledTonalIconButton(
                onClick = onClick,
                enabled = enabled,
                modifier = Modifier.size(52.dp),
                colors = IconButtonDefaults.filledTonalIconButtonColors(contentColor = tint),
                content = icon,
            )
        } else {
            FilledIconButton(
                onClick = onClick,
                enabled = enabled,
                modifier = Modifier.size(64.dp),
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = tint.copy(alpha = 0.18f),
                    contentColor = tint,
                ),
                content = icon,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
