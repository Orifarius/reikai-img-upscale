package eu.kanade.tachiyomi.ui.reader.model

class InsertPage(val parent: ReaderPage) : ReaderPage(parent.index, parent.url, parent.imageUrl) {

    override var chapter: ReaderChapter = parent.chapter

    init {
        status = State.Ready
        stream = parent.stream
        isPreUpscaled = parent.isPreUpscaled // RK: the same file, so upscaled on download as its first half
    }
}
