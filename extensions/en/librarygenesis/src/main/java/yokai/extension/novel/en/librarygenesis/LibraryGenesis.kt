package yokai.extension.novel.en.librarygenesis

import yokai.extension.novel.en.librarygenesis.api.LibraryGenesisApi
import yokai.extension.novel.en.librarygenesis.model.LibGenEdition
import yokai.extension.novel.lib.EpubContentExtractor
import yokai.extension.novel.lib.NovelChapter
import yokai.extension.novel.lib.NovelDetails
import yokai.extension.novel.lib.NovelSearchResult
import yokai.extension.novel.lib.NovelSource
import yokai.extension.novel.lib.NovelStatus
import yokai.extension.novel.lib.SourceCapabilities
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Library Genesis novel source for Miko — the Anna's Archive replacement.
 *
 * LibGen "Format 2" mirrors (libgen.li family) still serve the full
 * shadow-library catalog after Anna's Archive shut down on 2026-12-16.
 * Each book is treated as a "novel" with one chapter per EPUB spine
 * page; chapter URLs encode the page index as `editionUrl#page=N`,
 * exactly like the Anna's Archive source.
 *
 * Download flow: edition page → Files table md5 → get.php?md5 →
 * ads.php interstitial (key link) → get.php?md5&key → CDN file.
 * Content extraction reuses the shared [EpubContentExtractor] from
 * novel-extensions-lib. Non-EPUB formats fall back to a single chapter.
 *
 * Source ID: 6401 (Multi-language sources range)
 */
class LibraryGenesis : NovelSource() {

    override val id: Long = 6401L
    override val name: String = "Library Genesis"
    override val baseUrl: String = "https://libgen.li"
    override val lang: String = "all"
    override val hasMainPage: Boolean = false
    override val isNsfw: Boolean = true
    override val versionName: String = "1.0.1"
    override val versionCode: Int = 2
    override val rateLimitMs: Long = 1000L

    private val api by lazy { LibraryGenesisApi(client) }
    private val epubExtractor = EpubContentExtractor()

    /** Cache directory for downloaded EPUBs, keyed by URL hash. */
    private val epubCacheDir: File by lazy {
        File(System.getProperty("java.io.tmpdir"), "librarygenesis_epub_cache").also { it.mkdirs() }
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
        return api.search(query, page)
            .filter { it.extension.equals("epub", ignoreCase = true) || it.extension == null }
            .map { file ->
                NovelSearchResult(
                    title = file.title,
                    url = file.url,
                    coverUrl = file.coverUrl,
                    author = file.author
                )
            }
    }

    override val supportsIncrementalSearch: Boolean = true

    override suspend fun searchIncremental(
        query: String,
        page: Int,
        onBatch: (List<NovelSearchResult>) -> Unit,
    ): List<NovelSearchResult> {
        // LibGen returns the full result table in one response — emit once.
        val results = search(query, page)
        onBatch(results)
        return results
    }

    override suspend fun getNovelDetails(url: String): NovelDetails {
        val edition = api.getEdition(extractEditionId(url))

        return NovelDetails(
            url = url,
            title = edition.title,
            author = edition.author,
            coverUrl = edition.coverUrl,
            description = edition.description,
            genres = listOfNotNull(
                edition.language, edition.year, edition.series,
                edition.isbn?.let { "isbn:$it" },
            ).map { it.toString() },
            tags = edition.tags + listOfNotNull(edition.publisher).map { it.toString() },
            status = NovelStatus.COMPLETED
        )
    }

    /**
     * Download the EPUB and return one chapter per spine page.
     *
     * The EPUB is downloaded to a cache directory so [getChapterContent]
     * can extract individual pages without re-downloading. Chapter URLs
     * encode the page index as a fragment: `editionUrl#page=N`.
     *
     * For non-EPUB formats, falls back to a single chapter named after
     * the book.
     */
    override suspend fun getChapterList(novelUrl: String): List<NovelChapter> {
        // Try cached EPUB FIRST — no network needed for already-downloaded
        // books, so offline reading survives LibGen outages.
        val cachedEpub = getCachedEpub(novelUrl)
        if (cachedEpub != null && epubExtractor.isValidEpub(cachedEpub)) {
            val pages = try {
                epubExtractor.extractPages(cachedEpub)
            } catch (e: Exception) {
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

        val edition = api.getEdition(extractEditionId(novelUrl))
        val file = edition.file
            ?: return listOf(
                NovelChapter(
                    name = edition.title,
                    url = novelUrl,
                    chapterNumber = 1f
                )
            )

        // Download and cache the EPUB
        val epubFile = downloadAndCacheEpub(novelUrl, edition, file.md5)

        // If we got a valid EPUB, split into chapters by spine page
        if (epubFile != null && epubExtractor.isValidEpub(epubFile)) {
            val pages = try {
                epubExtractor.extractPages(epubFile)
            } catch (e: Exception) {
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
        }

        // Fallback: single chapter (non-EPUB, single-page EPUB, or extraction error)
        return listOf(
            NovelChapter(
                name = edition.title,
                url = novelUrl,
                chapterNumber = 1f
            )
        )
    }

    /**
     * Extract a single page's content from the cached EPUB.
     *
     * If the chapter URL contains a `#page=N` fragment, extract that
     * specific page from the cached EPUB. Otherwise (fallback
     * single-chapter mode), extract all content as before.
     */
    override suspend fun getChapterContent(chapterUrl: String): String {
        val pageIdx = parsePageIndex(chapterUrl)
        val bookUrl = stripFragment(chapterUrl)

        // Try cached EPUB FIRST — offline-safe.
        val cachedEpub = getCachedEpub(bookUrl)
        if (cachedEpub != null && epubExtractor.isValidEpub(cachedEpub)) {
            return if (pageIdx != null) {
                epubExtractor.extractPageContent(cachedEpub, pageIdx)
            } else {
                epubExtractor.extractContent(cachedEpub)
            }
        }

        // Cache miss — need network to fetch the edition and download.
        val edition = api.getEdition(extractEditionId(bookUrl))
        val file = edition.file
            ?: throw IOException("No downloadable file for this edition")
        val epubFile = downloadAndCacheEpub(bookUrl, edition, file.md5)

        if (epubFile == null || !epubExtractor.isValidEpub(epubFile)) {
            if (file.extension != "epub") {
                return handleNonEpubFormat(file.extension ?: "unknown")
            }
            throw IOException("Failed to download a valid EPUB for this book")
        }

        return if (pageIdx != null) {
            epubExtractor.extractPageContent(epubFile, pageIdx)
        } else {
            epubExtractor.extractContent(epubFile)
        }
    }

    /**
     * Download the book file and cache it as an EPUB when possible.
     * Returns null if the download fails or produces an invalid EPUB.
     */
    private suspend fun downloadAndCacheEpub(
        bookUrl: String,
        edition: LibGenEdition,
        md5: String,
    ): File? {
        val maxRetries = 3
        val tempDir = File(System.getProperty("java.io.tmpdir"), "librarygenesis")
        tempDir.mkdirs()

        for (attempt in 1..maxRetries) {
            try {
                val downloadedFile = api.downloadFile(
                    md5 = md5,
                    destDir = tempDir,
                    suggestedName = "${edition.title}.${edition.file?.extension ?: "epub"}",
                )

                // Only EPUBs go into the page-split cache; other formats
                // are handled by the single-chapter fallback.
                if (!epubExtractor.isValidEpub(downloadedFile)) {
                    downloadedFile.delete()
                    if (attempt < maxRetries) {
                        kotlinx.coroutines.delay(1000L * attempt)
                        continue
                    }
                    return null
                }

                val cacheFile = File(epubCacheDir, "${urlHash(bookUrl)}.epub")
                downloadedFile.copyTo(cacheFile, overwrite = true)
                downloadedFile.delete()
                return cacheFile
            } catch (e: Exception) {
                if (attempt < maxRetries) {
                    kotlinx.coroutines.delay(1000L * attempt)
                }
            }
        }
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

    private fun extractEditionId(url: String): String {
        return Regex("edition\\.php\\?id=(\\d+)").find(url)?.groupValues?.get(1)
            ?: url.substringAfterLast('/').substringBefore('?').ifBlank { url }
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
     * Handle non-EPUB formats with an informative message.
     */
    private fun handleNonEpubFormat(ext: String): String {
        return when (ext.lowercase()) {
            "pdf" ->
                "<p><strong>PDF format detected.</strong> " +
                "This book is in PDF format which is not yet supported " +
                "in the in-app reader.</p>"
            "mobi", "azw3" ->
                "<p><strong>${ext.uppercase()} format detected.</strong> " +
                "This format is not yet supported in the in-app reader.</p>"
            else ->
                throw IOException("Downloaded file is not a valid EPUB. " +
                    "Format: $ext")
        }
    }

    override suspend fun getLatestUpdates(page: Int): List<NovelSearchResult> {
        // LibGen "latest" = most recently added editions
        return runCatching { api.latest(page) }.getOrDefault(emptyList())
            .map { file ->
                NovelSearchResult(
                    title = file.title,
                    url = file.url,
                    coverUrl = file.coverUrl,
                    author = file.author
                )
            }
    }

    override suspend fun getPopularNovels(page: Int): List<NovelSearchResult> {
        // LibGen has no popularity ranking — newest additions as fallback
        return getLatestUpdates(page)
    }
}
