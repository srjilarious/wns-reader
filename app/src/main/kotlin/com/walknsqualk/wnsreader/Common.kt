// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

package com.walknsqualk.wnsreader

import android.os.Environment
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect

/**
 * Below this width (a phone, or a tablet's narrow panel) a header's
 * buttons go on a line of their own under the title instead of beside it.
 */
val NARROW = 600.dp

/**
 * A screen's title row: an optional back button, the title, then actions.
 * On a narrow screen the actions wrap onto lines of their own under the
 * title, so no button is ever squeezed (a label squeezed far enough is
 * drawn a letter per line).
 */
@Composable
fun ScreenHeader(
    title: String,
    onBack: (() -> Unit)?,
    backLabel: String = "‹ Back",
    titleSize: Int = 22,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Column {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val narrow = maxWidth < NARROW
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (onBack != null) {
                        TextButton(onClick = onBack) { ButtonLabel(backLabel) }
                    }
                    Text(
                        title,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp),
                        fontSize = titleSize.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!narrow) actions()
                }
                if (narrow) {
                    FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { actions() }
                }
            }
        }
        HorizontalDivider(color = Color.Black)
    }
}

/** A button's label: one line, never wrapped, so a tight row can't stand it on end. */
@Composable
fun ButtonLabel(text: String, fontSize: Int = 18, bold: Boolean = false, underline: Boolean = false) {
    Text(
        text,
        fontSize = fontSize.sp,
        maxLines = 1,
        softWrap = false,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        textDecoration = if (underline) TextDecoration.Underline else TextDecoration.None,
    )
}

/**
 * One of [options], picked: a row of tabs (the chosen one bold and
 * underlined) when they all fit on one line, else a drop-down showing the
 * chosen one, which is what a phone gets for anything but a few short
 * options.
 */
@Composable
fun <T> ChoicePicker(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    enabled: Boolean = true,
) {
    Column(modifier = modifier) {
        label?.let { Text(it, fontSize = 18.sp) }
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val measurer = rememberTextMeasurer()
            val density = LocalDensity.current
            // A TextButton is its label plus 12dp a side, and at least 58dp.
            val needed = remember(options, density) {
                val style = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.Bold)
                options.sumOf { (_, text) ->
                    val w = with(density) { measurer.measure(text, style).size.width.toDp() }
                    maxOf(w + 24.dp, 58.dp).value.toDouble() + 2
                }
            }
            if (needed <= maxWidth.value) {
                Row {
                    options.forEach { (value, text) ->
                        TextButton(onClick = { onSelect(value) }, enabled = enabled) {
                            ButtonLabel(text, bold = value == selected, underline = value == selected)
                        }
                    }
                }
            } else {
                val current = options.firstOrNull { it.first == selected }?.second ?: ""
                DropdownChoice("$current ▾", options, enabled, onSelect)
            }
        }
    }
}

/** A button that opens a menu of [options]. */
@Composable
fun <T> DropdownChoice(buttonLabel: String, options: List<Pair<T, String>>, enabled: Boolean = true, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, enabled = enabled) { ButtonLabel(buttonLabel, fontSize = 17) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (value, text) ->
                DropdownMenuItem(text = { Text(text, fontSize = 18.sp) }, onClick = {
                    open = false
                    onSelect(value)
                })
            }
        }
    }
}

/**
 * [label] beside [control] where there's room for both, [label] above it
 * where there isn't.
 */
@Composable
fun LabeledControl(label: String, labelWidth: Dp = 200.dp, control: @Composable () -> Unit) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        if (maxWidth >= labelWidth + 180.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, modifier = Modifier.width(labelWidth), fontSize = 18.sp)
                control()
            }
        } else {
            Column {
                Text(label, fontSize = 18.sp)
                control()
            }
        }
    }
}

/**
 * Shows [content] once the app has all-files access, and a prompt to
 * grant it otherwise. Rechecks on resume, which is how the app learns
 * the user came back from the system's settings page.
 */
@Composable
fun AllFilesGate(onRequestAllFiles: () -> Unit, content: @Composable () -> Unit) {
    var granted by remember { mutableStateOf(Environment.isExternalStorageManager()) }
    LifecycleResumeEffect(Unit) {
        granted = Environment.isExternalStorageManager()
        onPauseOrDispose { }
    }
    if (granted) {
        content()
        return
    }
    Column(modifier = Modifier.padding(32.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("wns-reader reads books and dictionaries from shared storage.", fontSize = 20.sp)
        Text(
            "Allow all-files access so it can open ${Paths.books.absolutePath} " +
                "and ${Paths.dictionaryDownloads.absolutePath}.",
            fontSize = 18.sp,
        )
        Button(onClick = onRequestAllFiles) { Text("Grant all-files access", fontSize = 18.sp) }
    }
}
