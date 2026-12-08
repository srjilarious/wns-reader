// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

package com.walknsqualk.wnsreader

import androidx.compose.foundation.clickable
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.TextStyle
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class PanelView { DICTIONARY, AI }

private sealed interface AiState {
    data object Idle : AiState
    data object Asking : AiState
    data class Done(val outcome: AiOutcome) : AiState
}

/** Study mode's question about the bubble, before the translation. */
private sealed interface QuizState {
    data object Idle : QuizState
    data object Asking : QuizState
    data class Ready(val quiz: Quiz, val picked: Int? = null) : QuizState
    data class Failed(val message: String) : QuizState
}

/**
 * The selected bubble's text, what a tap on it finds in the dictionary,
 * and what the AI says about it -- gw-read's OCR dialog, lookup panel and
 * AI panel in one.
 *
 * Tapping a character looks up what the text could start with there
 * (gw-yomi's Yomitan-style scan and deinflection), lists the words found
 * best first, and underlines the span the focused word covers. The AI
 * view asks about the whole bubble, with the focused word as the
 * highlight, once per bubble (gw-yomi's cache answers repeats); under the
 * answer, follow-up questions about it can be asked, and each reply's
 * explained words and grammar go into the learner log. Card makes an
 * Anki card from the focused word, or from the whole bubble when only the
 * AI answer is up. Mark bookmarks the bubble with the focused word;
 * opened from a bookmark ([restore]), the panel looks that word up again.
 *
 * Study mode ([studying], gw-read's `L`) underlines the words the learner
 * model calls new and shades the ones that have needed help, and the AI
 * view asks a multiple-choice question about the bubble before it
 * translates. With the learner log on ([learning]), every lookup, mark,
 * quiz answer and follow-up is recorded whether study mode is on or not.
 *
 * The ebook screen uses the same panel for a sentence: [unit] names what
 * the text is, and [lookupAt] (a codepoint of it) is the word the reader
 * tapped on the page, looked up as the panel opens. [onWordChange] hears
 * which span of the text (codepoints) the panel is showing a word for, so
 * the page can mark just that word; null when it shows none.
 */
@Composable
fun BubblePanel(
    text: String,
    position: Int,
    count: Int,
    side: PanelSide,
    aiEnabled: Boolean,
    aiLabel: String,
    bookmarked: Boolean,
    restore: Bookmark?,
    learning: Boolean,
    studying: Boolean,
    where: BubbleRef,
    language: Language,
    askAi: suspend (highlight: String?, fresh: Boolean) -> AiOutcome,
    askQuiz: suspend (unfamiliar: List<String>, fresh: Boolean) -> AiOutcome,
    askFollowUp: suspend (translation: String, chatKey: String, history: List<ChatTurn>, question: String) -> ChatOutcome,
    onStudyChange: (Boolean) -> Unit,
    onSideChange: (PanelSide) -> Unit,
    onAddCard: (CardRequest) -> Unit,
    onToggleBookmark: (word: String?, wordStart: Int) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    unit: String = "Bubble",
    lookupAt: Int? = null,
    lookupSpan: IntRange? = null,
    textScale: Float = 1f,
    onTextScale: ((delta: Int) -> Unit)? = null,
    fullScreen: Boolean = false,
    onFullScreen: ((Boolean) -> Unit)? = null,
    onWordChange: (IntRange?) -> Unit = {},
) {
    // Every size in the panel is in sp, so scaling the font scale scales
    // the panel's text, and nothing else.
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale * textScale)) {
        PanelContent(
            text, position, count, side, aiEnabled, aiLabel, bookmarked, restore, learning, studying, where, language,
            askAi, askQuiz, askFollowUp, onStudyChange, onSideChange, onAddCard, onToggleBookmark, onPrevious, onNext, onClose,
            modifier, unit, lookupAt, lookupSpan, onTextScale, fullScreen, onFullScreen, onWordChange,
        )
    }
}

@Composable
private fun PanelContent(
    text: String,
    position: Int,
    count: Int,
    side: PanelSide,
    aiEnabled: Boolean,
    aiLabel: String,
    bookmarked: Boolean,
    restore: Bookmark?,
    learning: Boolean,
    studying: Boolean,
    where: BubbleRef,
    language: Language,
    askAi: suspend (highlight: String?, fresh: Boolean) -> AiOutcome,
    askQuiz: suspend (unfamiliar: List<String>, fresh: Boolean) -> AiOutcome,
    askFollowUp: suspend (translation: String, chatKey: String, history: List<ChatTurn>, question: String) -> ChatOutcome,
    onStudyChange: (Boolean) -> Unit,
    onSideChange: (PanelSide) -> Unit,
    onAddCard: (CardRequest) -> Unit,
    onToggleBookmark: (word: String?, wordStart: Int) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
    unit: String,
    lookupAt: Int?,
    lookupSpan: IntRange?,
    onTextScale: ((delta: Int) -> Unit)?,
    fullScreen: Boolean,
    onFullScreen: ((Boolean) -> Unit)?,
    onWordChange: (IntRange?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var lookup by remember(text) { mutableStateOf<LookupResult?>(null) }
    var focused by remember(text) { mutableIntStateOf(0) }
    var view by remember(text) { mutableStateOf(PanelView.DICTIONARY) }
    var ai by remember(text) { mutableStateOf<AiState>(AiState.Idle) }
    var quiz by remember(text) { mutableStateOf<QuizState>(QuizState.Idle) }
    val chat = remember(text) { mutableStateListOf<ChatTurn>() }
    // Bumped by anything that changes how a word shows, to rescan.
    var logged by remember { mutableIntStateOf(0) }
    var tokens by remember(text) { mutableStateOf<List<StudyToken>>(emptyList()) }

    LaunchedEffect(text, studying, logged) {
        tokens = if (studying) withContext(Dispatchers.IO) { Learner.scan(text) } else emptyList()
    }

    fun show(result: LookupResult) {
        lookup = result
        focused = 0
        view = PanelView.DICTIONARY
        if (learning && result.found) {
            scope.launch {
                withContext(Dispatchers.IO) { Learner.lookup(result.groups.first(), where) }
                logged++
            }
        }
    }

    // Exactly [span] (codepoints of the text), as press-and-hold chose it:
    // only that text is looked up, so part of a long compound can be.
    fun lookUpSpan(span: IntRange) {
        val part = text.codepointSlice(span)
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { NativeCore.lookup(part, 0, language) }.getOrNull() } ?: return@launch
            show(if (result.found) result.copy(start = result.start + span.first) else result)
        }
    }

    fun lookUp(at: Int) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { NativeCore.lookup(text, at, language) }.getOrNull() } ?: return@launch
            lookup = result
            focused = 0
            view = PanelView.DICTIONARY
            if (learning && result.found) {
                withContext(Dispatchers.IO) { Learner.lookup(result.groups.first(), where) }
                logged++
            }
        }
    }

    // Opened by a tap on a word (the ebook page): look that word up.
    LaunchedEffect(text, lookupAt) {
        if (lookupAt != null && lookupAt >= 0) lookUp(lookupAt)
    }

    // Opened by press-and-hold on the page: look up exactly that span.
    LaunchedEffect(text, lookupSpan) {
        if (lookupSpan != null && !lookupSpan.isEmpty()) lookUpSpan(lookupSpan)
    }

    // Opened from a bookmark: look its word up again and focus it.
    LaunchedEffect(text, restore) {
        val mark = restore?.takeIf { it.word.isNotEmpty() } ?: return@LaunchedEffect
        val result = withContext(Dispatchers.IO) { runCatching { NativeCore.lookup(text, mark.wordStart, language) }.getOrNull() } ?: return@LaunchedEffect
        lookup = result
        focused = result.groups.indexOfFirst { it.term == mark.word }.coerceAtLeast(0)
        view = PanelView.DICTIONARY
    }

    val current = lookup
    val word = current?.takeIf { it.found }?.let { it.groups.getOrNull(focused) ?: it.groups.first() }
    val highlight = word?.let { current.start until current.start + it.length }
    // The looked-up span as written in the bubble: the AI's "highlighted" word.
    val highlightText = highlight?.let { text.codepointSlice(it) }
    val reportWord by rememberUpdatedState(onWordChange)
    LaunchedEffect(highlight) { reportWord(highlight) }
    val answer = (ai as? AiState.Done)?.outcome as? AiOutcome.Answer
    val aiAnswer = answer?.text

    fun ask(fresh: Boolean) {
        ai = AiState.Asking
        scope.launch {
            val outcome = askAi(highlightText, fresh)
            ai = AiState.Done(outcome)
            chat.clear()
            if (outcome is AiOutcome.Answer) chat.addAll(outcome.chat)
        }
    }

    fun askQuestion(fresh: Boolean) {
        quiz = QuizState.Asking
        scope.launch {
            val unfamiliar = tokens.filter { it.status != WordStatus.KNOWN }.map { text.codepointSlice(it.start until it.start + it.length) }
            quiz = when (val outcome = askQuiz(unfamiliar, fresh)) {
                is AiOutcome.QuizReady -> QuizState.Ready(outcome.quiz)
                is AiOutcome.Failure -> QuizState.Failed(outcome.message)
                is AiOutcome.Answer -> QuizState.Failed("Unexpected answer")
            }
        }
    }

    // Study mode guesses first: the question, and the translation only
    // once it is answered.
    fun openAi() {
        view = PanelView.AI
        val quizAnswered = (quiz as? QuizState.Ready)?.picked != null
        if (studying && !quizAnswered && ai == AiState.Idle) {
            if (quiz == QuizState.Idle) askQuestion(fresh = false)
        } else if (ai == AiState.Idle) {
            ask(fresh = false)
        }
    }

    fun pick(i: Int) {
        val ready = quiz as? QuizState.Ready ?: return
        if (ready.picked != null) return
        quiz = ready.copy(picked = i)
        if (learning) {
            scope.launch {
                withContext(Dispatchers.IO) { Learner.answer(ready.quiz, ready.quiz.choices[i], where) }
                logged++
            }
        }
    }

    fun mark(known: Boolean) {
        val w = word ?: return
        scope.launch {
            withContext(Dispatchers.IO) { Learner.mark(w.term, known, where) }
            logged++
        }
    }

    fun addCard() {
        val request = when {
            word != null -> CardRequest(
                kind = "word",
                term = word.term,
                reading = word.reading,
                spanStart = current.start,
                spanEnd = current.start + word.length,
                glossary = word.senses.map { it.text },
                ai = aiAnswer.orEmpty(),
                grammar = word.headline,
            )
            aiAnswer != null -> CardRequest("sentence", text, "", 0, 0, emptyList(), aiAnswer)
            else -> return
        }
        onAddCard(request)
    }

    // A narrow panel (a phone) keeps its header to about one line, with the
    // less-used actions in a menu, and the text short, so the definitions
    // get the room.
    BoxWithConstraints(modifier = modifier) {
    val compact = maxWidth < NARROW
    Column(modifier = Modifier.fillMaxSize()) {
        if (compact) {
            CompactHeader(
                position = position,
                count = count,
                view = view,
                aiEnabled = aiEnabled,
                aiTabLabel = if (studying && ai == AiState.Idle) "Quiz" else "AI",
                canCard = word != null || aiAnswer != null,
                bookmarked = bookmarked,
                learning = learning,
                studying = studying,
                side = side,
                fullScreen = fullScreen,
                onPrevious = onPrevious,
                onNext = onNext,
                onDictionary = { view = PanelView.DICTIONARY },
                onAi = ::openAi,
                onCard = ::addCard,
                onBookmark = { onToggleBookmark(word?.term, if (word != null) current.start else 0) },
                onStudyChange = onStudyChange,
                onSideChange = onSideChange,
                onTextScale = onTextScale,
                onFullScreen = onFullScreen,
                onClose = onClose,
            )
        } else {
        // A flow, not a row: with the panel's text made large, the
        // buttons wrap rather than squeeze.
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.End,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (position >= 0) "$unit ${position + 1} of $count" else unit,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 8.dp),
                fontSize = 16.sp,
                maxLines = 1,
                softWrap = false,
            )
            if (learning) {
                TextButton(onClick = { onStudyChange(!studying) }) {
                    ButtonLabel(if (studying) "Study: on" else "Study: off", fontSize = 16, bold = studying)
                }
            }
            TextButton(onClick = onClose) { ButtonLabel("Close") }
        }
        // Wraps onto more lines when the panel is narrow.
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onPrevious, enabled = position > 0) { Text("‹ Prev", fontSize = 18.sp) }
            TextButton(onClick = onNext, enabled = position >= 0 && position + 1 < count) { Text("Next ›", fontSize = 18.sp) }
            ViewTab("Dictionary", selected = view == PanelView.DICTIONARY) { view = PanelView.DICTIONARY }
            if (aiEnabled) {
                ViewTab(if (studying && ai == AiState.Idle) "Quiz" else "AI", selected = view == PanelView.AI, onClick = ::openAi)
            }
            TextButton(onClick = ::addCard, enabled = word != null || aiAnswer != null) { Text("+ Card", fontSize = 18.sp) }
            TextButton(onClick = { onToggleBookmark(word?.term, if (word != null) current.start else 0) }) {
                Text(if (bookmarked) "★ Marked" else "☆ Mark", fontSize = 18.sp)
            }
            PinMenu(side, onSideChange)
            if (onTextScale != null) {
                TextButton(onClick = { onTextScale(-10) }) { Text("A−", fontSize = 16.sp) }
                TextButton(onClick = { onTextScale(10) }) { Text("A+", fontSize = 18.sp) }
            }
            if (onFullScreen != null) {
                TextButton(onClick = { onFullScreen(!fullScreen) }) { ButtonLabel(if (fullScreen) "Smaller panel" else "Full screen") }
            }
        }
        }
        HorizontalDivider(color = LocalInk.current.rule)

        BubbleText(
            text = text,
            highlight = highlight,
            tokens = tokens,
            onCharTap = ::lookUp,
            onSpanSelect = ::lookUpSpan,
            compact = compact,
            modifier = Modifier
                .heightIn(max = if (compact && !fullScreen) 110.dp else 220.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = if (compact) 8.dp else 16.dp),
        )
        HorizontalDivider(color = LocalInk.current.text)

        when (view) {
            PanelView.AI -> {
                val quizState = quiz
                val showQuiz = studying && ai == AiState.Idle && quizState != QuizState.Idle
                if (showQuiz) {
                    QuizView(
                        quizState,
                        aiLabel,
                        onPick = ::pick,
                        onAskAgain = { askQuestion(fresh = true) },
                        onTranslate = { ask(fresh = false) },
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    AiView(
                        ai,
                        aiLabel,
                        chat = chat,
                        onAskAgain = { ask(fresh = true) },
                        onFollowUp = { question ->
                            val a = answer ?: return@AiView ChatOutcome.Failure("No translation to ask about")
                            val outcome = askFollowUp(a.text, a.chatKey, chat.toList(), question)
                            if (outcome is ChatOutcome.Reply) {
                                chat.add(outcome.turn)
                                if (outcome.turn.points.isNotEmpty()) logged++
                            }
                            outcome
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            PanelView.DICTIONARY -> when {
                current == null -> Hint(if (studying) "Tap a word to look it up. Underlined words are new to you; shaded ones have needed help." else "Tap a word to look it up.")
                current.noDictionary -> Hint("No dictionary installed. Add one from Library › Dictionaries.")
                !current.found -> Hint("Nothing found there.")
                else -> Column(modifier = Modifier.weight(1f)) {
                    if (learning && word != null) {
                        FlowRow(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                            Text(word.term, modifier = Modifier.padding(start = 8.dp).weight(1f), fontSize = 16.sp, color = LocalInk.current.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { mark(true) }) { ButtonLabel("I know this", fontSize = 16) }
                            TextButton(onClick = { mark(false) }) { ButtonLabel("I don't", fontSize = 16) }
                        }
                        HorizontalDivider(color = LocalInk.current.rule)
                    }
                    LazyColumn {
                        itemsIndexed(current.groups) { i, group ->
                            WordEntry(group, expanded = i == focused, onClick = { focused = i })
                            HorizontalDivider(color = LocalInk.current.rule)
                        }
                    }
                }
            }
        }
    }
    }
}

/** [range] of codepoints as a String slice, clamped to the text. */
private fun String.codepointSlice(range: IntRange): String {
    val codepoints = codePointCount(0, length)
    return substring(
        offsetByCodePoints(0, range.first.coerceIn(0, codepoints)),
        offsetByCodePoints(0, (range.last + 1).coerceIn(0, codepoints)),
    )
}

@Composable
private fun ViewTab(label: String, selected: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        Text(
            label,
            fontSize = 18.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            textDecoration = if (selected) TextDecoration.Underline else TextDecoration.None,
        )
    }
}

/**
 * A button for the compact header: just its label and a little padding,
 * without a TextButton's 58dp minimum width, so the header fits a phone
 * on one line.
 */
@Composable
private fun SmallButton(label: String, enabled: Boolean = true, selected: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .heightIn(min = 44.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = 17.sp,
            maxLines = 1,
            softWrap = false,
            color = if (enabled) LocalInk.current.text else LocalInk.current.rule,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            textDecoration = if (selected) TextDecoration.Underline else TextDecoration.None,
        )
    }
}

/**
 * The panel's header on a phone: previous/next with the position between
 * them, the Dictionary and AI tabs, + Card, a "⋯" menu with everything
 * else, and close, on as few lines as fit.
 */
@Composable
private fun CompactHeader(
    position: Int,
    count: Int,
    view: PanelView,
    aiEnabled: Boolean,
    aiTabLabel: String,
    canCard: Boolean,
    bookmarked: Boolean,
    learning: Boolean,
    studying: Boolean,
    side: PanelSide,
    fullScreen: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onDictionary: () -> Unit,
    onAi: () -> Unit,
    onCard: () -> Unit,
    onBookmark: () -> Unit,
    onStudyChange: (Boolean) -> Unit,
    onSideChange: (PanelSide) -> Unit,
    onTextScale: ((Int) -> Unit)?,
    onFullScreen: ((Boolean) -> Unit)?,
    onClose: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        SmallButton("‹", enabled = position > 0, onClick = onPrevious)
        if (position >= 0) Text("${position + 1}/$count", fontSize = 15.sp, color = LocalInk.current.dim, maxLines = 1, softWrap = false)
        SmallButton("›", enabled = position >= 0 && position + 1 < count, onClick = onNext)
        SmallButton("Dictionary", selected = view == PanelView.DICTIONARY, onClick = onDictionary)
        if (aiEnabled) SmallButton(aiTabLabel, selected = view == PanelView.AI, onClick = onAi)
        SmallButton("+ Card", enabled = canCard, onClick = onCard)
        Box {
            SmallButton("⋯") { menu = true }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                fun item(label: String, action: () -> Unit) = @Composable {
                    DropdownMenuItem(text = { Text(label, fontSize = 18.sp) }, onClick = {
                        menu = false
                        action()
                    })
                }
                item(if (bookmarked) "★ Remove bookmark" else "☆ Bookmark", onBookmark)()
                if (learning) item(if (studying) "Study mode: turn off" else "Study mode: turn on") { onStudyChange(!studying) }()
                if (onFullScreen != null && !fullScreen) item("Full screen") { onFullScreen(true) }()
                if (onTextScale != null) {
                    item("Smaller text (A−)") { onTextScale(-10) }()
                    item("Larger text (A+)") { onTextScale(10) }()
                }
                HorizontalDivider(color = LocalInk.current.rule)
                PanelSide.entries.forEach { s ->
                    item((if (s == side) "● " else "   ") + "Pin: ${s.label}") { onSideChange(s) }()
                }
            }
        }
        // Out in the header, not in the menu: full screen, it's the way
        // back to seeing the page.
        if (onFullScreen != null && fullScreen) SmallButton("Smaller") { onFullScreen(false) }
        SmallButton("✕", onClick = onClose)
    }
}

/** The panel's "Pin" menu: which edge of the screen it sits on. */
@Composable
private fun PinMenu(side: PanelSide, onSideChange: (PanelSide) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) { ButtonLabel("Pin: ${side.label} ▾", fontSize = 16) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            PanelSide.entries.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(choice.label, fontSize = 18.sp, fontWeight = if (choice == side) FontWeight.Bold else FontWeight.Normal) },
                    onClick = {
                        open = false
                        onSideChange(choice)
                    },
                )
            }
        }
    }
}

/**
 * The translation, then the follow-up conversation about it: each
 * question, its answer and the points it logged, and a field for the
 * next question.
 */
@Composable
private fun AiView(
    state: AiState,
    label: String,
    chat: List<ChatTurn>,
    onAskAgain: () -> Unit,
    onFollowUp: suspend (String) -> ChatOutcome,
    modifier: Modifier,
) {
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    var question by remember(state) { mutableStateOf("") }
    var pending by remember(state) { mutableStateOf<String?>(null) }
    var failure by remember(state) { mutableStateOf<String?>(null) }

    // Keep the newest turn (or the wait for it) in view.
    LaunchedEffect(chat.size, pending) {
        if (chat.isNotEmpty() || pending != null) scroll.animateScrollTo(scroll.maxValue)
    }

    fun send() {
        val q = question.trim()
        if (q.isEmpty() || pending != null) return
        pending = q
        failure = null
        scope.launch {
            when (val outcome = onFollowUp(q)) {
                is ChatOutcome.Reply -> question = ""
                is ChatOutcome.Failure -> failure = outcome.message
            }
            pending = null
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(scroll)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when (state) {
            AiState.Idle -> {}
            AiState.Asking -> Text("Asking $label…", fontSize = 18.sp, color = LocalInk.current.dim)
            is AiState.Done -> when (val outcome = state.outcome) {
                is AiOutcome.Answer -> {
                    Text(outcome.text, fontSize = 19.sp, lineHeight = 28.sp)
                    FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                        if (outcome.cached) Text("From the answer cache", fontSize = 15.sp, color = LocalInk.current.dim)
                        TextButton(onClick = onAskAgain) { ButtonLabel("Ask again", fontSize = 16) }
                    }
                    chat.forEach { ChatTurnView(it) }
                    pending?.let {
                        Text("› $it", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text("Asking $label…", fontSize = 17.sp, color = LocalInk.current.dim)
                    }
                    failure?.let { Text(it, fontSize = 17.sp, fontWeight = FontWeight.Bold) }
                    HorizontalDivider(color = LocalInk.current.rule)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = question,
                            onValueChange = { question = it },
                            placeholder = { Text("Ask a follow-up about this…", color = LocalInk.current.faint) },
                            enabled = pending == null,
                            textStyle = TextStyle(fontSize = 18.sp),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { send() }),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = ::send, enabled = pending == null && question.isNotBlank()) { Text("Ask", fontSize = 18.sp) }
                    }
                }
                is AiOutcome.Failure -> {
                    Text(outcome.message, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    TextButton(onClick = onAskAgain) { Text("Try again", fontSize = 16.sp) }
                }
                is AiOutcome.QuizReady -> {}
            }
        }
    }
}

/** One follow-up: the question, the answer, and the points it logged for study. */
@Composable
private fun ChatTurnView(turn: ChatTurn) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        HorizontalDivider(color = LocalInk.current.rule)
        Text("› ${turn.question}", fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(turn.answer, fontSize = 18.sp, lineHeight = 26.sp)
        turn.points.forEach { p ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                Badge(p.category.replace('_', ' '))
                Text(
                    if (p.note.isNotEmpty()) "${p.name} — ${p.note}" else p.name,
                    fontSize = 16.sp,
                    color = LocalInk.current.dim,
                )
            }
        }
    }
}

/**
 * Study mode's question: four readings of the bubble, one right. Once one
 * is picked, every choice says why it is right or what it misreads, and
 * the translation is a tap away.
 */
@Composable
private fun QuizView(
    state: QuizState,
    label: String,
    onPick: (Int) -> Unit,
    onAskAgain: () -> Unit,
    onTranslate: () -> Unit,
    modifier: Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when (state) {
            QuizState.Idle -> {}
            QuizState.Asking -> Text("Asking $label for a question…", fontSize = 18.sp, color = LocalInk.current.dim)
            is QuizState.Failed -> {
                Text(state.message, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Row {
                    TextButton(onClick = onAskAgain) { Text("Try again", fontSize = 16.sp) }
                    TextButton(onClick = onTranslate) { Text("Just translate", fontSize = 16.sp) }
                }
            }
            is QuizState.Ready -> {
                val picked = state.picked
                Text(
                    when {
                        picked == null -> "What does this bubble say?"
                        state.quiz.choices[picked].correct -> "Right!"
                        else -> "Not quite."
                    },
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                )
                state.quiz.choices.forEachIndexed { i, c ->
                    val mark = when {
                        picked == null -> ""
                        c.correct -> "✓ "
                        picked == i -> "✗ "
                        else -> ""
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(width = if (picked == i || (picked != null && c.correct)) 2.dp else 1.dp, color = if (picked == null) LocalInk.current.faint else LocalInk.current.text)
                            .clickable(enabled = picked == null) { onPick(i) }
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text("${i + 1}. $mark${c.text}", fontSize = 18.sp, color = if (picked != null && !c.correct && picked != i) LocalInk.current.dim else LocalInk.current.text)
                        if (picked != null && c.why.isNotEmpty()) Text(c.why, fontSize = 16.sp, color = LocalInk.current.dim)
                    }
                }
                if (picked != null) {
                    TextButton(onClick = onTranslate) { Text("Show the translation", fontSize = 18.sp) }
                }
            }
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, modifier = Modifier.padding(16.dp), fontSize = 18.sp, color = LocalInk.current.dim)
}

/**
 * The bubble's text, large, with [highlight] (a codepoint range)
 * underlined. In study mode [tokens] mark the words the learner model
 * calls new (underlined) and those that have needed help (shaded). A tap
 * reports the codepoint under the finger: offsets go to the Zig core in
 * codepoints, so a non-BMP kanji is one character on both sides.
 */
@Composable
private fun BubbleText(
    text: String,
    highlight: IntRange?,
    tokens: List<StudyToken>,
    onCharTap: (Int) -> Unit,
    onSpanSelect: (IntRange) -> Unit,
    modifier: Modifier,
    compact: Boolean = false,
) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    // Press and hold, then drag: the span being chosen, shown as it grows.
    var picking by remember(text) { mutableStateOf<IntRange?>(null) }
    val shown = picking ?: highlight
    val codepoints = text.codePointCount(0, text.length)
    fun utf16(cp: Int) = text.offsetByCodePoints(0, cp.coerceIn(0, codepoints))
    val ink = LocalInk.current
    val annotated = buildAnnotatedString {
        append(text)
        tokens.forEach { t ->
            val style = when (t.status) {
                WordStatus.UNKNOWN -> SpanStyle(textDecoration = TextDecoration.Underline)
                WordStatus.LEARNING -> SpanStyle(background = ink.tint)
                WordStatus.KNOWN -> null
            }
            style?.let { addStyle(it, utf16(t.start), utf16(t.start + t.length)) }
        }
        if (shown != null && !shown.isEmpty()) {
            addStyle(SpanStyle(background = ink.shade, textDecoration = TextDecoration.Underline), utf16(shown.first), utf16(shown.last + 1))
        }
    }
    Text(
        annotated,
        fontSize = if (compact) 24.sp else 30.sp,
        lineHeight = if (compact) 36.sp else 46.sp,
        onTextLayout = { layout = it },
        modifier = modifier
            .pointerInput(text) {
                detectTapGestures { position ->
                    layout?.let { l -> codepointAt(l, text, position)?.let(onCharTap) }
                }
            }
            .pointerInput(text) {
                var anchor = -1
                detectDragGesturesAfterLongPress(
                    onDragStart = { position ->
                        anchor = layout?.let { codepointAt(it, text, position) } ?: -1
                        picking = if (anchor >= 0) anchor..anchor else null
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        val at = layout?.let { codepointAt(it, text, change.position) }
                        if (anchor >= 0 && at != null) picking = minOf(anchor, at)..maxOf(anchor, at)
                    },
                    onDragEnd = {
                        picking?.let(onSpanSelect)
                        picking = null
                    },
                    onDragCancel = { picking = null },
                )
            },
    )
}

/** The codepoint whose glyph box contains [position], or null. */
private fun codepointAt(layout: TextLayoutResult, text: String, position: Offset): Int? {
    var utf16 = 0
    var codepoint = 0
    while (utf16 < text.length) {
        if (layout.getBoundingBox(utf16).contains(position)) return codepoint
        utf16 += Character.charCount(text.codePointAt(utf16))
        codepoint++
    }
    return null
}

/**
 * One word: headword and reading, frequency and how it was deinflected,
 * its tags, and -- when it's the focused one -- every sense.
 */
@Composable
private fun WordEntry(group: WordGroup, expanded: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(group.term, fontSize = 30.sp, fontWeight = FontWeight.Bold)
            if (group.reading.isNotEmpty() && group.reading != group.term) {
                Text(group.reading, fontSize = 20.sp)
            }
        }
        if (group.headline.isNotEmpty() && group.headline != group.term) {
            Text(group.headline, fontSize = 16.sp, maxLines = if (expanded) 4 else 1, overflow = TextOverflow.Ellipsis)
        }
        val meta = listOfNotNull(group.frequency?.let { "freq $it" }, group.reason?.let { "← $it" })
        if (meta.isNotEmpty()) Text(meta.joinToString("   "), fontSize = 16.sp, color = LocalInk.current.dim)
        if (group.tags.isNotEmpty()) Tags(group.tags)

        if (!expanded) {
            group.senses.firstOrNull()?.let {
                Text(it.text, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            return@Column
        }
        group.senses.forEachIndexed { i, sense ->
            Row {
                Text("${i + 1}.", modifier = Modifier.width(32.dp), fontSize = 18.sp)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (sense.tags.isNotEmpty()) Tags(sense.tags)
                    Text(sense.text, fontSize = 18.sp)
                }
            }
        }
        if (group.spellings.isNotEmpty()) {
            Text("Also written " + group.spellings.joinToString("、") { it.first }, fontSize = 16.sp, color = LocalInk.current.dim)
        }
    }
}

@Composable
private fun Tags(tags: List<Tag>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        tags.forEach { Badge(it.label) }
    }
}
