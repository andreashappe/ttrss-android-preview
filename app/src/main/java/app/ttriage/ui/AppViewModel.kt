package app.ttriage.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.ttriage.data.Article
import app.ttriage.data.ArticleChange
import app.ttriage.data.ArticleSync
import app.ttriage.data.dataStore
import app.ttriage.data.Prefs
import app.ttriage.data.PrefsRepository
import app.ttriage.data.ServerSettings
import app.ttriage.data.Source
import app.ttriage.data.TtRssApi
import app.ttriage.data.TtRssException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class Screen { Loading, Settings, Triage, Starred }

data class StarredState(
    val articles: List<Article> = emptyList(),
    val loading: Boolean = false,
    val exhausted: Boolean = false,
    val error: String? = null,
    val removing: Boolean = false,
) {
    fun appendPage(page: List<Article>, limit: Int): StarredState {
        val merged = (articles + page).distinctBy { it.id }
        return copy(
            articles = merged,
            loading = false,
            exhausted = page.size < limit || merged.size == articles.size,
        )
    }
}

/** What a swipe does to an article. */
enum class Decision {
    Star, MarkRead, Open;

    internal fun change(article: Article, undo: Boolean = false) = ArticleChange(
        articleId = article.id,
        unread = undo && article.unread,
        starred = if (this == Star) !undo || article.starred else null,
    )
}

data class UiState(
    val screen: Screen = Screen.Loading,
    val prefs: Prefs = Prefs(),
    val source: Source = Source.All,
    val starred: StarredState = StarredState(),
    /** Unprocessed articles; the first element is the card on top. */
    val queue: List<Article> = emptyList(),
    val loading: Boolean = false,
    val pendingChanges: Int = 0,
    val syncError: String? = null,
    val unsubscribing: Boolean = false,
    /** True once the server has no more matching articles for the current source. */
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
    private var sourcesJob: Job? = null
    private var starredJob: Job? = null
    private var loadJob: Job? = null

    /** Ids already shown for the current source, so paging never shows a card twice. */
    private val seenIds = HashSet<Long>()
    /** Extra offset added to `skip` when the server returned only already-seen items. */
    private var extraSkip = 0

    private class Done(var article: Article, val decision: Decision) {
        val change = decision.change(article)
        var addedStar = decision == Decision.Star && !article.starred
    }
    private val history = ArrayDeque<Done>()
    private lateinit var sync: ArticleSync
    private var countJob: Job? = null
    private var saving: Job? = null
    private val syncRequests = Channel<ArticleSync>(Channel.CONFLATED)

    init {
        viewModelScope.launch {
            for (target in syncRequests) flush(target)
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

    // Serialize local persistence separately so slow requests never delay saving later swipes.
    private fun enqueue(change: ArticleChange) {
        val target = sync
        val previous = saving
        saving = viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    previous?.join()
                    target.enqueue(change)
                    target.scheduleRetry(getApplication())
                }
                syncRequests.trySend(target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (target === sync) {
                    _events.tryEmit(UiEvent.Toast("Couldn’t save change: ${e.message}", isError = true))
                    reload()
                }
            }
        }
    }

    private suspend fun flush(target: ArticleSync): Boolean {
        return try {
            target.flush { token ->
                val latest = history.lastOrNull()
                if (target === sync && _state.value.screen == Screen.Triage && latest?.change?.token == token) {
                    val message = when (latest.decision) {
                        Decision.Star -> if (latest.addedStar) "Starred for later" else "Kept starred"
                        Decision.MarkRead -> "Marked as read"
                        Decision.Open -> "Opened and marked as read"
                    }
                    _events.tryEmit(UiEvent.Toast(message, undoable = true))
                }
            }
            if (target === sync) _state.update { it.copy(syncError = null) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (target === sync) {
                _state.update { it.copy(syncError = e.message ?: "Sync failed") }
            }
            false
        }
    }

    private suspend fun syncBeforeFetch() {
        val target = sync
        saving?.join()
        flush(target)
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
        loadJob?.cancel()
        starredJob?.cancel()
        val client = preAuthed ?: TtRssApi(server)
        api = client
        sync = ArticleSync(getApplication<Application>().dataStore, server, client)
        countJob?.cancel()
        countJob = viewModelScope.launch {
            val target = sync
            if (target.count.first() > 0) target.scheduleRetry(getApplication())
            target.count.collect { count ->
                _state.update { it.copy(pendingChanges = count, syncError = if (count == 0) null else it.syncError) }
            }
        }
        history.clear()
        _state.update {
            it.copy(
                screen = Screen.Triage, starred = StarredState(), queue = emptyList(), exhausted = false, loading = true,
                loadError = null, processedCount = 0, starredCount = 0, canUndo = false,
            )
        }
        refreshSources(thenRestore = restoreSourceKey)
    }

    // ------------------------------------------------------------------ sources

    fun refreshSources(thenRestore: String? = null) {
        val api = api ?: return
        sourcesJob?.cancel()
        sourcesJob = viewModelScope.launch {
            _state.update { it.copy(sourcesLoading = true) }
            try {
                syncBeforeFetch()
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
                if (thenRestore != null) selectSource(resolveSourceKey(thenRestore, emptyList(), emptyList()), persist = false)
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

    fun unsubscribe(article: Article) {
        val api = api ?: return
        val s = _state.value
        if (s.unsubscribing || article.feedId <= 0 || s.queue.firstOrNull() !== article) return
        _state.update { it.copy(unsubscribing = true) }
        // Run after pending decisions. Never automatically retry a destructive operation.
        viewModelScope.launch {
            try {
                saving?.join()
                if (!flush(sync)) throw TtRssException("Sync pending changes first.")
                api.unsubscribeFeed(article.feedId)
                if (api !== this@AppViewModel.api) return@launch
                loadJob?.cancel()
                history.removeAll { it.article.feedId == article.feedId }
                _state.update { state ->
                    state.copy(
                        feeds = state.feeds.filterNot { it.id == article.feedId },
                        queue = state.queue.filterNot { it.feedId == article.feedId },
                        loading = false, canUndo = history.isNotEmpty(),
                    )
                }
                extraSkip = 0
                val source = _state.value.source
                if (source is Source.Feed && source.id == article.feedId) selectSource(Source.All)
                else maybePrefetch()
                refreshSources()
                val name = article.feedTitle.ifBlank { "feed #${article.feedId}" }
                _events.tryEmit(UiEvent.Toast("Unsubscribed from $name"))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _events.tryEmit(UiEvent.Toast("Couldn’t unsubscribe: ${e.message}", isError = true))
            } finally {
                _state.update { it.copy(unsubscribing = false) }
            }
        }
    }

    // Starred has its own pages so visiting it never clears the pile or its undo history.
    fun showStarred() {
        if (api == null || _state.value.unsubscribing || _state.value.starred.removing) return
        starredJob?.cancel()
        _state.update { it.copy(screen = Screen.Starred, starred = StarredState()) }
        loadStarred()
    }

    fun showTriage() {
        if (_state.value.starred.removing) return
        starredJob?.cancel()
        _state.update { it.copy(screen = Screen.Triage, starred = StarredState()) }
    }

    private fun updateStarred(transform: (StarredState) -> StarredState) {
        _state.update { it.copy(starred = transform(it.starred)) }
    }

    fun loadStarred() {
        val client = api ?: return
        val list = _state.value.starred
        if (_state.value.screen != Screen.Starred || list.loading || list.exhausted || list.removing) return
        updateStarred { it.copy(loading = true, error = null) }
        starredJob = viewModelScope.launch {
            try {
                if (list.articles.isEmpty()) syncBeforeFetch()
                val page = client.getHeadlines(Source.Starred, limit = PAGE_SIZE, skip = list.articles.size)
                updateStarred { it.appendPage(page, PAGE_SIZE) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                updateStarred { it.copy(loading = false, error = e.message ?: "Could not load stars") }
            }
        }
    }

    fun removeStar(articleId: Long) {
        val client = api ?: return
        val list = _state.value.starred
        if (list.removing || list.articles.none { it.id == articleId }) return
        // Removing a row shifts the next server offset. Discard any page still in flight.
        starredJob?.cancel()
        updateStarred { it.copy(loading = false, removing = true, error = null) }
        starredJob = viewModelScope.launch {
            try {
                saving?.join()
                if (!flush(sync)) throw TtRssException("Sync pending changes first.")
                client.setStarred(listOf(articleId), false)
                // Undoing a previous swipe must not reintroduce a deliberately removed star.
                val previous = history.lastOrNull { it.article.id == articleId }
                val counted = previous?.addedStar == true
                if (previous != null) {
                    previous.article = previous.article.copy(starred = false)
                    previous.addedStar = false
                }
                _state.update { state ->
                    state.copy(
                        starredCount = if (counted) state.starredCount - 1 else state.starredCount,
                        starred = state.starred.copy(
                            articles = state.starred.articles.filterNot { it.id == articleId },
                            removing = false,
                        ),
                        queue = state.queue.map { if (it.id == articleId) it.copy(starred = false) else it },
                    )
                }
                _events.tryEmit(UiEvent.Toast("Removed from Starred"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                updateStarred { it.copy(removing = false) }
                _events.tryEmit(UiEvent.Toast("Couldn’t remove star: ${e.message}", isError = true))
            }
        }
    }

    // ------------------------------------------------------------------ headlines

    private fun loadMore() {
        val api = api ?: return
        val s = _state.value
        if (s.loading || s.exhausted) return
        loadJob = viewModelScope.launch {
            _state.update { it.copy(loading = true, loadError = null) }
            try {
                // Reload and source changes must see all preceding swipes and undos.
                if (seenIds.isEmpty()) syncBeforeFetch()
                var fresh: List<Article> = emptyList()
                var exhausted = false
                var attempts = 0
                while (fresh.isEmpty() && !exhausted && attempts < 4) {
                    attempts++
                    val skip = _state.value.queue.size + extraSkip
                    val page = api.getHeadlines(s.source, limit = PAGE_SIZE, skip = skip)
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
        if (s.unsubscribing) return false
        val article = s.queue.firstOrNull()?.takeIf { it.id == articleId } ?: return false
        if (api == null) return false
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
                starredCount = it.starredCount + if (done.addedStar) 1 else 0,
                canUndo = true,
            )
        }
        enqueue(done.change)
        val label = when (decision) {
            Decision.Star -> "Saving star…"
            Decision.MarkRead, Decision.Open -> "Marking as read…"
        }
        _events.tryEmit(UiEvent.Toast(label, undoable = true))
        maybePrefetch()
        return true
    }

    fun undo() {
        if (_state.value.unsubscribing) return
        if (api == null) return
        val last = history.removeLastOrNull() ?: return
        seenIds.add(last.article.id) // paging must not hand us this card a second time
        _state.update {
            it.copy(
                queue = listOf(last.article) + it.queue,
                processedCount = (it.processedCount - 1).coerceAtLeast(0),
                starredCount = (it.starredCount - if (last.addedStar) 1 else 0).coerceAtLeast(0),
                canUndo = history.isNotEmpty(),
            )
        }
        enqueue(last.decision.change(last.article, undo = true))
        // Replaces the previous decision's snackbar so its stale "Undo" cannot undo something else.
        _events.tryEmit(UiEvent.Toast("Undone"))
    }

    companion object {
        private const val PAGE_SIZE = 40
        private const val PREFETCH_THRESHOLD = 8
        private const val MAX_UNDO = 50
    }
}
