package yokai.extension.novel.en.lightnovelpub

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Headers
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import yokai.extension.novel.lib.NovelChapter
import yokai.extension.novel.lib.NovelComment
import yokai.extension.novel.lib.NovelDetails
import yokai.extension.novel.lib.NovelSearchResult
import yokai.extension.novel.lib.NovelSource
import yokai.extension.novel.lib.NovelStatus
import yokai.extension.novel.lib.SourceCapabilities

/**
 * LightNovelPub / LightNovelWorld
 *
 * The original lightnovelpub.com was shut down in April 2025 by Kakao Entertainment's
 * anti-piracy action. The site relaunched at lightnovelpub.org, then moved to
 * lightnovelpub.io (which also runs the "Chikari" platform). The JSON API is served
 * from a separate domain: api.novelbuddy.me.
 *
 * API endpoints (all require trailing slashes) — hosted on the same domain:
 *  - GET /api/search/?q=QUERY              — search by title (returns slug)
 *  - GET /api/novel/{slug}/chapters/?page=N — chapter list (paginated, 150 per page)
 * HTML pages — hosted on the same domain:
 *  - GET /genre-all/?order=popular&page=N  — browse popular (paginated, 24 per page)
 *  - GET /genre-all/?order=new&page=N      — browse latest (paginated, 24 per page)
 *  - GET /novel/{slug}/                    — novel details page (HTML)
 *  - GET /novel/{slug}/chapter/{number}/   — chapter content (HTML)
 *
 * NOTE: The /api/novels/ browse endpoint does NOT return a slug field, so it cannot
 * be used to build novel URLs. Popular/latest listings use the HTML /genre-all/ page
 * instead, which contains the slug in each card's anchor href.
 */
class LightNovelPub : NovelSource() {

    override val id: Long = 6023L
    override val name: String = "LightNovelPub"
    override val baseUrl: String = "https://lightnovelpub.org"
    /** The JSON API is served from the same domain under /api/. */
    private val apiUrl: String = "https://lightnovelpub.org"
    override val lang: String = "en"
    override val hasMainPage: Boolean = true
    override val rateLimitMs: Long = 2000L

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

    // ===== Search =====

    override suspend fun search(query: String, page: Int): List<NovelSearchResult> {
        // The search API returns all results at once (no pagination param)
        if (page > 1) return emptyList()
        val url = "$apiUrl/api/search/?q=${query.encodeUrl()}"
        val response = get(url)
        val body = response.body?.string() ?: return emptyList()
        return try {
            val jsonObj = json.parseToJsonElement(body).jsonObject
            val novels = jsonObj["novels"]?.jsonArray ?: return emptyList()
            novels.map { el ->
                val obj = el.jsonObject
                val title = obj["title"]?.jsonPrimitive?.content ?: ""
                val slug = obj["slug"]?.jsonPrimitive?.content ?: ""
                val coverPath = obj["cover_path"]?.jsonPrimitive?.contentOrNull
                NovelSearchResult(
                    title = title,
                    url = "$baseUrl/novel/$slug/",
                    coverUrl = coverPath?.let { "$baseUrl$it" },
                )
            }.filter { it.title.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ===== Popular / Latest =====

    override suspend fun getPopularNovels(page: Int): List<NovelSearchResult> {
        // HTML page: GET /genre-all/?order=popular&page=N (24 per page)
        return fetchNovelListFromHtml("$baseUrl/genre-all/?order=popular&page=$page")
    }

    override suspend fun getLatestUpdates(page: Int): List<NovelSearchResult> {
        // HTML page: GET /genre-all/?order=new&page=N (24 per page)
        return fetchNovelListFromHtml("$baseUrl/genre-all/?order=new&page=$page")
    }

    private suspend fun fetchNovelListFromHtml(url: String): List<NovelSearchResult> {
        val doc = getDocument(url)
        // Each card: a.card-cover-link[href="/novel/{slug}/"] > div.card-cover > img[src][alt]
        return doc.select("div.recommendation-card").mapNotNull { card ->
            val link = card.selectFirst("a.card-cover-link") ?: return@mapNotNull null
            val href = link.absUrl("href").ifEmpty { link.attr("href") }
            if (href.isBlank() || !href.contains("/novel/")) return@mapNotNull null
            val img = card.selectFirst("img")
            val title = card.selectFirst("h3.card-title")?.text()?.trim()
                ?: img?.attr("alt")?.trim()
                ?: return@mapNotNull null
            val coverSrc = img?.absUrl("src")?.ifEmpty { img.attr("src") }
            val coverUrl = coverSrc?.takeIf { it.isNotBlank() }?.let {
                if (it.startsWith("http")) it else "$baseUrl$it"
            }
            NovelSearchResult(
                title = title,
                url = if (href.startsWith("http")) href else "$baseUrl$href",
                coverUrl = coverUrl,
            )
        }
    }

    // ===== Novel Details =====

    override suspend fun getNovelDetails(url: String): NovelDetails {
        val doc = getDocument(url)

        val title = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("title")?.text()?.substringBefore(" | ")?.trim() ?: ""

        // Cover: look for og:image meta or the main cover img
        val coverUrl = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst("img[alt]")?.absUrl("src")

        // Description: from meta description or the page content
        val description = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?: doc.selectFirst("div[class*=description]")?.text()?.trim()
            ?: doc.selectFirst("div[class*=summary]")?.text()?.trim()

        // Author: look in the page
        val author = doc.selectFirst("[itemprop=author]")?.text()?.trim()
            ?: doc.selectFirst("a[href*=author]")?.text()?.trim()
            ?: run {
                // Try to extract from meta description "by AuthorName"
                val metaDesc = doc.selectFirst("meta[name=description]")?.attr("content") ?: ""
                val byMatch = Regex("""by\s+([^.]+?)(?:\.|Genres:)""").find(metaDesc)
                byMatch?.groupValues?.get(1)?.trim()
            }

        // Genres: from the page (span.genre-tag on current site, or a[href*=genre] on older layouts)
        val genres = doc.select("span.genre-tag, a[href*=/genre/], a[href*=genre]").map { it.text().trim() }
            .filter { it.isNotBlank() }
            .ifEmpty {
                // Try extracting from meta description "Genres: X, Y, Z"
                val metaDesc = doc.selectFirst("meta[name=description]")?.attr("content") ?: ""
                val genresMatch = Regex("""Genres:\s*(.+)""").find(metaDesc)
                genresMatch?.groupValues?.get(1)?.split(",")?.map { it.trim() } ?: emptyList()
            }

        // Status: look in the page
        val statusText = doc.selectFirst("div[class*=status]")?.text()?.trim()
            ?: doc.selectFirst("span[class*=status]")?.text()?.trim()
            ?: run {
                val metaDesc = doc.selectFirst("meta[name=description]")?.attr("content") ?: ""
                if (metaDesc.contains("Ongoing", ignoreCase = true)) "Ongoing"
                else if (metaDesc.contains("Completed", ignoreCase = true)) "Completed"
                else null
            }
        val status = parseNovelStatus(statusText)

        return NovelDetails(
            url = url,
            title = title,
            author = author,
            coverUrl = coverUrl,
            description = description,
            genres = genres.distinct(),
            status = status,
        )
    }

    // ===== Chapter List =====

    /**
     * Chapter list via JSON API: GET /api/novel/{slug}/chapters?page=N
     * Returns: { chapters: [{ number, title, display_name, ... }], has_more: bool }
     * Pages are oldest-first (page 1 = chapter 1+), 150 per page.
     */
    override suspend fun getChapterList(novelUrl: String): List<NovelChapter> {
        val slug = novelUrl.trimEnd('/').substringAfterLast("/")
        val chapters = mutableListOf<NovelChapter>()
        var page = 1
        while (true) {
            val chapterApiUrl = "$apiUrl/api/novel/$slug/chapters/?page=$page"
            val response = get(chapterApiUrl)
            val body = response.body?.string() ?: break
            val jsonObj = try {
                json.parseToJsonElement(body).jsonObject
            } catch (_: Exception) { break }

            val chapterArray = jsonObj["chapters"]?.jsonArray ?: break
            if (chapterArray.isEmpty()) break

            chapterArray.forEach { el ->
                val obj = el.jsonObject
                val number = obj["number"]?.jsonPrimitive?.intOrNull ?: 0
                val title = obj["title"]?.jsonPrimitive?.contentOrNull
                    ?: obj["display_name"]?.jsonPrimitive?.contentOrNull
                    ?: "Chapter $number"
                val chapterUrl = "$baseUrl/novel/$slug/chapter/$number/"
                chapters.add(
                    NovelChapter(
                        name = title,
                        url = chapterUrl,
                        chapterNumber = number.toFloat(),
                    )
                )
            }

            val hasMore = jsonObj["has_more"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false
            if (!hasMore) break
            page++
        }
        // API returns oldest-first already, so no reversal needed
        return chapters
    }

    // ===== Chapter Content =====

    override suspend fun getChapterContent(chapterUrl: String): String {
        val doc = getDocument(chapterUrl)
        val contentEl = doc.selectFirst("div.chapter-content")
            ?: doc.selectFirst("div.chapter-text")
            ?: doc.selectFirst("div#content")
            ?: doc.selectFirst("div.text")
        contentEl?.select("script, style, .ads, ins.adsbygoogle, iframe, .ad-container, .chapter-ad-container")?.remove()
        return contentEl?.html() ?: ""
    }

    // ===== Chapter Comments =====

    /**
     * LightNovelPub provides a JSON API for chapter comments:
     *   GET /api/comments/?comment_type=chapter&commentable_id={id}&sort=newest&page=N&parent_only=true
     *
     * The chapter ID is extracted from the chapter page's <meta name="chapter-id"> tag.
     * The API returns top-level comments with inline `replies` arrays (already nested),
     * plus a `pagination` object with `total_pages` and `has_next`.
     *
     * Comment fields: id, content, author.{username,profile_image_url}, total_likes,
     * reply_count, replies[], created_at (ISO 8601 with microseconds + offset).
     */
    override suspend fun getChapterComments(chapterUrl: String): List<NovelComment> {
        val doc = getDocument(chapterUrl)
        val chapterId = doc.selectFirst("meta[name=chapter-id]")?.attr("content")
            ?.takeIf { it.isNotBlank() } ?: return emptyList()

        val comments = mutableListOf<NovelComment>()
        var page = 1
        var hasMore = true

        while (hasMore && page <= 10) {
            val url = "$apiUrl/api/comments/?comment_type=chapter&commentable_id=$chapterId&sort=newest&page=$page&parent_only=true"
            val response = get(url)
            val body = response.body?.string() ?: break
            val jsonObj = try {
                json.parseToJsonElement(body).jsonObject
            } catch (_: Exception) { break }

            val commentsArray = jsonObj["comments"]?.jsonArray ?: break
            commentsArray.forEach { el ->
                parseComment(el.jsonObject)?.let { comments.add(it) }
            }

            val pagination = jsonObj["pagination"]?.jsonObject
            hasMore = pagination?.get("has_next")?.jsonPrimitive?.contentOrNull == "true"
            page++
        }

        return comments
    }

    private fun parseComment(obj: JsonObject): NovelComment? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        val author = obj["author"]?.jsonObject
        val username = author?.get("username")?.jsonPrimitive?.contentOrNull ?: "Unknown"
        val avatarUrl = author?.get("profile_image_url")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() && !it.contains("default-avatar") }
            ?.let { if (it.startsWith("http")) it else "$baseUrl$it" }
        val content = obj["content"]?.jsonPrimitive?.contentOrNull ?: ""
        val likes = obj["total_likes"]?.jsonPrimitive?.intOrNull ?: 0
        val dateStr = obj["created_at"]?.jsonPrimitive?.contentOrNull
        val repliesArray = obj["replies"] as? JsonArray
        val replies = repliesArray?.mapNotNull { parseComment(it.jsonObject) } ?: emptyList()

        return NovelComment(
            id = id,
            userName = username,
            avatarUrl = avatarUrl,
            content = content,
            likes = likes,
            replyCount = replies.size,
            date = parseIsoDate(dateStr),
            replies = replies,
        )
    }

    private fun parseIsoDate(dateStr: String?): Long {
        if (dateStr.isNullOrBlank()) return 0L
        // Format: 2026-06-30T01:17:19.013194+00:00
        return try {
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSSSSXXX", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                .parse(dateStr)?.time ?: 0L
        } catch (_: Exception) {
            try {
                java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US)
                    .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                    .parse(dateStr)?.time ?: 0L
            } catch (_: Exception) {
                0L
            }
        }
    }
}
