// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

package com.walknsqualk.wnsreader

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ichi2.anki.api.AddContentApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.min
import kotlin.math.roundToInt

private enum class CardStage { CROP, PREVIEW, EDIT }

/**
 * Making one card, gw-read's way: frame a picture from the page (when a
 * field takes one), then check every field before it goes to AnkiDroid.
 * [note] is the card as [CardMaker.noteInput] built it. [onDone] gets a
 * message for the reader to show, or null when cancelled.
 *
 * With no [page] (a card from an ebook) there is nothing to frame: the
 * picture field stays empty and the flow starts at the preview.
 *
 * "Edit…" on the preview opens [EditView]: the sentence's text, the
 * card's span in it, word, reading, meaning and AI notes can all be changed, and
 * the card is rendered again from them. [askDefine] is the AI fallback
 * for a selection the dictionary doesn't have; null when AI is off.
 * [onDone] also gets the word a word card ended up about, for the learner
 * log.
 */
@Composable
fun CardFlow(
    prefs: Prefs,
    language: Language,
    bookId: Int,
    page: LoadedPage?,
    bubble: Block?,
    note: JSONObject,
    askDefine: (suspend (String) -> DefineOutcome)?,
    onDone: (message: String?, term: String?) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var current by remember(note) { mutableStateOf(note) }
    val rendered = remember(current) { runCatching { CardMaker.render(current) } }
    val card = rendered.getOrNull()

    var stage by remember { mutableStateOf(if (page != null && card?.uses("image") == true) CardStage.CROP else CardStage.PREVIEW) }
    var image by remember { mutableStateOf<ByteArray?>(null) }
    var audio by remember { mutableStateOf<CardAudio>(CardAudio.Off) }
    var adding by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(card) {
        if (card != null && card.uses("audio") && card.audioUrl.isNotEmpty()) {
            audio = CardAudio.Checking
            audio = CardMaker.fetchAudio(prefs, card, current.optString("term"), language)
        }
    }

    fun add() {
        val ready = card ?: return
        adding = true
        problem = null
        scope.launch {
            when (val outcome = CardMaker.add(context, prefs, ready, image, audio)) {
                is AddOutcome.Added -> onDone(
                    "Added to ${outcome.deck}",
                    current.optString("term").takeIf { current.optString("kind") == "word" },
                )
                is AddOutcome.Failed -> {
                    problem = outcome.message
                    adding = false
                }
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) add() else problem = "AnkiDroid access wasn't granted."
    }

    fun requestAdd() {
        val anki = AnkiDroid(context)
        when {
            !anki.installed() -> problem = "AnkiDroid isn't installed."
            !anki.hasPermission() -> permission.launch(AddContentApi.READ_WRITE_PERMISSION)
            else -> add()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(LocalInk.current.paper)
            .pointerInput(Unit) { awaitEachGesture { do { val e = awaitPointerEvent() } while (e.changes.any { it.pressed }) } },
    ) {
        when {
            card == null -> Column(modifier = Modifier.padding(32.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Couldn't build the card: ${rendered.exceptionOrNull()?.message}", fontSize = 18.sp)
                Button(onClick = { onDone(null, null) }) { Text("Close", fontSize = 18.sp) }
            }
            stage == CardStage.CROP && page != null && bubble != null -> CropView(
                prefs = prefs,
                bookId = bookId,
                page = page,
                bubble = bubble,
                onAccept = { jpeg ->
                    image = jpeg
                    stage = CardStage.PREVIEW
                },
                onSkip = {
                    image = null
                    stage = CardStage.PREVIEW
                },
                onCancel = { onDone(null, null) },
            )
            stage == CardStage.EDIT -> EditView(
                note = current,
                language = language,
                askDefine = askDefine,
                onApply = { edited ->
                    current = edited
                    stage = CardStage.PREVIEW
                },
                onCancel = { stage = CardStage.PREVIEW },
            )
            else -> PreviewView(
                prefs = prefs,
                card = card,
                image = image,
                audio = audio,
                adding = adding,
                problem = problem,
                onRecrop = if (page != null && card.uses("image")) ({ stage = CardStage.CROP }) else null,
                onEdit = { stage = CardStage.EDIT },
                onAdd = ::requestAdd,
                onCancel = { onDone(null, null) },
            )
        }
    }
}

/**
 * The page, fitted, with the card's picture box over it. Dragging inside
 * the box moves it, dragging near an edge or corner resizes it; gw-yomi's
 * `crop` decides which (`handleAt`) and keeps the box on the page
 * (`dragged`), in page-image pixels.
 */
@Composable
private fun CropView(
    prefs: Prefs,
    bookId: Int,
    page: LoadedPage,
    bubble: Block,
    onAccept: (ByteArray) -> Unit,
    onSkip: () -> Unit,
    onCancel: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    var box by remember { mutableStateOf(NativeCore.initialCrop(bubble, page.ocrWidth, page.ocrHeight)) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var encoding by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    // Page-image (OCR) pixels to view pixels and back.
    fun scale(): Float {
        if (viewSize.width == 0 || viewSize.height == 0) return 1f
        return min(viewSize.width.toFloat() / page.ocrWidth, viewSize.height.toFloat() / page.ocrHeight)
    }

    fun origin() = Offset((viewSize.width - page.ocrWidth * scale()) / 2f, (viewSize.height - page.ocrHeight * scale()) / 2f)

    Column(modifier = Modifier.fillMaxSize()) {
        Text(
            "Frame the card's picture: drag the box, or its edges and corners.",
            modifier = Modifier.padding(16.dp),
            fontSize = 18.sp,
        )
        Canvas(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { viewSize = it }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val s = scale()
                        val start = box
                        val at = (down.position - origin()) / s
                        val tolerance = with(density) { 28.dp.toPx() } / s
                        val handle = NativeCore.cropHandleAt(start, at.x.roundToInt(), at.y.roundToInt(), tolerance.roundToInt())
                        do {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            val delta = (change.position - down.position) / s
                            box = NativeCore.dragCrop(start, handle, delta.x.roundToInt(), delta.y.roundToInt(), page.ocrWidth, page.ocrHeight)
                            change.consume()
                        } while (change.pressed)
                    }
                },
        ) {
            val s = scale()
            val o = origin()
            drawImage(
                image = page.image,
                dstOffset = IntOffset(o.x.roundToInt(), o.y.roundToInt()),
                dstSize = IntSize((page.ocrWidth * s).roundToInt(), (page.ocrHeight * s).roundToInt()),
                filterQuality = FilterQuality.Medium,
            )
            val topLeft = Offset(o.x + box[0] * s, o.y + box[1] * s)
            val size = Size(box[2] * s, box[3] * s)
            // Dim everything outside the box.
            val shade = Color(0x88000000)
            drawRect(shade, Offset(0f, 0f), Size(this.size.width, topLeft.y))
            drawRect(shade, Offset(0f, topLeft.y + size.height), Size(this.size.width, this.size.height - topLeft.y - size.height))
            drawRect(shade, Offset(0f, topLeft.y), Size(topLeft.x, size.height))
            drawRect(shade, Offset(topLeft.x + size.width, topLeft.y), Size(this.size.width - topLeft.x - size.width, size.height))
            drawRect(Color.White, topLeft, size, style = Stroke(width = 3.dp.toPx()))
            val knob = 14.dp.toPx()
            listOf(
                topLeft,
                Offset(topLeft.x + size.width, topLeft.y),
                Offset(topLeft.x, topLeft.y + size.height),
                Offset(topLeft.x + size.width, topLeft.y + size.height),
            ).forEach { corner ->
                drawRect(Color.White, Offset(corner.x - knob / 2, corner.y - knob / 2), Size(knob, knob))
                drawRect(Color.Black, Offset(corner.x - knob / 2, corner.y - knob / 2), Size(knob, knob), style = Stroke(width = 2.dp.toPx()))
            }
        }
        if (failed) Text("Couldn't cut the picture out of this page.", modifier = Modifier.padding(horizontal = 16.dp), fontSize = 18.sp, fontWeight = FontWeight.Bold)
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            // Wraps on a phone instead of squeezing the buttons.
            horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = onCancel, enabled = !encoding) { Text("Cancel", fontSize = 18.sp) }
            OutlinedButton(onClick = onSkip, enabled = !encoding) { Text("No picture", fontSize = 18.sp) }
            Button(
                onClick = {
                    encoding = true
                    failed = false
                    scope.launch {
                        val jpeg = withContext(Dispatchers.IO) {
                            NativeCore.encodeCrop(bookId, page.index, box, prefs.ankiImageMaxWidth, prefs.ankiImageMaxHeight, prefs.ankiImageQuality)
                        }
                        encoding = false
                        if (jpeg != null) onAccept(jpeg) else failed = true
                    }
                },
                enabled = !encoding,
            ) { Text(if (encoding) "Cutting…" else "Use picture", fontSize = 18.sp) }
        }
    }
}

/** Every field as it will be filled, then Add. */
@Composable
private fun PreviewView(
    prefs: Prefs,
    card: RenderedCard,
    image: ByteArray?,
    audio: CardAudio,
    adding: Boolean,
    problem: String?,
    onRecrop: (() -> Unit)?,
    onEdit: () -> Unit,
    onAdd: () -> Unit,
    onCancel: () -> Unit,
) {
    val picture = remember(image) { image?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
    Column(modifier = Modifier.fillMaxSize()) {
        ScreenHeader("New card", onBack = null)
        Text(
            "${prefs.ankiModel}  ·  deck ${prefs.ankiDeck}",
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            fontSize = 16.sp,
            color = LocalInk.current.dim,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            card.fields.forEach { field ->
                Row(verticalAlignment = Alignment.Top) {
                    Text(field.field, modifier = Modifier.width(160.dp), fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    when (field.source) {
                        "image" -> if (picture != null) {
                            Image(
                                bitmap = picture,
                                contentDescription = "Card picture",
                                modifier = Modifier.heightIn(max = 240.dp),
                                contentScale = ContentScale.Fit,
                            )
                        } else {
                            Text("(no picture)", fontSize = 17.sp, color = LocalInk.current.dim)
                        }
                        "audio" -> Text(
                            when (audio) {
                                CardAudio.Off -> "(no audio source)"
                                CardAudio.Checking -> "looking for a clip…"
                                is CardAudio.Found -> "clip found"
                                CardAudio.Missing -> "no clip for this word"
                                is CardAudio.Failed -> "couldn't fetch the clip: ${audio.message}"
                            },
                            fontSize = 17.sp,
                        )
                        else -> Text(field.preview.ifEmpty { "—" }, fontSize = 17.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    }
                }
                HorizontalDivider(color = LocalInk.current.rule)
            }
        }
        problem?.let { Text(it, modifier = Modifier.padding(16.dp), fontSize = 18.sp, fontWeight = FontWeight.Bold) }
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            // Wraps on a phone instead of squeezing the buttons.
            horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = onCancel, enabled = !adding) { Text("Cancel", fontSize = 18.sp) }
            OutlinedButton(onClick = onEdit, enabled = !adding) { Text("Edit…", fontSize = 18.sp) }
            if (onRecrop != null) OutlinedButton(onClick = onRecrop, enabled = !adding) { Text("Picture…", fontSize = 18.sp) }
            Button(onClick = onAdd, enabled = !adding && audio != CardAudio.Checking) {
                Text(if (adding) "Adding…" else "Add card", fontSize = 18.sp)
            }
        }
    }
}

/** Where the card editor's span selection is. */
private enum class Picking { START, END }

/** What the last lookup of the selection found. */
private sealed interface SelectionLookup {
    data object None : SelectionLookup
    data object Looking : SelectionLookup
    data class Dictionary(val term: String) : SelectionLookup
    data object Missing : SelectionLookup
    data object Asking : SelectionLookup
    data object Ai : SelectionLookup
    data class Failed(val message: String) : SelectionLookup
}

/**
 * Changing a card before it goes: the span it's about in the sentence,
 * and the inputs the fields are rendered from.
 *
 * The sentence is shown large; a tap on a character starts a new span
 * there, the next tap ends it (either order). A finished span is looked
 * up whole in the dictionary, and a match fills the word, reading and
 * meaning; when there's none (a set phrase like 名の売れた), "Ask AI" asks
 * for a reading and meaning in context instead. Every field stays
 * editable either way. Clearing the span makes a sentence card.
 *
 * "Edit text" turns the sentence into a text field, for fixing what OCR
 * got wrong (furigana read in with the kanji, say). The span follows the
 * edit ([carrySpan]); an edit across one of its ends clears it. Only the
 * card changes, not the page's OCR.
 */
@Composable
private fun EditView(
    note: JSONObject,
    language: Language,
    askDefine: (suspend (String) -> DefineOutcome)?,
    onApply: (JSONObject) -> Unit,
    onCancel: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var sentence by remember { mutableStateOf(note.optString("sentence")) }
    var editingText by remember { mutableStateOf(false) }
    val codepoints = sentence.codePointCount(0, sentence.length)
    var start by remember { mutableIntStateOf(note.optInt("span_start").coerceIn(0, codepoints)) }
    var end by remember { mutableIntStateOf(note.optInt("span_end").coerceIn(0, codepoints)) }
    var picking by remember { mutableStateOf(Picking.START) }
    var term by remember { mutableStateOf(note.optString("term")) }
    var reading by remember { mutableStateOf(note.optString("reading")) }
    var meaning by remember {
        val glossary = note.optJSONArray("glossary")
        mutableStateOf(if (glossary == null) "" else (0 until glossary.length()).joinToString("\n") { glossary.getString(it) })
    }
    var notes by remember { mutableStateOf(note.optString("ai")) }
    var grammar by remember { mutableStateOf(note.optString("grammar")) }
    var lookup by remember { mutableStateOf<SelectionLookup>(SelectionLookup.None) }

    fun utf16(cp: Int) = sentence.offsetByCodePoints(0, cp.coerceIn(0, codepoints))
    fun selection() = if (end > start) sentence.substring(utf16(start), utf16(end)) else ""

    fun lookUpSelection() {
        val text = selection()
        if (text.isEmpty()) return
        lookup = SelectionLookup.Looking
        scope.launch {
            val length = text.codePointCount(0, text.length)
            val result = withContext(Dispatchers.IO) { runCatching { NativeCore.lookup(text, 0, language) }.getOrNull() }
            // Only a match of the whole selection counts: anything shorter
            // is what the reader is trying to get past.
            val whole = result?.groups?.firstOrNull { it.length == length }
            if (whole != null) {
                term = whole.term
                reading = whole.reading
                grammar = whole.headline
                meaning = whole.senses.joinToString("\n") { it.text }
                lookup = SelectionLookup.Dictionary(whole.term)
            } else {
                term = text
                lookup = SelectionLookup.Missing
            }
        }
    }

    fun askAi() {
        val ask = askDefine ?: return
        val text = selection()
        if (text.isEmpty()) return
        lookup = SelectionLookup.Asking
        scope.launch {
            lookup = when (val outcome = ask(text)) {
                is DefineOutcome.Found -> {
                    term = outcome.form.ifEmpty { text }
                    reading = outcome.reading
                    grammar = outcome.grammar
                    meaning = outcome.meaning
                    SelectionLookup.Ai
                }
                is DefineOutcome.Failure -> SelectionLookup.Failed(outcome.message)
            }
        }
    }

    fun clearSpan() {
        start = 0
        end = 0
        picking = Picking.START
        lookup = SelectionLookup.None
    }

    fun editText(text: String) {
        val carried = if (end > start) carrySpan(sentence, text, start, end) else null
        sentence = text
        if (carried != null) {
            start = carried.first
            end = carried.last + 1
        } else {
            clearSpan()
        }
    }

    fun tap(cp: Int) {
        if (picking == Picking.START) {
            start = cp
            end = cp + 1
            picking = Picking.END
        } else {
            val a = minOf(start, cp)
            val b = maxOf(start, cp) + 1
            start = a
            end = b
            picking = Picking.START
            lookUpSelection()
        }
    }

    fun apply() {
        val edited = JSONObject(note.toString())
        val word = end > start
        edited.put("sentence", sentence)
        edited.put("kind", if (word) "word" else "sentence")
        edited.put("term", if (word) term.trim() else sentence)
        edited.put("reading", if (word) reading.trim() else "")
        edited.put("span_start", if (word) start else 0)
        edited.put("span_end", if (word) end else 0)
        edited.put("glossary", JSONArray(meaning.lines().map { it.trim() }.filter { it.isNotEmpty() }))
        edited.put("ai", notes)
        edited.put("grammar", if (word) grammar.trim() else "")
        onApply(edited)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        ScreenHeader("Edit card", onBack = onCancel)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when {
                        editingText -> "Fix the sentence's text. Done goes back to picking the span."
                        picking == Picking.END -> "Now tap the last character."
                        else -> "Tap the first character of what the card is about, then the last."
                    },
                    modifier = Modifier.weight(1f),
                    fontSize = 16.sp,
                    color = LocalInk.current.dim,
                )
                OutlinedButton(onClick = {
                    editingText = !editingText
                    picking = Picking.START
                }) { Text(if (editingText) "Done" else "Edit text", fontSize = 16.sp) }
            }
            if (editingText) {
                OutlinedTextField(
                    value = sentence,
                    onValueChange = ::editText,
                    label = { Text("Sentence") },
                    minLines = 2,
                    textStyle = TextStyle(fontSize = 24.sp),
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                SpanText(sentence, if (end > start) start until end else null, onCharTap = ::tap)
            }
            if (!editingText) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when (val l = lookup) {
                        SelectionLookup.None -> if (end > start) "Selected: ${selection()}" else "No span: a sentence card."
                        SelectionLookup.Looking -> "Looking it up…"
                        is SelectionLookup.Dictionary -> "From the dictionary: ${l.term}"
                        SelectionLookup.Missing -> "Not in the dictionary."
                        SelectionLookup.Asking -> "Asking the AI…"
                        SelectionLookup.Ai -> "From the AI. Check it before adding."
                        is SelectionLookup.Failed -> l.message
                    },
                    modifier = Modifier.weight(1f),
                    fontSize = 16.sp,
                )
                if (askDefine != null && end > start) {
                    OutlinedButton(onClick = ::askAi, enabled = lookup != SelectionLookup.Asking) { Text("Ask AI", fontSize = 16.sp) }
                }
                if (end > start) {
                    OutlinedButton(onClick = ::clearSpan) { Text("Clear", fontSize = 16.sp) }
                }
            }
            HorizontalDivider(color = LocalInk.current.rule)
            EditField("Word", term, enabled = end > start) { term = it }
            EditField("Reading", reading, enabled = end > start) { reading = it }
            EditField("Grammar (gender, plural, principal parts)", grammar, enabled = end > start, singleLine = false) { grammar = it }
            EditField("Meaning (one sense per line)", meaning, singleLine = false) { meaning = it }
            EditField("AI notes", notes, singleLine = false) { notes = it }
        }
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            // Wraps on a phone instead of squeezing the buttons.
            horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = onCancel) { Text("Cancel", fontSize = 18.sp) }
            Button(onClick = ::apply) { Text("Done", fontSize = 18.sp) }
        }
    }
}

/**
 * The span `start until end` (codepoints) of [old], carried over to [new]
 * after one edit of it: the edit is what lies between their common prefix
 * and common suffix. An edit wholly before the span shifts it, one after
 * leaves it, and one inside it (furigana removed from the word itself)
 * grows or shrinks it. Null when the edit crosses one of the span's ends,
 * or leaves it empty: there's no telling what the span should be then.
 */
internal fun carrySpan(old: String, new: String, start: Int, end: Int): IntRange? {
    val a = old.codePoints().toArray()
    val b = new.codePoints().toArray()
    var prefix = 0
    while (prefix < a.size && prefix < b.size && a[prefix] == b[prefix]) prefix++
    var suffix = 0
    while (suffix < a.size - prefix && suffix < b.size - prefix && a[a.size - 1 - suffix] == b[b.size - 1 - suffix]) suffix++
    // The edit replaced old[prefix, changedEnd) with new[prefix, b.size - suffix).
    val changedEnd = a.size - suffix
    val delta = b.size - a.size
    val carried = when {
        changedEnd <= start -> (start + delta) until (end + delta)
        prefix >= end -> start until end
        prefix >= start && changedEnd <= end -> start until (end + delta)
        else -> return null
    }
    return carried.takeIf { !it.isEmpty() }
}

@Composable
private fun EditField(label: String, value: String, enabled: Boolean = true, singleLine: Boolean = true, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        enabled = enabled,
        singleLine = singleLine,
        minLines = if (singleLine) 1 else 2,
        textStyle = TextStyle(fontSize = 18.sp),
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * [text] large with [span] (codepoints) underlined and shaded; a tap
 * reports the codepoint under the finger, as the bubble panel's text does.
 */
@Composable
private fun SpanText(text: String, span: IntRange?, onCharTap: (Int) -> Unit) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val codepoints = text.codePointCount(0, text.length)
    fun utf16(cp: Int) = text.offsetByCodePoints(0, cp.coerceIn(0, codepoints))
    val ink = LocalInk.current
    val annotated = buildAnnotatedString {
        append(text)
        if (span != null && !span.isEmpty()) {
            addStyle(SpanStyle(background = ink.shade, textDecoration = TextDecoration.Underline), utf16(span.first), utf16(span.last + 1))
        }
    }
    Text(
        annotated,
        fontSize = 30.sp,
        lineHeight = 46.sp,
        onTextLayout = { layout = it },
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(text) {
                detectTapGestures { position ->
                    val l = layout ?: return@detectTapGestures
                    var u = 0
                    var cp = 0
                    while (u < text.length) {
                        if (l.getBoundingBox(u).contains(position)) {
                            onCharTap(cp)
                            return@detectTapGestures
                        }
                        u += Character.charCount(text.codePointAt(u))
                        cp++
                    }
                }
            },
    )
}
