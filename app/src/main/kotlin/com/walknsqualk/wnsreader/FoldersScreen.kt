// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

package com.walknsqualk.wnsreader

import android.os.Environment
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

/**
 * The books folders ([Prefs.roots]) and the language each one's books are
 * in. "Auto" works it out per book: an EPUB by its text (then its
 * `dc:language`), a manga as Japanese. Changes save as they're made.
 */
@Composable
fun FoldersScreen(prefs: Prefs, onBack: () -> Unit) {
    var roots by remember { mutableStateOf(prefs.roots) }
    var adding by remember { mutableStateOf(Environment.getExternalStorageDirectory().absolutePath + "/") }
    var problem by remember { mutableStateOf<String?>(null) }

    fun save(updated: List<LibraryRoot>) {
        roots = updated
        prefs.roots = updated
    }

    Column(modifier = Modifier.fillMaxSize()) {
        ScreenHeader("Books folders", onBack)
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "Each folder's books are read in its language. Auto decides per book: an EPUB by the language " +
                    "its text is in, a manga as Japanese.",
                fontSize = 18.sp,
            )
            roots.forEachIndexed { i, root ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(root.name, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            Text(root.path, fontSize = 16.sp, color = Color.DarkGray)
                        }
                        if (roots.size > 1) {
                            TextButton(onClick = { save(roots.filterIndexed { j, _ -> j != i }) }) { Text("Remove", fontSize = 18.sp) }
                        }
                    }
                    FlowRow {
                        (listOf<Language?>(null) + Language.entries).forEach { language ->
                            val selected = root.language == language
                            TextButton(onClick = { save(roots.mapIndexed { j, r -> if (j == i) r.copy(language = language) else r }) }) {
                                Text(
                                    language?.label ?: "Auto",
                                    fontSize = 18.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                    textDecoration = if (selected) TextDecoration.Underline else TextDecoration.None,
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(color = Color.LightGray)
            }

            Text("Add a folder", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            OutlinedTextField(
                value = adding,
                onValueChange = {
                    adding = it
                    problem = null
                },
                label = { Text("Folder path") },
                singleLine = true,
                textStyle = TextStyle(fontSize = 18.sp),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = {
                    val path = File(adding.trim()).absolutePath.trimEnd('/')
                    problem = when {
                        adding.isBlank() -> "Type the folder's path."
                        roots.any { it.path.trimEnd('/') == path } -> "That folder is already in the list."
                        !File(path).isDirectory && !File(path).mkdirs() -> "Couldn't find or create $path."
                        else -> {
                            save(roots + LibraryRoot(path, null))
                            null
                        }
                    }
                }) { Text("Add", fontSize = 18.sp) }
                problem?.let { Text(it, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }
}
