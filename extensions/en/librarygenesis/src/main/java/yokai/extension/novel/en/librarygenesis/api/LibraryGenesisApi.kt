package yokai.extension.novel.en.librarygenesis.api

import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import yokai.extension.novel.en.librarygenesis.model.LibGenEdition
import yokai.extension.novel.en.librarygenesis.model.LibGenFile
import yokai.extension.novel.en.librarygenesis.model.LibGenFileInfo
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Client for interacting with Library Genesis "Format 2" mirrors
 * (libgen.li family). The old libgen.rs/.is/.st domains are dead;
 * .li/.bz/.vg serve directly and .gl/.la sit behind Cloudflare checks.
 *
 * Flow per book:
 *  - Search: `index.php?req=…&view=simple` HTML table; rows carry
 *    `edition.php?id=` links and `get.php?md5=`/`ads.php?md5=` mirrors.
 *  - Details: `edition.php?id=` page — metadata block, description,
 *    cover (`/fictioncovers/…jpg`) and the Files table (md5 + ext).
 *  - Download: `get.php?md5=` 307s to `ads.php?md5=` (ad interstitial
 *    holding the real `get.php?md5=…&key=…` link), which 307s to the
 *    `*.booksdl.lc` CDN and streams the file.
 */
class LibraryGenesisApi(private val client: OkHttpClient) {

    companion object {
        private val BASE_URLS = listOf(
            "https://libgen.li",
            "https://libgen.bz",
            "https://libgen.vg",
            "https://libgen.gl",
            "https://libgen.la",
        )

        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        private const val MAX_FILE_SIZE = 80L * 1024 * 1024

        private val EDITION_ID_PATTERN = Regex("edition\\.php\\?id=(\\d+)")
        private val MD5_PATTERN = Regex("(?:get|ads)\\.php\\?md5=([a-f0-9]{32})")
        private val KEY_PATTERN = Regex("get\\.php\\?md5=[a-f0-9]+&key=([A-Za-z0-9]+)")
        private val EXT_PATTERN = Regex("\\.(epub|pdf|mobi|azw3|fb2|djvu|txt)$", RegexOption.IGNORE_CASE)
        private val DOWNLOADABLE_EXTS = setOf("epub", "pdf", "mobi", "azw3", "fb2", "txt", "djvu")
        private val YEAR_PATTERN = Regex("\\d{4}")
        private val FILE_EXT_PATTERN = Regex("Extension:\\s*([A-Za-z0-9]+)")
        private val FILE_SIZE_PATTERN = Regex("Size:\\s*(.+?)\\s*Extension:")
        private val FILE_PAGES_PATTERN = Regex("Pages:\\s*(\\d+)")
    }

    @Volatile
    private var workingBaseUrl: String? = null

    /**
     * Fast-timeout client for mirror discovery — a dead mirror should
     * fail over quickly instead of eating the source's rate-limit budget.
     */
    private val fastClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    // ===== Search =====

    suspend fun search(query: String, page: Int = 1): List<LibGenFile> {
        val path = "/index.php?req=${java.net.URLEncoder.encode(query, "UTF-8")}&open=0&res=50" +
            "&view=simple&phrase=1&column=def&page=$page"
        val (html, baseUrl) = fetchHtmlForSearch(path)
        val document = Jsoup.parse(html, baseUrl + path)
        return parseSearchResults(document, baseUrl)
    }

    /**
     * Browse list. `mode:last` only returns journal articles without
     * download links, so browse uses the EPUB-extension listing instead.
     */
    suspend fun latest(page: Int = 1): List<LibGenFile> {
        val path = "/index.php?req=epub&column=extension&open=0&res=50&view=simple&phrase=1&page=$page"
        val (html, baseUrl) = fetchHtmlForSearch(path)
        val document = Jsoup.parse(html, baseUrl + path)
        return parseSearchResults(document, baseUrl)
    }

    // ===== Edition details =====

    suspend fun getEdition(editionId: String): LibGenEdition {
        val path = "/edition.php?id=$editionId"
        val (html, baseUrl) = fetchHtmlWithFallback(path)
        val document = Jsoup.parse(html, baseUrl + path)
        return parseEdition(document, editionId, baseUrl)
    }

    // ===== Download =====

    /**
     * Resolve the md5's download key via the ads interstitial, then stream
     * the file from the CDN. Returns the file written to [destDir].
     */
    suspend fun downloadFile(md5: String, destDir: File, suggestedName: String? = null): File {
        val base = workingBaseUrl ?: BASE_URLS.first()
        destDir.mkdirs()

        // Step 1: get.php?md5 → 307 → ads.php?md5 (ad page holding the key link)
        val adsHtml = fetchHtml("$base/get.php?md5=$md5")
        val key = KEY_PATTERN.find(adsHtml)?.groupValues?.get(1)
            ?: throw IOException("No download key found on ads page for md5=$md5")

        // Step 2: get.php?md5&key → 307 → CDN file stream
        val dlUrl = "$base/get.php?md5=$md5&key=$key"
        val request = Request.Builder()
            .url(dlUrl)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "$base/ads.php?md5=$md5")
            .build()

        val response = client.newCall(request).execute()
        if (!response.isSuccessful) {
            response.close()
            throw IOException("Download failed: HTTP ${response.code} for $dlUrl")
        }
        val body = response.body ?: throw IOException("Empty download body for $dlUrl")
        if (body.contentLength() > MAX_FILE_SIZE) {
            response.close()
            throw IOException("File too large: ${body.contentLength()} bytes")
        }

        val ext = EXT_PATTERN.find(suggestedName ?: "")?.groupValues?.get(1) ?: "bin"
        val out = File(destDir, "lg_${md5.take(12)}.$ext")
        FileOutputStream(out).use { fos ->
            body.byteStream().use { it.copyTo(fos, bufferSize = 64 * 1024) }
        }
        response.close()

        // Guard against HTML error pages saved as "files"
        val head = out.inputStream().use { s -> ByteArray(4).also { s.read(it) } }
        val isZip = head[0] == 0x50.toByte() && head[1] == 0x4B.toByte()
        val isPdf = String(head).startsWith("%PDF")
        if (!isZip && !isPdf) {
            out.delete()
            throw IOException("Downloaded file is not EPUB/PDF (md5=$md5)")
        }
        return out
    }

    // ===== Search result parsing =====

    private fun parseSearchResults(document: Document, baseUrl: String): List<LibGenFile> {
        val results = mutableListOf<LibGenFile>()
        val seenEditions = mutableSetOf<String>()

        for (row in document.select("tr")) {
            val cells = row.select("td")
            if (cells.size < 8) continue
            val ext = cellText(cells.getOrNull(7)).substringBefore(' ').trim().lowercase()
                .ifBlank { null }

            // Edition link — the row's canonical detail page. The title
            // cell holds several edition.php links (date badge, ISBN,
            // title); the title link has the longest text.
            val editionLink = cells[0].select("a[href*=edition.php?id=]")
                .maxByOrNull { it.text().length } ?: continue
            val editionId = EDITION_ID_PATTERN.find(editionLink.attr("href"))?.groupValues?.get(1)
            // Dedupe per edition+format — an edition can list several
            // files (epub, pdf, cbz) as separate rows.
            if (editionId != null && !seenEditions.add("$editionId|$ext")) continue

            val md5 = MD5_PATTERN.find(row.html())?.groupValues?.get(1) ?: continue

            // Skip obvious non-book formats entirely.
            if (ext != null && ext !in DOWNLOADABLE_EXTS) continue

            val title = parseRowTitle(cells[0], editionLink)
            if (title.isBlank()) continue

            results += LibGenFile(
                title = title,
                author = cellText(cells.getOrNull(1)).ifBlank { null },
                editionId = editionId,
                md5 = md5,
                coverUrl = null,
                filesize = cellText(cells.getOrNull(6)).ifBlank { null },
                extension = ext,
                language = cellText(cells.getOrNull(4)).ifBlank { null },
                year = YEAR_PATTERN.find(cellText(cells.getOrNull(3)))?.value,
                publisher = cellText(cells.getOrNull(2)).ifBlank { null },
                pages = cellText(cells.getOrNull(5)).ifBlank { null },
                url = fixUrl("/edition.php?id=${editionId ?: ""}", baseUrl),
            )
        }
        return results
    }

    /**
     * Row title cell shapes vary: `<b>Series</b><a>Title</a>` for books,
     * `<b><a series>` + filename `<font>` for comics. Prefer the edition
     * link's own text; fall back to the filename-ish font/bold text.
     */
    private fun parseRowTitle(cell: Element, editionLink: Element): String {
        val linkText = editionLink.text().trim()
        if (linkText.isNotBlank()) return linkText
        val fontText = cell.selectFirst("font")?.text()?.trim()
        if (!fontText.isNullOrBlank()) return fontText.substringBefore('\n').trim()
        // Strip badges/ids, keep the first line of remaining text.
        return cell.text().replace(Regex("\\s+"), " ").trim()
            .substringBefore(" b ").substringBefore(" f ").trim()
    }

    // ===== Edition page parsing =====

    private fun parseEdition(document: Document, editionId: String, baseUrl: String): LibGenEdition {
        fun field(label: String): String? {
            val strong = document.select("strong").firstOrNull {
                it.text().trim().startsWith(label)
            } ?: return null
            val p = strong.parents().firstOrNull { it.tagName() == "p" } ?: return null
            return p.text().removePrefix(label).removePrefix(":").trim()
                .ifBlank { null }
        }

        // Cover: /fictioncovers/{dir}/{md5}.jpg — prefer full-size.
        val coverCandidates = document.select("img[src*=covers]")
            .map { it.attr("src").ifBlank { it.attr("data-src") } }
            .filter { it.isNotBlank() }
        val coverUrl = coverCandidates
            .firstOrNull { !it.endsWith("_small.jpg") }
            ?.let { fixUrl(it, baseUrl) }
            ?: coverCandidates.firstOrNull()?.let { fixUrl(it, baseUrl) }

        // Files table rows → md5 + extension + size + pages.
        val files = document.select("#tablelibgen tr").mapNotNull { row ->
            val md5 = MD5_PATTERN.find(row.html())?.groupValues?.get(1) ?: return@mapNotNull null
            val text = row.text()
            LibGenFileInfo(
                md5 = md5,
                extension = FILE_EXT_PATTERN.find(text)?.groupValues?.get(1)?.lowercase(),
                filesize = FILE_SIZE_PATTERN.find(text)?.groupValues?.get(1)?.trim(),
                pages = FILE_PAGES_PATTERN.find(text)?.groupValues?.get(1),
            )
        }
        // Prefer epub; fall back to the first listed file so non-epub
        // editions still produce a (single-chapter, unsupported-format)
        // result instead of an empty chapter list.
        val file = files.firstOrNull { it.extension == "epub" } ?: files.firstOrNull()

        val tags = document.select("p").firstOrNull {
            it.selectFirst("strong")?.text()?.trim()?.startsWith("Tags:") == true
        }?.select("a")?.map { a -> a.text().trim() }?.filter { it.isNotBlank() }
            ?: emptyList()

        return LibGenEdition(
            editionId = editionId,
            title = field("Title:") ?: document.selectFirst("h1")?.text()?.trim() ?: "Unknown Title",
            series = field("Series:"),
            author = field("Author(s):") ?: field("Author:"),
            description = null, // LibGen edition pages carry no reliable annotation block
            coverUrl = coverUrl,
            language = field("Language:"),
            year = field("Year:")?.filter { it.isDigit() }?.take(4),
            publisher = field("Publisher:"),
            isbn = field("ISBN:")?.filter { it.isDigit() || it == 'X' || it == 'x' },
            tags = tags,
            file = file,
        )
    }

    // ===== HTTP helpers =====

    private suspend fun fetchHtml(url: String): String = fetchHtml(url, client)

    private suspend fun fetchHtml(url: String, httpClient: OkHttpClient): String {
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

    /**
     * Fetch HTML trying mirrors in order; caches the first that answers.
     */
    private suspend fun fetchWithMirrors(path: String): Pair<String, String> {
        val cached = workingBaseUrl
        if (cached != null) {
            try {
                val html = fetchHtml(cached + path, fastClient)
                return Pair(html, cached)
            } catch (e: Exception) {
                workingBaseUrl = null
            }
        }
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
        throw IOException("All Library Genesis mirrors failed: ${lastError?.message}", lastError)
    }

    private suspend fun fetchHtmlForSearch(path: String): Pair<String, String> =
        fetchWithMirrors(path)

    private suspend fun fetchHtmlWithFallback(path: String): Pair<String, String> =
        fetchWithMirrors(path)

    private fun fixUrl(url: String, baseUrl: String): String {
        val base = workingBaseUrl ?: baseUrl
        return when {
            url.startsWith("http") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> "$base$url"
            else -> "$base/$url"
        }
    }

    private fun cellText(cell: Element?): String =
        cell?.text()?.replace(Regex("\\s+"), " ")?.trim() ?: ""

}
