// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

package com.walknsqualk.wnsreader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The app's screens, kept as a back stack. */
sealed interface Screen {
    /** A folder, or with no [dir] the top of the library: the books folders, or the one folder's books. */
    data class Library(val dir: String?) : Screen
    data class Reader(val path: String) : Screen
    data class Ebook(val path: String) : Screen
    data object Dictionaries : Screen
    data object Settings : Screen
    data object Diagnostics : Screen
    data object Folders : Screen
}

class MainActivity : ComponentActivity() {
    private lateinit var prefs: Prefs
    private lateinit var appearance: Appearance

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install()
        prefs = Prefs(this)
        appearance = Appearance(prefs)

        // Open the installed dictionaries once, up front, every language's;
        // the reader looks words up through whatever is open.
        val dictionaryRoot = Paths.installedDictionaries(this).absolutePath
        val answerCache = Paths.answerCache(this).absolutePath
        val appDatabase = Paths.appDatabase(this).absolutePath
        lifecycleScope.launch(Dispatchers.IO) {
            // First: it's quick, and the reader asks it for bookmarks.
            runCatching { NativeCore.openDatabase(appDatabase) }
            Language.entries.forEach { language ->
                runCatching { NativeCore.openDictionaries(dictionaryRoot, language, prefs.frequencyOrder(language)) }
            }
            runCatching { NativeCore.openAnswerCache(answerCache) }
            Learner.reopen(prefs)
        }

        setContent {
            val dark = appearance.isDark()
            val brightness = appearance.brightness
            SideEffect {
                // Status bar icons that show against the theme's paper.
                WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !dark
                window.attributes = window.attributes.apply {
                    screenBrightness = brightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
            }
            CompositionLocalProvider(LocalAppearance provides appearance) {
                WnsTheme(dark) {
                    // The app targets edge-to-edge; keep content clear of the
                    // status and navigation bars (the reader hides them). The
                    // strips under the bars are painted too, or the window's
                    // white would show there in the dark.
                    Box(modifier = Modifier.fillMaxSize().background(LocalInk.current.paper)) {
                        Surface(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
                            App(prefs, onRequestAllFiles = ::requestAllFilesAccess)
                        }
                        BrightnessIndicator(appearance)
                    }
                }
            }
        }
    }

    /**
     * The volume keys step the screen light while a reader is open
     * ([VolumeKeysSetBrightness]). Taken here, before any view sees them,
     * so a focused WebView or text field can't swallow them first. Held
     * down, the key repeats and keeps stepping.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> 1
            KeyEvent.KEYCODE_VOLUME_DOWN -> -1
            else -> 0
        }
        if (direction != 0 && appearance.volumeKeysSetBrightness) {
            if (event.action == KeyEvent.ACTION_DOWN) appearance.stepBrightness(direction, this)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun requestAllFilesAccess() {
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.fromParts("package", packageName, null),
            ),
        )
    }
}

@Composable
private fun App(prefs: Prefs, onRequestAllFiles: () -> Unit) {
    val stack = remember { mutableStateListOf<Screen>(Screen.Library(null)) }
    fun push(screen: Screen) = stack.add(screen)
    fun pop() = stack.removeAt(stack.lastIndex)

    BackHandler(enabled = stack.size > 1) { pop() }

    when (val screen = stack.last()) {
        is Screen.Library -> LibraryScreen(
            dir = screen.dir,
            isRoot = stack.size == 1,
            prefs = prefs,
            onRequestAllFiles = onRequestAllFiles,
            onOpenFolder = { push(Screen.Library(it)) },
            onOpenBook = { push(Screen.Reader(it)) },
            onOpenEbook = { push(Screen.Ebook(it)) },
            onUp = { pop() },
            onDictionaries = { push(Screen.Dictionaries) },
            onSettings = { push(Screen.Settings) },
            onFolders = { push(Screen.Folders) },
        )
        is Screen.Reader -> ReaderScreen(path = screen.path, prefs = prefs, onBack = { pop() })
        is Screen.Ebook -> EbookScreen(path = screen.path, prefs = prefs, onBack = { pop() })
        Screen.Dictionaries -> DictionariesScreen(prefs = prefs, onBack = { pop() })
        Screen.Settings -> SettingsScreen(prefs = prefs, onBack = { pop() }, onDiagnostics = { push(Screen.Diagnostics) })
        Screen.Diagnostics -> DiagnosticsScreen(onBack = { pop() })
        Screen.Folders -> FoldersScreen(prefs = prefs, onBack = { pop() })
    }
}

/** The screen light's new level, shown for a moment after each volume-key step. */
@Composable
private fun BoxScope.BrightnessIndicator(appearance: Appearance) {
    var visible by remember { mutableStateOf(false) }
    val nudges = appearance.brightnessNudges
    LaunchedEffect(nudges) {
        if (nudges == 0) return@LaunchedEffect
        visible = true
        delay(1200)
        visible = false
    }
    if (!visible) return
    val ink = LocalInk.current
    Text(
        "Light: ${brightnessLabel(appearance.brightness)}",
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(top = 24.dp)
            .background(ink.text)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        color = ink.paper,
        fontSize = 18.sp,
    )
}
