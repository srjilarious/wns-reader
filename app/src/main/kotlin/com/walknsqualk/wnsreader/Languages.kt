// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

package com.walknsqualk.wnsreader

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The languages the reader reads (gw-yomi's `lang.Language`). Each has
 * its own dictionaries, learner log and settings profile: Anki deck, note
 * type and field mapping, card audio, AI instructions and level
 * ([Prefs.profile]).
 */
enum class Language(val code: String, val label: String) {
    JA("ja", "Japanese"),
    DE("de", "German"),
    FR("fr", "French"),
    ES("es", "Spanish"),
    ;

    /** Words separated by spaces: a tap looks up the whole word it's in. */
    val spaced: Boolean get() = this != JA

    companion object {
        fun fromCode(code: String?): Language? = entries.firstOrNull { it.code == code }

        /**
         * A language tag as an EPUB's `dc:language` writes it: "de",
         * "de-AT", "fre", "jpn" and the like. Null for anything else,
         * English included.
         */
        fun fromTag(tag: String?): Language? {
            val primary = tag?.trim()?.lowercase()?.split('-', '_')?.firstOrNull() ?: return null
            return when (primary) {
                "ja", "jpn" -> JA
                "de", "deu", "ger" -> DE
                "fr", "fra", "fre" -> FR
                "es", "spa" -> ES
                else -> null
            }
        }
    }
}

/**
 * A books folder. Its books are in [language], or, when that's null
 * ("Auto"), in whatever language each book turns out to be in
 * ([BookLanguage]).
 */
data class LibraryRoot(val path: String, val language: Language?) {
    val name: String get() = File(path).name.ifEmpty { path }

    fun toJson(): JSONObject = JSONObject().put("path", path).put("language", language?.code ?: "auto")

    companion object {
        fun listFrom(array: JSONArray): List<LibraryRoot> = (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            LibraryRoot(o.getString("path"), Language.fromCode(o.optString("language")))
        }

        fun listJson(roots: List<LibraryRoot>): JSONArray = JSONArray(roots.map { it.toJson() })
    }
}

/** Which language a book is read in. */
object BookLanguage {
    /** The books folder [path] is in: the deepest one, should they nest. */
    fun rootFor(prefs: Prefs, path: String): LibraryRoot? =
        prefs.roots
            .filter { path == it.path || path.startsWith(it.path.trimEnd('/') + "/") }
            .maxByOrNull { it.path.length }

    /**
     * A manga (a folder of pages or an archive): its folder's language,
     * else Japanese, since mokuro's OCR is Japanese.
     */
    fun forManga(prefs: Prefs, path: String): Language = rootFor(prefs, path)?.language ?: Language.JA

    /**
     * An EPUB: its folder's language when the folder has one; otherwise
     * the language its text reads as (the Zig core's detection over the
     * opening chapters), then its `dc:language`, then Japanese. The text
     * goes first because converters stamp "en" on everything they touch.
     */
    fun forEbook(prefs: Prefs, path: String, info: EpubInfo): Language =
        rootFor(prefs, path)?.language
            ?: Language.fromCode(info.detected)
            ?: Language.fromTag(info.language)
            ?: Language.JA
}
