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
 * Uses HTML scraping for search and book details retrieval.
 */
class AnnasArchiveApi(private val client: OkHttpClient) {

    companion object {
        private val BASE_URLS = listOf(
            "https://annas-archive.gl",
            "https://annas-archive.li",
            "https://annas-archive.gs",
            "https://annas-archive.vg",
            "https://annas-archive.org",
            "https://annas-archive.gd",
            "https://annas-archive.pk",
            "https://annas-archive.se",
        )
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        private val DIRECT_DOWNLOAD_PATTERN =
            Regex(".*\\.(epub|pdf|mobi|azw3|fb2|djvu|txt)(\\?.*)?$", RegexOption.IGNORE_CASE)
    }

    @Volatile
    private var workingBaseUrl: String? = null

    /**
     * Fast-timeout client for domain discovery. Uses a short 8-second
     * connect timeout so we don't waste 30+ seconds on dead domains during
     * the initial search. Once a working domain is found, all subsequent
     * requests use the main [client] (which may have longer timeouts).
     */
    private val fastClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Search Anna's Archive for EPUB books matching [query].
     * Uses the HTML search page with ext=epub filter.
     */
    suspend fun search(query: String, page: Int = 1): List<AnnasBookResult> {
        val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
        val path = "/search?ext=epub&sort=&q=$encodedQuery&page=$page"

        val (html, baseUrl) = fetchHtmlWithFallback(path)
        // Anna's Archive wraps some content in HTML comments — unwrap them.
        // Using simple string replace is faster than regex (per nana project approach).
        val unwrapped = html.replace("<!--", "").replace("-->", "")
        val document = Jsoup.parse(unwrapped, baseUrl + path)

        return parseSearchResults(document)
    }

    /**
     * Incremental search: fetch the search page and emit results in batches
     * as they're parsed. Each emission contains the cumulative list of results
     * found so far, so the caller can replace its list with each emission.
     *
     * The HTML is fetched once, then parsing happens in batches of [batchSize]
     * items. This lets the UI show results progressively without waiting for
     * the full page to be parsed.
     *
     * @param query Search query string
     * @param page Page number (1-indexed)
     * @param batchSize Number of results to parse before each emission (default 5)
     * @return Flow emitting cumulative lists of search results
     */
    fun searchIncremental(query: String, page: Int = 1, batchSize: Int = 5): kotlinx.coroutines.flow.Flow<List<AnnasBookResult>> = kotlinx.coroutines.flow.flow {
        val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
        val path = "/search?ext=epub&sort=&q=$encodedQuery&page=$page"

        val (html, baseUrl) = fetchHtmlWithFallback(path)
        val unwrapped = html.replace("<!--", "").replace("-->", "")
        val document = Jsoup.parse(unwrapped, baseUrl + path)

        // Parse incrementally — emit batches as we go
        val allResults = parseSearchResultsIncremental(document, batchSize) { batch ->
            emit(batch)
        }
        // Only emit the final batch if it wasn't already emitted by the parser
        // (i.e., the last batch was partial and smaller than batchSize)
        val lastBatchSize = allResults.size % batchSize
        if (lastBatchSize != 0 && allResults.isNotEmpty()) {
            emit(allResults)
        }
    }

    /**
     * Incremental search with callback: fetches the search page and parses
     * results in batches, calling [onBatch] with the cumulative list after
     * each batch. Returns the final complete list.
     *
     * This is the callback-based version used by extensions that need to
     * forward batches to the app without using Flow directly.
     *
     * @param query Search query string
     * @param page Page number (1-indexed)
     * @param batchSize Number of results to parse before each callback (default 5)
     * @param onBatch Callback receiving the cumulative list of results after each batch
     * @return The final complete list of search results
     */
    suspend fun searchIncrementalWithCallback(
        query: String,
        page: Int = 1,
        batchSize: Int = 5,
        onBatch: (List<AnnasBookResult>) -> Unit,
    ): List<AnnasBookResult> {
        val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
        val path = "/search?ext=epub&sort=&q=$encodedQuery&page=$page"

        val (html, baseUrl) = fetchHtmlWithFallback(path)
        val unwrapped = html.replace("<!--", "").replace("-->", "")
        val document = Jsoup.parse(unwrapped, baseUrl + path)

        val allResults = parseSearchResultsIncremental(document, batchSize) { batch ->
            onBatch(batch)
        }
        // Only emit the final batch if it wasn't already emitted by the parser
        // (i.e., the last batch was partial and smaller than batchSize)
        val lastBatchSize = allResults.size % batchSize
        if (lastBatchSize != 0 && allResults.isNotEmpty()) {
            onBatch(allResults)
        }
        return allResults
    }

    /**
     * Browse newest EPUB books (no search query, sorted by newest).
     */
    suspend fun searchNewest(page: Int = 1): List<AnnasBookResult> {
        val path = "/search?ext=epub&sort=newest&page=$page"

        val (html, baseUrl) = fetchHtmlWithFallback(path)
        val unwrapped = html.replace("<!--", "").replace("-->", "")
        val document = Jsoup.parse(unwrapped, baseUrl + path)

        return parseSearchResults(document)
    }

    /**
     * Get detailed book information from the book page at /md5/{md5}.
     */
    suspend fun getBookDetails(md5: String): AnnasBookDetails {
        val path = "/md5/$md5"
        val (html, baseUrl) = fetchHtmlWithFallback(path)
        // Unwrap HTML comments
        val unwrapped = html.replace(Regex("<!--([\\W\\w]*?)-->")) { it.groupValues[1] }
        val url = baseUrl + path
        val document = Jsoup.parse(unwrapped, url)

        return parseBookDetails(document, md5, url)
    }

    /**
     * Get book details by full URL (e.g., https://annas-archive.org/md5/abc123).
     */
    suspend fun getBookDetailsByUrl(bookUrl: String): AnnasBookDetails {
        val md5 = extractMd5FromUrl(bookUrl)
            ?: throw IOException("Cannot extract MD5 from URL: $bookUrl")
        return getBookDetails(md5)
    }

    /**
     * Extract MD5 hash from an Anna's Archive URL.
     * URLs look like: https://annas-archive.org/md5/{md5}
     */
    fun extractMd5FromUrl(url: String): String? {
        val regex = Regex("/md5/([a-fA-F0-9]+)")
        return regex.find(url)?.groupValues?.get(1)
    }

    // ===== Private parsing methods =====

    private fun parseSearchResults(document: Document): List<AnnasBookResult> {
        // Anna's Archive renders each result's cover in a *sibling* column of
        // the same row as the title link, so a pure ancestor scan (parents())
        // can miss it. We therefore attach covers three ways, most-to-least
        // reliable:
        //   1. positional: cover images appear in the same DOM order as the
        //      title links, so zip them by index,
        //   2. md5 map: a page-wide md5 -> coverUrl map,
        //   3. ancestor scan: the original parents() fallback.
        val coverByMd5 = buildCoverMap(document)
        val orderedCovers = document.select("img[src*=covers], img[data-src*=covers]")
            .mapNotNull { img ->
                (img.attr("src").ifBlank { img.attr("data-src") })
                    .takeIf { it.isNotBlank() }?.let { fixCoverUrl(it) }
            }

        val titleLinks: List<Element> = document.select("a.js-vim-focus")
            .toList()
            .filter { it.attr("href").contains("/md5/") }
            .distinctBy { it.attr("href") }

        val links = if (titleLinks.isNotEmpty()) {
            titleLinks
        } else {
            // Fallback: any anchor with /md5/ href that has text content
            document.select("a[href*='/md5/']")
                .toList()
                .filter { element ->
                    val href = element.attr("href")
                    href.matches(Regex(".*/md5/[a-fA-F0-9]+$")) &&
                        element.text().isNotBlank()
                }
                .distinctBy { it.attr("href") }
        }

        // Limit to first 25 results for faster parsing and display.
        // Anna's Archive returns 50 results per page, but most users only
        // look at the first few. This cuts parsing time in half.
        val maxResults = 25
        val limitedLinks = if (links.size > maxResults) links.take(maxResults) else links

        return limitedLinks.mapIndexedNotNull { index, element ->
            val positionalCover = orderedCovers.getOrNull(index)
            if (titleLinks.isNotEmpty()) {
                parseSearchResultItemNew(element, document, positionalCover, coverByMd5)
            } else {
                parseSearchResultItem(element, positionalCover, coverByMd5)
            }
        }
    }

    /**
     * Parse search results incrementally, calling [onBatch] with the cumulative
     * list after every [batchSize] items are parsed. Returns the full list.
     *
     * This is used by [searchIncremental] to emit results in batches via a Flow,
     * so the UI can display results progressively without waiting for all items
     * to be parsed.
     */
    private suspend fun parseSearchResultsIncremental(
        document: Document,
        batchSize: Int,
        onBatch: suspend (List<AnnasBookResult>) -> Unit,
    ): List<AnnasBookResult> {
        val coverByMd5 = buildCoverMap(document)
        val orderedCovers = document.select("img[src*=covers], img[data-src*=covers]")
            .mapNotNull { img ->
                (img.attr("src").ifBlank { img.attr("data-src") })
                    .takeIf { it.isNotBlank() }?.let { fixCoverUrl(it) }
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

        val results = mutableListOf<AnnasBookResult>()
        for ((index, element) in limitedLinks.withIndex()) {
            val positionalCover = orderedCovers.getOrNull(index)
            val result = if (titleLinks.isNotEmpty()) {
                parseSearchResultItemNew(element, document, positionalCover, coverByMd5)
            } else {
                parseSearchResultItem(element, positionalCover, coverByMd5)
            }
            if (result != null) {
                results.add(result)
                // Emit a batch every batchSize items
                if (results.size % batchSize == 0) {
                    onBatch(results.toList())
                }
            }
        }
        return results.toList()
    }

    /**
     * Collect every cover image on the search page and map it by the book md5
     * found in the image URL. Used to attach covers that live in a sibling
     * column rather than an ancestor of the title link.
     */
    private fun buildCoverMap(document: Document): Map<String, String> {
        val map = mutableMapOf<String, String>()
        document.select("img[src*=covers], img[data-src*=covers]").forEach { img ->
            val src = (img.attr("src").ifBlank { img.attr("data-src") })
                .takeIf { it.isNotBlank() } ?: return@forEach
            val md5 = extractMd5FromUrl(src) ?: return@forEach
            if (!map.containsKey(md5)) {
                map[md5] = fixCoverUrl(src)
            }
        }
        return map
    }

    private fun parseSearchResultItem(element: Element, positionalCover: String?, coverByMd5: Map<String, String>): AnnasBookResult? {
        val href = element.attr("href") ?: return null
        val md5 = extractMd5FromUrl(href) ?: return null

        val title = element.text()?.trim() ?: return null
        if (title.isBlank() || title.length < 2) return null

        // 1) positional, 2) md5 map, 3) ancestor scan fallback.
        val coverUrl = positionalCover
            ?: coverByMd5[md5]
            ?: run {
                val coverImg = element.parents().firstNotNullOfOrNull { p ->
                    p.selectFirst("img[src*=covers], img[data-src*=covers]")
                } ?: element.parents().firstNotNullOfOrNull { p -> p.selectFirst("img") }
                coverImg?.let { img ->
                    val src = img.attr("src").ifBlank { img.attr("data-src") }
                    if (src.isNotBlank()) fixCoverUrl(src) else null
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
            coverUrl = coverUrl,
            filesize = filesize,
            format = format,
            language = language,
            year = year,
            url = fixUrl(href)
        )
    }

    private fun parseSearchResultItemNew(element: Element, document: Document, positionalCover: String?, coverByMd5: Map<String, String>): AnnasBookResult? {
        val href = element.attr("href") ?: return null
        val md5 = extractMd5FromUrl(href) ?: return null

        val title = element.text()?.trim() ?: return null
        if (title.isBlank() || title.length < 2) return null

        // The cover image lives in a sibling column within the same row container
        // (div.flex). The ancestor scan searches all descendants of each parent,
        // so it will find the cover img even though it's in a sibling element.
        // Priority: 1) ancestor scan (most reliable — finds cover in same row),
        //            2) md5 map, 3) positional (fragile — breaks if covers missing).
        val coverUrl = run {
            // 1) Ancestor scan: find the row container (div.flex) and get its cover img
            val coverImg = element.parents().firstNotNullOfOrNull { parent ->
                if (parent.className().contains("flex")) {
                    parent.selectFirst("img[src*=covers], img[data-src*=covers]")
                        ?: parent.selectFirst("img")
                } else null
            }
            coverImg?.let { img ->
                val src = img.attr("src").ifBlank { img.attr("data-src") }
                if (src.isNotBlank()) fixCoverUrl(src) else null
            }
        } ?: coverByMd5[md5] ?: positionalCover

        // The content column (div.flex.flex-col) holds the title, author, publisher and
        // file info, but NOT the cover image, which lives in a sibling column.
        val container = element.parents().firstOrNull { it.className().contains("flex") }

        // Author: find anchor with icon-[mdi--user-edit] span
        val author = container?.selectFirst("a:has(span[class*=user-edit])")?.text()?.trim()

        // Publisher/year: find anchor with icon-[mdi--company] span
        val pubInfo = container?.selectFirst("a:has(span[class*=company])")?.text()?.trim()

        // File info: find div with font-mono class
        val fileinfo = container?.selectFirst("div.font-mono")?.text()?.trim()

        val format = "epub"
        val filesize = extractFilesize(fileinfo ?: "")
        val language = extractLanguage(fileinfo ?: "")
        val year = extractYear(pubInfo ?: fileinfo ?: "")

        return AnnasBookResult(
            title = title,
            author = author?.takeIf { it.isNotBlank() },
            md5 = md5,
            coverUrl = coverUrl,
            filesize = filesize,
            format = format,
            language = language,
            year = year,
            url = fixUrl(href)
        )
    }

    private fun parseBookDetails(document: Document, md5: String, pageUrl: String): AnnasBookDetails {
        // Title: first data-content attribute on font-bold text-violet-900 div
        val title = document.selectFirst("div.text-violet-900")?.attr("data-content")?.trim()
            ?: document.selectFirst("a.js-vim-focus")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: "Unknown Title"

        // Author: data-content on font-bold text-amber-900 div, or anchor with user-edit icon
        val author = document.selectFirst("div.text-amber-900")?.attr("data-content")?.trim()
            ?: document.selectFirst("a:has(span[class*=user-edit])")?.text()?.trim()

        // Description: find the div that immediately follows the "description" label
        // inside js-md5-top-box-description container.
        // IMPORTANT: Only return content from a label that says "description" or "summary".
        // Do NOT fall back to the first content div if no description label is found,
        // because that would grab "Alternative filename", "date open sourced", etc.
        val description = document.selectFirst("div.js-md5-top-box-description")?.let { descContainer ->
            val labelDivs = descContainer.select("div.text-xs.text-gray-500")
            // Look for a label that says "description" or "summary"
            val descLabel = labelDivs.firstOrNull {
                val text = it.text().trim().lowercase()
                text == "description" || text == "summary"
            }
            if (descLabel != null) {
                // The next sibling div.mb-1 contains the actual description text
                descLabel.nextElementSibling()?.text()?.trim()
            } else {
                // No description/summary label found — return null instead of
                // grabbing the wrong field (date, filename, etc.)
                null
            }
        }?.let { desc ->
            // Filter out known metadata patterns that might leak through
            if (desc.isBlank()) return@let null
            val metadataPatterns = listOf(
                "Alternative filename", "Alternative title", "Alternative author",
                "Alternative publisher", "Alternative edition", "metadata comments",
                "date open sourced", "zlib/", "lgrsfic/", "lgli/", "lgrs/"
            )
            // Also filter out pure dates (YYYY-MM-DD) and very short strings
            val isDate = desc.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))
            val isMetadata = metadataPatterns.any { desc.startsWith(it, ignoreCase = true) }
            val isTooShort = desc.length < 20
            when {
                isMetadata || isDate || isTooShort -> null
                else -> desc
            }
        }

        val coverImg =
            document.selectFirst("main img[src*=covers], main img[data-src*=covers]")
                ?: document.selectFirst("img[src*=covers], img[data-src*=covers]")
                ?: document.selectFirst("main img")
                ?: document.selectFirst("img")
        val coverUrl = coverImg?.let { img ->
            val src = img.attr("src").ifBlank { img.attr("data-src") }
            if (src.isNotBlank()) fixCoverUrl(src) else null
        }

        // Extract metadata from the page text
        val fullText = document.text()
        val format = extractFormat(fullText) ?: "epub"
        val filesize = extractFilesize(fullText)
        val language = extractLanguage(fullText)
        val year = extractYear(fullText)
        val publisher = extractPublisher(fullText)

        // Extract download links
        val downloadLinks = extractDownloadLinks(document)

        return AnnasBookDetails(
            title = title,
            author = author?.takeIf { it.isNotBlank() },
            description = description?.takeIf { it.isNotBlank() },
            coverUrl = coverUrl,
            md5 = md5,
            format = format,
            filesize = filesize,
            language = language,
            publisher = publisher,
            year = year,
            downloadLinks = downloadLinks
        )
    }

    private fun extractDownloadLinks(document: Document): List<AnnasDownloadLink> {
        // Try QuickNovel's selector first: ul.mb-4 > li > a.js-download-link
        var links = document.select("a.js-download-link").mapNotNull { element ->
            parseDownloadLink(element)
        }

        // Fallback: any anchor with download-related href
        if (links.isEmpty()) {
            links = document.select("a[href*='download']").mapNotNull { element ->
                parseDownloadLink(element)
            }
        }

        // Also look for slow_download links specifically
        val slowDownloadLinks = document.select("a[href*='slow_download']").mapNotNull { element ->
            parseDownloadLink(element)
        }

        // Extract external partner links (libgen.li, z-lib, etc.)
        val partnerLinks = document.select("a[href*='libgen'], a[href*='z-lib'], a[href*='zlibrary']").mapNotNull { element ->
            parseDownloadLink(element)
        }

        // Merge and deduplicate by URL
        return (links + slowDownloadLinks + partnerLinks).distinctBy { it.url }
    }

    private fun parseDownloadLink(element: Element): AnnasDownloadLink? {
        val href = element.attr("href") ?: return null
        if (href.isBlank()) return null

        val url = fixUrl(href)
        val label = element.text()?.trim()?.ifBlank { "Download" } ?: "Download"

        val type = when {
            href.contains("fast_download") -> DownloadLinkType.FAST_DOWNLOAD
            href.contains("slow_download") -> DownloadLinkType.SLOW_DOWNLOAD
            href.contains("ipfs") -> DownloadLinkType.IPFS
            DIRECT_DOWNLOAD_PATTERN.matches(url) -> DownloadLinkType.DIRECT
            href.contains("libgen") -> {
                // Only keep actual download page links, skip biblioservice, index, etc.
                if (href.contains("ads.php") || href.contains("file.php") ||
                    href.contains("get.php") || href.contains("/book/")) {
                    DownloadLinkType.PARTNER
                } else {
                    return null
                }
            }
            href.contains("z-lib") || href.contains("zlibrary") -> DownloadLinkType.PARTNER
            href.endsWith("/datasets") -> return null // Skip non-download links
            else -> DownloadLinkType.UNKNOWN
        }

        // Skip member-only fast_download links
        if (type == DownloadLinkType.FAST_DOWNLOAD) return null

        return AnnasDownloadLink(url = url, label = label, type = type)
    }

    // ===== Utility methods =====

    private fun fixUrl(url: String): String {
        val base = workingBaseUrl ?: BASE_URLS.first()
        return when {
            url.startsWith("http") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$base$url"
            else -> "$base/$url"
        }
    }

    private fun fixCoverUrl(url: String): String {
        // Cover images are served from covers.z-lib.sk, which is the only host that
        // currently returns a valid certificate and the actual image. Do NOT rewrite
        // to covers.z-lib.org: its certificate has a hostname mismatch and the request
        // fails, so covers would never load.
        return url
    }

    private suspend fun fetchHtmlWithFallback(path: String): Pair<String, String> {
        // Try cached working domain first — this is fast because it skips
        // the domain discovery phase on subsequent requests.
        val cached = workingBaseUrl
        if (cached != null) {
            try {
                val html = fetchHtml(cached + path, client)
                return Pair(html, cached)
            } catch (e: Exception) {
                // Cached domain failed, clear cache and try all
                workingBaseUrl = null
            }
        }

        // Domain discovery: try all domains with a SHORT timeout (fastClient)
        // so we don't waste 30+ seconds on dead/slow domains. The first domain
        // that responds is cached for all subsequent requests.
        var lastError: Exception? = null
        for (baseUrl in BASE_URLS) {
            try {
                val html = fetchHtml(baseUrl + path, fastClient)
                workingBaseUrl = baseUrl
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
        // Look for language codes or common language names
        val langRegex = Regex("\\b(English|en|Spanish|es|French|fr|German|de|Italian|it|Portuguese|pt|Russian|ru|Chinese|zh|Japanese|ja|Korean|ko|Arabic|ar)\\b", RegexOption.IGNORE_CASE)
        return langRegex.find(text)?.value?.lowercase()
    }

    private fun extractYear(text: String): String? {
        val regex = Regex("\\b(19|20)\\d{2}\\b")
        return regex.find(text)?.value
    }

    private fun extractFormat(text: String): String? {
        val regex = Regex("\\b(epub|pdf|mobi|azw3|fb2|djvu|txt)\\b", RegexOption.IGNORE_CASE)
        return regex.find(text)?.value?.lowercase()
    }

    private fun extractPublisher(text: String): String? {
        val regex = Regex("Publisher:?\\s*(.+?)(?:\\s{2,}|$)", RegexOption.IGNORE_CASE)
        return regex.find(text)?.groupValues?.get(1)?.trim()
    }
}
