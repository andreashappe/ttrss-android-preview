package app.ttriage.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Absolute values make retries safe. Null leaves the existing star untouched. */
@Serializable
internal data class ArticleChange(
    val articleId: Long,
    val unread: Boolean,
    val starred: Boolean? = null,
    val token: String = UUID.randomUUID().toString(),
) {
    suspend fun applyTo(api: TtRssApi, onStarSaved: suspend () -> Unit) {
        val ids = listOf(articleId)
        if (starred != null) {
            api.setStarred(ids, starred)
            onStarSaved()
        }
        api.setUnread(ids, unread)
    }
}

internal class ArticleSync(
    private val store: DataStore<Preferences>,
    server: ServerSettings,
    private val api: TtRssApi,
) {
    // Credentials can change without losing work. Never replay another account's article IDs.
    private val key = stringPreferencesKey("pending:" + Json.encodeToString(
        listOf(TtRssApi.normaliseBaseUrl(server.baseUrl), server.username.trim())
    ))
    private fun decode(raw: String?): List<ArticleChange> =
        if (raw == null) emptyList() else Json.decodeFromString(raw)

    private val pending = store.data.map { decode(it[key]) }.distinctUntilChanged()
    val count = pending.map { it.size }.distinctUntilChanged()

    private suspend fun edit(transform: (List<ArticleChange>) -> List<ArticleChange>) {
        store.edit { prefs ->
            val changes = transform(decode(prefs[key]))
            if (changes.isEmpty()) prefs.remove(key) else prefs[key] = Json.encodeToString(changes)
        }
    }

    suspend fun enqueue(change: ArticleChange) {
        edit { it + change }
    }

    fun scheduleRetry(context: Context) {
        // Foreground sync starts immediately. Keep one delayed fallback if the app exits.
        val request = OneTimeWorkRequestBuilder<ArticleSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(20, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(key.name, ExistingWorkPolicy.REPLACE, request)
    }

    /** Serialize foreground and background writes. A failed item must not block other articles. */
    suspend fun flush(onConfirmed: (String) -> Unit = {}) = writer.withLock {
        val blocked = mutableSetOf<Long>()
        var failure: Exception? = null
        for (change in pending.first()) {
            if (change.articleId in blocked) continue
            try {
                change.applyTo(api) {
                    // A later read failure must not replay a successful star on the next attempt.
                    edit { rows -> rows.map { if (it.token == change.token) it.copy(starred = null) else it } }
                }
                edit { rows -> rows.filterNot { it.token == change.token } }
                onConfirmed(change.token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is TtRssException && (e.code == "NETWORK" || e.code == "LOGIN_ERROR" ||
                        e.code?.startsWith("HTTP_") == true)) throw e
                blocked.add(change.articleId)
                failure = e
            }
        }
        failure?.let { throw it }
        Unit
    }

    companion object {
        private val writer = Mutex()
    }
}

class ArticleSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        val server = PrefsRepository(applicationContext).prefs.first().server
        if (server.isConfigured) {
            ArticleSync(applicationContext.dataStore, server, TtRssApi(server)).flush()
        }
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        Result.retry()
    }
}
