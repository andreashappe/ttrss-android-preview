package app.ttriage.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ttriage.data.Source

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedPickerSheet(
    current: Source,
    categories: List<Source.Category>,
    feeds: List<Source.Feed>,
    loading: Boolean,
    onSelect: (Source) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        val catNames = categories.associate { it.id to it.name }
        LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 32.dp)) {
            item { SectionHeader("Special") }
            item { SourceRow(Source.All, current, null, onSelect) }
            item { SourceRow(Source.Fresh, current, null, onSelect) }
            item { SourceRow(Source.Starred, current, null, onSelect) }

            if (loading) {
                item {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
            }
            if (categories.isNotEmpty()) {
                item { SectionHeader("Categories") }
                items(categories, key = { "c${it.id}" }) { cat ->
                    SourceRow(cat, current, cat.unread, onSelect)
                }
            }
            if (feeds.isNotEmpty()) {
                item { SectionHeader("Feeds") }
                items(feeds, key = { "f${it.id}" }) { feed ->
                    SourceRow(feed, current, feed.unread, onSelect, subtitle = catNames[feed.categoryId])
                }
            }
            if (!loading && categories.isEmpty() && feeds.isEmpty()) {
                item {
                    Text(
                        "No feeds with unread articles.",
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 6.dp),
    )
}

@Composable
private fun SourceRow(
    source: Source,
    current: Source,
    unread: Int?,
    onSelect: (Source) -> Unit,
    subtitle: String? = null,
) {
    val selected = source.key() == current.key()
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onSelect(source) }
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                source.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            )
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (unread != null && unread > 0) {
            Text(
                unread.toString(),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(end = 12.dp),
            )
        }
        if (selected) {
            Icon(Icons.Filled.Check, contentDescription = "Selected", tint = MaterialTheme.colorScheme.primary)
        } else {
            Box(Modifier.size(24.dp).height(24.dp))
        }
    }
}
