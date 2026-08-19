package yokai.extension.novel.en.annasarchive

import yokai.extension.novel.en.annasarchive.api.AnnasArchiveApi
import yokai.extension.novel.en.annasarchive.download.DownloadResolver
import yokai.extension.novel.en.annasarchive.download.EpubContentExtractor
import yokai.extension.novel.lib.*
import okhttp3.Headers
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Anna's Archive novel source for Miko.
 *
 * Anna's Archive is a shadow library that aggregates books from multiple sources.
 * This source treats each book as a "novel" with one chapter per EPUB spine page.
 * When the user opens the book detail page, the EPUB is downloaded and cached
 * so the chapter list (one per spine page) can be extracted. Each chapter URL
 * encodes the page index as a fragment: `bookUrl#page=N`.
 *
 * For non-EPUB formats (PDF, MOBI, AZW3), falls back to a single chapter.
 *
 * Search filters to EPUB format only via the ext=epub URL parameter.
 * Download flow: try direct links first, fall back to slow_download via WebViewResolver.
 * Content extraction: downloads EPUB and extracts individual XHTML spine pages.
 *
 * Source ID: 6400 (Multi-language sources range)
 */
class AnnasArchive : NovelSource() {

    override val id: Long = 6400L
    override val name: String = "Anna's Archive"
    override val baseUrl: String = "https://annas-archive.gl"
    override val lang: String = "all"
    override val hasMainPage: Boolean = false
    override val isNsfw: Boolean = false
    override val versionName: String = "2.0.0"
    override val versionCode: Int = 21
    override val rateLimitMs: Long = 500L

    /**
     * Covers are served from a different host (covers.z-lib.sk) than [baseUrl].
     * Anna's Archive requires a Referer (and a browser User-Agent) on that host,
     * otherwise the cover request is rejected and covers never load in the app.
     * The default User-Agent is provided by the base implementation.
     */
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", baseUrl)

    private val api by lazy { AnnasArchiveApi(client) }
    private val downloadResolver = DownloadResolver()
    private val epubExtractor = EpubContentExtractor()

    /** Cache directory for downloaded EPUBs, keyed by URL hash. */
    private val epubCacheDir: File by lazy {
        File(System.getProperty("java.io.tmpdir"), "annasarchive_epub_cache").also { it.mkdirs() }
    }

    /** Max age for cached EPUBs (24 hours). */
    private val CACHE_TTL_MS = 24 * 60 * 60 * 1000L

    override fun getCapabilities(): SourceCapabilities = SourceCapabilities(
        supportsSearch = true,
        supportedSorts = listOf("newest"),
        supportsSortDirection = false,
        supportsAuthorFilter = false,
        supportsComments = false
    )

    override suspend fun search(query: String, page: Int): List<NovelSearchResult> {
        val results = api.search(query, page)

        return results.map { book ->
            NovelSearchResult(
                title = book.title,
                url = book.url,
                coverUrl = book.coverUrl,
                author = book.author
            )
        }
    }

    /**
     * Incremental search: emits results in batches of 5 as they're parsed
     * from the search page HTML. This lets the UI display results progressively
     * without waiting for all 25 results to be parsed.
     */
    override val supportsIncrementalSearch: Boolean = true

    override suspend fun searchIncremental(
        query: String,
        page: Int,
        onBatch: (List<NovelSearchResult>) -> Unit,
    ): List<NovelSearchResult> {
        val allResults = mutableListOf<NovelSearchResult>()
        api.searchIncrementalWithCallback(query, page, batchSize = 5) { batch ->
            val mapped = batch.map { book ->
                NovelSearchResult(
                    title = book.title,
                    url = book.url,
                    coverUrl = book.coverUrl,
                    author = book.author
                )
            }
            allResults.clear()
            allResults.addAll(mapped)
            onBatch(allResults.toList())
        }
        return allResults
    }

    override suspend fun getNovelDetails(url: String): NovelDetails {
        val details = api.getBookDetailsByUrl(url)

        return NovelDetails(
            url = url,
            title = details.title,
            author = details.author,
            coverUrl = details.coverUrl,
            description = details.description,
            genres = listOfNotNull(details.format, details.language, details.year)
                .map { it.toString() },
            tags = listOfNotNull(details.publisher).map { it.toString() },
            status = NovelStatus.COMPLETED
        )
    }

    /**
     * Download the EPUB and return one chapter per spine page.
     *
     * The EPUB is downloaded to a cache directory so [getChapterContent] can
     * extract individual pages without re-downloading. Chapter URLs encode the
     * page index as a fragment: `bookUrl#page=N`.
     *
     * For non-EPUB formats, falls back to a single chapter named after the book.
     */
    override suspend fun getChapterList(novelUrl: String): List<NovelChapter> {
        android.util.Log.i("AnnasArchive", "getChapterList: url=$novelUrl")

        // Try cached EPUB FIRST — no network needed for already-downloaded books.
        // This is critical for offline access: when Anna's Archive is down
        // (DDoS-Guard, domain seizure, etc.), users must still be able to
        // read books they already downloaded.
        val cachedEpub = getCachedEpub(novelUrl)
        if (cachedEpub != null && epubExtractor.isValidEpub(cachedEpub)) {
            android.util.Log.i("AnnasArchive", "getChapterList: using cached EPUB (offline-safe)")
            val pages = try {
                epubExtractor.extractPages(cachedEpub)
            } catch (e: Exception) {
                android.util.Log.e("AnnasArchive", "getChapterList: cached extractPages failed", e)
                null
            }
            if (pages != null && pages.size > 1) {
                return pages.map { page ->
                    NovelChapter(
                        name = page.title,
                        url = "${novelUrl}#page=${page.index}",
                        chapterNumber = (page.index + 1).toFloat(),
                    )
                }
            }
            // Cached EPUB has issues — fall through to network fetch
        }

        // Network path: fetch book details and download EPUB
        val details = api.getBookDetailsByUrl(novelUrl)
        android.util.Log.i("AnnasArchive", "getChapterList: title='${details.title}', format=${details.format}, downloadLinks=${details.downloadLinks.size}")

        // Download and cache the EPUB
        val epubFile = downloadAndCacheEpub(novelUrl, details)
        android.util.Log.i("AnnasArchive", "getChapterList: epubFile=$epubFile, valid=${epubFile?.let { epubExtractor.isValidEpub(it) }}")

        // If we got a valid EPUB, split into chapters by spine page
        if (epubFile != null && epubExtractor.isValidEpub(epubFile)) {
            val pages = try {
                epubExtractor.extractPages(epubFile)
            } catch (e: Exception) {
                android.util.Log.e("AnnasArchive", "getChapterList: extractPages failed", e)
                null
            }

            android.util.Log.i("AnnasArchive", "getChapterList: pages=${pages?.size}")

            if (pages != null && pages.size > 1) {
                // One chapter per spine page
                return pages.map { page ->
                    NovelChapter(
                        name = page.title,
                        url = "${novelUrl}#page=${page.index}",
                        chapterNumber = (page.index + 1).toFloat(),
                    )
                }
            }
        }

        // Fallback: single chapter (non-EPUB, single-page EPUB, or extraction error)
        android.util.Log.w("AnnasArchive", "getChapterList: falling back to single chapter")
        return listOf(
            NovelChapter(
                name = details.title,
                url = novelUrl,
                chapterNumber = 1f
            )
        )
    }

    /**
     * Extract a single page's content from the cached EPUB.
     *
     * If the chapter URL contains a `#page=N` fragment, extract that specific
     * page from the cached EPUB. Otherwise (fallback single-chapter mode),
     * extract all content as before.
     */
    override suspend fun getChapterContent(chapterUrl: String): String {
        // Parse page index from URL fragment
        val pageIdx = parsePageIndex(chapterUrl)
        val bookUrl = stripFragment(chapterUrl)

        // Try cached EPUB FIRST — no network needed for already-downloaded books.
        // This is critical for offline access: when Anna's Archive is down,
        // users must still be able to read books they already downloaded.
        val cachedEpub = getCachedEpub(bookUrl)
        if (cachedEpub != null && epubExtractor.isValidEpub(cachedEpub)) {
            return if (pageIdx != null) {
                epubExtractor.extractPageContent(cachedEpub, pageIdx)
            } else {
                epubExtractor.extractContent(cachedEpub)
            }
        }

        // Cache miss — need network to fetch details and download
        val details = api.getBookDetailsByUrl(bookUrl)
        val epubFile = downloadAndCacheEpub(bookUrl, details)

        if (epubFile == null || !epubExtractor.isValidEpub(epubFile)) {
            // If no download links, the new site requires login — show helpful error
            if (details.downloadLinks.isEmpty()) {
                throw IOException(
                    "Anna's Archive downloads require the old domains (annas-archive.gl/.pk/.gd) " +
                    "which are blocked by some VPN/DNS providers. " +
                    "Enable DoH in Miko Settings → Network → DoH provider → Google, " +
                    "or disable your VPN, then try again."
                )
            }
            // Non-EPUB fallback: download and handle as before
            val tempDir = File(System.getProperty("java.io.tmpdir"), "annasarchive")
            tempDir.mkdirs()
            val downloadedFile = downloadResolver.download(
                details = details,
                client = client,
                webViewResolver = webViewResolver,
                tempDir = tempDir
            )
            val content = try {
                if (epubExtractor.isValidEpub(downloadedFile)) {
                    if (pageIdx != null) {
                        epubExtractor.extractPageContent(downloadedFile, pageIdx)
                    } else {
                        epubExtractor.extractContent(downloadedFile)
                    }
                } else {
                    handleNonEpubFormat(downloadedFile)
                }
            } finally {
                downloadedFile.delete()
            }
            return content
        }

        // Extract the specific page from the freshly downloaded EPUB
        return if (pageIdx != null) {
            epubExtractor.extractPageContent(epubFile, pageIdx)
        } else {
            epubExtractor.extractContent(epubFile)
        }
    }

    /**
     * Download the EPUB for a book and cache it.
     * Returns null if the download fails or the file is not a valid EPUB.
     */
    private suspend fun downloadAndCacheEpub(
        bookUrl: String,
        details: yokai.extension.novel.en.annasarchive.model.AnnasBookDetails,
    ): File? {
        // The new Anna's Archive site (annas-archive.is/.sh/.mx) requires login
        // for all downloads. If there are no download links, we can't download.
        if (details.downloadLinks.isEmpty()) {
            android.util.Log.w("AnnasArchive", "downloadAndCacheEpub: no download links available (new site requires login)")
            return null
        }

        // Retry the download up to 3 times — Anna's Archive download servers
        // can be unreliable (rate limiting, temporary failures, corrupted transfers).
        val maxRetries = 3
        val tempDir = File(System.getProperty("java.io.tmpdir"), "annasarchive")
        tempDir.mkdirs()

        for (attempt in 1..maxRetries) {
            try {
                android.util.Log.i("AnnasArchive", "downloadAndCacheEpub: attempt $attempt/$maxRetries for url=$bookUrl")

                val downloadedFile = downloadResolver.download(
                    details = details,
                    client = client,
                    webViewResolver = webViewResolver,
                    tempDir = tempDir
                )
                android.util.Log.i("AnnasArchive", "downloadAndCacheEpub: downloaded file=${downloadedFile.name}, size=${downloadedFile.length()}, ext=${downloadedFile.extension}")

                if (!epubExtractor.isValidEpub(downloadedFile)) {
                    android.util.Log.w("AnnasArchive", "downloadAndCacheEpub: not a valid EPUB (attempt $attempt), cleaning up")
                    downloadedFile.delete()
                    if (attempt < maxRetries) {
                        // Brief delay before retry to avoid hammering the server
                        kotlinx.coroutines.delay(1000L * attempt)
                        continue
                    }
                    return null
                }

                // Move to cache
                val cacheFile = File(epubCacheDir, "${urlHash(bookUrl)}.epub")
                downloadedFile.copyTo(cacheFile, overwrite = true)
                downloadedFile.delete()
                android.util.Log.i("AnnasArchive", "downloadAndCacheEpub: cached to ${cacheFile.name}")
                return cacheFile
            } catch (e: Exception) {
                android.util.Log.e("AnnasArchive", "downloadAndCacheEpub: attempt $attempt failed", e)
                if (attempt < maxRetries) {
                    kotlinx.coroutines.delay(1000L * attempt)
                }
            }
        }
        android.util.Log.e("AnnasArchive", "downloadAndCacheEpub: all $maxRetries attempts failed")
        return null
    }

    /**
     * Get a cached EPUB file if it exists and is not expired.
     */
    private fun getCachedEpub(bookUrl: String): File? {
        val cacheFile = File(epubCacheDir, "${urlHash(bookUrl)}.epub")
        if (!cacheFile.exists()) return null
        val age = System.currentTimeMillis() - cacheFile.lastModified()
        if (age > CACHE_TTL_MS) {
            cacheFile.delete()
            return null
        }
        return cacheFile
    }

    /**
     * Parse the page index from a URL fragment (#page=N).
     * Returns null if no fragment is present.
     */
    private fun parsePageIndex(url: String): Int? {
        val fragment = url.substringAfter("#page=", "")
        return fragment.toIntOrNull()
    }

    /**
     * Strip the URL fragment, returning just the book URL.
     */
    private fun stripFragment(url: String): String {
        return url.substringBefore("#")
    }

    /**
     * Generate a hash for the URL to use as cache key.
     */
    private fun urlHash(url: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(url.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * Handle non-EPUB formats (PDF, MOBI, AZW3) with an informative message.
     */
    private fun handleNonEpubFormat(file: File): String {
        val ext = file.extension.lowercase()
        return when (ext) {
            "pdf" -> {
                "<p><strong>PDF format detected.</strong> " +
                "This book is in PDF format which is not yet supported " +
                "in the in-app reader. The file has been downloaded to: " +
                file.absolutePath + "</p>"
            }
            "mobi", "azw3" -> {
                "<p><strong>${ext.uppercase()} format detected.</strong> " +
                "This format is not yet supported in the in-app reader. " +
                "The file has been downloaded to: " +
                file.absolutePath + "</p>"
            }
            else -> {
                throw IOException("Downloaded file is not a valid EPUB or PDF. " +
                    "File size: ${file.length()} bytes. " +
                    "The download may have failed due to DDoS-Guard protection or " +
                    "membership requirements. Try again later.")
            }
        }
    }

    override suspend fun getLatestUpdates(page: Int): List<NovelSearchResult> {
        // Anna's Archive "latest" = newest EPUB books
        return api.searchNewest(page).map { book ->
            NovelSearchResult(
                title = book.title,
                url = book.url,
                coverUrl = book.coverUrl,
                author = book.author
            )
        }
    }

    override suspend fun getPopularNovels(page: Int): List<NovelSearchResult> {
        // Anna's Archive has no "popular" page — use newest as fallback
        return getLatestUpdates(page)
    }
}
