package yokai.extension.novel.en.novelfire

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Headers
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import yokai.extension.novel.lib.NovelChapter
import yokai.extension.novel.lib.NovelComment
import yokai.extension.novel.lib.NovelDetails
import yokai.extension.novel.lib.NovelSearchResult
import yokai.extension.novel.lib.NovelSource
import yokai.extension.novel.lib.NovelStatus
import yokai.extension.novel.lib.SourceCapabilities

class NovelFire : NovelSource() {

    override val id: Long = 6024L
    override val name: String = "NovelFire"
    override val baseUrl: String = "https://novelfire.net"
    override val lang: String = "en"
    override val hasMainPage: Boolean = true
    override val rateLimitMs: Long = 2500L

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override fun headersBuilder(): Headers.Builder = Headers.Builder()
        .add("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "en-US,en;q=0.9")

    override fun getCapabilities(): SourceCapabilities = SourceCapabilities(
        supportedSorts = listOf("popular", "latest"),
        supportsSortDirection = false,
        supportsSearch = true,
        supportsComments = true
    )

    /**
     * Ensure a URL is absolute (prepend baseUrl if it's a relative path).
     * Handles both new relative URLs and legacy absolute URLs stored in the DB.
     */
    private fun resolveUrl(url: String): String {
        return if (url.startsWith("http")) url else "$baseUrl$url"
    }

    /**
     * Convert an absolute URL to a relative path for storage.
     * The app's getNovelUrl() does baseUrl + novel.url, so novel.url must be relative.
     */
    private fun toRelativeUrl(url: String): String {
        return if (url.startsWith(baseUrl)) url.removePrefix(baseUrl) else url
    }

    // ===== Search =====

    override suspend fun search(query: String, page: Int): List<NovelSearchResult> {
        val url = "$baseUrl/search?title=${query.encodeUrl()}&page=$page"
        val doc = getDocument(url)
        return doc.select("li.novel-item").map { el ->
            val titleLink = el.selectFirst("a")
            val title = titleLink?.attr("title") ?: titleLink?.text() ?: ""
            // Store relative path — the app prepends baseUrl when needed
            val novelUrl = titleLink?.attr("href")?.takeIf { it.isNotBlank() } ?: ""
            val img = el.selectFirst("img")
            val coverUrl = img?.let {
                it.absUrl("data-src").ifBlank { it.absUrl("src") }
            }
            NovelSearchResult(title = title, url = novelUrl, coverUrl = coverUrl)
        }.filter { it.title.isNotBlank() && it.url.isNotBlank() }
    }

    // ===== Popular / Latest =====

    override suspend fun getPopularNovels(page: Int): List<NovelSearchResult> {
        val url = "$baseUrl/genre-all/sort-popular/status-all/all-novel?page=$page"
        return getBrowsePage(url)
    }

    override suspend fun getLatestUpdates(page: Int): List<NovelSearchResult> {
        val url = "$baseUrl/genre-all/sort-new/status-all/all-novel?page=$page"
        return getBrowsePage(url)
    }

    private suspend fun getBrowsePage(url: String): List<NovelSearchResult> {
        val doc = getDocument(url)
        return doc.select("li.novel-item").map { el ->
            val titleLink = el.selectFirst("a")
            val title = titleLink?.attr("title") ?: titleLink?.text() ?: ""
            val novelUrl = titleLink?.attr("href")?.takeIf { it.isNotBlank() } ?: ""
            val img = el.selectFirst("img")
            val coverUrl = img?.let {
                it.absUrl("data-src").ifBlank { it.absUrl("src") }
            }
            NovelSearchResult(title = title, url = novelUrl, coverUrl = coverUrl)
        }.filter { it.title.isNotBlank() && it.url.isNotBlank() }
    }

    // ===== Novel Details =====

    override suspend fun getNovelDetails(url: String): NovelDetails {
        val doc = getDocument(resolveUrl(url))

        val title = doc.selectFirst("h1")?.text()?.trim() ?: ""

        val coverUrl = doc.selectFirst("div.fixed-img img")?.absUrl("src")
            ?: doc.selectFirst("img[alt]")?.absUrl("src")

        val description = doc.selectFirst("div.content")?.text()?.trim()
            ?: doc.selectFirst("div.description")?.text()?.trim()

        val author = doc.selectFirst("li:contains(Author) a")?.text()?.trim()
            ?: doc.selectFirst("div.author a")?.text()?.trim()

        val genres = doc.select("div.tags a, div.genres a").map { it.text().trim() }
            .filter { it.isNotBlank() }

        val statusText = doc.selectFirst("small:contains(Status)")?.parent()?.text()
            ?: doc.selectFirst("li:contains(Status)")?.text()
        val cleanedStatusText = statusText?.replace("(?i)Status".toRegex(), "")?.trim()
        val status = parseNovelStatus(cleanedStatusText)

        val ratingText = doc.selectFirst("div.rating")?.text()?.substringBefore("/")?.trim()
        val rating = ratingText?.toFloatOrNull()

        return NovelDetails(
            url = toRelativeUrl(url),
            title = title,
            author = author,
            coverUrl = coverUrl,
            description = description,
            genres = genres.distinct(),
            status = status,
            rating = rating
        )
    }

    // ===== Chapter List =====

    companion object {
        private const val CHAPTERS_PER_PAGE = 100
    }

    /**
     * NovelFire has paginated chapter list at /book/<slug>/chapters?page=N
     * Each page has ~100 chapters, oldest-first.
     */
    override suspend fun getChapterList(novelUrl: String): List<NovelChapter> {
        val chapters = mutableListOf<NovelChapter>()
        var page = 1
        while (true) {
            val (pageChapters, hasNext) = parseChapterPage(novelUrl, page)
            if (pageChapters.isEmpty()) break
            chapters.addAll(pageChapters)
            if (!hasNext) break
            page++
        }
        return chapters
    }

    /**
     * Fetch only the pages needed to get chapters beyond what the user already has.
     * NovelFire returns 100 chapters per page, oldest-first. If the user has N chapters,
     * new chapters start at page ceil(N/100)+1. We fetch from that page to the end.
     */
    override suspend fun getLatestChapters(novelUrl: String, existingCount: Int): List<NovelChapter> {
        if (existingCount == 0) return getChapterList(novelUrl)
        val startPage = (existingCount / CHAPTERS_PER_PAGE) + 1
        val chapters = mutableListOf<NovelChapter>()
        var page = startPage
        while (true) {
            val (pageChapters, hasNext) = parseChapterPage(novelUrl, page)
            if (pageChapters.isEmpty()) break
            chapters.addAll(pageChapters)
            if (!hasNext) break
            page++
        }
        return chapters
    }

    private suspend fun parseChapterPage(novelUrl: String, page: Int): Pair<List<NovelChapter>, Boolean> {
        val absoluteNovelUrl = resolveUrl(novelUrl)
        val url = "$absoluteNovelUrl/chapters?page=$page"
        val doc = getDocument(url)
        // Each chapter is <li> inside <ul class="chapter-list">
        // <a href="..."><span class="chapter-no">1</span><strong class="chapter-title">Chapter 1 - ...</strong><time class="chapter-update" datetime="2022-06-02 14:30:56">4 years ago</time></a>
        val chapters = doc.select("ul.chapter-list li a[href*=chapter]").mapNotNull { a ->
            val href = a.attr("href")
            if (href.isBlank()) return@mapNotNull null
            val name = a.selectFirst("strong.chapter-title")?.text()?.trim()
                ?: a.attr("title").takeIf { it.isNotBlank() }
                ?: a.text().trim()
            val chapterNo = a.selectFirst("span.chapter-no")?.text()?.trim()?.toFloatOrNull()
            val dateStr = a.selectFirst("time.chapter-update")?.attr("datetime")
            val dateUpload = parseChapterDate(dateStr) ?: 0L
            if (name.isNotBlank() && !name.contains("Chapters")) {
                NovelChapter(
                    name = name,
                    url = href,
                    dateUpload = dateUpload,
                    chapterNumber = chapterNo ?: 0f,
                )
            } else null
        }.distinctBy { it.url }
        val hasNext = doc.selectFirst("a[rel=next]") != null
        return chapters to hasNext
    }

    private fun parseChapterDate(dateStr: String?): Long? {
        if (dateStr.isNullOrBlank()) return null
        return try {
            // Format: "2022-06-02 14:30:56"
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
            sdf.parse(dateStr)?.time ?: 0L
        } catch (_: Exception) {
            try {
                // Try just the date part: "2022-06-02"
                val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
                sdf.parse(dateStr.substringBefore(" "))?.time ?: 0L
            } catch (_: Exception) { null }
        }
    }

    // ===== Chapter Content =====

    override suspend fun getChapterContent(chapterUrl: String): String {
        val doc = getDocument(resolveUrl(chapterUrl))
        val contentEl = doc.selectFirst("div#content")
            ?: doc.selectFirst("div.chapter-content")
            ?: doc.selectFirst("div.text")
        contentEl?.select("script, .ads, ins.adsbygoogle, iframe, .ad-container")?.remove()
        return contentEl?.html() ?: ""
    }

    // ===== Chapter Comments =====

    /**
     * NovelFire loads comments via AJAX: GET /comment/show
     * Params: post_id, chapter_id, order_by, cursor
     * Returns JSON: { html, next_cursor, has_more_pages }
     * The HTML contains <li> elements with comment data.
     *
     * chapter_id and post_id are found in the chapter page's inline JS:
     *   chapter_id=parseInt("58592219"); post_id=parseInt("2196");
     */
    override suspend fun getChapterComments(chapterUrl: String): List<NovelComment> {
        val doc = getDocument(resolveUrl(chapterUrl))
        val html = doc.outerHtml()

        // Extract chapter_id and post_id from inline JS
        val chapterIdRegex = Regex("""chapter_id\s*=\s*parseInt\(["'](\d+)["']""")
        val postIdRegex = Regex("""post_id\s*=\s*parseInt\(["'](\d+)["']""")
        val chapterId = chapterIdRegex.find(html)?.groupValues?.get(1) ?: return emptyList()
        val postId = postIdRegex.find(html)?.groupValues?.get(1) ?: return emptyList()

        val flat = mutableListOf<FlatComment>()
        var cursor = "0"

        // Fetch up to 5 pages of comments
        for (i in 0 until 5) {
            val url = "$baseUrl/comment/show?post_id=$postId&chapter_id=$chapterId&order_by=newest&cursor=$cursor"
            val response = get(url)
            val body = response.body?.string() ?: break

            val jsonObj = try {
                json.parseToJsonElement(body).jsonObject
            } catch (_: Exception) { break }

            val htmlContent = jsonObj["html"]?.jsonPrimitive?.contentOrNull ?: break
            val commentDoc = Jsoup.parse(htmlContent)
            commentDoc.select("li").forEach { li ->
                val (comment, parentId) = parseCommentFromHtml(li) ?: return@forEach
                flat.add(FlatComment(comment, parentId))
            }

            val hasMore = jsonObj["has_more_pages"]?.jsonPrimitive?.contentOrNull
            val nextCursor = jsonObj["next_cursor"]?.jsonPrimitive?.contentOrNull
            if (hasMore != "true" && hasMore != "1") break
            if (nextCursor.isNullOrBlank()) break
            cursor = nextCursor
        }

        return buildReplyTree(flat)
    }

    /**
     * Build a nested reply tree from a flat list of comments with optional
     * parent IDs. Comments whose parent is not in the set (or that have no
     * parent) become top-level comments.
     */
    private fun buildReplyTree(
        flat: List<FlatComment>,
    ): List<NovelComment> {
        val byId = flat.associateBy { it.comment.id }
        val childrenByParent = flat.filter { it.parentId != null }
            .groupBy { it.parentId!! }

        fun build(commentId: String): NovelComment {
            val entry = byId[commentId]
            val comment = entry?.comment ?: NovelComment(
                id = commentId,
                userName = "Unknown",
                content = "",
            )
            val replies = childrenByParent[commentId]?.map { build(it.comment.id) } ?: emptyList()
            return comment.copy(replyCount = replies.size, replies = replies)
        }

        // Top-level comments: those whose parent ID is null OR whose parent is
        // not in the set (e.g. parent was on a different page).
        return flat.filter { it.parentId == null || it.parentId !in byId }
            .map { build(it.comment.id) }
    }

    /**
     * Parse a single <li> comment element. Returns a pair of (comment, parentId)
     * where parentId is the ID of the comment this one replies to (extracted
     * from the <a class="text1row" href="#lnw-comment-{id}"> reply indicator),
     * or null if this <li> is not a comment.
     */
    private fun parseCommentFromHtml(li: Element): Pair<NovelComment, String?>? {
        val commentItem = li.selectFirst("div.comment-item") ?: return null
        val commentId = commentItem.attr("data-comid")

        val username = commentItem.selectFirst(".username")?.text() ?: "Unknown"
        val avatarUrl = commentItem.selectFirst("img.avatar")?.absUrl("src")
        val content = commentItem.selectFirst(".comment-text")?.html()?.trim() ?: ""
        val likesText = commentItem.selectFirst(".like-button span")?.text()
        val likes = likesText?.toIntOrNull() ?: 0
        val dateStr = commentItem.selectFirst(".post-date")?.text()
        val dateTimestamp = parseDate(dateStr) ?: 0L

        // Reply indicator: <a class="text1row" href="#lnw-comment-{parentId}">
        // The text is the parent comment's author name. Extract the parent ID.
        val replyLink = commentItem.selectFirst("a.text1row")
        val parentId = replyLink?.attr("href")
            ?.removePrefix("#lnw-comment-")
            ?.takeIf { it.isNotBlank() }

        return NovelComment(
            id = commentId,
            userName = username,
            avatarUrl = avatarUrl,
            content = content,
            likes = likes,
            date = dateTimestamp,
        ) to parentId
    }
}

/**
 * Flat comment entry with optional parent ID — used to build a nested reply
 * tree after all comment pages have been fetched.
 */
private data class FlatComment(
    val comment: NovelComment,
    val parentId: String?,
)
