package yokai.extension.novel.en.librarygenesis

import yokai.extension.novel.lib.NovelSource
import yokai.extension.novel.lib.NovelSourceFactory

class LibraryGenesisFactory : NovelSourceFactory {
    override fun createSources(): List<NovelSource> = listOf(LibraryGenesis())
}
