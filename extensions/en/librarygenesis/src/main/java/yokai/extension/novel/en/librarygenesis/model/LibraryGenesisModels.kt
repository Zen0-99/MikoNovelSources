package yokai.extension.novel.en.librarygenesis.model

/**
 * A book/file row parsed from a Library Genesis search result.
 *
 * Rows are per-file: the same edition can appear multiple times with
 * different md5s (different formats or mirrors). Callers dedupe by
 * [editionId] and prefer [extension] == "epub".
 */
data class LibGenFile(
    val title: String,
    val author: String?,
    val editionId: String?,
    val md5: String?,
    val coverUrl: String?,
    val filesize: String?,
    val extension: String?,
    val language: String?,
    val year: String?,
    val publisher: String?,
    val pages: String?,
    val url: String,
)

/**
 * Detailed information about an edition from its `edition.php?id=` page.
 */
data class LibGenEdition(
    val editionId: String,
    val title: String,
    val series: String?,
    val author: String?,
    val description: String?,
    val coverUrl: String?,
    val language: String?,
    val year: String?,
    val publisher: String?,
    val isbn: String?,
    val tags: List<String>,
    /** The file to download — epub preferred, otherwise the first file. */
    val file: LibGenFileInfo?,
)

/**
 * A downloadable file attached to an edition (one row of the Files table).
 */
data class LibGenFileInfo(
    val md5: String,
    val extension: String?,
    val filesize: String?,
    val pages: String?,
)
