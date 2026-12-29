package app.ttriage.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "ttriage_prefs")

/**
 * Persists server credentials and UI preferences.
 *
 * Note: the password is stored in app-private storage (DataStore). This is the same level of
 * protection most RSS clients use; on a non-rooted phone other apps cannot read it.
 */
class PrefsRepository(private val context: Context) {

    private object Keys {
        val BASE_URL = stringPreferencesKey("base_url")
        val USERNAME = stringPreferencesKey("username")
        val PASSWORD = stringPreferencesKey("password")
        val TRUST_SELF_SIGNED = booleanPreferencesKey("trust_self_signed")
        val OPEN_MARKS_READ = booleanPreferencesKey("open_marks_read")
        val SOURCE_KEY = stringPreferencesKey("source_key")
    }

    val prefs: Flow<Prefs> = context.dataStore.data.map { p ->
        Prefs(
            server = ServerSettings(
                baseUrl = p[Keys.BASE_URL] ?: "",
                username = p[Keys.USERNAME] ?: "",
                password = p[Keys.PASSWORD] ?: "",
                trustSelfSigned = p[Keys.TRUST_SELF_SIGNED] ?: false,
            ),
            openAlsoMarksRead = p[Keys.OPEN_MARKS_READ] ?: true,
            sourceKey = p[Keys.SOURCE_KEY] ?: "all",
        )
    }

    suspend fun saveServer(server: ServerSettings) {
        context.dataStore.edit { p ->
            p[Keys.BASE_URL] = TtRssApi.normaliseBaseUrl(server.baseUrl)
            p[Keys.USERNAME] = server.username.trim()
            p[Keys.PASSWORD] = server.password
            p[Keys.TRUST_SELF_SIGNED] = server.trustSelfSigned
        }
    }

    suspend fun setOpenAlsoMarksRead(value: Boolean) {
        context.dataStore.edit { it[Keys.OPEN_MARKS_READ] = value }
    }

    suspend fun setSourceKey(key: String) {
        context.dataStore.edit { it[Keys.SOURCE_KEY] = key }
    }
}
