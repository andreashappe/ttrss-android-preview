package app.ttriage.data

import app.ttriage.util.Html
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Minimal client for the Tiny Tiny RSS JSON API (`/api/`).
 *
 * All requests are POSTs with a JSON body containing an `op` and, after login, the `sid`.
 * Responses look like `{"seq":0,"status":0,"content":...}`; `status != 0` means an error
 * whose code is in `content.error` (e.g. `NOT_LOGGED_IN`, `LOGIN_ERROR`, `API_DISABLED`).
 *
 * The client logs in lazily and transparently re-authenticates once when the session expired.
 */
class TtRssApi(private val settings: ServerSettings) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val http: OkHttpClient = buildHttpClient(settings.trustSelfSigned)
    private val apiUrl: String = normaliseBaseUrl(settings.baseUrl) + "api/"

    private val sessionMutex = Mutex()
    @Volatile private var sessionId: String? = null

    // ---------------------------------------------------------------- public API

    /** Logs in explicitly and returns the server API level. Throws on failure. */
    suspend fun login(): Int = withContext(Dispatchers.IO) {
        val content = rawCall(
            buildJsonObject {
                put("op", "login")
                put("user", settings.username)
                put("password", settings.password)
            }
        ).jsonObject
        sessionId = content["session_id"]?.jsonPrimitive?.contentOrNull
            ?: throw TtRssException("Login response did not contain a session id")
        content["api_level"]?.jsonPrimitive?.longOrNull?.toInt() ?: 0
    }

    suspend fun getCategories(unreadOnly: Boolean = true): List<Source.Category> = authed { sid ->
        val arr = rawCall(
            buildJsonObject {
                put("op", "getCategories")
                put("sid", sid)
                put("unread_only", unreadOnly)
                put("enable_nested", false)
                put("include_empty", false)
            }
        ).asArray()
        arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.long("id") ?: return@mapNotNull null
            // Negative ids are tt-rss' special pseudo-categories (Special, Labels); skip them.
            if (id < 0) return@mapNotNull null
            Source.Category(id, o.string("title") ?: "Category $id", o.long("unread")?.toInt() ?: 0)
        }.sortedBy { it.name.lowercase() }
    }

    suspend fun getFeeds(unreadOnly: Boolean = true): List<Source.Feed> = authed { sid ->
        val arr = rawCall(
            buildJsonObject {
                put("op", "getFeeds")
                put("sid", sid)
                put("cat_id", -3) // all feeds, excluding virtual feeds
                put("unread_only", unreadOnly)
                put("include_nested", true)
            }
        ).asArray()
        arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.long("id") ?: return@mapNotNull null
            if (id < 0) return@mapNotNull null
            Source.Feed(
                id = id,
                name = o.string("title") ?: "Feed $id",
                categoryId = o.long("cat_id") ?: 0L,
                unread = o.long("unread")?.toInt() ?: 0,
            )
        }.sortedBy { it.name.lowercase() }
    }

    /**
     * Fetches headlines for [source], newest first.
     * @param skip number of matching headlines to skip for paging.
     */
    suspend fun getHeadlines(source: Source, limit: Int = 50, skip: Int = 0): List<Article> =
        authed { sid ->
            val arr = rawCall(
                buildJsonObject {
                    put("op", "getHeadlines")
                    put("sid", sid)
                    put("feed_id", source.feedId)
                    put("is_cat", source.isCat)
                    put("limit", limit.coerceIn(1, 200))
                    put("skip", skip)
                    put("view_mode", if (source == Source.Starred) "all_articles" else "unread")
                    put("order_by", "feed_dates")
                    put("show_excerpt", true)
                    put("excerpt_length", 400)
                    put("show_content", true)
                    put("include_attachments", false)
                    put("include_nested", true)
                }
            ).asArray()
            arr.mapNotNull { el -> (el as? JsonObject)?.let(::parseArticle) }
        }

    suspend fun unsubscribeFeed(feedId: Long) {
        require(feedId > 0)
        authed { sid ->
            val result = rawCall(buildJsonObject {
                put("op", "unsubscribeFeed")
                put("sid", sid)
                put("feed_id", feedId)
            })
            if ((result as? JsonObject)?.string("status") != "OK") {
                throw TtRssException("The server did not confirm the unsubscribe request.")
            }
        }
    }

    suspend fun setStarred(articleIds: Collection<Long>, starred: Boolean) =
        updateArticle(articleIds, field = 0, mode = if (starred) 1 else 0)

    suspend fun setUnread(articleIds: Collection<Long>, unread: Boolean) =
        updateArticle(articleIds, field = 2, mode = if (unread) 1 else 0)

    /** Returns the total number of unread articles. */
    suspend fun getUnreadCount(): Int = authed { sid ->
        val content = rawCall(buildJsonObject { put("op", "getUnread"); put("sid", sid) }).jsonObject
        content["unread"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
    }

    // ---------------------------------------------------------------- internals

    /**
     * `field`: 0 = starred, 1 = published, 2 = unread, 3 = note.
     * `mode`: 0 = false, 1 = true, 2 = toggle.
     */
    private suspend fun updateArticle(articleIds: Collection<Long>, field: Int, mode: Int) {
        if (articleIds.isEmpty()) return
        val ids = articleIds.toSet()
        val csv = ids.joinToString(",")
        authed { sid ->
            val result = rawCall(
                buildJsonObject {
                    put("op", "updateArticle")
                    put("sid", sid)
                    put("article_ids", csv)
                    // Older tt-rss releases can interpret numeric zero as missing.
                    put("mode", mode.toString())
                    put("field", field.toString())
                }
            ) as? JsonObject
            val flag = if (field == 0) "marked" else "unread"
            if (result?.string("status") != "OK" || result.containsKey("error")) {
                throw TtRssException("tt-rss did not confirm the $flag update.")
            }
            if (result.long("updated") != ids.size.toLong()) {
                // A retry can report zero changes if the first request already succeeded.
                val articles = rawCall(buildJsonObject {
                    put("op", "getArticle")
                    put("sid", sid)
                    put("article_id", csv)
                }).asArray()
                val confirmed = articles.filterIsInstance<JsonObject>()
                    .filter { it.bool(flag) == (mode == 1) }
                    .mapNotNull { it.long("id") }.toSet()
                if (!confirmed.containsAll(ids)) {
                    throw TtRssException("Could not verify the $flag update on tt-rss.")
                }
            }
        }
    }

    /** Runs [block] with a valid session id, logging in first if needed and retrying once on expiry. */
    private suspend fun <T> authed(block: suspend (sid: String) -> T): T = withContext(Dispatchers.IO) {
        val sid = sessionId ?: sessionMutex.withLock { sessionId ?: run { login(); sessionId!! } }
        try {
            block(sid)
        } catch (e: TtRssException) {
            if (e.code == "NOT_LOGGED_IN") {
                sessionMutex.withLock {
                    // Only re-login if nobody else already did so in the meantime.
                    if (sessionId == sid) { sessionId = null; login() }
                }
                block(sessionId!!)
            } else throw e
        }
    }

    /** POSTs [body] and returns the `content` element of a successful response. */
    private fun rawCall(body: JsonObject): JsonElement {
        val request = Request.Builder()
            .url(apiUrl)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .build()
        val responseText = try {
            http.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw TtRssException("HTTP ${resp.code} from $apiUrl", code = "HTTP_${resp.code}")
                }
                text
            }
        } catch (e: IOException) {
            throw TtRssException(e.message ?: "Network error", code = "NETWORK", cause = e)
        }
        val root = try {
            json.parseToJsonElement(responseText).jsonObject
        } catch (e: Exception) {
            throw TtRssException(
                "Server did not return JSON. Is the URL the tt-rss root (e.g. https://host/tt-rss/)?",
                code = "BAD_RESPONSE", cause = e
            )
        }
        val status = root["status"]?.jsonPrimitive?.longOrNull ?: 0L
        val content = root["content"] ?: JsonNull
        if (status != 0L) {
            val error = (content as? JsonObject)?.get("error")?.jsonPrimitive?.contentOrNull ?: "UNKNOWN"
            throw TtRssException(describeError(error), code = error)
        }
        // Some error conditions come back with status 0 but an `error` key in content.
        if (content is JsonObject && content.containsKey("error") && content.size == 1) {
            val error = content["error"]?.jsonPrimitive?.contentOrNull ?: "UNKNOWN"
            throw TtRssException(describeError(error), code = error)
        }
        return content
    }

    private fun parseArticle(o: JsonObject): Article? {
        val id = o.long("id") ?: return null
        val tags = (o["tags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.filter { it.isNotBlank() } ?: emptyList()
        val rawContent = o.string("content")
        val rawExcerpt = o.string("excerpt")
        val content = Html.toPlainText(rawContent)
        val excerpt = Html.toPlainText(rawExcerpt).ifBlank { content.take(400) }
        return Article(
            id = id,
            title = Html.toPlainText(o.string("title")).ifBlank { "(untitled)" },
            link = o.string("link").orEmpty(),
            feedId = o.long("feed_id") ?: 0L,
            feedTitle = o.string("feed_title").orEmpty(),
            author = o.string("author").orEmpty(),
            publishedEpochSeconds = o.long("updated") ?: 0L,
            excerpt = excerpt,
            content = content,
            unread = o.bool("unread") ?: true,
            starred = o.bool("marked") ?: false,
            tags = tags,
        )
    }

    private fun JsonElement.asArray(): JsonArray = when (this) {
        is JsonArray -> this
        is JsonObject -> this["content"]?.let { if (it is JsonArray) it else null } ?: JsonArray(emptyList())
        else -> JsonArray(emptyList())
    }

    // tt-rss is not consistent about numbers vs. numeric strings vs. booleans, so parse leniently.
    private fun JsonObject.long(key: String): Long? {
        val p = this[key] as? JsonPrimitive ?: return null
        return p.longOrNull ?: p.contentOrNull?.trim()?.toLongOrNull()
    }

    private fun JsonObject.string(key: String): String? {
        val p = this[key] as? JsonPrimitive ?: return null
        return p.contentOrNull
    }

    private fun JsonObject.bool(key: String): Boolean? {
        val p = this[key] as? JsonPrimitive ?: return null
        return p.booleanOrNull ?: when (p.contentOrNull?.trim()?.lowercase()) {
            "1", "true", "t", "yes" -> true
            "0", "false", "f", "no", "" -> false
            else -> null
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun normaliseBaseUrl(raw: String): String {
            var url = raw.trim()
            if (url.isEmpty()) return url
            val lower = url.lowercase()
            url = when {
                lower.startsWith("https://") -> "https://" + url.substring(8)
                lower.startsWith("http://") -> "http://" + url.substring(7)
                else -> "https://$url"
            }
            // Accept users pasting the API endpoint or index.php itself.
            url = url.trimEnd('/')
            url = url.removeSuffix("/index.php").trimEnd('/')
            url = url.removeSuffix("/api").trimEnd('/')
            return "$url/"
        }

        fun describeError(code: String): String = when (code) {
            "LOGIN_ERROR" -> "Login failed: wrong username or password."
            "API_DISABLED" -> "The API is disabled for this user. Enable it in tt-rss under Preferences → General → \"Enable API\"."
            "NOT_LOGGED_IN" -> "Session expired."
            "INCORRECT_USAGE" -> "The server rejected the request (INCORRECT_USAGE)."
            "UNKNOWN_METHOD" -> "The server does not know this API method (UNKNOWN_METHOD)."
            else -> "tt-rss error: $code"
        }

        private fun buildHttpClient(trustSelfSigned: Boolean): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
            if (trustSelfSigned) {
                // Opt-in only: accept any certificate (self-signed / private CA) for this server.
                val trustAll = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
                }
                val sslContext = SSLContext.getInstance("TLS")
                sslContext.init(null, arrayOf(trustAll), SecureRandom())
                builder.sslSocketFactory(sslContext.socketFactory, trustAll)
                builder.hostnameVerifier { _, _ -> true }
            }
            return builder.build()
        }
    }
}
