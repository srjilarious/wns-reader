// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

package com.walknsqualk.wnsreader

import org.json.JSONArray
import org.json.JSONObject

// The shapes the Zig core's JSON comes back in (native/src/*.zig), parsed
// once here so the screens deal in plain Kotlin values.

/** Thrown for a native call that answered `{"error": ...}`. */
class NativeException(message: String) : Exception(message)

internal fun JSONObject.orThrow(): JSONObject {
    if (has("error")) throw NativeException(getString("error"))
    return this
}

internal inline fun <T> JSONArray.map(transform: (Int) -> T): List<T> = (0 until length()).map(transform)

internal fun JSONArray.strings(): List<String> = map { getString(it) }

enum class EntryKind { FOLDER, BOOK, ARCHIVE, EPUB }

data class LibraryEntry(val name: String, val path: String, val kind: EntryKind, val ocr: Boolean) {
    companion object {
        fun listFrom(json: JSONObject): List<LibraryEntry> {
            val entries = json.orThrow().getJSONArray("entries")
            return entries.map { i ->
                val e = entries.getJSONObject(i)
                LibraryEntry(
                    name = e.getString("name"),
                    path = e.getString("path"),
                    kind = EntryKind.valueOf(e.getString("kind").uppercase()),
                    ocr = e.getBoolean("ocr"),
                )
            }
        }
    }
}

data class BookInfo(val id: Int, val title: String, val pages: List<String>, val ocr: Boolean, val ocrPages: Int) {
    companion object {
        fun from(json: JSONObject): BookInfo {
            json.orThrow()
            return BookInfo(
                id = json.getInt("book"),
                title = json.getString("title"),
                pages = json.getJSONArray("pages").strings(),
                ocr = json.getBoolean("ocr"),
                ocrPages = json.getInt("ocr_pages"),
            )
        }
    }
}

/** One OCR bubble. `box` is x1, y1, x2, y2 in the page image's pixels. */
data class Block(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val vertical: Boolean, val text: String)

/**
 * A page's OCR. `width`/`height` are the image size mokuro measured,
 * which the boxes are in (0 when the page has no OCR). `order` is the
 * blocks' indices in reading order.
 */
data class PageText(val width: Int, val height: Int, val blocks: List<Block>, val order: List<Int>) {
    companion object {
        val EMPTY = PageText(0, 0, emptyList(), emptyList())

        fun from(json: JSONObject): PageText {
            json.orThrow()
            val blocks = json.getJSONArray("blocks")
            if (blocks.length() == 0) return EMPTY
            val order = json.getJSONArray("order")
            return PageText(
                width = json.getInt("width"),
                height = json.getInt("height"),
                blocks = blocks.map { i ->
                    val b = blocks.getJSONObject(i)
                    val box = b.getJSONArray("box")
                    Block(box.getInt(0), box.getInt(1), box.getInt(2), box.getInt(3), b.getBoolean("vertical"), b.getString("text"))
                },
                order = order.map { order.getInt(it) },
            )
        }
    }
}

/**
 * A bookmarked bubble: [block] of page [page] (both 0-based), its text,
 * and the word looked up in it -- [word] empty if none, else the lookup
 * began at codepoint [wordStart] of [text].
 */
data class Bookmark(val id: Long, val page: Int, val block: Int, val text: String, val word: String, val wordStart: Int) {
    /**
     * The bubble on [pageText] this bookmark points at: the one at its
     * index if the text still matches, else the first with its text (the
     * `.mokuro` may have been regenerated), else whatever is at its index.
     */
    fun blockIn(pageText: PageText): Int? {
        val blocks = pageText.blocks
        if (blocks.getOrNull(block)?.text == text) return block
        val moved = blocks.indexOfFirst { it.text == text }
        if (moved >= 0) return moved
        return block.takeIf { it in blocks.indices }
    }

    companion object {
        fun listFrom(json: JSONObject): List<Bookmark> {
            val marks = json.orThrow().getJSONArray("bookmarks")
            return marks.map { i ->
                val m = marks.getJSONObject(i)
                Bookmark(
                    id = m.getLong("id"),
                    page = m.getInt("page"),
                    block = m.getInt("block"),
                    text = m.getString("text"),
                    word = m.getString("word"),
                    wordStart = m.getInt("word_start"),
                )
            }
        }
    }
}

data class Tag(val label: String, val category: String)

data class Sense(val text: String, val tags: List<Tag>)

/**
 * One word a lookup found. `length` is how many codepoints of the bubble
 * text it covers, from the lookup's start; `reason` is the deinflection
 * chain ("negative, past"), null for a word as written.
 */
data class WordGroup(
    val term: String,
    val reading: String,
    val length: Int,
    val reason: String?,
    val frequency: String?,
    val tags: List<Tag>,
    val senses: List<Sense>,
    val spellings: List<Pair<String, String>>,
    /** A Wiktionary dictionary's grammar line ("Haus n (strong, genitive Hauses, plural Häuser)"), else empty. */
    val headline: String = "",
)

/** A lookup's answer. `start` is the codepoint the lookup began at. */
data class LookupResult(val found: Boolean, val noDictionary: Boolean, val start: Int, val groups: List<WordGroup>) {
    companion object {
        private fun tags(array: JSONArray): List<Tag> = array.map { i ->
            val t = array.getJSONObject(i)
            Tag(t.getString("label"), t.getString("category"))
        }

        fun from(json: JSONObject): LookupResult {
            json.orThrow()
            if (!json.getBoolean("found")) {
                return LookupResult(false, json.optBoolean("no_dictionary"), 0, emptyList())
            }
            val groups = json.getJSONArray("groups")
            return LookupResult(
                found = true,
                noDictionary = false,
                start = json.getInt("start"),
                groups = groups.map { i ->
                    val g = groups.getJSONObject(i)
                    val senses = g.getJSONArray("senses")
                    val spellings = g.getJSONArray("spellings")
                    WordGroup(
                        term = g.getString("term"),
                        reading = g.getString("reading"),
                        length = g.getInt("length"),
                        reason = if (g.isNull("reason")) null else g.getString("reason"),
                        frequency = if (g.isNull("frequency")) null else g.getString("frequency"),
                        tags = tags(g.getJSONArray("tags")),
                        senses = senses.map { s ->
                            val sense = senses.getJSONObject(s)
                            Sense(sense.getString("text"), tags(sense.getJSONArray("tags")))
                        },
                        spellings = spellings.map { s ->
                            val sp = spellings.getJSONObject(s)
                            sp.getString("term") to sp.getString("reading")
                        },
                        headline = g.optString("headline"),
                    )
                },
            )
        }
    }
}

data class SlotStatus(val installed: Boolean, val title: String)

data class DictionaryStatus(val terms: SlotStatus, val frequency: SlotStatus, val order: String) {
    companion object {
        private fun slot(json: JSONObject) = SlotStatus(json.getBoolean("installed"), json.getString("title"))

        fun from(json: JSONObject): DictionaryStatus {
            json.orThrow()
            return DictionaryStatus(slot(json.getJSONObject("terms")), slot(json.getJSONObject("frequency")), json.getString("order"))
        }
    }
}

/** Where a dictionary install is: `done` of `total` entries or bank files. */
data class InstallProgress(val slot: String, val language: String, val phase: String, val done: Int, val total: Int) {
    val finished get() = phase == "done"

    companion object {
        fun from(json: JSONObject): InstallProgress {
            json.orThrow()
            return InstallProgress(json.getString("slot"), json.optString("language", "ja"), json.getString("phase"), json.getInt("done"), json.getInt("total"))
        }
    }
}

/** A chapter (spine index) and the paragraph at the top of its page. */
data class EbookPosition(val chapter: Int, val block: Int)

data class EpubTocEntry(val title: String, val path: String, val fragment: String, val depth: Int, val spine: Int)

/**
 * An open EPUB (native/src/ebook.zig `writeInfo`). [spine] holds zip
 * paths. [language] is its `dc:language` as written; [detected] the
 * language code its text reads as, or null.
 */
data class EpubInfo(
    val id: Int,
    val title: String,
    val author: String,
    val rtl: Boolean,
    val spine: List<String>,
    val toc: List<EpubTocEntry>,
    val language: String = "",
    val detected: String? = null,
) {
    companion object {
        fun from(json: JSONObject): EpubInfo {
            json.orThrow()
            val spine = json.getJSONArray("spine")
            val toc = json.getJSONArray("toc")
            return EpubInfo(
                id = json.getInt("book"),
                title = json.getString("title"),
                author = json.optString("author"),
                rtl = json.optString("direction") == "rtl",
                spine = spine.map { spine.getJSONObject(it).getString("path") },
                toc = toc.map { i ->
                    val t = toc.getJSONObject(i)
                    EpubTocEntry(t.getString("title"), t.getString("path"), t.optString("fragment"), t.optInt("depth"), t.optInt("spine", -1))
                },
                language = json.optString("language"),
                detected = if (json.isNull("detected")) null else json.optString("detected"),
            )
        }
    }
}

/** A sentence of a chapter: paragraph [block], codepoints [start] until [end]. */
data class SentenceSpan(val block: Int, val start: Int, val end: Int) {
    companion object {
        fun listFrom(json: JSONObject): List<SentenceSpan> {
            val list = json.orThrow().getJSONArray("sentences")
            return list.map { i ->
                val s = list.getJSONObject(i)
                SentenceSpan(s.getInt("block"), s.getInt("start"), s.getInt("end"))
            }
        }
    }
}
