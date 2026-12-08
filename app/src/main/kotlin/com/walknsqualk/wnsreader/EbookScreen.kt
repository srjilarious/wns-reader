// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

package com.walknsqualk.wnsreader

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import kotlin.math.roundToInt

/**
 * Reading an EPUB: the book's own XHTML in a WebView, one chapter (spine
 * item) at a time, with the manga reader's study flows on its sentences.
 *
 * **Serving.** The WebView loads `https://book.wns/<zip path>`; every
 * request to that host is answered from the book through the Zig core
 * ([NativeCore.ebookFile]) and nothing else reaches the network. Each
 * chapter gets reader.css and reader.js (assets/ebook/) added to its
 * head; the script paginates, maps taps to text and draws highlights,
 * and talks back through [EbookBridge].
 *
 * **Sentences stand in for bubbles.** When a chapter has loaded, its
 * paragraphs' text comes back from the page and gw-yomi splits it into
 * sentences. A tap on text selects the sentence under it and opens the
 * same [BubblePanel] as the manga reader, with the tapped word already
 * looked up: dictionary, AI translation and quiz, follow-up chat, cards
 * (no picture, nothing to crop) and bookmarks, all logged to the learner
 * log the same way, with the chapter as the page and the sentence's index
 * in it as the block.
 *
 * **Turning pages.** The page sits between two full-height buttons that
 * turn it, in the book's direction (a right-to-left book's next page is
 * on the left, as in manga); horizontal swipes turn it too, and past the
 * last page the next chapter opens. "☰ Menu" above the page shows the
 * bar; the chapter and page are below it. A tap inside the page is always
 * about text, however near the edge.
 */
@Composable
fun EbookScreen(path: String, prefs: Prefs, onBack: () -> Unit) {
    var book by remember(path) { mutableStateOf<EpubInfo?>(null) }
    var language by remember(path) { mutableStateOf(Language.JA) }
    var openError by remember(path) { mutableStateOf<String?>(null) }

    LaunchedEffect(path) {
        withContext(Dispatchers.IO) {
            try {
                val opened = NativeCore.openEbook(path)
                // The book's language's settings and learner log, before
                // anything is looked up.
                language = BookLanguage.forEbook(prefs, path, opened)
                Learner.enter(prefs, language)
                book = opened
            } catch (e: NativeException) {
                openError = e.message
            }
        }
    }
    DisposableEffect(path) {
        onDispose { book?.let { NativeCore.closeEbook(it.id) } }
    }
    FullScreen()
    VolumeKeysSetBrightness()

    val current = book
    when {
        openError != null -> Column {
            ScreenHeader(path.substringAfterLast('/'), onBack)
            Text("Couldn't open this book: $openError", modifier = Modifier.padding(32.dp), fontSize = 18.sp)
        }
        current == null -> Text("Opening…", modifier = Modifier.padding(32.dp), fontSize = 18.sp)
        else -> Ebook(current, path, prefs, language, onBack)
    }
}

/** A loaded chapter's paragraphs (as the page laid them out) and their sentences. */
private class Chapter(val index: Int, val blocks: List<String>, val sentences: List<SentenceSpan>) {
    fun text(i: Int): String? {
        val s = sentences.getOrNull(i) ?: return null
        return blocks.getOrNull(s.block)?.codepointRange(s.start, s.end)
    }

    /** The sentence holding codepoint [cp] of paragraph [block], or the next one in it. */
    fun sentenceAt(block: Int, cp: Int): Int? =
        sentences.indexOfFirst { it.block == block && cp < it.end }.takeIf { it >= 0 }
}

private fun String.codepointRange(start: Int, end: Int): String {
    val count = codePointCount(0, length)
    return substring(offsetByCodePoints(0, start.coerceIn(0, count)), offsetByCodePoints(0, end.coerceIn(0, count)))
}

/** Where the page script should open a chapter: reader.js `target`. */
private fun startTarget() = JSONObject().put("kind", "start")
private fun endTarget() = JSONObject().put("kind", "end")
private fun blockTarget(block: Int) = JSONObject().put("kind", "block").put("block", block)
private fun fragmentTarget(fragment: String) = JSONObject().put("kind", "fragment").put("fragment", fragment)

/** The layouts the bar cycles through, and their labels. */
private val LAYOUTS = listOf("auto" to "Layout: book", "vertical" to "Layout: vertical", "horizontal" to "Layout: horizontal")

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun Ebook(book: EpubInfo, path: String, prefs: Prefs, language: Language, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lastChapter = book.spine.size - 1
    val saved = remember { prefs.ebookPosition(path) }

    var chapterIndex by remember { mutableIntStateOf((saved?.chapter ?: 0).coerceIn(0, lastChapter)) }
    var chapter by remember { mutableStateOf<Chapter?>(null) }
    var page by remember { mutableIntStateOf(0) }
    var pages by remember { mutableIntStateOf(1) }
    var topBlock by remember { mutableIntStateOf(saved?.block ?: 0) }
    var selected by remember { mutableStateOf<Int?>(null) }
    var lookupAt by remember { mutableStateOf<Int?>(null) }
    // The word the panel shows, as (sentence, codepoints in it): the page
    // marks only that word, since the panel already shows the sentence.
    var word by remember { mutableStateOf<Pair<Int, IntRange>?>(null) }
    var chrome by remember { mutableStateOf(false) }
    var showToc by remember { mutableStateOf(false) }
    var showMarks by remember { mutableStateOf(false) }
    var panelSide by remember { mutableStateOf(prefs.panelSide) }
    var studying by remember { mutableStateOf(prefs.studyMode && prefs.learnEnabled) }
    var notice by remember { mutableStateOf<String?>(null) }
    var marks by remember { mutableStateOf<List<Bookmark>>(emptyList()) }
    var card by remember { mutableStateOf<JSONObject?>(null) }
    var cardFor by remember { mutableStateOf<Pair<String?, BubbleRef>?>(null) }
    // The AI fallback for the card editor, captured with the bubble or
    // sentence the card came from; null when AI is off.
    var cardDefine by remember { mutableStateOf<(suspend (String) -> DefineOutcome)?>(null) }
    var textZoom by remember { mutableIntStateOf(prefs.ebookTextZoom) }
    var margin by remember { mutableIntStateOf(prefs.ebookMargin(path)) }
    var panelScale by remember { mutableIntStateOf(prefs.panelTextScale) }
    var panelFull by remember { mutableStateOf(prefs.panelFullScreen) }
    // A span chosen by press-and-hold, as codepoints of the selected
    // sentence: looked up exactly, instead of from a tapped character.
    var lookupSpan by remember { mutableStateOf<IntRange?>(null) }
    var layout by remember { mutableStateOf(prefs.ebookLayout(path)) }
    // A bookmark whose chapter is loading: its sentence is selected once
    // the chapter's sentences are known.
    var jump by remember { mutableStateOf<Bookmark?>(null) }
    var restore by remember { mutableStateOf<Bookmark?>(null) }
    // Bumped when the panel closes, to rescan the page's study marks.
    var rescan by remember { mutableIntStateOf(0) }

    val bridge = remember { EbookBridge() }
    val webView = remember { createWebView(context, book.id, bridge, textZoom) }
    DisposableEffect(webView) { onDispose { webView.destroy() } }

    // Guarded: Compose effects can run before the chapter's script has
    // defined `wns` (the first frame, or a chapter still loading).
    fun js(code: String) = webView.evaluateJavascript("window.wns && $code", null)

    // The page's tone: sepia if Settings asks for it, else the app's
    // theme. A chapter that loads later reads it from the bridge on
    // start; the one showing is recoloured in place.
    val pageInk = ebookPageInk(prefs.ebookPage, LocalAppearance.current.isDark())
    val tone = when (pageInk) {
        SepiaInk -> "sepia"
        DarkInk -> "dark"
        else -> "light"
    }
    LaunchedEffect(tone) {
        bridge.tone = tone
        webView.setBackgroundColor(pageInk.paper.toArgb())
        js("wns.setTone('$tone')")
    }

    fun select(sentence: Int?, at: Int? = null, span: IntRange? = null) {
        selected = sentence
        lookupAt = at
        lookupSpan = span
        restore = null
    }

    /** Opens chapter [index] at [target] (a reader.js target). */
    fun load(index: Int, target: JSONObject) {
        val i = index.coerceIn(0, lastChapter)
        bridge.config = JSONObject()
            .put("mode", layout)
            .put("rtl", book.rtl)
            .put("margin", margin)
            .put("target", target)
            .toString()
        chapterIndex = i
        chapter = null
        select(null)
        webView.loadUrl(chapterUrl(book.spine[i]))
    }

    suspend fun loadMarks(): List<Bookmark> = withContext(Dispatchers.IO) {
        runCatching { NativeCore.bookmarks(path) }.getOrDefault(emptyList())
    }

    // The page script's calls, always on the main thread. Kept current
    // with rememberUpdatedState so the bridge never calls a stale closure.
    val onChapter by rememberUpdatedState { json: String ->
        val data = JSONObject(json)
        val loadedPath = data.optString("path").removePrefix("/")
        if (loadedPath == book.spine.getOrNull(chapterIndex)) {
            val blocks = data.getJSONArray("blocks").strings()
            val index = chapterIndex
            scope.launch {
                val sentences = withContext(Dispatchers.IO) { runCatching { NativeCore.sentences(blocks, language) }.getOrDefault(emptyList()) }
                if (index != chapterIndex) return@launch
                val loaded = Chapter(index, blocks, sentences)
                chapter = loaded
                jump?.takeIf { it.page == index }?.let { mark ->
                    selected = mark.sentenceIn(loaded)
                    lookupAt = null
                    restore = mark
                }
                jump = null
            }
        }
    }
    val onPage by rememberUpdatedState { newPage: Int, count: Int, block: Int ->
        page = newPage
        pages = count
        topBlock = block
        prefs.setEbookPosition(path, EbookPosition(chapterIndex, block))
    }
    // Taps in the page only ever mean text: page turns and the bar have
    // buttons of their own around it, so a word by the edge is a word.
    val onTap by rememberUpdatedState { block: Int, cp: Int, _: Double, _: Double ->
        val loaded = chapter
        val sentence = if (block >= 0 && loaded != null) loaded.sentenceAt(block, cp) else null
        when {
            sentence != null && loaded != null -> select(sentence, (cp - loaded.sentences[sentence].start).coerceAtLeast(0))
            selected != null -> select(null)
            chrome -> chrome = false
        }
    }
    // Press and hold, then drag: exactly that span of the paragraph, cut to
    // the sentence it starts in.
    val onSelectSpan by rememberUpdatedState { block: Int, start: Int, end: Int ->
        val loaded = chapter
        val sentence = loaded?.sentenceAt(block, start)
        if (loaded != null && sentence != null) {
            val s = loaded.sentences[sentence]
            val from = (start - s.start).coerceAtLeast(0)
            val to = minOf(end, s.end) - s.start
            if (to > from) select(sentence, span = from until to)
        }
    }
    val onEdge by rememberUpdatedState { direction: Int ->
        when {
            direction > 0 && chapterIndex < lastChapter -> load(chapterIndex + 1, startTarget())
            direction < 0 && chapterIndex > 0 -> load(chapterIndex - 1, endTarget())
            direction > 0 -> notice = "The end of the book"
        }
    }
    val onLink by rememberUpdatedState { href: String ->
        val uri = Uri.parse(href)
        if (uri.host == BOOK_HOST) {
            val target = uri.path.orEmpty().removePrefix("/")
            val index = book.spine.indexOf(target)
            if (index >= 0) load(index, uri.fragment?.let(::fragmentTarget) ?: startTarget())
        }
    }
    LaunchedEffect(bridge) {
        bridge.chapterLoaded = { onChapter(it) }
        bridge.pageShown = { p, n, b -> onPage(p, n, b) }
        bridge.tapped = { b, cp, fx, fy -> onTap(b, cp, fx, fy) }
        bridge.selectedSpan = { b, start, end -> onSelectSpan(b, start, end) }
        bridge.edge = { onEdge(it) }
        bridge.link = { onLink(it) }
        load(chapterIndex, if (saved != null) blockTarget(saved.block) else startTarget())
        marks = loadMarks()
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(3000)
            notice = null
        }
    }

    // The selection, highlighted on the page (which turns to it): the
    // looked-up word when there is one, else the tapped character while its
    // lookup runs (or finds nothing), else the whole sentence (one reached
    // by Previous/Next or a bookmark without a word).
    val loaded = chapter
    LaunchedEffect(selected, loaded, word, lookupAt, lookupSpan) {
        val index = selected
        val s = index?.let { loaded?.sentences?.getOrNull(it) }
        val span = word?.takeIf { it.first == index }?.second ?: lookupSpan
        val at = lookupAt
        when {
            s == null -> js("wns.clearSelection()")
            span != null -> js("wns.select(${s.block},${s.start + span.first},${s.start + span.last + 1})")
            at != null -> js("wns.select(${s.block},${s.start + at},${s.start + at + 1})")
            else -> js("wns.select(${s.block},${s.start},${s.end})")
        }
    }

    // Study mode's marks over the whole chapter: new words underlined,
    // ones that needed help shaded, as in the panel.
    LaunchedEffect(loaded, studying, rescan) {
        if (loaded == null) return@LaunchedEffect
        if (!studying) {
            js("wns.marks([])")
            return@LaunchedEffect
        }
        val list = withContext(Dispatchers.IO) {
            val out = JSONArray()
            loaded.blocks.forEachIndexed { i, text ->
                if (text.isBlank()) return@forEachIndexed
                Learner.scan(text).forEach { t ->
                    val status = when (t.status) {
                        WordStatus.UNKNOWN -> "u"
                        WordStatus.LEARNING -> "l"
                        WordStatus.KNOWN -> null
                    }
                    if (status != null) out.put(JSONArray().put(i).put(t.start).put(t.length).put(status))
                }
            }
            out
        }
        if (chapter === loaded) js("wns.marks($list)")
    }

    fun reloadHere() = load(chapterIndex, blockTarget(topBlock))

    fun jumpTo(mark: Bookmark) {
        showMarks = false
        chrome = false
        val current = chapter
        if (mark.page == chapterIndex && current != null) {
            selected = mark.sentenceIn(current)
            lookupAt = null
            restore = mark
        } else {
            jump = mark
            load(mark.page, startTarget())
        }
    }

    fun deleteMark(mark: Bookmark) {
        scope.launch {
            val failure = withContext(Dispatchers.IO) { runCatching { NativeCore.deleteBookmark(mark.id) }.exceptionOrNull() }
            if (failure != null) notice = "Couldn't delete the bookmark: ${failure.message}"
            marks = loadMarks()
        }
    }

    // Back closes the panel (full screen, it's a screen of its own) before
    // it leaves the book.
    BackHandler(enabled = selected != null && !showMarks && !showToc && card == null) { select(null) }
    BackHandler(enabled = showMarks || showToc) {
        showMarks = false
        showToc = false
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val panelWidth = (maxWidth * PANEL_SHARE).coerceAtLeast(minOf(PANEL_MIN_WIDTH, maxWidth * PANEL_MAX_SHARE))
        val panelHeight = panelHeightFor(maxWidth, maxHeight)

        fun turn(direction: Int) {
            select(null)
            js("wns.turn($direction)")
        }
        // While the panel is up the page moves out from under it, as a
        // manga page does: it shrinks to the rest of the screen, and
        // reader.js lays it out again there with the selection in view.
        val panelOpen = selected != null && loaded != null
        val fitted = panelSide.fitting(maxWidth)
        // Covering the screen, the panel hides the page rather than
        // making room beside it, so the page is left as it is.
        val covers = panelCovers(panelFull, fitted, maxHeight)
        val room = when {
            !panelOpen || covers -> Modifier
            fitted == PanelSide.LEFT -> Modifier.padding(start = panelWidth)
            fitted == PanelSide.RIGHT -> Modifier.padding(end = panelWidth)
            fitted == PanelSide.TOP -> Modifier.padding(top = panelHeight)
            else -> Modifier.padding(bottom = panelHeight)
        }
        // The page between its controls: a page-turn strip down each side
        // (the next page is on the left in a right-to-left book, as in
        // manga), the menu button above and the page count below.
        // The bars and strips beside the page share its paper, so a
        // sepia page isn't framed in white or black.
        PagePaper(pageInk, Modifier.fillMaxSize().then(room)) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().height(CONTROL_BAR),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${book.title}  ·  ${language.label}",
                        modifier = Modifier.weight(1f).padding(start = 16.dp),
                        fontSize = 14.sp,
                        color = LocalInk.current.dim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = { chrome = !chrome }) { Text("☰ Menu", fontSize = 16.sp) }
                }
                Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    PageTurnStrip(if (book.rtl) "›" else "‹") { turn(if (book.rtl) 1 else -1) }
                    AndroidView(factory = { webView }, modifier = Modifier.weight(1f).fillMaxHeight())
                    PageTurnStrip(if (book.rtl) "‹" else "›") { turn(if (book.rtl) -1 else 1) }
                }
                Text(
                    "Ch. ${chapterIndex + 1}/${book.spine.size}  ·  ${page + 1}/$pages",
                    modifier = Modifier.fillMaxWidth().height(CONTROL_BAR).padding(top = 6.dp),
                    fontSize = 15.sp,
                    color = LocalInk.current.dim,
                    textAlign = TextAlign.Center,
                )
            }
        }

        val sentenceIndex = selected
        val sentence = sentenceIndex?.let { loaded?.text(it) }
        if (loaded != null && sentenceIndex != null && sentence != null) {
            val where = BubbleRef(book.title, chapterIndex + 1, sentenceIndex, sentence)
            val markHere = marks.firstOrNull { it.page == chapterIndex && it.sentenceIn(loaded) == sentenceIndex }
            val aiQuestion = { highlight: String? ->
                AiQuestion(
                    dialog = sentence,
                    previous = loaded.text(sentenceIndex - 1),
                    next = loaded.text(sentenceIndex + 1),
                    highlight = highlight,
                    title = book.title,
                    page = chapterIndex + 1,
                    block = sentenceIndex,
                    medium = "novel",
                    language = language,
                )
            }
            SidePanel(fitted, panelWidth, panelHeight, covers) { modifier ->
                BubblePanel(
                    text = sentence,
                    position = sentenceIndex,
                    count = loaded.sentences.size,
                    side = panelSide,
                    aiEnabled = prefs.aiEnabled,
                    aiLabel = prefs.provider().label,
                    bookmarked = markHere != null,
                    restore = restore,
                    learning = prefs.learnEnabled,
                    studying = studying,
                    where = where,
                    language = language,
                    askAi = { highlight, fresh -> AiClient.ask(context, prefs, aiQuestion(highlight), fresh) },
                    askQuiz = { unfamiliar, fresh -> AiClient.quiz(context, prefs, aiQuestion(null), unfamiliar, fresh) },
                    askFollowUp = { translation, chatKey, history, question ->
                        AiClient.followUp(context, prefs, aiQuestion(null), translation, chatKey, history, question)
                    },
                    onStudyChange = {
                        studying = it
                        prefs.studyMode = it
                    },
                    onSideChange = {
                        panelSide = it
                        prefs.panelSide = it
                    },
                    onAddCard = { request ->
                        card = CardMaker.noteInput(prefs, request, sentence, book.title, chapterIndex + 1)
                        cardFor = (if (request.kind == "word") request.term else null) to where
                        cardDefine = if (prefs.aiEnabled) ({ text: String -> AiClient.define(context, prefs, aiQuestion(null), text) }) else null
                    },
                    onToggleBookmark = { word, wordStart ->
                        val existing = markHere
                        val chapterNow = chapterIndex
                        scope.launch {
                            val failure = withContext(Dispatchers.IO) {
                                runCatching {
                                    if (existing != null) {
                                        NativeCore.deleteBookmark(existing.id)
                                    } else {
                                        NativeCore.saveBookmark(path, chapterNow, sentenceIndex, sentence, word.orEmpty(), wordStart)
                                    }
                                }.exceptionOrNull()
                            }
                            notice = when {
                                failure != null -> "Couldn't save the bookmark: ${failure.message}"
                                existing != null -> "Bookmark removed"
                                else -> "Bookmarked"
                            }
                            marks = loadMarks()
                        }
                    },
                    onPrevious = { if (sentenceIndex > 0) select(sentenceIndex - 1) },
                    onNext = { if (sentenceIndex + 1 < loaded.sentences.size) select(sentenceIndex + 1) },
                    onClose = {
                        select(null)
                        rescan++
                    },
                    modifier = modifier,
                    unit = "Sentence",
                    lookupAt = lookupAt,
                    lookupSpan = lookupSpan,
                    // In proportion to the book's text.
                    textScale = panelScale / 100f * textZoom / 100f,
                    onTextScale = { delta ->
                        panelScale = (panelScale + delta).coerceIn(40, 200)
                        prefs.panelTextScale = panelScale
                    },
                    fullScreen = covers,
                    // Null when the screen is too short for anything but full
                    // screen: there'd be nothing to switch to.
                    onFullScreen = if (covers && !panelFull) {
                        null
                    } else {
                        {
                            panelFull = it
                            prefs.panelFullScreen = it
                        }
                    },
                    onWordChange = { range -> word = range?.let { sentenceIndex to it } },
                )
            }
        }

        if (chrome) {
            EbookChrome(
                title = book.title,
                chapter = chapterIndex,
                chapterCount = book.spine.size,
                page = page,
                pageCount = pages,
                bookmarkCount = marks.size,
                layoutLabel = LAYOUTS.firstOrNull { it.first == layout }?.second ?: LAYOUTS[0].second,
                onBack = onBack,
                onContents = { showToc = true },
                onBookmarks = { showMarks = true },
                onTextSize = { delta ->
                    textZoom = (textZoom + delta).coerceIn(60, 250)
                    prefs.ebookTextZoom = textZoom
                    webView.settings.textZoom = textZoom
                    reloadHere()
                },
                margin = margin,
                onMargin = { delta ->
                    margin = (margin + delta).coerceIn(0, 120)
                    prefs.setEbookMargin(path, margin)
                    reloadHere()
                },
                onLayout = {
                    val next = LAYOUTS[(LAYOUTS.indexOfFirst { it.first == layout } + 1) % LAYOUTS.size].first
                    layout = next
                    prefs.setEbookLayout(path, next)
                    reloadHere()
                },
                onGoToPage = { js("wns.goPage($it)") },
            )
        }

        if (showToc) {
            Contents(
                book = book,
                current = chapterIndex,
                onPick = { index, fragment ->
                    showToc = false
                    chrome = false
                    load(index, if (fragment.isNotEmpty()) fragmentTarget(fragment) else startTarget())
                },
                onClose = { showToc = false },
            )
        }

        if (showMarks) {
            BookmarkList(
                marks = marks,
                onJump = ::jumpTo,
                onDelete = ::deleteMark,
                onClose = { showMarks = false },
                place = { "ch. ${it.page + 1}" },
                emptyHint = "No bookmarks yet. Tap a sentence and tap ☆ Mark in its panel.",
            )
        }

        notice?.let {
            Text(
                it,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp)
                    .background(LocalInk.current.text)
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                color = LocalInk.current.paper,
                fontSize = 18.sp,
            )
        }

        card?.let { note ->
            CardFlow(
                prefs = prefs,
                language = language,
                bookId = book.id,
                page = null,
                bubble = null,
                note = note,
                askDefine = cardDefine,
                onDone = { message, term ->
                    val made = cardFor
                    if (message != null && made != null && prefs.learnEnabled) {
                        scope.launch(Dispatchers.IO) { Learner.card(term, made.second) }
                    }
                    card = null
                    cardFor = null
                    cardDefine = null
                    notice = message
                },
            )
        }
    }
}

/**
 * The sentence of [chapter] this bookmark points at: the one at its index
 * if the text still matches, else the first with its text (a different
 * WebView may split paragraphs differently), else whatever is at its index.
 */
private fun Bookmark.sentenceIn(chapter: Chapter): Int? {
    if (chapter.text(block) == text) return block
    val moved = chapter.sentences.indices.firstOrNull { chapter.text(it) == text }
    if (moved != null) return moved
    return block.takeIf { it in chapter.sentences.indices }
}

/** Height of the bars above and below the page. */
private val CONTROL_BAR = 36.dp

/**
 * A full-height button beside the page that turns it. The arrow points
 * the way the reader's eye moves: "›" on the left of a right-to-left
 * book is still the next page.
 */
@Composable
private fun PageTurnStrip(arrow: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .width(44.dp)
            .fillMaxHeight()
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(arrow, fontSize = 30.sp, color = LocalInk.current.faint)
    }
}

private const val BOOK_HOST = "book.wns"

private fun chapterUrl(zipPath: String) = "https://$BOOK_HOST/" + Uri.encode(zipPath, "/")

/**
 * The page script's way back into Kotlin (`window.WnsBridge`). Calls
 * arrive on the WebView's JavaBridge thread and are posted to the main
 * thread before the callbacks run.
 */
private class EbookBridge {
    private val main = Handler(Looper.getMainLooper())

    /** What reader.js reads on start: layout, direction, margin, where to open. */
    @Volatile var config: String = "{}"

    /** The page's colours in reader.js: "light", "dark" or "sepia" ([ebookPageInk]). */
    @Volatile var tone: String = "light"

    var chapterLoaded: (String) -> Unit = {}
    var pageShown: (Int, Int, Int) -> Unit = { _, _, _ -> }
    var tapped: (Int, Int, Double, Double) -> Unit = { _, _, _, _ -> }
    var selectedSpan: (Int, Int, Int) -> Unit = { _, _, _ -> }
    var edge: (Int) -> Unit = {}
    var link: (String) -> Unit = {}

    @JavascriptInterface fun config(): String = config

    @JavascriptInterface fun tone(): String = tone

    @JavascriptInterface fun onChapter(json: String) { main.post { chapterLoaded(json) } }

    @JavascriptInterface fun onPage(page: Int, pages: Int, block: Int) { main.post { pageShown(page, pages, block) } }

    @JavascriptInterface fun onTap(block: Int, cp: Int, fx: Double, fy: Double) { main.post { tapped(block, cp, fx, fy) } }

    /** Press and hold, then drag: codepoints [start] until [end] of paragraph [block]. */
    @JavascriptInterface fun onSelect(block: Int, start: Int, end: Int) { main.post { selectedSpan(block, start, end) } }

    @JavascriptInterface fun onEdge(direction: Int) { main.post { edge(direction) } }

    @JavascriptInterface fun onLink(href: String) { main.post { link(href) } }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createWebView(context: Context, bookId: Int, bridge: EbookBridge, textZoom: Int): WebView {
    // Debug builds: the page can be inspected from a desktop Chrome
    // (chrome://inspect), and its console goes to `adb logcat -s wns-ebook`.
    val debuggable = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    if (debuggable) WebView.setWebContentsDebuggingEnabled(true)
    return WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.textZoom = textZoom
        // Never zoom out to show a whole wide page (see BookClient's viewport tag).
        settings.loadWithOverviewMode = false
        settings.useWideViewPort = false
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        isLongClickable = false
        setOnLongClickListener { true }
        addJavascriptInterface(bridge, "WnsBridge")
        webViewClient = BookClient(context, bookId)
        webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                android.util.Log.i("wns-ebook", "${message.messageLevel()} ${message.sourceId()}:${message.lineNumber()} ${message.message()}")
                return true
            }
        }
    }
}

/**
 * Answers the WebView's requests from the book. Anything not on
 * [BOOK_HOST] is refused, so a book can't reach the network.
 */
private class BookClient(private val context: Context, private val bookId: Int) : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
        val url = request.url
        if (url.host != BOOK_HOST) return notFound()
        val path = url.path.orEmpty().removePrefix("/")
        if (path.startsWith(ASSET_PREFIX)) {
            val name = path.removePrefix(ASSET_PREFIX)
            val bytes = runCatching { context.assets.open("ebook/$name").use { it.readBytes() } }.getOrNull() ?: return notFound()
            val mime = if (name.endsWith(".js")) "text/javascript" else "text/css"
            return WebResourceResponse(mime, "utf-8", ByteArrayInputStream(bytes))
        }
        val bytes = NativeCore.ebookFile(bookId, path) ?: return notFound()
        val mime = NativeCore.ebookMediaType(bookId, path)
        val isPage = mime == "application/xhtml+xml" || mime == "text/html"
        val body = if (isPage) withReader(bytes) else bytes
        val charset = if (isPage || mime.startsWith("text/")) "utf-8" else null
        return WebResourceResponse(mime, charset, ByteArrayInputStream(body))
    }

    private fun notFound() = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    /** A chapter with reader.css and reader.js added at the end of its head. */
    private fun withReader(bytes: ByteArray): ByteArray {
        val page = bytes.toString(Charsets.UTF_8)
        // The viewport pinned to the screen at scale 1: without it the
        // WebView zooms out to fit a chapter whose vertical text overflows
        // sideways, and reports a viewport several screens wide.
        val tags = "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, minimum-scale=1, maximum-scale=1, user-scalable=no\"/>" +
            "<link rel=\"stylesheet\" type=\"text/css\" href=\"/${ASSET_PREFIX}reader.css\"/>" +
            "<script type=\"text/javascript\" src=\"/${ASSET_PREFIX}reader.js\"></script>"
        val head = Regex("</head\\s*>", RegexOption.IGNORE_CASE).find(page)
        val body = Regex("</body\\s*>", RegexOption.IGNORE_CASE).find(page)
        val out = when {
            head != null -> page.substring(0, head.range.first) + tags + page.substring(head.range.first)
            body != null -> page.substring(0, body.range.first) + tags + page.substring(body.range.first)
            else -> page + tags
        }
        return out.toByteArray(Charsets.UTF_8)
    }

    companion object {
        const val ASSET_PREFIX = "__wns/"
    }
}

/** The bar shown by a tap at the top: title, contents, bookmarks, text size, layout, and the page in the chapter. */
@Composable
private fun EbookChrome(
    title: String,
    chapter: Int,
    chapterCount: Int,
    page: Int,
    pageCount: Int,
    bookmarkCount: Int,
    layoutLabel: String,
    onBack: () -> Unit,
    onContents: () -> Unit,
    onBookmarks: () -> Unit,
    onTextSize: (Int) -> Unit,
    margin: Int,
    onMargin: (Int) -> Unit,
    onLayout: () -> Unit,
    onGoToPage: (Int) -> Unit,
) {
    var slider by remember(page) { mutableFloatStateOf(page.toFloat()) }
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
        Column(modifier = Modifier.fillMaxWidth().background(LocalInk.current.paper)) {
            ScreenHeader(title, onBack, backLabel = "‹ Library", titleSize = 20) {
                TextButton(onClick = onContents) { ButtonLabel("Contents") }
                TextButton(onClick = onBookmarks) { ButtonLabel(if (bookmarkCount > 0) "Bookmarks ($bookmarkCount)" else "Bookmarks") }
                ThemeToggleButton()
            }
            // Wraps onto a second line on a phone.
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Text", fontSize = 18.sp, modifier = Modifier.padding(start = 8.dp))
                    TextButton(onClick = { onTextSize(-10) }) { ButtonLabel("A−") }
                    TextButton(onClick = { onTextSize(10) }) { ButtonLabel("A+", fontSize = 20) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Margin $margin", fontSize = 18.sp, maxLines = 1, softWrap = false, modifier = Modifier.padding(start = 8.dp))
                    TextButton(onClick = { onMargin(-8) }, enabled = margin > 0) { ButtonLabel("−", fontSize = 20) }
                    TextButton(onClick = { onMargin(8) }) { ButtonLabel("+", fontSize = 20) }
                }
                TextButton(onClick = onLayout) { ButtonLabel(layoutLabel) }
            }
            HorizontalDivider(color = LocalInk.current.text)
        }
        Column(modifier = Modifier.fillMaxWidth().background(LocalInk.current.paper)) {
            HorizontalDivider(color = LocalInk.current.text)
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Ch. ${chapter + 1}/$chapterCount  ·  ${slider.roundToInt() + 1}/$pageCount", modifier = Modifier.padding(end = 12.dp), fontSize = 18.sp, maxLines = 1, softWrap = false)
                if (pageCount > 1) {
                    Slider(
                        value = slider,
                        onValueChange = { slider = it },
                        onValueChangeFinished = { onGoToPage(slider.roundToInt()) },
                        valueRange = 0f..(pageCount - 1).toFloat(),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** The table of contents (or, for a book without one, the chapters in order). */
@Composable
private fun Contents(book: EpubInfo, current: Int, onPick: (spine: Int, fragment: String) -> Unit, onClose: () -> Unit) {
    val entries = book.toc.filter { it.spine >= 0 }.ifEmpty {
        book.spine.mapIndexed { i, p -> EpubTocEntry("Chapter ${i + 1}", p, "", 0, i) }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LocalInk.current.paper)
            .pointerInput(Unit) { awaitEachGesture { do { val event = awaitPointerEvent() } while (event.changes.any { it.pressed }) } },
    ) {
        ScreenHeader("Contents", onBack = onClose)
        LazyColumn(modifier = Modifier.weight(1f)) {
            itemsIndexed(entries) { _, entry ->
                Text(
                    entry.title.ifEmpty { "Chapter ${entry.spine + 1}" },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPick(entry.spine, entry.fragment) }
                        .padding(start = (24 + 24 * entry.depth).dp, end = 24.dp, top = 14.dp, bottom = 14.dp),
                    fontSize = 20.sp,
                    fontWeight = if (entry.spine == current) FontWeight.Bold else FontWeight.Normal,
                )
                HorizontalDivider(color = LocalInk.current.rule)
            }
        }
    }
}
