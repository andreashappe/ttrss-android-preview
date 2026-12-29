package app.ttriage.data

/** A headline as returned by tt-rss `getHeadlines`. */
data class Article(
    val id: Long,
    val title: String,
    val link: String,
    val feedId: Long,
    val feedTitle: String,
    val author: String,
    val publishedEpochSeconds: Long,
    /** Plain-text excerpt (HTML stripped). */
    val excerpt: String,
    /** Plain-text full content (HTML stripped). May be empty. */
    val content: String,
    val unread: Boolean,
    val starred: Boolean,
    val tags: List<String>,
)

/**
 * What the user is triaging. Maps onto tt-rss `getHeadlines` parameters:
 * special feeds are negative ids, categories use `is_cat = true`.
 */
sealed class Source(val title: String) {
    abstract val feedId: Long
    abstract val isCat: Boolean

    /** Everything unread (`feed_id = -4`). */
    data object All : Source("All articles") {
        override val feedId = -4L
        override val isCat = false
    }

    /** tt-rss' "Fresh articles" virtual feed (`feed_id = -3`). */
    data object Fresh : Source("Fresh articles") {
        override val feedId = -3L
        override val isCat = false
    }

    data object Starred : Source("Starred articles") {
        override val feedId = -1L
        override val isCat = false
    }

    data class Category(val id: Long, val name: String, val unread: Int) : Source(name) {
        override val feedId get() = id
        override val isCat get() = true
    }

    data class Feed(val id: Long, val name: String, val categoryId: Long, val unread: Int) : Source(name) {
        override val feedId get() = id
        override val isCat get() = false
    }

    /** Stable string key for persisting the selection. */
    fun key(): String = when (this) {
        All -> "all"
        Fresh -> "fresh"
        Starred -> "starred"
        is Category -> "cat:$id"
        is Feed -> "feed:$id"
    }
}

data class ServerSettings(
    val baseUrl: String = "",
    val username: String = "",
    val password: String = "",
    val trustSelfSigned: Boolean = false,
) {
    val isConfigured: Boolean get() = baseUrl.isNotBlank() && username.isNotBlank()
}

data class Prefs(
    val server: ServerSettings = ServerSettings(),
    /** Swiping up opens the article in the browser; this also marks it read and removes it. */
    val openAlsoMarksRead: Boolean = true,
    /** Persisted key of the last chosen [Source]. */
    val sourceKey: String = "all",
)

class TtRssException(message: String, val code: String? = null, cause: Throwable? = null) :
    Exception(message, cause)
