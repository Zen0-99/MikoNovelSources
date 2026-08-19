package yokai.extension.novel.en.annasarchive.api

import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import yokai.extension.novel.en.annasarchive.model.AnnasBookDetails
import yokai.extension.novel.en.annasarchive.model.AnnasBookResult
import yokai.extension.novel.en.annasarchive.model.AnnasDownloadLink
import yokai.extension.novel.en.annasarchive.model.DownloadLinkType
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Client for interacting with Anna's Archive website.
 *
 * Supports two site versions:
 * - **Old** (annas-archive.gl/.pk/.gd): Uses /md5/{md5} URLs, free downloads,
 *   behind DDoS-Guard. DNS may be blocked on some resolvers.
 * - **New** (annas-archive.is/.sh/.mx): Uses /books/{id}-{slug} URLs, login
 *   required for downloads, behind Cloudflare. Search and metadata are free.
 *
 * The client tries new domains first (they resolve reliably), then falls back
 * to old domains. Search result parsing auto-detects which site version
 * responded and uses the appropriate parser.
 */
class AnnasArchiveApi(private val client: OkHttpClient) {

    companion object {
        // New site domains (behind Cloudflare, search/metadata free, downloads need login)
        private val NEW_BASE_URLS = listOf(
            "https://annas-archive.is",
            "https://annas-archive.sh",
            "https://annas-archive.mx",
        )

        // Old site domains (behind DDoS-Guard, free downloads, DNS may be blocked)
        private val OLD_BASE_URLS = listOf(
            "https://annas-archive.gl",
            "https://annas-archive.pk",
            "https://annas-archive.gd",
        )

        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        private val DIRECT_DOWNLOAD_PATTERN =
            Regex(".*\\.(epub|pdf|mobi|azw3|fb2|djvu|txt)(\\?.*)?$", RegexOption.IGNORE_CASE)
    }

    @Volatile
    private var workingBaseUrl: String? = null

    @Volatile
    private var workingSearchBaseUrl: String? = null

    /**
     * Fast-timeout client for domain discovery.
     */
    private val fastClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    // ===== Search =====

    suspend fun search(query: String, page: Int = 1): List<AnnasBookResult> {
        val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
        val path = "/search?ext=epub&sort=&q=$encodedQuery&page=$page"

        val (html, baseUrl) = fetchHtmlForSearch(path)
        val unwrapped = html.replace("<!--", "").replace("-->", "")
        val document = Jsoup.parse(unwrapped, baseUrl + path)

        return parseSearchResults(document, baseUrl)
    }

    suspend fun searchIncrementalWithCallback(
        query: String,
        page: Int = 1,
        batchSize: Int = 5,
        onBatch: (List<AnnasBookResult>) -> Unit,
    ): List<AnnasBookResult> {
        val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
        val path = "/search?ext=epub&sort=&q=$encodedQuery&page=$page"

        val (html, baseUrl) = fetchHtmlForSearch(path)
        val unwrapped = html.replace("<!--", "").replace("-->", "")
        val document = Jsoup.parse(unwrapped, baseUrl + path)

        val allResults = parseSearchResultsIncremental(document, baseUrl, batchSize) { batch ->
            onBatch(batch)
        }
        val lastBatchSize = allResults.size % batchSize
        if (lastBatchSize != 0 && allResults.isNotEmpty()) {
            onBatch(allResults)
        }
        return allResults
    }

    suspend fun searchNewest(page: Int = 1): List<AnnasBookResult> {
        val path = "/search?ext=epub&sort=newest&page=$page"

        val (html, baseUrl) = fetchHtmlForSearch(path)
        val unwrapped = html.replace("<!--", "").replace("-->", "")
        val document = Jsoup.parse(unwrapped, baseUrl + path)

        return parseSearchResults(document, baseUrl)
    }

    // ===== Book details =====

    suspend fun getBookDetails(md5: String): AnnasBookDetails {
        val path = "/md5/$md5"
        val (html, baseUrl) = fetchHtmlWithFallback(path)
        val unwrapped = html.replace(Regex("<!--([\\W\\w]*?)-->")) { it.groupValues[1] }
        val url = baseUrl + path
        val document = Jsoup.parse(unwrapped, url)

        return parseBookDetails(document, md5 = md5, bookId = null, pageUrl = url)
    }

    suspend fun getBookDetailsByUrl(bookUrl: String): AnnasBookDetails {
        // Support both old (/md5/{md5}) and new (/books/{id}-{slug}) URL formats
        val md5 = extractMd5FromUrl(bookUrl)
        val bookId = extractBookIdFromUrl(bookUrl)

        if (md5 != null) {
            return getBookDetails(md5)
        }
        if (bookId != null) {
            return getBookDetailsByBookId(bookId, bookUrl)
        }
        throw IOException("Cannot extract MD5 or book ID from URL: $bookUrl")
    }

    /**
     * Get book details using the new /books/{id} URL format.
     */
    private suspend fun getBookDetailsByBookId(bookId: String, fullUrl: String): AnnasBookDetails {
        // Extract the path from the full URL
        val path = if (fullUrl.startsWith("http")) {
            java.net.URI(fullUrl).path
        } else {
            fullUrl
        }

        val (html, baseUrl) = fetchHtmlWithFallback(path)
        val unwrapped = html.replace(Regex("<!--([\\W\\w]*?)-->")) { it.groupValues[1] }
        val url = baseUrl + path
        val document = Jsoup.parse(unwrapped, url)

        return parseBookDetails(document, md5 = null, bookId = bookId, pageUrl = url)
    }

    // ===== URL extraction helpers =====

    /**
     * Extract MD5 hash from an old-style Anna's Archive URL.
     * URLs look like: https://annas-archive.org/md5/{md5}
     */
    fun extractMd5FromUrl(url: String): String? {
        val regex = Regex("/md5/([a-fA-F0-9]+)")
        return regex.find(url)?.groupValues?.get(1)
    }

    /**
     * Extract book ID from a new-style Anna's Archive URL.
     * URLs look like: https://annas-archive.is/books/{id}-{slug}
     * e.g. /books/674762-dune-674762 → "674762"
     */
    fun extractBookIdFromUrl(url: String): String? {
        val regex = Regex("/books/(\\d+)-")
        return regex.find(url)?.groupValues?.get(1)
    }

    // ===== Search result parsing =====

    /**
     * Parse search results, auto-detecting old vs new site format.
     */
    private fun parseSearchResults(document: Document, baseUrl: String): List<AnnasBookResult> {
        // Detect site version by checking which URL pattern is present
        val hasNewFormat = document.select("a[href*='/books/']").isNotEmpty()
        val hasOldFormat = document.select("a[href*='/md5/']").isNotEmpty()

        return when {
            hasNewFormat -> parseSearchResultsNew(document, baseUrl)
            hasOldFormat -> parseSearchResultsOld(document, baseUrl)
            else -> emptyList()
        }
    }

    private suspend fun parseSearchResultsIncremental(
        document: Document,
        baseUrl: String,
        batchSize: Int,
        onBatch: suspend (List<AnnasBookResult>) -> Unit,
    ): List<AnnasBookResult> {
        val hasNewFormat = document.select("a[href*='/books/']").isNotEmpty()
        val hasOldFormat = document.select("a[href*='/md5/']").isNotEmpty()

        val coverByMd5 = if (hasOldFormat) buildCoverMapOld(document) else emptyMap()
        val orderedCovers = if (hasOldFormat) {
            document.select("img[src*=covers], img[data-src*=covers]")
                .mapNotNull { img ->
                    (img.attr("src").ifBlank { img.attr("data-src") })
                        .takeIf { it.isNotBlank() }
                }
        } else emptyList()

        // Collect links based on format
        val links = if (hasNewFormat) {
            document.select("a[href*='/books/']")
                .toList()
                .filter { it.className().contains("text-black") } // title links only
                .distinctBy { it.attr("href") }
        } else {
            val titleLinks = document.select("a.js-vim-focus")
                .toList()
                .filter { it.attr("href").contains("/md5/") }
                .distinctBy { it.attr("href") }
            if (titleLinks.isNotEmpty()) titleLinks else
                document.select("a[href*='/md5/']")
                    .toList()
                    .filter { it.text().isNotBlank() }
                    .distinctBy { it.attr("href") }
        }

        val maxResults = 25
        val limitedLinks = if (links.size > maxResults) links.take(maxResults) else links

        val results = mutableListOf<AnnasBookResult>()
        for ((index, element) in limitedLinks.withIndex()) {
            val result: AnnasBookResult? = when {
                hasNewFormat -> parseSearchResultItemNew(element, document, baseUrl)
                hasOldFormat -> {
                    val cover = orderedCovers.getOrNull(index)
                    parseSearchResultItemOld(element, cover, coverByMd5, baseUrl)
                }
                else -> null
            }
            if (result != null) {
                results.add(result)
                if (results.size % batchSize == 0) {
                    onBatch(results.toList())
                }
            }
        }
        return results.toList()
    }

    /**
     * Parse search results from the NEW site format (/books/{id}-{slug}).
     *
     * New site HTML structure (each result):
     *   <a href="...books/{id}" class="custom-a shrink-0">  ← cover image link
     *     <img src="..." alt="title">
     *   </a>
     *   <h3><a href="...books/{id}" class="custom-a text-black">Title</a></h3>
     *   <div class="text-sm text-[#666] mt-1">Author · Year · Format · Size · Catalog</div>
     *   <div class="text-sm text-[#666] mt-1">Publisher: ...</div>
     */
    private fun parseSearchResultsNew(document: Document, baseUrl: String): List<AnnasBookResult> {
        // Title links: <a href="...books/..." class="custom-a text-black ...">
        val titleLinks = document.select("a[href*='/books/']")
            .toList()
            .filter { it.className().contains("text-black") }
            .distinctBy { it.attr("href") }

        val maxResults = 25
        val limitedLinks = if (titleLinks.size > maxResults) titleLinks.take(maxResults) else titleLinks

        return limitedLinks.mapNotNull { element ->
            parseSearchResultItemNew(element, document, baseUrl)
        }
    }

    private fun parseSearchResultItemNew(element: Element, document: Document, baseUrl: String): AnnasBookResult? {
        val href = element.attr("href") ?: return null
        val bookId = extractBookIdFromUrl(href) ?: return null

        val title = element.text()?.trim() ?: return null
        if (title.isBlank() || title.length < 2) return null

        // Find the parent container that holds all info for this result
        // The structure is: <div class="flex gap-[18px] items-start">
        //   <a class="custom-a shrink-0">cover</a>
        //   <div class="min-w-0 flex-1">
        //     <h3><a class="custom-a text-black">title</a></h3>
        //     <div class="text-sm text-[#666] mt-1">info</div>
        //   </div>
        // </div>
        val container = element.parents().firstOrNull { it.className().contains("flex") }

        // Cover: find the sibling anchor with class "shrink-0" that contains an img
        val coverUrl = container?.selectFirst("a.shrink-0 img")?.let { img ->
            val src = img.attr("src").ifBlank { img.attr("data-src") }
            if (src.isNotBlank()) src else null
        }

        // Info div: "Author · Year · Format · Size · Catalog"
        val infoDivs = container?.select("div.text-sm")
        val infoText = infoDivs?.firstOrNull()?.text()?.trim() ?: ""

        // Parse info: "Herbert, Frank · 1982 · EPUB · 1 B · Books catalog"
        val infoParts = infoText.split("·").map { it.trim() }
        val author = infoParts.getOrNull(0)?.takeIf { it.isNotBlank() && it != "Unknown" }
        val year = infoParts.firstOrNull { it.matches(Regex("\\d{4}")) }
        val format = infoParts.firstOrNull { it.matches(Regex("(?i)epub|pdf|mobi|azw3|fb2|djvu|txt|lrf")) }?.lowercase()
        val filesize = infoParts.firstOrNull { it.matches(Regex("\\d+(?:\\.\\d+)?\\s*(?:B|KB|MB|GB)", RegexOption.IGNORE_CASE)) }
        val language = infoParts.firstOrNull { it.matches(Regex("(?i)english|spanish|french|german|italian|portuguese|russian|chinese|japanese|korean|arabic")) }?.lowercase()

        // Publisher: "Publisher: Berkley"
        val publisher = infoDivs?.firstOrNull { it.text().contains("Publisher:") }
            ?.text()?.substringAfter("Publisher:")?.trim()

        return AnnasBookResult(
            title = title,
            author = author,
            md5 = null,
            bookId = bookId,
            coverUrl = coverUrl,
            filesize = filesize,
            format = format ?: "epub",
            language = language,
            year = year,
            url = fixUrl(href, baseUrl)
        )
    }

    // ===== Old site parsing (kept for backward compatibility) =====

    private fun parseSearchResultsOld(document: Document, baseUrl: String): List<AnnasBookResult> {
        val coverByMd5 = buildCoverMapOld(document)
        val orderedCovers = document.select("img[src*=covers], img[data-src*=covers]")
            .mapNotNull { img ->
                (img.attr("src").ifBlank { img.attr("data-src") })
                    .takeIf { it.isNotBlank() }
            }

        val titleLinks: List<Element> = document.select("a.js-vim-focus")
            .toList()
            .filter { it.attr("href").contains("/md5/") }
            .distinctBy { it.attr("href") }

        val links = if (titleLinks.isNotEmpty()) {
            titleLinks
        } else {
            document.select("a[href*='/md5/']")
                .toList()
                .filter { element ->
                    val href = element.attr("href")
                    href.matches(Regex(".*/md5/[a-fA-F0-9]+$")) &&
                        element.text().isNotBlank()
                }
                .distinctBy { it.attr("href") }
        }

        val maxResults = 25
        val limitedLinks = if (links.size > maxResults) links.take(maxResults) else links

        return limitedLinks.mapIndexedNotNull { index, element ->
            val positionalCover = orderedCovers.getOrNull(index)
            if (titleLinks.isNotEmpty()) {
                parseSearchResultItemOldNew(element, document, positionalCover, coverByMd5, baseUrl)
            } else {
                parseSearchResultItemOld(element, positionalCover, coverByMd5, baseUrl)
            }
        }
    }

    private fun parseSearchResultItemOld(element: Element, positionalCover: String?, coverByMd5: Map<String, String>, baseUrl: String): AnnasBookResult? {
        val href = element.attr("href") ?: return null
        val md5 = extractMd5FromUrl(href) ?: return null

        val title = element.text()?.trim() ?: return null
        if (title.isBlank() || title.length < 2) return null

        val coverUrl = positionalCover
            ?: coverByMd5[md5]
            ?: run {
                val coverImg = element.parents().firstNotNullOfOrNull { p ->
                    p.selectFirst("img[src*=covers], img[data-src*=covers]")
                } ?: element.parents().firstNotNullOfOrNull { p -> p.selectFirst("img") }
                coverImg?.let { img ->
                    val src = img.attr("src").ifBlank { img.attr("data-src") }
                    if (src.isNotBlank()) src else null
                }
            }

        val fullText = element.text()
        val format = "epub"
        val filesize = extractFilesize(fullText)
        val language = extractLanguage(fullText)
        val year = extractYear(fullText)

        return AnnasBookResult(
            title = title,
            author = null,
            md5 = md5,
            bookId = null,
            coverUrl = coverUrl,
            filesize = filesize,
            format = format,
            language = language,
            year = year,
            url = fixUrl(href, baseUrl)
        )
    }

    private fun parseSearchResultItemOldNew(element: Element, document: Document, positionalCover: String?, coverByMd5: Map<String, String>, baseUrl: String): AnnasBookResult? {
        val href = element.attr("href") ?: return null
        val md5 = extractMd5FromUrl(href) ?: return null

        val title = element.text()?.trim() ?: return null
        if (title.isBlank() || title.length < 2) return null

        val coverUrl = run {
            val coverImg = element.parents().firstNotNullOfOrNull { parent ->
                if (parent.className().contains("flex")) {
                    parent.selectFirst("img[src*=covers], img[data-src*=covers]")
                        ?: parent.selectFirst("img")
                } else null
            }
            coverImg?.let { img ->
                val src = img.attr("src").ifBlank { img.attr("data-src") }
                if (src.isNotBlank()) src else null
            }
        } ?: coverByMd5[md5] ?: positionalCover

        val container = element.parents().firstOrNull { it.className().contains("flex") }
        val author = container?.selectFirst("a:has(span[class*=user-edit])")?.text()?.trim()
        val pubInfo = container?.selectFirst("a:has(span[class*=company])")?.text()?.trim()
        val fileinfo = container?.selectFirst("div.font-mono")?.text()?.trim()

        val format = "epub"
        val filesize = extractFilesize(fileinfo ?: "")
        val language = extractLanguage(fileinfo ?: "")
        val year = extractYear(pubInfo ?: fileinfo ?: "")

        return AnnasBookResult(
            title = title,
            author = author?.takeIf { it.isNotBlank() },
            md5 = md5,
            bookId = null,
            coverUrl = coverUrl,
            filesize = filesize,
            format = format,
            language = language,
            year = year,
            url = fixUrl(href, baseUrl)
        )
    }

    private fun buildCoverMapOld(document: Document): Map<String, String> {
        val map = mutableMapOf<String, String>()
        document.select("img[src*=covers], img[data-src*=covers]").forEach { img ->
            val src = (img.attr("src").ifBlank { img.attr("data-src") })
                .takeIf { it.isNotBlank() } ?: return@forEach
            val md5 = extractMd5FromUrl(src) ?: return@forEach
            if (!map.containsKey(md5)) {
                map[md5] = src
            }
        }
        return map
    }

    // ===== Book details parsing =====

    private fun parseBookDetails(document: Document, md5: String?, bookId: String?, pageUrl: String): AnnasBookDetails {
        // Try JSON-LD structured data first (new site has this)
        val jsonLd = extractJsonLdBook(document)
        if (jsonLd != null) {
            return parseBookDetailsFromJsonLd(jsonLd, document, md5, bookId, pageUrl)
        }

        // Fall back to HTML scraping (old site)
        return parseBookDetailsFromHtml(document, md5, bookId, pageUrl)
    }

    /**
     * Extract JSON-LD Book schema from the page.
     * New site includes: <script type="application/ld+json">{"@type":"Book",...}</script>
     */
    private fun extractJsonLdBook(document: Document): String? {
        val scripts = document.select("script[type=application/ld+json]")
        for (script in scripts) {
            val content = script.data()
            if (content.contains("\"@type\":\"Book\"") || content.contains("\"@type\": \"Book\"")) {
                return content
            }
        }
        return null
    }

    /**
     * Parse book details from JSON-LD structured data (new site).
     */
    private fun parseBookDetailsFromJsonLd(
        jsonLd: String,
        document: Document,
        md5: String?,
        bookId: String?,
        pageUrl: String
    ): AnnasBookDetails {
        // Simple JSON parsing without a JSON library (the extension doesn't depend on one
        // for this — we use regex to extract fields from the flat JSON-LD object)
        val title = extractJsonField(jsonLd, "name") ?: "Unknown Title"
        val author = extractJsonField(jsonLd, "author")
        val publisher = extractJsonField(jsonLd, "publisher")
        val description = extractJsonField(jsonLd, "description")
        val coverUrl = extractJsonField(jsonLd, "image")
        val format = extractJsonField(jsonLd, "bookFormat")?.lowercase()
        val language = extractJsonField(jsonLd, "inLanguage")?.lowercase()
        val year = extractJsonField(jsonLd, "datePublished")
        val isbn = extractJsonField(jsonLd, "isbn")

        // Extract download links from the HTML (new site shows them even if login-required)
        val downloadLinks = extractDownloadLinksNew(document, pageUrl)

        return AnnasBookDetails(
            title = title,
            author = author?.takeIf { it.isNotBlank() },
            description = description?.takeIf { it.isNotBlank() && it.length > 20 },
            coverUrl = coverUrl,
            md5 = md5,
            bookId = bookId,
            format = format ?: "epub",
            filesize = null,
            language = language,
            publisher = publisher,
            year = year,
            downloadLinks = downloadLinks
        )
    }

    /**
     * Extract a string field value from a flat JSON-LD object.
     * Handles both "key": "value" and "key": number patterns.
     */
    private fun extractJsonField(json: String, field: String): String? {
        // Try string value: "field": "value"
        val stringPattern = Regex("\"$field\"\\s*:\\s*\"([^\"]+)\"")
        stringPattern.find(json)?.let { return it.groupValues[1] }

        // Try numeric value: "field": 1234
        val numberPattern = Regex("\"$field\"\\s*:\\s*(\\d+)")
        numberPattern.find(json)?.let { return it.groupValues[1] }

        return null
    }

    /**
     * Parse book details from HTML (old site format).
     */
    private fun parseBookDetailsFromHtml(document: Document, md5: String?, bookId: String?, pageUrl: String): AnnasBookDetails {
        val title = document.selectFirst("div.text-violet-900")?.attr("data-content")?.trim()
            ?: document.selectFirst("a.js-vim-focus")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: "Unknown Title"

        val author = document.selectFirst("div.text-amber-900")?.attr("data-content")?.trim()
            ?: document.selectFirst("a:has(span[class*=user-edit])")?.text()?.trim()

        val description = document.selectFirst("div.js-md5-top-box-description")?.let { descContainer ->
            val labelDivs = descContainer.select("div.text-xs.text-gray-500")
            val descLabel = labelDivs.firstOrNull {
                val text = it.text().trim().lowercase()
                text == "description" || text == "summary"
            }
            descLabel?.nextElementSibling()?.text()?.trim()
        }?.let { desc ->
            if (desc.isBlank()) return@let null
            val metadataPatterns = listOf(
                "Alternative filename", "Alternative title", "Alternative author",
                "Alternative publisher", "Alternative edition", "metadata comments",
                "date open sourced", "zlib/", "lgrsfic/", "lgli/", "lgrs/"
            )
            val isDate = desc.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))
            val isMetadata = metadataPatterns.any { desc.startsWith(it, ignoreCase = true) }
            val isTooShort = desc.length < 20
            when {
                isMetadata || isDate || isTooShort -> null
                else -> desc
            }
        }

        val coverImg = document.selectFirst("main img[src*=covers], main img[data-src*=covers]")
            ?: document.selectFirst("img[src*=covers], img[data-src*=covers]")
            ?: document.selectFirst("main img")
            ?: document.selectFirst("img")
        val coverUrl = coverImg?.let { img ->
            val src = img.attr("src").ifBlank { img.attr("data-src") }
            if (src.isNotBlank()) src else null
        }

        val fullText = document.text()
        val format = extractFormat(fullText) ?: "epub"
        val filesize = extractFilesize(fullText)
        val language = extractLanguage(fullText)
        val year = extractYear(fullText)
        val publisher = extractPublisher(fullText)

        val downloadLinks = extractDownloadLinksOld(document)

        return AnnasBookDetails(
            title = title,
            author = author?.takeIf { it.isNotBlank() },
            description = description?.takeIf { it.isNotBlank() },
            coverUrl = coverUrl,
            md5 = md5,
            bookId = bookId,
            format = format,
            filesize = filesize,
            language = language,
            publisher = publisher,
            year = year,
            downloadLinks = downloadLinks
        )
    }

    // ===== Download link extraction =====

    /**
     * Extract download links from the NEW site.
     * The new site requires login for downloads — all download links point to
     * /account. We return an empty list; the caller will show an appropriate
     * error message.
     */
    private fun extractDownloadLinksNew(document: Document, pageUrl: String): List<AnnasDownloadLink> {
        // The new site shows "Log in to access downloads" for all links.
        // No actual download URLs are available without authentication.
        // Return empty — the DownloadResolver will handle this with an error message.
        return emptyList()
    }

    /**
     * Extract download links from the OLD site.
     */
    private fun extractDownloadLinksOld(document: Document): List<AnnasDownloadLink> {
        var links = document.select("a.js-download-link").mapNotNull { parseDownloadLink(it) }

        if (links.isEmpty()) {
            links = document.select("a[href*='download']").mapNotNull { parseDownloadLink(it) }
        }

        val slowDownloadLinks = document.select("a[href*='slow_download']").mapNotNull { parseDownloadLink(it) }
        val partnerLinks = document.select("a[href*='libgen'], a[href*='z-lib'], a[href*='zlibrary']").mapNotNull { parseDownloadLink(it) }

        return (links + slowDownloadLinks + partnerLinks).distinctBy { it.url }
    }

    private fun parseDownloadLink(element: Element): AnnasDownloadLink? {
        val href = element.attr("href") ?: return null
        if (href.isBlank()) return null

        val url = href
        val label = element.text()?.trim()?.ifBlank { "Download" } ?: "Download"

        val type = when {
            href.contains("fast_download") -> DownloadLinkType.FAST_DOWNLOAD
            href.contains("slow_download") -> DownloadLinkType.SLOW_DOWNLOAD
            href.contains("ipfs") -> DownloadLinkType.IPFS
            DIRECT_DOWNLOAD_PATTERN.matches(url) -> DownloadLinkType.DIRECT
            href.contains("libgen") -> {
                if (href.contains("ads.php") || href.contains("file.php") ||
                    href.contains("get.php") || href.contains("/book/")) {
                    DownloadLinkType.PARTNER
                } else {
                    return null
                }
            }
            href.contains("z-lib") || href.contains("zlibrary") -> DownloadLinkType.PARTNER
            href.endsWith("/datasets") -> return null
            else -> DownloadLinkType.UNKNOWN
        }

        if (type == DownloadLinkType.FAST_DOWNLOAD) return null

        return AnnasDownloadLink(url = url, label = label, type = type)
    }

    // ===== Utility methods =====

    private fun fixUrl(url: String, baseUrl: String): String {
        val base = workingSearchBaseUrl ?: workingBaseUrl ?: baseUrl
        return when {
            url.startsWith("http") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$base$url"
            else -> "$base/$url"
        }
    }

    /**
     * Fetch HTML for book details/downloads — tries OLD domains first
     * (they have free downloads), then falls back to new domains.
     * The DDoSGuardInterceptor in the app handles the JS challenge on old domains.
     */
    private suspend fun fetchHtmlWithFallback(path: String): Pair<String, String> {
        // Try cached working domain first
        val cached = workingBaseUrl
        if (cached != null) {
            try {
                val html = fetchHtml(cached + path, client)
                return Pair(html, cached)
            } catch (e: Exception) {
                workingBaseUrl = null
            }
        }

        // Try OLD domains first (free downloads, DDoS-Guard handled by interceptor),
        // then NEW domains as fallback (search/metadata only, no downloads)
        var lastError: Exception? = null
        for (baseUrl in OLD_BASE_URLS + NEW_BASE_URLS) {
            try {
                val html = fetchHtml(baseUrl + path, client)
                workingBaseUrl = baseUrl
                return Pair(html, baseUrl)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IOException("All Anna's Archive domains failed: ${lastError?.message}", lastError)
    }

    /**
     * Fetch HTML for search — tries OLD domains first (same site, free downloads),
     * then falls back to NEW domains (reliable DNS, but login required for downloads).
     * Uses a separate cache so search domain preference doesn't affect download domain.
     */
    private suspend fun fetchHtmlForSearch(path: String): Pair<String, String> {
        // Try cached search domain first
        val cached = workingSearchBaseUrl
        if (cached != null) {
            try {
                val html = fetchHtml(cached + path, client)
                return Pair(html, cached)
            } catch (e: Exception) {
                workingSearchBaseUrl = null
            }
        }

        // Try OLD domains first, then NEW domains
        var lastError: Exception? = null
        for (baseUrl in OLD_BASE_URLS + NEW_BASE_URLS) {
            try {
                val html = fetchHtml(baseUrl + path, client)
                workingSearchBaseUrl = baseUrl
                return Pair(html, baseUrl)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IOException("All Anna's Archive domains failed: ${lastError?.message}", lastError)
    }

    private suspend fun fetchHtml(url: String, httpClient: OkHttpClient = client): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code} for $url")
                }
                response.body?.string() ?: throw IOException("Empty response body for $url")
            }
        } catch (e: Exception) {
            throw IOException("Failed to fetch $url: ${e.message}", e)
        }
    }

    private fun extractFilesize(text: String): String? {
        val regex = Regex("(\\d+(?:\\.\\d+)?)\\s*(KB|MB|GB)", RegexOption.IGNORE_CASE)
        return regex.find(text)?.value
    }

    private fun extractLanguage(text: String): String? {
        val langRegex = Regex("\\b(English|en|Spanish|es|French|fr|German|de|Italian|it|Portuguese|pt|Russian|ru|Chinese|zh|Japanese|ja|Korean|ko|Arabic|ar)\\b", RegexOption.IGNORE_CASE)
        return langRegex.find(text)?.value?.lowercase()
    }

    private fun extractYear(text: String): String? {
        val regex = Regex("\\b(19|20)\\d{2}\\b")
        return regex.find(text)?.value
    }

    private fun extractFormat(text: String): String? {
        val regex = Regex("\\b(epub|pdf|mobi|azw3|fb2|djvu|txt|lrf)\\b", RegexOption.IGNORE_CASE)
        return regex.find(text)?.value?.lowercase()
    }

    private fun extractPublisher(text: String): String? {
        val regex = Regex("Publisher:?\\s*(.+?)(?:\\s{2,}|$)", RegexOption.IGNORE_CASE)
        return regex.find(text)?.groupValues?.get(1)?.trim()
    }
}
