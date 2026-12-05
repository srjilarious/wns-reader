// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

package com.walknsqualk.wnsreader

import org.json.JSONObject

/**
 * The Zig core, libwnscore.so (native/src/jni.zig).
 *
 * Every call passes and returns UTF-8 byte arrays rather than Strings:
 * JNI's string functions use "modified UTF-8", which mangles characters
 * outside the BMP, and Japanese text has real ones (𠮷). Results are
 * JSON; a failed call returns `{"error": "<name>"}`, which the wrappers
 * here turn into a [NativeException].
 *
 * The calls do file and database work, so call them off the main thread.
 */
object NativeCore {
    init {
        System.loadLibrary("wnscore")
    }

    @JvmStatic private external fun version(): ByteArray
    @JvmStatic private external fun runDiagnostics(scratchDir: ByteArray, booksDir: ByteArray?): ByteArray
    @JvmStatic private external fun listDirectory(path: ByteArray): ByteArray
    @JvmStatic private external fun openBook(path: ByteArray): ByteArray
    @JvmStatic private external fun closeBook(book: Int)
    @JvmStatic private external fun readPage(book: Int, index: Int): ByteArray?
    @JvmStatic private external fun pageText(book: Int, index: Int): ByteArray
    @JvmStatic private external fun blockAt(book: Int, index: Int, x: Int, y: Int): Int
    @JvmStatic private external fun openEpub(path: ByteArray): ByteArray
    @JvmStatic private external fun closeEpub(book: Int)
    @JvmStatic private external fun epubResource(book: Int, path: ByteArray): ByteArray?
    @JvmStatic private external fun epubMediaType(book: Int, path: ByteArray): ByteArray
    @JvmStatic private external fun splitSentences(blocks: ByteArray): ByteArray
    @JvmStatic private external fun openDictionaries(root: ByteArray, language: ByteArray, order: ByteArray): ByteArray
    @JvmStatic private external fun dictionaryStatus(language: ByteArray): ByteArray
    @JvmStatic private external fun lookup(text: ByteArray, at: Int, language: ByteArray): ByteArray
    @JvmStatic private external fun installBegin(zip: ByteArray, root: ByteArray, language: ByteArray): ByteArray
    @JvmStatic private external fun installStep(): ByteArray
    @JvmStatic private external fun installCancel()
    @JvmStatic private external fun defaults(): ByteArray
    @JvmStatic private external fun openAiCache(path: ByteArray): ByteArray
    @JvmStatic private external fun aiPrepare(question: ByteArray): ByteArray
    @JvmStatic private external fun aiFinish(reply: ByteArray): ByteArray
    @JvmStatic private external fun cardFields(note: ByteArray): ByteArray
    @JvmStatic private external fun pickAudio(pick: ByteArray): ByteArray
    @JvmStatic private external fun studyOpen(open: ByteArray): ByteArray
    @JvmStatic private external fun studyClose()
    @JvmStatic private external fun studyRecord(event: ByteArray): ByteArray
    @JvmStatic private external fun studyScan(text: ByteArray): ByteArray
    @JvmStatic private external fun studyWeakest(n: Int): ByteArray
    @JvmStatic private external fun openAppDatabase(path: ByteArray): ByteArray
    @JvmStatic private external fun listBookmarks(query: ByteArray): ByteArray
    @JvmStatic private external fun saveBookmark(mark: ByteArray): ByteArray
    @JvmStatic private external fun deleteBookmark(which: ByteArray): ByteArray
    @JvmStatic private external fun cropInitial(bubble: IntArray, pageW: Int, pageH: Int): IntArray?
    @JvmStatic private external fun cropHandle(box: IntArray, x: Int, y: Int, tolerance: Int): Int
    @JvmStatic private external fun cropDrag(start: IntArray, handle: Int, dx: Int, dy: Int, pageW: Int, pageH: Int): IntArray?
    @JvmStatic private external fun cropEncode(book: Int, index: Int, box: IntArray, maxW: Int, maxH: Int, quality: Int): ByteArray?

    private fun String.utf8() = toByteArray(Charsets.UTF_8)

    private fun ByteArray.json() = JSONObject(toString(Charsets.UTF_8))

    fun versionInfo(): JSONObject = version().json()

    fun diagnostics(scratchDir: String, booksDir: String?): JSONObject =
        runDiagnostics(scratchDir.utf8(), booksDir?.utf8()).json()

    fun list(dir: String): List<LibraryEntry> = LibraryEntry.listFrom(listDirectory(dir.utf8()).json())

    fun open(path: String): BookInfo = BookInfo.from(openBook(path.utf8()).json())

    fun close(book: Int) = closeBook(book)

    /** The page image file's bytes, or null if it can't be read. */
    fun page(book: Int, index: Int): ByteArray? = readPage(book, index)

    fun text(book: Int, index: Int): PageText = PageText.from(pageText(book, index).json())

    /** The OCR bubble under image pixel (x, y), or null. */
    fun bubbleAt(book: Int, index: Int, x: Int, y: Int): Int? = blockAt(book, index, x, y).takeIf { it >= 0 }

    // EPUBs (native/src/ebook.zig). Paths are zip paths inside the book.

    fun openEbook(path: String): EpubInfo = EpubInfo.from(openEpub(path.utf8()).json())

    fun closeEbook(book: Int) = closeEpub(book)

    /** One file of the book, or null if it has none at [path]. */
    fun ebookFile(book: Int, path: String): ByteArray? = epubResource(book, path.utf8())

    fun ebookMediaType(book: Int, path: String): String = epubMediaType(book, path.utf8()).toString(Charsets.UTF_8)

    /** [blocks] (a chapter's paragraphs) split into sentences by gw-yomi, by [language]'s rules. */
    fun sentences(blocks: List<String>, language: Language): List<SentenceSpan> {
        val input = JSONObject().put("blocks", org.json.JSONArray(blocks)).put("language", language.code)
        return SentenceSpan.listFrom(splitSentences(input.toString().utf8()).json())
    }

    /** (Re)opens [language]'s installed dictionaries under [root]. */
    fun openDictionaries(root: String, language: Language, order: String): DictionaryStatus =
        DictionaryStatus.from(openDictionaries(root.utf8(), language.code.utf8(), order.utf8()).json())

    fun dictionaries(language: Language): DictionaryStatus = DictionaryStatus.from(dictionaryStatus(language.code.utf8()).json())

    /**
     * Looks up what [text] could start with at codepoint [at], in
     * [language]'s dictionaries. For a language with spaces the lookup
     * starts at the beginning of the word [at] is in ([LookupResult.start]).
     */
    fun lookup(text: String, at: Int, language: Language): LookupResult =
        LookupResult.from(lookup(text.utf8(), at, language.code.utf8()).json())

    /** Starts installing [zip] as one of [language]'s dictionaries. */
    fun beginInstall(zip: String, root: String, language: Language): InstallProgress =
        InstallProgress.from(installBegin(zip.utf8(), root.utf8(), language.code.utf8()).json())

    fun stepInstall(): InstallProgress = InstallProgress.from(installStep().json())

    fun cancelInstall() = installCancel()

    /** gw-read's Anki and AI defaults and the AI providers; see native/src/cards.zig. */
    fun defaultSettings(): JSONObject = defaults().json().orThrow()

    fun openAnswerCache(path: String) {
        openAiCache(path.utf8()).json().orThrow()
    }

    /** See native/src/assistant.zig `writePrepare`. */
    fun prepareQuestion(question: JSONObject): JSONObject = aiPrepare(question.toString().utf8()).json().orThrow()

    /** See native/src/assistant.zig `writeFinish`. */
    fun finishQuestion(reply: JSONObject): JSONObject = aiFinish(reply.toString().utf8()).json().orThrow()

    /** See native/src/cards.zig `writeFields`. */
    fun renderCard(note: JSONObject): JSONObject = cardFields(note.toString().utf8()).json().orThrow()

    /**
     * The recording of [term] to download, from Wiktionary's answer [body]
     * to a card's audio lookup, or null when it has none in [language]
     * (native/src/cards.zig `writeAudioPick`).
     */
    fun pickAudio(language: Language, term: String, body: String): String? {
        val pick = JSONObject().put("language", language.code).put("term", term).put("body", body)
        val json = pickAudio(pick.toString().utf8()).json().orThrow()
        return if (json.isNull("url")) null else json.getString("url")
    }

    /** Opens [language]'s learner log in [dir] as [device] (native/src/study.zig `writeOpen`). */
    fun openStudy(dir: String, device: String, level: String, language: Language): JSONObject {
        val open = JSONObject().put("dir", dir).put("device", device).put("level", level).put("language", language.code)
        return studyOpen(open.toString().utf8()).json().orThrow()
    }

    fun closeStudy() = studyClose()

    /** See native/src/study.zig `writeRecord`. */
    fun recordStudy(event: JSONObject): JSONObject = studyRecord(event.toString().utf8()).json().orThrow()

    fun scanStudy(text: String): List<StudyToken> = StudyToken.listFrom(studyScan(text.utf8()).json())

    /** The [n] items giving the most trouble (native/src/study.zig `writeWeakest`). */
    fun weakestStudy(n: Int): JSONObject = studyWeakest(n).json().orThrow()

    fun openDatabase(path: String) {
        openAppDatabase(path.utf8()).json().orThrow()
    }

    /** [bookPath]'s bookmarks, in page order. They're stored by the book's file name (native/src/bookmarks.zig). */
    fun bookmarks(bookPath: String): List<Bookmark> =
        Bookmark.listFrom(listBookmarks(JSONObject().put("book", bookPath).toString().utf8()).json())

    /** Bookmarks bubble [block] of page [page], or updates its word if it has one already. */
    fun saveBookmark(bookPath: String, page: Int, block: Int, text: String, word: String, wordStart: Int) {
        val mark = JSONObject()
            .put("book", bookPath)
            .put("page", page)
            .put("block", block)
            .put("text", text)
            .put("word", word)
            .put("word_start", wordStart)
        saveBookmark(mark.toString().utf8()).json().orThrow()
    }

    fun deleteBookmark(id: Long) {
        deleteBookmark(JSONObject().put("id", id).toString().utf8()).json().orThrow()
    }

    // Crop boxes are [x, y, w, h] in page-image pixels (native/src/cards.zig).

    fun initialCrop(bubble: Block, pageW: Int, pageH: Int): IntArray =
        cropInitial(intArrayOf(bubble.x1, bubble.y1, bubble.x2 - bubble.x1, bubble.y2 - bubble.y1), pageW, pageH)
            ?: intArrayOf(0, 0, pageW, pageH)

    /** What a drag from (x, y) grabs: an opaque handle for [dragCrop]. */
    fun cropHandleAt(box: IntArray, x: Int, y: Int, tolerance: Int): Int = cropHandle(box, x, y, tolerance)

    fun dragCrop(start: IntArray, handle: Int, dx: Int, dy: Int, pageW: Int, pageH: Int): IntArray =
        cropDrag(start, handle, dx, dy, pageW, pageH) ?: start

    /** The box cut out of the page as a JPEG, or null if it can't be. */
    fun encodeCrop(book: Int, index: Int, box: IntArray, maxW: Int, maxH: Int, quality: Int): ByteArray? =
        cropEncode(book, index, box, maxW, maxH, quality)
}
