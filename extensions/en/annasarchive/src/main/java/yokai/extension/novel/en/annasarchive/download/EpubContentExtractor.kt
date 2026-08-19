package yokai.extension.novel.en.annasarchive.download

import android.util.Log
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Extracts text content from downloaded EPUB files.
 *
 * EPUB structure:
 * - mimetype (stored, uncompressed)
 * - META-INF/container.xml — points to the OPF package document
 * - OEBPS/content.opf (or similar) — manifest + spine listing all XHTML pages
 * - OEBPS/toc.ncx (EPUB2) or OEBPS/nav.xhtml (EPUB3) — table of contents
 * - OEBPS/chapter_001.html, etc. — actual content pages
 *
 * Chapter titles are extracted from the EPUB's Table of Contents (TOC):
 * - EPUB2: toc.ncx with navPoint/navLabel/text entries
 * - EPUB3: nav.xhtml with nav[epub:type="toc"] > ol > li > a entries
 * Each TOC entry maps an href to a human-readable title.
 *
 * Spine items not in the TOC but with text content get "Chapter N" naming.
 * Spine items with no text content (covers, blank pages) are skipped.
 *
 * TODO: Add image-based content support to the novel reader so that books
 * with illustrations (covers, inline images, image-only pages) can be viewed.
 * Currently, image-only spine items are skipped because they have no text.
 * The reader needs to render <img> tags with locally-sourced image data
 * extracted from the EPUB's image manifest.
 */
class EpubContentExtractor {

    companion object {
        private const val TAG = "EpubContentExtractor"
    }

    /**
     * Represents a single page/chapter extracted from an EPUB spine item.
     *
     * @param index The 0-based content page index (only counting pages with text)
     * @param title The chapter title (from TOC, or "Chapter N" fallback)
     * @param html The body HTML content of the page
     */
    data class EpubPage(
        val index: Int,
        val title: String,
        val html: String,
    )

    /**
     * Extract content from an EPUB file as a single HTML string.
     * All spine pages are concatenated with <hr/> separators.
     */
    fun extractContent(epubFile: File): String {
        val pages = extractPages(epubFile)
        return pages.joinToString("\n<hr/>\n") { it.html }
    }

    /**
     * Extract all pages from an EPUB as a list of [EpubPage] objects.
     * Each page corresponds to one spine item (XHTML file) in reading order
     * that has actual text content.
     *
     * Chapter titles are resolved from the EPUB's Table of Contents (TOC).
     * Spine items not listed in the TOC get "Chapter N" names.
     * Spine items with no text content (covers, blank pages) are skipped.
     *
     * @param epubFile The downloaded EPUB file
     * @return List of pages with index, title, and HTML content
     * @throws IOException if the file is not a valid EPUB or has no content
     */
    fun extractPages(epubFile: File): List<EpubPage> {
        Log.i(TAG, "extractPages: file=${epubFile.name}, size=${epubFile.length()} bytes")
        if (!epubFile.exists()) {
            Log.e(TAG, "extractPages: file does not exist: ${epubFile.absolutePath}")
            throw IOException("EPUB file does not exist: ${epubFile.absolutePath}")
        }

        ZipFile(epubFile).use { zipFile ->
            val opfPath = findOpfPath(zipFile)
            Log.i(TAG, "extractPages: OPF path=$opfPath")
            val opfDoc = readXmlEntry(zipFile, opfPath)

            // Get manifest items (id -> href, media-type, properties)
            val manifestItems = opfDoc.select("manifest > item")
                .associateBy { it.attr("id") }
            val manifestHrefs = manifestItems.mapValues { it.value.attr("href") }
            val manifestMediaTypes = manifestItems.mapValues { it.value.attr("media-type") }
            val manifestProperties = manifestItems.mapValues { it.value.attr("properties") }

            Log.i(TAG, "extractPages: manifest items=${manifestItems.size}")
            Log.i(TAG, "extractPages: manifest hrefs=${manifestHrefs.values.take(10)}")

            // Get spine order
            val spineIds = opfDoc.select("spine > itemref")
                .map { it.attr("idref") }
                .filter { it.isNotBlank() }

            Log.i(TAG, "extractPages: spine items=${spineIds.size}, ids=${spineIds.take(10)}")

            if (spineIds.isEmpty()) {
                Log.e(TAG, "extractPages: empty spine")
                throw IOException("Invalid EPUB: empty spine")
            }

            val opfBasePath = opfPath.substringBeforeLast("/", "")
            Log.i(TAG, "extractPages: OPF base path=$opfBasePath")

            // Build TOC map: href (relative to OPF) -> title
            val tocMap = buildTocMap(zipFile, opfDoc, opfBasePath, manifestHrefs, manifestMediaTypes, manifestProperties)
            Log.i(TAG, "extractPages: TOC map size=${tocMap.size}")
            if (tocMap.isNotEmpty()) {
                Log.i(TAG, "extractPages: TOC entries (first 10)=${tocMap.entries.take(10)}")
            }

            val pages = mutableListOf<EpubPage>()
            var contentPageIndex = 0
            var skippedCount = 0
            var notFoundCount = 0
            var nonHtmlCount = 0

            for (id in spineIds) {
                val href = manifestHrefs[id]
                if (href == null) {
                    Log.w(TAG, "extractPages: spine id '$id' not in manifest, skipping")
                    continue
                }
                val mediaType = manifestMediaTypes[id] ?: ""

                // Only process XHTML/HTML items
                if (mediaType.isNotBlank() &&
                    !mediaType.contains("xhtml", ignoreCase = true) &&
                    !mediaType.contains("html", ignoreCase = true)) {
                    nonHtmlCount++
                    Log.d(TAG, "extractPages: skipping non-HTML spine item id='$id' mediaType='$mediaType' href='$href'")
                    continue
                }

                val entryPath = resolvePath(opfBasePath, href)
                val entry = zipFile.getEntry(entryPath)
                    ?: zipFile.getEntry(entryPath.replace("/", "\\"))
                if (entry == null) {
                    notFoundCount++
                    Log.w(TAG, "extractPages: zip entry not found for path='$entryPath' (href='$href')")
                    continue
                }

                val pageDoc = zipFile.getInputStream(entry).use { stream ->
                    Jsoup.parse(stream, null, "", Parser.xmlParser())
                }

                val body = pageDoc.body()
                val bodyHtml = cleanHtml(body.html())

                // Skip pages with no text content (covers, blank pages, image-only pages)
                // TODO: Once image support is added, don't skip image-only pages
                if (bodyHtml.isBlank() || !hasTextContent(bodyHtml)) {
                    skippedCount++
                    val textLen = if (bodyHtml.isNotBlank()) Jsoup.parse(bodyHtml).text().length else 0
                    Log.d(TAG, "extractPages: skipping no-text page id='$id' href='$href' bodyHtmlLen=${bodyHtml.length} textLen=$textLen")
                    continue
                }

                // Resolve title: TOC entry > "Chapter N"
                val resolvedHref = resolvePath(opfBasePath, href)
                val rawTitle = tocMap[resolvedHref]
                    ?: tocMap[href]
                    ?: tocMap[entryPath]
                    // Try matching by filename only (TOC hrefs may differ in path)
                    ?: tocMap.entries.firstOrNull {
                        it.key.endsWith(href.substringAfterLast("/"), ignoreCase = true)
                    }?.value
                    ?: "Chapter ${contentPageIndex + 1}"

                // Standardize roman numeral chapter titles to Arabic numerals
                // e.g. "Chapter XV" -> "Chapter 15", "Chapter LXXIV" -> "Chapter 74"
                val title = standardizeChapterTitle(rawTitle, contentPageIndex + 1)

                // Skip non-content pages: copyright, trademark, dedication, etc.
                // These are common in EPUBs but not actual chapters.
                if (isNonContentPage(title, bodyHtml)) {
                    skippedCount++
                    Log.d(TAG, "extractPages: skipping non-content page title='$title' href='$href'")
                    continue
                }

                Log.i(TAG, "extractPages: page[$contentPageIndex] title='$title' (raw='$rawTitle') href='$href' resolvedHref='$resolvedHref'")
                pages.add(EpubPage(contentPageIndex, title, bodyHtml))
                contentPageIndex++
            }

            Log.i(TAG, "extractPages: done. pages=${pages.size}, skipped=$skippedCount, notFound=$notFoundCount, nonHtml=$nonHtmlCount")

            if (pages.isEmpty()) {
                Log.e(TAG, "extractPages: no readable content found (skipped=$skippedCount, notFound=$notFoundCount, nonHtml=$nonHtmlCount)")
                throw IOException("No readable content found in EPUB (skipped=$skippedCount, notFound=$notFoundCount, nonHtml=$nonHtmlCount)")
            }

            return pages
        }
    }

    /**
     * Extract a single page's content by index.
     *
     * @param epubFile The downloaded EPUB file
     * @param pageIndex The 0-based page index
     * @return The HTML content of the specified page
     * @throws IOException if the page index is out of bounds
     */
    fun extractPageContent(epubFile: File, pageIndex: Int): String {
        val pages = extractPages(epubFile)
        return pages.getOrNull(pageIndex)?.html
            ?: throw IOException("Page index $pageIndex out of bounds (total: ${pages.size})")
    }

    /**
     * Get the number of content pages (spine items with text) in the EPUB.
     */
    fun getPageCount(epubFile: File): Int {
        return try {
            extractPages(epubFile).size
        } catch (e: Exception) {
            0
        }
    }

    /**
     * Build a map of href -> title from the EPUB's Table of Contents.
     * Supports both EPUB2 (toc.ncx) and EPUB3 (nav.xhtml).
     *
     * @return Map where keys are resolved paths (relative to OPF) and values are titles
     */
    private fun buildTocMap(
        zipFile: ZipFile,
        opfDoc: Document,
        opfBasePath: String,
        manifestHrefs: Map<String, String>,
        manifestMediaTypes: Map<String, String>,
        manifestProperties: Map<String, String>,
    ): Map<String, String> {
        val tocMap = mutableMapOf<String, String>()

        // EPUB3: Find nav.xhtml (manifest item with properties="nav")
        val navItemId = manifestProperties.entries.firstOrNull {
            it.value.contains("nav", ignoreCase = true)
        }?.key
        Log.i(TAG, "buildTocMap: EPUB3 nav item id=$navItemId")
        if (navItemId != null) {
            val navHref = manifestHrefs[navItemId]
            if (navHref != null) {
                val navPath = resolvePath(opfBasePath, navHref)
                Log.i(TAG, "buildTocMap: nav path=$navPath")
                try {
                    val navDoc = readXmlEntry(zipFile, navPath)
                    // Parse <nav epub:type="toc"> <ol> <li> <a href="...">Title</a>
                    // Also parse <nav> without epub:type, and nested <ol> structures
                    val navLinks = navDoc.select("nav a[href]")
                    Log.i(TAG, "buildTocMap: nav links found=${navLinks.size}")
                    for (link in navLinks) {
                        val linkHref = link.attr("href")
                        val linkText = link.text().trim()
                        if (linkHref.isNotBlank() && linkText.isNotBlank()) {
                            // Resolve the href relative to the nav file's location
                            val navBasePath = navPath.substringBeforeLast("/", "")
                            val resolved = resolvePath(navBasePath, linkHref)
                            // Remove fragment (#section) from href
                            val cleanHref = resolved.substringBefore("#")
                            if (cleanHref.isNotBlank()) {
                                tocMap.putIfAbsent(cleanHref, linkText)
                            }
                        }
                    }
                    Log.i(TAG, "buildTocMap: after nav, tocMap size=${tocMap.size}")
                } catch (e: Exception) {
                    Log.w(TAG, "buildTocMap: nav parse failed: ${e.message}")
                }
            }
        }

        // EPUB2: Find toc.ncx (manifest item with media-type="application/x-dtbncx+xml")
        val ncxItemId = manifestMediaTypes.entries.firstOrNull {
            it.value.contains("dtbncx", ignoreCase = true)
        }?.key
        Log.i(TAG, "buildTocMap: EPUB2 NCX item id=$ncxItemId")
        if (ncxItemId != null) {
            val ncxHref = manifestHrefs[ncxItemId]
            if (ncxHref != null) {
                val ncxPath = resolvePath(opfBasePath, ncxHref)
                Log.i(TAG, "buildTocMap: NCX path=$ncxPath")
                try {
                    val ncxDoc = readXmlEntry(zipFile, ncxPath)
                    // Parse <navMap> <navPoint> <navLabel><text>Title</text></navLabel> <content src="..."/>
                    val navPoints = ncxDoc.select("navPoint")
                    Log.i(TAG, "buildTocMap: NCX navPoints found=${navPoints.size}")
                    for (navPoint in navPoints) {
                        val src = navPoint.selectFirst("content")?.attr("src")
                        val text = navPoint.selectFirst("navLabel text")?.text()?.trim()
                        if (!src.isNullOrBlank() && !text.isNullOrBlank()) {
                            // Resolve the src relative to the NCX file's location
                            val ncxBasePath = ncxPath.substringBeforeLast("/", "")
                            val resolved = resolvePath(ncxBasePath, src)
                            // Remove fragment (#section) from src
                            val cleanHref = resolved.substringBefore("#")
                            if (cleanHref.isNotBlank()) {
                                tocMap.putIfAbsent(cleanHref, text)
                            }
                        }
                    }
                    Log.i(TAG, "buildTocMap: after NCX, tocMap size=${tocMap.size}")
                } catch (e: Exception) {
                    Log.w(TAG, "buildTocMap: NCX parse failed: ${e.message}")
                }
            }
        }

        // Also try common TOC filenames if nothing was found
        if (tocMap.isEmpty()) {
            Log.i(TAG, "buildTocMap: TOC map empty, trying common filenames")
            for (tocName in listOf("toc.ncx", "nav.xhtml", "toc.xhtml", "nav.html", "toc.html")) {
                for (basePath in listOf(opfBasePath, "OEBPS", "OEBPS/Text", "")) {
                    val tocPath = if (basePath.isBlank()) tocName else "$basePath/$tocName"
                    try {
                        val tocDoc = readXmlEntry(zipFile, tocPath)
                        // Try NCX format
                        val navPoints = tocDoc.select("navPoint")
                        if (navPoints.isNotEmpty()) {
                            for (navPoint in navPoints) {
                                val src = navPoint.selectFirst("content")?.attr("src")
                                val text = navPoint.selectFirst("navLabel text")?.text()?.trim()
                                if (!src.isNullOrBlank() && !text.isNullOrBlank()) {
                                    val tocBasePath = tocPath.substringBeforeLast("/", "")
                                    val resolved = resolvePath(tocBasePath, src).substringBefore("#")
                                    if (resolved.isNotBlank()) {
                                        tocMap.putIfAbsent(resolved, text)
                                    }
                                }
                            }
                            break
                        }
                        // Try nav format
                        val navLinks = tocDoc.select("nav a[href]")
                        if (navLinks.isNotEmpty()) {
                            for (link in navLinks) {
                                val linkHref = link.attr("href")
                                val linkText = link.text().trim()
                                if (linkHref.isNotBlank() && linkText.isNotBlank()) {
                                    val tocBasePath = tocPath.substringBeforeLast("/", "")
                                    val resolved = resolvePath(tocBasePath, linkHref).substringBefore("#")
                                    if (resolved.isNotBlank()) {
                                        tocMap.putIfAbsent(resolved, linkText)
                                    }
                                }
                            }
                            break
                        }
                    } catch (e: Exception) {
                        // Try next
                    }
                }
                if (tocMap.isNotEmpty()) break
            }
        }

        return tocMap
    }

    /**
     * Clean HTML content for display in Miko's novel reader.
     *
     * The raw body.html() from Jsoup's XML parser can contain:
     * - <style> and <script> blocks that render as visible garbage text
     * - CSS class names and inline styles that the reader can't interpret
     * - SVG elements, MathML, and other non-text markup
     * - XML processing instructions and namespace declarations
     * - Page-break markers and other print-specific artifacts
     *
     * This method strips all of that, keeping only the structural HTML that
     * the reader can render: paragraphs, headings, emphasis, line breaks,
     * lists, blockquotes, and tables.
     */
    private fun cleanHtml(html: String): String {
        val doc = Jsoup.parse(html)

        // Remove non-content elements entirely
        doc.select("style, script, link, meta, iframe, object, embed, svg, math, " +
            "head, noscript, template, audio, video, canvas, map, area").remove()

        // Remove elements that are typically print/EPUB-specific artifacts:
        // - .pagenum, .page-number, .pagebreak: page number markers
        // - .calibre*: Calibre conversion artifacts
        // - .MsoNormal: Word conversion artifacts
        // - [role="doc-pagebreak"]: EPUB3 page break markers
        doc.select(".pagenum, .page-number, .pagebreak, .page-break, " +
            "[class*=calibre], [class*=MsoNormal], [class*=pagenum], " +
            "[role=doc-pagebreak], [epub|type=pagebreak]").remove()

        // Remove all class and style attributes — they don't work in Miko's
        // reader and can cause rendering artifacts.
        doc.getAllElements().forEach { el ->
            el.removeAttr("class")
            el.removeAttr("style")
            el.removeAttr("id")
            // Remove XML namespace attributes
            el.attributes().filter { it.key.startsWith("xmlns") || it.key.contains(":") }
                .forEach { el.removeAttr(it.key) }
        }

        // Unwrap span elements — they're usually just CSS containers with no
        // structural meaning once classes are stripped.
        doc.select("span").forEach { span ->
            span.unwrap()
        }

        // Convert <div> to <p> if it contains text and no block-level children,
        // otherwise unwrap it (divs are layout containers, not content).
        doc.select("div").forEach { div ->
            val hasBlockChildren = div.children().any { child ->
                child.tagName() in setOf("p", "div", "h1", "h2", "h3", "h4", "h5", "h6",
                    "ul", "ol", "blockquote", "table", "pre", "hr")
            }
            if (!hasBlockChildren && div.text().isNotBlank()) {
                div.tagName("p")
            } else {
                div.unwrap()
            }
        }

        // Normalize whitespace: collapse multiple blank lines
        val cleaned = doc.body().html()
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()

        return cleaned
    }

    /**
     * Check if HTML content has actual readable text (not just whitespace or images).
     */
    private fun hasTextContent(html: String): Boolean {
        // Parse and check for actual text content
        val doc = Jsoup.parse(html)
        val text = doc.text().trim()
        // Require at least 50 characters of text to count as a content page
        // This filters out cover pages, title pages, and image-only pages
        return text.length >= 50
    }

    private fun findOpfPath(zipFile: ZipFile): String {
        val containerEntry = zipFile.getEntry("META-INF/container.xml")
            ?: zipFile.getEntry("META-INF\\container.xml")
            ?: throw IOException("Invalid EPUB: missing META-INF/container.xml")

        val containerDoc = readXmlEntry(zipFile, containerEntry.name)
        return containerDoc.selectFirst("rootfile")?.attr("full-path")
            ?: "OEBPS/content.opf"
    }

    private fun readXmlEntry(zipFile: ZipFile, path: String): Document {
        val entry = zipFile.getEntry(path)
            ?: zipFile.getEntry(path.replace("/", "\\"))
            ?: throw IOException("Invalid EPUB: missing $path")
        return zipFile.getInputStream(entry).use { stream ->
            Jsoup.parse(stream, null, "", Parser.xmlParser())
        }
    }

    /**
     * Check if a file is a valid EPUB by trying to open it and read the container.
     */
    fun isValidEpub(file: File): Boolean {
        return try {
            ZipFile(file).use { zipFile ->
                zipFile.getEntry("META-INF/container.xml") != null ||
                zipFile.getEntry("META-INF\\container.xml") != null
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Resolve a relative path against a base path using forward slashes.
     */
    private fun resolvePath(basePath: String, relativePath: String): String {
        if (relativePath.startsWith("/") || relativePath.startsWith("http")) {
            return relativePath.replace("\\", "/")
        }

        if (basePath.isBlank()) {
            return relativePath.replace("\\", "/")
        }

        val combined = if (basePath.endsWith("/")) {
            basePath + relativePath
        } else {
            "$basePath/$relativePath"
        }

        // Normalize path segments (handle ../ and ./)
        val segments = combined.replace("\\", "/").split("/")
        val result = mutableListOf<String>()
        for (segment in segments) {
            when {
                segment == ".." -> {
                    if (result.isNotEmpty() && result.last() != "..") {
                        result.removeAt(result.lastIndex)
                    }
                }
                segment != "." && segment.isNotBlank() -> result.add(segment)
            }
        }
        return result.joinToString("/")
    }

    /**
     * Detect non-content pages that should be filtered out during chapter splitting.
     *
     * EPUBs often contain front-matter or back-matter pages that are not actual
     * chapters: copyright pages, trademark notices, dedications, imprint info,
     * publisher details, etc. These get parsed as "chapters" but should not be
     * shown to the user as readable chapters.
     *
     * Detection is based on the title (case-insensitive) and, as a fallback,
     * the text content for short pages that look like legal notices.
     */
    private fun isNonContentPage(title: String, bodyHtml: String): Boolean {
        val lowerTitle = title.trim().lowercase()
        // Title-based detection: common front/back-matter page titles
        val nonContentTitles = listOf(
            "copyright", "trademark", "dedication", "imprint", "colophon",
            "about the publisher", "publisher", "disclaimer", "legal",
            "about the author", "about author", "acknowledgments", "acknowledgements",
            "about this book", "front matter", "back matter",
            "table of contents", "contents",
        )
        if (nonContentTitles.any { lowerTitle == it || lowerTitle.startsWith("$it ") || lowerTitle.startsWith("$it:") }) {
            return true
        }
        // Content-based detection for short legal pages without clear titles
        // (e.g., title is "Chapter 1" but content is just a copyright notice)
        val text = Jsoup.parse(bodyHtml).text().lowercase()
        if (text.length < 500) {
            val copyrightIndicators = listOf(
                "all rights reserved",
                "copyright ©",
                "copyright by",
                "no part of this book",
                "no part of this publication",
                "without written permission",
                "trademark of",
                "is a trademark",
                "are trademarks",
            )
            if (copyrightIndicators.any { text.contains(it) }) {
                return true
            }
        }
        return false
    }

    /**
     * Standardize chapter titles by converting roman numerals to Arabic numerals.
     * Handles patterns like:
     *   "Chapter XV" -> "Chapter 15"
     *   "Chapter LXXIV" -> "Chapter 74"
     *   "Chapter III: The Beginning" -> "Chapter 3: The Beginning"
     *
     * If the title doesn't contain a roman numeral pattern, it's returned as-is.
     */
    private fun standardizeChapterTitle(title: String, fallbackNumber: Int): String {
        // Match "Chapter <roman>" optionally followed by ": subtitle" or " - subtitle"
        val romanPattern = Regex(
            """^(.+?\s+)([IVXLCDM]+)(\s*[:\-\u2013\u2014].*)?$""",
            RegexOption.IGNORE_CASE,
        )
        val match = romanPattern.matchEntire(title.trim())
        if (match != null) {
            val prefix = match.groupValues[1] // e.g. "Chapter "
            val roman = match.groupValues[2].uppercase()
            val suffix = match.groupValues[3] ?: ""
            val number = romanToInt(roman)
            if (number != null && number > 0 && number < 5000) {
                return "$prefix$number$suffix"
            }
        }
        return title
    }

    /**
     * Convert a roman numeral string to an integer.
     * Returns null if the string is not a valid roman numeral.
     */
    private fun romanToInt(roman: String): Int? {
        if (roman.isBlank()) return null
        val values = mapOf(
            'I' to 1, 'V' to 5, 'X' to 10, 'L' to 50,
            'C' to 100, 'D' to 500, 'M' to 1000,
        )
        // Validate: only valid roman numeral characters
        if (roman.any { it !in values }) return null

        var result = 0
        var prev = 0
        for (ch in roman.reversed()) {
            val curr = values[ch] ?: return null
            if (curr < prev) {
                result -= curr
            } else {
                result += curr
                prev = curr
            }
        }
        return result
    }
}
