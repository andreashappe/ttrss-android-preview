package app.ttriage

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ttriage.ui.AppViewModel
import app.ttriage.ui.Screen
import app.ttriage.ui.SettingsScreen
import app.ttriage.ui.StarredScreen
import app.ttriage.ui.TriageScreen
import app.ttriage.ui.TriageTheme
import app.ttriage.ui.UiEvent
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TriageTheme {
                Surface(Modifier.fillMaxSize()) {
                    TriageApp(viewModel)
                }
            }
        }
    }
}

@Composable
fun TriageApp(viewModel: AppViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // One-off events: toasts/snackbars and "open this URL".
    LaunchedEffect(viewModel) {
        var snackbarJob: Job? = null
        viewModel.events.collect { event ->
            when (event) {
                is UiEvent.OpenUrl -> openUrl(context, event.url)
                is UiEvent.Toast -> {
                    // Replace the previous snackbar immediately so quick swipes do not queue up.
                    snackbarJob?.cancel()
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarJob = scope.launch {
                        val result = snackbarHostState.showSnackbar(
                            message = event.message,
                            actionLabel = if (event.undoable) "Undo" else null,
                            withDismissAction = event.isError,
                            duration = if (event.isError) SnackbarDuration.Long else SnackbarDuration.Short,
                        )
                        if (result == SnackbarResult.ActionPerformed && event.undoable) viewModel.undo()
                    }
                }
            }
        }
    }

    when (state.screen) {
        Screen.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        Screen.Settings -> SettingsScreen(
            state = state,
            canCancel = state.prefs.server.isConfigured,
            onSave = viewModel::saveSettings,
            onCancel = viewModel::cancelSettings,
            onOpenAlsoMarksReadChange = viewModel::setOpenAlsoMarksRead,
        )
        Screen.Starred -> StarredScreen(
            state = state.starred,
            snackbarHostState = snackbarHostState,
            onTriage = viewModel::showTriage,
            onRefresh = viewModel::showStarred,
            onLoadMore = viewModel::loadStarred,
            onRemove = viewModel::removeStar,
            onOpen = { openUrl(context, it) },
        )
        Screen.Triage -> TriageScreen(
            state = state,
            snackbarHostState = snackbarHostState,
            onDecision = { article, decision -> viewModel.decide(article.id, decision) },
            onUnsubscribe = viewModel::unsubscribe,
            onStarred = {
                snackbarHostState.currentSnackbarData?.dismiss()
                viewModel.showStarred()
            },
            onUndo = viewModel::undo,
            onSelectSource = viewModel::selectSource,
            onReload = viewModel::reload,
            onOpenSettings = viewModel::openSettings,
        )
    }
}

private fun openUrl(context: android.content.Context, url: String) {
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return
    val viaCustomTab = runCatching {
        CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, uri)
    }.isSuccess
    if (viaCustomTab) return
    val viaIntent = runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess
    if (!viaIntent) Toast.makeText(context, "No browser found to open the link", Toast.LENGTH_SHORT).show()
}
