package app.ttriage.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.ttriage.ui.Decision
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TtRssApiTest {
    @get:Rule val folder = TemporaryFolder()
    private val store by lazy {
        PreferenceDataStoreFactory.create { folder.root.resolve("changes.preferences_pb") }
    }
    private val account = ServerSettings("https://example.org", "alice")
    private val article = Article(42, "", "", 7, "", "", 0, "", "", true, false, emptyList())

    private val server = MockWebServer()
    private lateinit var api: TtRssApi

    @Before fun connect() {
        server.start()
        api = TtRssApi(ServerSettings(server.url("/").toString()))
        reply("""{"session_id":"test"}""")
        runBlocking { api.login() }
        server.takeRequest()
    }

    @After fun close() = server.shutdown()

    private fun reply(content: String) {
        server.enqueue(MockResponse().setBody("""{"status":0,"content":$content}"""))
    }

    private fun request() = Json.parseToJsonElement(server.takeRequest().body.readUtf8())
        .jsonObject.mapValues { it.value.jsonPrimitive.content }

    @Test fun starredIncludesReadArticlesAndUsesRequestedOffset() = runBlocking {
        reply("""[{"id":42,"feed_id":7,"marked":true,"unread":false}]""")
        val article = api.getHeadlines(Source.Starred, skip = 40).single()
        assertTrue(article.starred)
        assertFalse(article.unread)
        val query = request()
        assertEquals("getHeadlines", query["op"])
        assertEquals("-1", query["feed_id"])
        assertEquals("false", query["is_cat"])
        assertEquals("all_articles", query["view_mode"])
        assertEquals("40", query["skip"])

        reply("[]")
        api.getHeadlines(Source.All)
        assertEquals("unread", request()["view_mode"])
    }

    @Test fun starUsesMarkedFieldAndChecksZeroUpdates() = runBlocking {
        reply("""{"status":"OK","updated":1}""")
        api.setStarred(listOf(42L), true)
        val write = request()
        assertEquals("updateArticle", write["op"])
        assertEquals("42", write["article_ids"])
        assertEquals("0", write["field"])
        assertEquals("1", write["mode"])

        reply("""{"status":"OK","updated":0}""")
        reply("""[{"id":42,"marked":false}]""")
        val failure = runCatching { api.setStarred(listOf(42L), true) }.exceptionOrNull()
        assertTrue(failure is TtRssException)
        request()
        assertEquals(mapOf("op" to "getArticle", "article_id" to "42", "sid" to "test"), request())
    }

    @Test fun alreadyStarredRetrySucceedsButExplicitFailureDoesNot() = runBlocking {
        reply("""{"status":"OK","updated":0}""")
        reply("""[{"id":"42","marked":"1"}]""")
        api.setStarred(listOf(42L), true)
        reply("""{"status":"FAILED","updated":1}""")
        assertTrue(runCatching { api.setStarred(listOf(42L), true) }.exceptionOrNull() is TtRssException)
    }

    @Test fun everyDismissalWritesReadEvenForPreviouslyReadCards() = runBlocking {
        val sync = ArticleSync(store, account, api)
        val read = article.copy(unread = false, starred = true)
        for (decision in Decision.entries) {
            sync.enqueue(decision.change(read))
            reply("""{"status":"OK","updated":1}""")
            if (decision == Decision.Star) reply("""{"status":"OK","updated":1}""")
            sync.flush()
            if (decision == Decision.Star) assertWrite("0", "1")
            assertWrite("2", "0")
        }
        assertEquals(0, sync.count.first())
    }

    private fun assertWrite(field: String, mode: String) {
        val write = request()
        assertEquals("updateArticle", write["op"])
        assertEquals("42", write["article_ids"])
        assertEquals(field, write["field"])
        assertEquals(mode, write["mode"])
    }

    @Test fun starAndImmediateUndoSurviveReopeningAndStayWithAccount() = runBlocking {
        val sync = ArticleSync(store, account, api)
        sync.enqueue(Decision.Star.change(article))
        sync.enqueue(Decision.Star.change(article, undo = true))
        assertEquals(0, ArticleSync(store, account.copy(username = "bob"), api).count.first())
        val reopened = ArticleSync(store, account.copy(password = "changed"), api)
        assertEquals(2, reopened.count.first())
        repeat(4) { reply("""{"status":"OK","updated":1}""") }
        reopened.flush()
        assertWrite("0", "1")
        assertWrite("2", "0")
        assertWrite("0", "0")
        assertWrite("2", "1")
        assertEquals(0, reopened.count.first())
    }

    @Test fun retryAfterPartialFailureOnlySendsMissingReadUpdate() = runBlocking {
        val sync = ArticleSync(store, account, api)
        sync.enqueue(Decision.Star.change(article))
        reply("""{"status":"OK","updated":1}""")
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(runCatching { sync.flush() }.exceptionOrNull() is TtRssException)
        assertWrite("0", "1")
        assertWrite("2", "0")
        assertEquals(1, sync.count.first())

        reply("""{"status":"OK","updated":1}""")
        ArticleSync(store, account, api).flush()
        assertWrite("2", "0")
        assertEquals(0, sync.count.first())
    }

    @Test fun unsubscribeRequiresRealFeedAndServerConfirmation() = runBlocking {
        assertTrue(runCatching { api.unsubscribeFeed(-1) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(1, server.requestCount) // login only
        reply("""{"status":"OK"}""")
        api.unsubscribeFeed(7)
        assertEquals(mapOf("op" to "unsubscribeFeed", "feed_id" to "7", "sid" to "test"), request())
        reply("""{"status":"FAILED"}""")
        assertTrue(runCatching { api.unsubscribeFeed(7) }.exceptionOrNull() is TtRssException)
    }
}
