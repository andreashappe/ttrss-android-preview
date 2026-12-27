package app.ttriage.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.ttriage.data.Article
import app.ttriage.data.Prefs
import app.ttriage.data.PrefsRepository
import app.ttriage.data.ServerSettings
import app.ttriage.data.Source
import app.ttriage.data.TtRssApi
import app.ttriage.data.TtRssException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class Screen { Loading, Settings, Triage }

/** What a swipe does to an article. */
enum class Decision { Star, MarkRead, Open }

data class UiState(
    val screen: Screen = Screen.Loading,
    val prefs: Prefs = Prefs(),
    val source: Source = Source.All,
    /** Unprocessed articles; the first element is the card on top. */
    val queue: List<Article> = emptyList(),
    val loading: Boolean = false,
    /** True once the server has no more unread articles for the current source. */
    val exhausted: Boolean = false,
    /** Set when the last headline fetch failed (shown instead of "all caught up"). */
    val loadError: String? = null,
    val categories: List<Source.Category> = emptyList(),
    val feeds: List<Source.Feed> = emptyList(),
    val sourcesLoading: Boolean = false,
    val processedCount: Int = 0,
    val starredCount: Int = 0,
    val canUndo: Boolean = false,
    /** Non-null while the settings screen is checking credentials. */
    val settingsBusy: Boolean = false,
    val settingsError: String? = null,
)

sealed class UiEvent {
    data class Toast(val message: String, val undoable: Boolean = false, val isError: Boolean = false) : UiEvent()
    data class OpenUrl(val url: String) : UiEvent()
}

class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val prefsRepo = PrefsRepository(app)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    private var api: TtRssApi? = null
    private var loadJob: Job? = null

    /** Ids already shown for the current source, so paging never shows a card twice. */
    private val seenIds = HashSet<Long>()
    /** Extra offset added to `skip` when the server returned only already-seen items. */
    private var extraSkip = 0

    private data class Done(val article: Article, val decision: Decision)
    private val history = ArrayDeque<Done>()

    /** A server write belonging to one decision; on final failure the article is put back on the pile. */
    private class ServerOp(val done: Done?, val run: suspend () -> Unit)

    /** Server writes are serialised through this channel so they happen in swipe order. */
    private val serverOps = Channel<ServerOp>(Channel.UNLIMITED)

    init {
        viewModelScope.launch {
            for (op in serverOps) runWithRetry(op)
        }
        viewModelScope.launch {
            val prefs = try { prefsRepo.prefs.first() } catch (e: Exception) {
                if (e is CancellationException) throw e
                Prefs()
            }
            _state.update { it.copy(prefs = prefs) }
            if (prefs.server.isConfigured) {
                connect(prefs.server, restoreSourceKey = prefs.sourceKey)
            } else {
                _state.update { it.copy(screen = Screen.Settings) }
            }
        }
        viewModelScope.launch {
            prefsRepo.prefs.collect { p -> _state.update { it.copy(prefs = p) } }
        }
    }

    /**
     * Runs a server write, retrying transient failures (network, HTTP 5xx) with backoff.
     * If it still fails, the decision is rolled back locally so the article is not lost.
     */
    private suspend fun runWithRetry(op: ServerOp) {
        var attempt = 0
        while (true) {
            try {
                op.run()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val transient = e is TtRssException &&
                    (e.code == "NETWORK" || e.code?.startsWith("HTTP_5") == true)
                attempt++
                if (transient && attempt < RETRY_DELAYS_MS.size + 1) {
                    delay(RETRY_DELAYS_MS[attempt - 1])
                    continue
                }
                val done = op.done
                if (done != null) putBack(done)
                val what = if (done != null) " — card put back on the pile" else ""
                _events.tryEmit(UiEvent.Toast((e.message ?: "Server error") + what, isError = true))
                return
            }
        }
    }

    /** Reverts a decision locally after its server write failed for good. */
    private fun putBack(done: Done) {
        history.remove(done)
        _state.update {
            val alreadyThere = it.queue.any { a -> a.id == done.article.id }
            it.copy(
                queue = if (alreadyThere) it.queue else listOf(done.article) + it.queue,
                processedCount = (it.processedCount - 1).coerceAtLeast(0),
                starredCount = (it.starredCount - if (done.decision == Decision.Star) 1 else 0).coerceAtLeast(0),
                canUndo = history.isNotEmpty(),
            )
        }
    }

    // ------------------------------------------------------------------ settings

    fun openSettings() = _state.update { it.copy(screen = Screen.Settings, settingsError = null) }

    fun cancelSettings() {
        if (api != null) _state.update { it.copy(screen = Screen.Triage, settingsError = null) }
    }

    fun setOpenAlsoMarksRead(value: Boolean) {
        viewModelScope.launch { prefsRepo.setOpenAlsoMarksRead(value) }
    }

    /** Verifies the credentials against the server, then saves them and starts triage. */
    fun saveSettings(server: ServerSettings) {
        if (server.baseUrl.isBlank() || server.username.isBlank()) {
            _state.update { it.copy(settingsError = "Server URL and username are required.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(settingsBusy = true, settingsError = null) }
            val candidate = TtRssApi(server)
            try {
                candidate.login()
            } catch (e: TtRssException) {
                _state.update { it.copy(settingsBusy = false, settingsError = e.message) }
                return@launch
            } catch (e: Exception) {
                _state.update { it.copy(settingsBusy = false, settingsError = e.message ?: "Unknown error") }
                return@launch
            }
            prefsRepo.saveServer(server)
            _state.update { it.copy(settingsBusy = false) }
            connect(server, restoreSourceKey = _state.value.prefs.sourceKey, preAuthed = candidate)
        }
    }

    private fun connect(server: ServerSettings, restoreSourceKey: String, preAuthed: TtRssApi? = null) {
        api = preAuthed ?: TtRssApi(server)
        history.clear()
        _state.update {
            it.copy(
                screen = Screen.Triage, queue = emptyList(), exhausted = false, loading = true,
                loadError = null, processedCount = 0, starredCount = 0, canUndo = false,
            )
        }
        refreshSources(thenRestore = restoreSourceKey)
    }

    // ------------------------------------------------------------------ sources

    fun refreshSources(thenRestore: String? = null) {
        val api = api ?: return
        viewModelScope.launch {
            _state.update { it.copy(sourcesLoading = true) }
            try {
                val cats = api.getCategories(unreadOnly = true)
                val feeds = api.getFeeds(unreadOnly = true)
                _state.update { it.copy(categories = cats, feeds = feeds, sourcesLoading = false) }
                if (thenRestore != null) {
                    val restored = resolveSourceKey(thenRestore, cats, feeds)
                    selectSource(restored, persist = false)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update { it.copy(sourcesLoading = false) }
                _events.tryEmit(UiEvent.Toast(e.message ?: "Could not load feeds", isError = true))
                if (thenRestore != null) selectSource(Source.All, persist = false)
            }
        }
    }

    private fun resolveSourceKey(key: String, cats: List<Source.Category>, feeds: List<Source.Feed>): Source {
        return when {
            key == "fresh" -> Source.Fresh
            key.startsWith("cat:") -> cats.firstOrNull { it.id == key.removePrefix("cat:").toLongOrNull() } ?: Source.All
            key.startsWith("feed:") -> feeds.firstOrNull { it.id == key.removePrefix("feed:").toLongOrNull() } ?: Source.All
            else -> Source.All
        }
    }

    /**
     * Switches the pile to [source]. Resets paging, undo history and counters.
     * @param persist false when restoring the remembered choice at startup, so a temporary failure
     *        (offline, feed currently has no unread items) does not overwrite the user's choice.
     */
    fun selectSource(source: Source, persist: Boolean = true) {
        loadJob?.cancel()
        seenIds.clear()
        extraSkip = 0
        history.clear()
        _state.update {
            it.copy(
                source = source, queue = emptyList(), exhausted = false, loading = false, loadError = null,
                processedCount = 0, starredCount = 0, canUndo = false,
            )
        }
        if (persist) viewModelScope.launch { prefsRepo.setSourceKey(source.key()) }
        loadMore()
    }

    /** Re-fetches the current source from scratch (pull-to-refresh / "Reload"). */
    fun reload() {
        selectSource(_state.value.source)
        refreshSources()
    }

    // ------------------------------------------------------------------ headlines

    private fun loadMore() {
        val api = api ?: return
        val s = _state.value
        if (s.loading || s.exhausted) return
        loadJob = viewModelScope.launch {
            _state.update { it.copy(loading = true, loadError = null) }
            try {
                var fresh: List<Article> = emptyList()
                var exhausted = false
                var attempts = 0
                while (fresh.isEmpty() && !exhausted && attempts < 4) {
                    attempts++
                    val skip = _state.value.queue.size + extraSkip
                    val page = api.getUnreadHeadlines(_state.value.source, limit = PAGE_SIZE, skip = skip)
                    fresh = page.filter { seenIds.add(it.id) }
                    if (fresh.isNotEmpty()) extraSkip = 0
                    if (page.size < PAGE_SIZE) exhausted = true
                    else if (fresh.isEmpty()) extraSkip += page.size
                }
                _state.update { it.copy(queue = it.queue + fresh, exhausted = exhausted, loading = false) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val msg = e.message ?: "Could not load articles"
                _state.update { it.copy(loading = false, loadError = msg) }
                _events.tryEmit(UiEvent.Toast(msg, isError = true))
            }
        }
    }

    private fun maybePrefetch() {
        val s = _state.value
        if (s.queue.size <= PREFETCH_THRESHOLD && !s.loading && !s.exhausted) loadMore()
    }

    // ------------------------------------------------------------------ decisions

    /**
     * Applies [decision] to the top card, which must be the article with [articleId]
     * (guards against the pile having changed while the swipe animation was running).
     * @return true if the card was removed from the pile, false if it stays (e.g. swipe-up with
     *         "also mark read" disabled, or the card is no longer on top).
     */
    fun decide(articleId: Long, decision: Decision): Boolean {
        val s = _state.value
        val article = s.queue.firstOrNull()?.takeIf { it.id == articleId } ?: return false
        val api = api ?: return false
        val marksRead = decision != Decision.Open || s.prefs.openAlsoMarksRead

        if (decision == Decision.Open) {
            if (article.link.isNotBlank()) _events.tryEmit(UiEvent.OpenUrl(article.link))
            else _events.tryEmit(UiEvent.Toast("This article has no link", isError = true))
            if (!marksRead) return false // card stays on the pile
        }

        val done = Done(article, decision)
        history.addLast(done)
        while (history.size > MAX_UNDO) history.removeFirst()
        _state.update {
            it.copy(
                queue = it.queue.drop(1),
                processedCount = it.processedCount + 1,
                starredCount = it.starredCount + if (decision == Decision.Star) 1 else 0,
                canUndo = true,
            )
        }
        serverOps.trySend(ServerOp(done) {
            when (decision) {
                Decision.Star -> {
                    api.setStarred(listOf(article.id), true)
                    api.setUnread(listOf(article.id), false)
                }
                Decision.MarkRead, Decision.Open -> api.setUnread(listOf(article.id), false)
            }
        })
        val label = when (decision) {
            Decision.Star -> "Starred for later"
            Decision.MarkRead -> "Marked as read"
            Decision.Open -> "Opened and marked as read"
        }
        _events.tryEmit(UiEvent.Toast(label, undoable = true))
        maybePrefetch()
        return true
    }

    fun undo() {
        val api = api ?: return
        val last = history.removeLastOrNull() ?: return
        seenIds.add(last.article.id) // paging must not hand us this card a second time
        _state.update {
            it.copy(
                queue = listOf(last.article) + it.queue,
                processedCount = (it.processedCount - 1).coerceAtLeast(0),
                starredCount = (it.starredCount - if (last.decision == Decision.Star) 1 else 0).coerceAtLeast(0),
                canUndo = history.isNotEmpty(),
            )
        }
        serverOps.trySend(ServerOp(null) {
            if (last.decision == Decision.Star) api.setStarred(listOf(last.article.id), false)
            api.setUnread(listOf(last.article.id), true)
        })
        // Replaces the previous decision's snackbar so its stale "Undo" cannot undo something else.
        _events.tryEmit(UiEvent.Toast("Undone"))
    }

    companion object {
        private const val PAGE_SIZE = 40
        private const val PREFETCH_THRESHOLD = 8
        private const val MAX_UNDO = 50
        private val RETRY_DELAYS_MS = longArrayOf(1_000, 3_000, 9_000)
    }
}
