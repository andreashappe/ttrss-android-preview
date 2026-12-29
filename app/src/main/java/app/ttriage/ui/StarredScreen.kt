package app.ttriage.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ttriage.data.Article
import java.text.DateFormat
import java.util.Date

@Composable
internal fun ArticleTabs(starred: Boolean, onSwitch: () -> Unit) {
    TabRow(selectedTabIndex = if (starred) 1 else 0) {
        Tab(selected = !starred, onClick = { if (starred) onSwitch() }, text = { Text("Triage") })
        Tab(selected = starred, onClick = { if (!starred) onSwitch() }, text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Star, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Starred")
            }
        })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StarredScreen(
    state: StarredState,
    snackbarHostState: SnackbarHostState,
    onTriage: () -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onRemove: (Long) -> Unit,
    onOpen: (String) -> Unit,
) {
    val listState = rememberLazyListState()
    var selectedId by rememberSaveable { mutableStateOf<Long?>(null) }
    val article = state.articles.firstOrNull { it.id == selectedId }
    var confirm by rememberSaveable(selectedId) { mutableStateOf(false) }
    LaunchedEffect(article?.id) {
        if (article == null) selectedId = null
    }
    BackHandler {
        if (article != null) selectedId = null else onTriage()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(if (article == null) "Starred articles" else "Starred") },
                navigationIcon = {
                    if (article != null) {
                        IconButton(onClick = { selectedId = null }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to Starred")
                        }
                    }
                },
                actions = {
                    if (article == null) {
                        IconButton(onClick = onRefresh, enabled = !state.loading && !state.removing) {
                            Icon(Icons.Filled.Refresh, "Reload starred articles")
                        }
                    } else {
                        TextButton(onClick = { confirm = true }, enabled = !state.removing) {
                            Icon(Icons.Outlined.Delete, null)
                            Spacer(Modifier.width(4.dp))
                            Text(if (state.removing) "Removing…" else "Remove")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (article != null) {
                ArticleReader(article, onOpen)
            } else {
                Box(Modifier.padding(horizontal = 16.dp)) {
                    ArticleTabs(starred = true, onSwitch = onTriage)
                }
                LazyColumn(Modifier.fillMaxSize(), state = listState) {
                    items(state.articles, key = { it.id }) { row ->
                        Column(
                            Modifier.fillMaxWidth().clickable { selectedId = row.id }.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Byline(row)
                            Text(row.title, style = MaterialTheme.typography.titleMedium)
                            if (row.excerpt.isNotBlank()) {
                                Text(row.excerpt, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    }
                    item {
                        Column(Modifier.fillMaxWidth().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            when {
                                state.error != null -> {
                                    Text(state.error)
                                    TextButton(onClick = onLoadMore) { Text("Retry") }
                                }
                                state.loading || state.removing -> CircularProgressIndicator()
                                !state.exhausted -> LaunchedEffect(state.articles.size) { onLoadMore() }
                                state.articles.isEmpty() -> {
                                    Text("No starred articles", style = MaterialTheme.typography.titleMedium)
                                    Text("Swipe right in Triage to save an article here.")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirm && article != null) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Remove from Starred?") },
            text = { Text("This removes the star from “${article.title}” in tt-rss on all devices. The article and its read status are preserved.") },
            confirmButton = {
                TextButton(onClick = { confirm = false; onRemove(article.id) }) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ArticleReader(article: Article, onOpen: (String) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Byline(article)
        Text(article.title, style = MaterialTheme.typography.headlineSmall)
        if (article.link.isNotBlank()) {
            OutlinedButton(onClick = { onOpen(article.link) }) { Text("Open original article") }
        }
        Text(article.content.ifBlank { article.excerpt }.ifBlank { "No article text in this feed." },
            style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun Byline(article: Article) {
    val text = remember(article) {
        val date = if (article.publishedEpochSeconds > 0) {
            DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(article.publishedEpochSeconds * 1000))
        } else ""
        listOf(article.feedTitle, article.author, date).filter { it.isNotBlank() }.joinToString(" · ")
    }
    if (text.isNotEmpty()) {
        Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    }
}
