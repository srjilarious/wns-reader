// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

package com.walknsqualk.wnsreader

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.time.Duration
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The HTTP side of AI questions and card audio. Zig decides what is sent
 * and reads what comes back; this only moves the bytes, so a coroutine
 * cancelled (the panel closed) cancels the call.
 */
object Network {
    // An AI answer can take a while: Opus thinks before it answers.
    private val client = OkHttpClient.Builder()
        .connectTimeout(Duration.ofSeconds(20))
        .readTimeout(Duration.ofMinutes(5))
        .callTimeout(Duration.ofMinutes(6))
        .build()

    /** The status and body of [request]. Cancelling the coroutine cancels the call. */
    suspend fun fetch(request: Request): Pair<Int, ByteArray> = client.newCall(request).await()

    /**
     * The body is read here, on OkHttp's own thread. Read after resuming,
     * it would be read on the caller's thread -- the main thread, for the
     * card screen -- and a body not already buffered then trips Android's
     * no-network-on-the-main-thread rule and kills the app.
     */
    private suspend fun Call.await(): Pair<Int, ByteArray> = suspendCancellableCoroutine { cont ->
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use { it.code to it.body.bytes() }
                } catch (e: IOException) {
                    cont.resumeWithException(e)
                    return
                }
                cont.resume(result)
            }

            override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
        })
        cont.invokeOnCancellation { cancel() }
    }

    fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
}

/**
 * Android 17 (API 37) blocks connections to the local network unless the
 * app holds `ACCESS_LOCAL_NETWORK`, which matters for an Ollama server on
 * the LAN. Earlier Android (the Daylight's 13) has no such rule.
 */
object LocalNetwork {
    private const val FIRST_RESTRICTED_SDK = 37

    fun needsPermission(context: Context, url: String): Boolean {
        if (Build.VERSION.SDK_INT < FIRST_RESTRICTED_SDK) return false
        if (!isLocal(url)) return false
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
    }

    /** Whether [url]'s host is on the local network: a private or link-local address, or a `.local` name. */
    fun isLocal(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: return false
        if (host.endsWith(".local")) return true
        val parts = host.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size == 4) {
            val (a, b) = parts
            return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
        }
        val v6 = host.lowercase()
        return v6.startsWith("fc") || v6.startsWith("fd") || v6.startsWith("fe80")
    }
}

/** What an AI question came back with. */
sealed interface AiOutcome {
    /**
     * A translation. [chatKey] is where its follow-up conversation is
     * cached, and [chat] the turns cached there already.
     */
    data class Answer(val text: String, val cached: Boolean, val chatKey: String = "", val chat: List<ChatTurn> = emptyList()) : AiOutcome

    /** Study mode's question about the bubble. */
    data class QuizReady(val quiz: Quiz, val cached: Boolean) : AiOutcome

    data class Failure(val message: String) : AiOutcome
}

/** What a follow-up question came back with. */
sealed interface ChatOutcome {
    data class Reply(val turn: ChatTurn) : ChatOutcome
    data class Failure(val message: String) : ChatOutcome
}

/** The bubble and its surroundings, as the panel sends them. */
data class AiQuestion(
    val dialog: String,
    val previous: String?,
    val next: String?,
    val highlight: String?,
    val title: String?,
    val page: Int?,
    /** The bubble's OCR block (an ebook's sentence index), for the learner log. */
    val block: Int? = null,
    /** "manga", or "novel" for an ebook's sentence: see gw-yomi's `ai.Medium`. */
    val medium: String = "manga",
    /** The book's language: which language the prompts name. */
    val language: Language = Language.JA,
)

/** What [AiClient.define] found for a card's selection. [form] is its dictionary form, or empty. */
sealed interface DefineOutcome {
    data class Found(val reading: String, val meaning: String, val form: String, val grammar: String = "") : DefineOutcome

    data class Failure(val message: String) : DefineOutcome
}

/**
 * Asks the configured provider about a bubble: native/src/assistant.zig
 * builds the request (or answers from the cache), OkHttp sends it, and
 * the Zig side parses and caches the reply. Three kinds of question go
 * through the one exchange: a translation, study mode's quiz, and a
 * follow-up about a translation.
 */
object AiClient {
    suspend fun ask(context: Context, prefs: Prefs, q: AiQuestion, fresh: Boolean = false): AiOutcome {
        val question = baseQuestion(prefs, q, "translate", useCache = prefs.aiUseCache && !fresh)
        q.highlight?.let { question.put("highlight", it) }
        return when (val ex = exchange(context, prefs, question, finishExtras(q, "translate"))) {
            is Exchange.Failed -> AiOutcome.Failure(ex.message)
            is Exchange.Cached -> AiOutcome.Answer(
                ex.prepared.getString("answer"),
                cached = true,
                chatKey = ex.prepared.optString("chat_key"),
                chat = ChatTurn.listFrom(ex.prepared.optJSONArray("chat")),
            )
            is Exchange.Finished -> if (ex.finished.has("answer")) {
                AiOutcome.Answer(
                    ex.finished.getString("answer"),
                    cached = false,
                    chatKey = ex.prepared.optString("chat_key"),
                    chat = ChatTurn.listFrom(ex.prepared.optJSONArray("chat")),
                )
            } else {
                AiOutcome.Failure(ex.finished.getString("failure"))
            }
        }
    }

    /** Study mode's question. [unfamiliar] are the bubble's new or shaky words, as written. */
    suspend fun quiz(context: Context, prefs: Prefs, q: AiQuestion, unfamiliar: List<String>, fresh: Boolean = false): AiOutcome {
        val question = baseQuestion(prefs, q, "quiz", useCache = prefs.aiUseCache && !fresh)
            .put("level", prefs.learnLevel)
            .put("unfamiliar", JSONArray(unfamiliar))
        return when (val ex = exchange(context, prefs, question, finishExtras(q, "quiz"))) {
            is Exchange.Failed -> AiOutcome.Failure(ex.message)
            is Exchange.Cached -> AiOutcome.QuizReady(Quiz.from(ex.prepared.getJSONObject("quiz")), cached = true)
            is Exchange.Finished -> if (ex.finished.has("quiz")) {
                AiOutcome.QuizReady(Quiz.from(ex.finished.getJSONObject("quiz")), cached = false)
            } else {
                AiOutcome.Failure(ex.finished.getString("failure"))
            }
        }
    }

    /**
     * The card editor's reading and meaning for [text], a selection of
     * [AiQuestion.dialog] the dictionary doesn't have (gw-yomi's `define`).
     */
    suspend fun define(context: Context, prefs: Prefs, q: AiQuestion, text: String): DefineOutcome {
        val question = baseQuestion(prefs, q, "define", useCache = prefs.aiUseCache)
            .put("question", text)
            .put("level", prefs.learnLevel)
        fun from(d: JSONObject) = DefineOutcome.Found(d.optString("reading"), d.optString("meaning"), d.optString("form"), d.optString("grammar"))
        return when (val ex = exchange(context, prefs, question, finishExtras(q, "define"))) {
            is Exchange.Failed -> DefineOutcome.Failure(ex.message)
            is Exchange.Cached -> from(ex.prepared.getJSONObject("definition"))
            is Exchange.Finished -> if (ex.finished.has("definition")) {
                from(ex.finished.getJSONObject("definition"))
            } else {
                DefineOutcome.Failure(ex.finished.getString("failure"))
            }
        }
    }

    /**
     * A follow-up about [translation]. The Zig side appends the reply to
     * the conversation cached under [chatKey] and logs its points.
     */
    suspend fun followUp(
        context: Context,
        prefs: Prefs,
        q: AiQuestion,
        translation: String,
        chatKey: String,
        history: List<ChatTurn>,
        ask: String,
    ): ChatOutcome {
        val question = baseQuestion(prefs, q, "chat", useCache = false)
            .put("level", prefs.learnLevel)
            .put("translation", translation)
            .put("history", JSONArray(history.map { it.toJson() }))
            .put("question", ask)
        val extras = finishExtras(q, "chat")
            .put("question", ask)
            .put("chat_key", chatKey)
            .put("text", q.dialog)
        return when (val ex = exchange(context, prefs, question, extras)) {
            is Exchange.Failed -> ChatOutcome.Failure(ex.message)
            // Chat is never answered from the cache.
            is Exchange.Cached -> ChatOutcome.Failure("Unexpected cached reply")
            is Exchange.Finished -> if (ex.finished.has("answer")) {
                ChatOutcome.Reply(ChatTurn(ask, ex.finished.getString("answer"), ChatPoint.listFrom(ex.finished.optJSONArray("points"))))
            } else {
                ChatOutcome.Failure(ex.finished.getString("failure"))
            }
        }
    }

    private fun baseQuestion(prefs: Prefs, q: AiQuestion, mode: String, useCache: Boolean): JSONObject {
        val provider = prefs.provider()
        val question = JSONObject()
            .put("mode", mode)
            .put("provider", provider.id)
            .put("model", prefs.aiModel(provider.id))
            .put("endpoint", prefs.aiEndpoint(provider.id))
            .put("api_key", prefs.aiKey(provider.id))
            .put("style", prefs.aiStyle)
            .put("dialog", q.dialog)
            .put("medium", q.medium)
            .put("language", q.language.code)
            .put("use_cache", useCache)
        if (prefs.aiIncludeNeighbors) {
            q.previous?.let { question.put("previous", it) }
            q.next?.let { question.put("next", it) }
        }
        if (prefs.aiIncludeBookInfo) {
            q.title?.let { question.put("title", it) }
            q.page?.let { question.put("page", it) }
        }
        return question
    }

    /** What `writeFinish` records beside the answer, besides the reply itself. */
    private fun finishExtras(q: AiQuestion, mode: String): JSONObject {
        val extras = JSONObject()
            .put("mode", mode)
            .put("title", q.title ?: "")
            .put("page", q.page ?: 0)
            .put("highlight", q.highlight ?: "")
        q.block?.let { extras.put("block", it) }
        return extras
    }

    private sealed interface Exchange {
        data class Cached(val prepared: JSONObject) : Exchange
        data class Finished(val prepared: JSONObject, val finished: JSONObject) : Exchange
        data class Failed(val message: String) : Exchange
    }

    /** Prepare, then (unless the cache answered) send and finish. */
    private suspend fun exchange(context: Context, prefs: Prefs, question: JSONObject, extras: JSONObject): Exchange {
        val provider = prefs.provider()
        val endpoint = prefs.aiEndpoint(provider.id).ifEmpty { provider.endpoint }
        if (LocalNetwork.needsPermission(context, endpoint)) {
            return Exchange.Failed("$endpoint is on the local network. Allow local network access in Settings.")
        }
        val prepared = try {
            NativeCore.prepareQuestion(question)
        } catch (e: NativeException) {
            return Exchange.Failed(
                when (e.message) {
                    "MissingApiKey" -> "No API key for ${provider.label}. Add one in Settings."
                    else -> "Couldn't build the request: ${e.message}"
                },
            )
        }
        if (prepared.getBoolean("cached")) return Exchange.Cached(prepared)

        val request = Request.Builder()
            .url(prepared.getString("url"))
            .post(prepared.getString("body").toRequestBody(JSON))
            .apply {
                val headers = prepared.getJSONArray("headers")
                for (i in 0 until headers.length()) {
                    val h = headers.getJSONObject(i)
                    header(h.getString("name"), h.getString("value"))
                }
            }
            .build()
        val (status, body) = try {
            Network.fetch(request)
        } catch (e: IOException) {
            return Exchange.Failed("Request failed: ${e.message ?: e.javaClass.simpleName}")
        }

        val reply = extras
            .put("provider", provider.id)
            .put("model", prefs.aiModel(provider.id))
            .put("status", status)
            .put("body", body.toString(Charsets.UTF_8))
            .put("key", prepared.getString("key"))
        val finished = try {
            NativeCore.finishQuestion(reply)
        } catch (e: NativeException) {
            return Exchange.Failed("Couldn't read the reply: ${e.message}")
        }
        return Exchange.Finished(prepared, finished)
    }

    private val JSON = "application/json".toMediaType()
}
