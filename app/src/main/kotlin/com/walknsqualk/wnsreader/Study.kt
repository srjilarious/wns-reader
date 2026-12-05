// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

package com.walknsqualk.wnsreader

import org.json.JSONArray
import org.json.JSONObject

/**
 * Study mode's learner log (native/src/study.zig, gw-yomi's `learn`), as
 * gw-read keeps it: every lookup, known/unknown mark, quiz answer, card
 * and follow-up explanation is one line in `events-<device>.jsonl` in
 * [Prefs.learnDir]. Point Syncthing at that folder and the laptop's
 * `learn_dir`, and both readers share one history.
 *
 * One log is open at a time: the one for [Prefs.profile]'s language, in
 * its own folder ([Prefs.learnDirFor]), so each language has its own
 * history. Opening a book in another language reopens it ([reopen]).
 *
 * Everything here does file work: call it off the main thread.
 */
object Learner {
    /** The language whose log is open, or null with none open. */
    @Volatile
    private var open: Language? = null

    /**
     * Opens the log of [prefs]'s current profile language, or closes it
     * when learning is off. Null, or why it couldn't open.
     */
    fun reopen(prefs: Prefs): String? {
        if (!prefs.learnEnabled) {
            NativeCore.closeStudy()
            open = null
            return null
        }
        val language = prefs.profile
        return runCatching {
            NativeCore.openStudy(prefs.learnDirFor(language), prefs.learnDevice, prefs.learnLevel, language)
            open = language
            null
        }.getOrElse {
            open = null
            it.message ?: it.javaClass.simpleName
        }
    }

    /**
     * Makes [language] the profile and opens its log, unless it's the one
     * open already. For a book being opened; call off the main thread.
     */
    fun enter(prefs: Prefs, language: Language) {
        prefs.profile = language
        if (open != language || !prefs.learnEnabled) reopen(prefs)
    }

    /** Best effort: losing one event is no reason to interrupt reading. */
    fun record(event: JSONObject, where: BubbleRef?) {
        where?.let {
            event.put("book", it.book).put("page", it.page).put("block", it.block).put("text", it.text)
        }
        runCatching { NativeCore.recordStudy(event) }
    }

    fun lookup(word: WordGroup, where: BubbleRef?) {
        val ev = JSONObject().put("kind", "lookup").put("term", word.term)
        word.reason?.let { ev.put("reason", it) }
        record(ev, where)
    }

    fun mark(term: String, known: Boolean, where: BubbleRef?) =
        record(JSONObject().put("kind", "mark").put("term", term).put("known", known), where)

    fun card(term: String?, where: BubbleRef?) {
        val ev = JSONObject().put("kind", "card")
        if (term != null) ev.put("term", term)
        record(ev, where)
    }

    /** Picking [choice] of [quiz]: right, or blamed on the choice's tag. */
    fun answer(quiz: Quiz, choice: QuizChoice, where: BubbleRef?) {
        val ev = JSONObject()
            .put("kind", "quiz")
            .put("correct", choice.correct)
            .put("tags", JSONArray(if (!choice.correct && choice.tag.isNotEmpty()) listOf(choice.tag) else emptyList()))
            .put("items", JSONArray(quiz.points))
        record(ev, where)
    }

    /** The words of [text] and how each shows; empty without a dictionary or a log. */
    fun scan(text: String): List<StudyToken> = runCatching { NativeCore.scanStudy(text) }.getOrDefault(emptyList())
}

/** Where an event happened: the book's title (never a path), 1-based page, block, bubble text. */
data class BubbleRef(val book: String, val page: Int, val block: Int, val text: String)

enum class WordStatus { UNKNOWN, LEARNING, KNOWN }

/** One word of a bubble, in codepoints, and how the learner model sees it. */
data class StudyToken(val start: Int, val length: Int, val key: String, val status: WordStatus) {
    companion object {
        fun listFrom(json: JSONObject): List<StudyToken> = json.orThrow().getJSONArray("tokens").let { a ->
            a.map { i ->
                val t = a.getJSONObject(i)
                StudyToken(
                    start = t.getInt("start"),
                    length = t.getInt("length"),
                    key = t.getString("key"),
                    status = when (t.getString("status")) {
                        "known" -> WordStatus.KNOWN
                        "learning" -> WordStatus.LEARNING
                        else -> WordStatus.UNKNOWN
                    },
                )
            }
        }
    }
}

/** One reading of a bubble in the study quiz; a wrong one's [tag] names what it misreads. */
data class QuizChoice(val text: String, val correct: Boolean, val tag: String, val why: String)

/** Study mode's guess-first question (gw-yomi's `quiz`), choices already shuffled. */
data class Quiz(val choices: List<QuizChoice>, val points: List<String>) {
    companion object {
        fun from(json: JSONObject): Quiz {
            val choices = json.getJSONArray("choices")
            return Quiz(
                choices = choices.map { i ->
                    val c = choices.getJSONObject(i)
                    QuizChoice(c.getString("text"), c.getBoolean("correct"), c.optString("tag"), c.optString("why"))
                },
                points = json.optJSONArray("points")?.strings() ?: emptyList(),
            )
        }
    }
}

/** A word or grammar point a follow-up reply explained, and the AI's category for it. */
data class ChatPoint(val item: String, val category: String, val note: String) {
    /** The item without its `vocab:` / `grammar:` prefix. */
    val name: String get() = item.substringAfter(':')

    fun toJson(): JSONObject = JSONObject().put("item", item).put("category", category).put("note", note)

    companion object {
        fun listFrom(array: JSONArray?): List<ChatPoint> = array?.let { a ->
            a.map { i ->
                val p = a.getJSONObject(i)
                ChatPoint(p.getString("item"), p.optString("category", "other"), p.optString("note"))
            }
        } ?: emptyList()
    }
}

/** One follow-up question and its reply. */
data class ChatTurn(val question: String, val answer: String, val points: List<ChatPoint>) {
    fun toJson(): JSONObject = JSONObject()
        .put("question", question)
        .put("answer", answer)
        .put("points", JSONArray(points.map { it.toJson() }))

    companion object {
        fun listFrom(array: JSONArray?): List<ChatTurn> = array?.let { a ->
            a.map { i ->
                val t = a.getJSONObject(i)
                ChatTurn(t.getString("question"), t.getString("answer"), ChatPoint.listFrom(t.optJSONArray("points")))
            }
        } ?: emptyList()
    }
}
