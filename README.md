# wns-reader

A manga reader for Android (built for the Daylight DC-1), sharing its core
with glyphwire's `gw-read`: mokuro OCR overlays, Yomitan-style dictionary
lookup with deinflection, AI questions about a bubble, and Anki cards via
AnkiDroid.

The UI is Kotlin + Jetpack Compose. Everything else is Zig, built into
`libwnscore.so` and called over JNI.

**Status: manga and EPUBs, lookup, AI, study mode and Anki cards.** Browse /sdcard/Manga,
read a book (folder of images or `.cbz`) right to left with tap zones,
swipes and pinch zoom, tap an OCR bubble to open its panel, then:

- tap a word to look it up in an installed Yomitan dictionary, with
  gw-read's deinflection and frequency ranking;
- switch to **AI** to ask the configured provider (Anthropic, OpenAI or
  Ollama) about the bubble, with its neighbours and the looked-up word,
  then ask follow-up questions about the translation underneath it;
- **+ Card** to frame a picture from the page and add an Anki card
  through AnkiDroid, fields filled the way gw-read fills them.

The panel can be pinned to any edge ("Pin" in the panel, or Settings).
With the panel up, a tap off the bubbles closes it rather than turning
the page.

**Bookmarks**: "☆ Mark" in the panel bookmarks the bubble along with the
word looked up in it; the reader's top bar (tap the middle of the page)
lists the book's bookmarks, and tapping one opens that bubble with the
word looked up again. They're kept by the book's file name, so moving a
book to another folder keeps them.

**Study mode**, as in gw-read: every lookup, "I know this" / "I don't"
mark, quiz answer, card and follow-up question goes into a learner log.
"Study: on" in the panel underlines the words the log says are new to you
and shades the ones that have needed help, and the AI tab asks a
multiple-choice question about the bubble before it translates, each
wrong answer tagged with the misreading it stands for. Each follow-up
reply lists the words and grammar it explained, categorized by the AI
(particle, conjugation, keigo, ...) with a one-line note; those go into
the log as well and count like a lookup. Settings › Study lists what is
giving the most trouble.

**EPUBs**: a `.epub` in the books folder opens in the ebook reader,
which shows the book's own pages (vertical text and furigana included)
in a WebView, a page per screen. Tap near the left or right edge or
swipe to turn the page, in the book's direction; tap the top strip for
the bar (contents, bookmarks, text size, the side margin, and a
vertical/horizontal override for books whose styling Chrome doesn't
follow). Tapping text selects the sentence it's in and opens the same
panel as a bubble, with the tapped word looked up; pressing and holding,
then dragging, looks up exactly the span chosen instead (part of a long
German compound, say), on the page or in the panel's own text. The
panel's A−/A+ size its text, which in an ebook also follows the book's
text size: the sentence stands in for a bubble in the
AI translation, the quiz, follow-up questions, bookmarks and the
learner log, and study mode underlines new words across the page. The
AI is told it's reading a novel, not OCR. Cards from an ebook have no
picture.

**German, French and Spanish**: EPUBs in these languages get the same
panel, with a tap looking up the whole word it lands on (and the
Wiktionary dictionaries' forms and grammar lines: Häuser shows Haus,
"fängt ... an" shows anfangen), AI translation, quiz and follow-up
questions that name the book's language, and cards. Each language has
its own dictionaries, learner log and settings profile (Anki deck, note
type and field mapping, word audio, AI instructions, level). A book's
language comes from its books folder: each folder in Library › Folders
is set to a language or to Auto, which goes by the language of the
book's text, then its `dc:language`, and reads a manga as Japanese. The
ebook's top line says which language it's being read in.

The reading core is [gw-yomi](../gw-yomi), extracted from glyphwire's
gw-read; this repo is the Android UI and the JNI layer over it.

## Where things go on the tablet

| What | Where |
|---|---|
| Books | `/sdcard/Manga/` to start with, and any other folders added in Library › Folders, each with its language (or Auto); nested however you like. A folder of page images is a book; put its `.mokuro` beside it (`Vol1/` and `Vol1.mokuro`, mokuro's own layout). A `.cbz` can carry its `.mokuro` inside or beside it. EPUBs go in the same tree. |
| Dictionary zips | `/sdcard/wns-reader/dictionaries/`. Yomitan format, as downloaded: for Japanese a term dictionary such as [Jitendex](https://jitendex.org) and optionally a frequency list such as JPDB's; for German, French and Spanish the [Wiktionary ones](https://yomidevs.github.io/wiktionary-to-yomitan/download/) (`wty-de-en.zip`, `wty-fr-en.zip`, `wty-es-en.zip`). Install each from Library › Dictionaries, on its language's tab. |
| Installed dictionaries | App storage: Japanese's in `dictionaries/`, each other language's in `dictionaries/<code>/`. Installing unpacks the zip, indexes it into SQLite and keeps only the index; the zip can be deleted afterwards. |
| Bookmarks | App storage, `wns-reader.sqlite3`. |
| Learner log | `/sdcard/wns-reader/learn/events-<device>.jsonl`, one file per device, the same format as gw-read's `learn_dir`. Sync the folder with Syncthing and the tablet and laptop share one history. German, French and Spanish each keep theirs in a subfolder (`learn/de/`, ...). |
| Follow-up conversations | In the AI answer cache, beside the translation they follow. |
| Crash log | `/sdcard/wns-reader/last-crash.txt`: the stack trace of the last uncaught exception. A panic in the Zig core only shows in `adb logcat -s wnscore`. |

The app asks for all-files access on first launch so it can read both
folders by path.

## Settings

Everything gw-read reads from `read.conf.lua` is on Library › Settings.
The AI instructions, the study level and the Anki settings are kept per
language; the language picker above them chooses which one's are shown:

- **Reading**: where the bubble panel goes, the OCR outlines, the theme
  (Light, Dark or following Android's dark theme; "Dark"/"Light" in
  either reader's top bar switches it mid-book, EPUB pages included,
  manga pages untouched), whether ebook pages follow the theme or are
  always sepia (brown on cream, for less contrast), and the screen light. In the readers the volume
  keys step the screen light up and down, down to the backlight off; it's
  the app's own level, so other apps keep the system's, and "Follow
  system" here hands it back.
- **AI**: provider, model and endpoint (blank means gw-read's default for
  the provider), API key (encrypted with an Android Keystore key), the
  instructions, whether to include the neighbouring bubbles and the book's
  name and page, and the answer cache.
- **Study**: whether to keep the learner log, its folder and this
  device's name, the starting level (JLPT for Japanese, gw-read's
  `learn_level`; CEFR for the others), and whether books open in study
  mode.
- **Anki**: deck, note type and which piece of the card fills each field
  (gw-read's `anki_fields`; the defaults match jidoujisho's
  `jidoujisho Kinomoto`; for German, French and Spanish the dictionary's
  grammar line fills Reading and there's no Furigana), tags, duplicates,
  the word audio (JapanesePod101 for Japanese; "wiktionary" for the
  others, which takes the word's recording from Wiktionary or Lingua
  Libre), and the picture's size and quality. With AnkiDroid installed and access allowed,
  decks, note types and fields come from AnkiDroid, and a missing note
  type can be created from there.

**Ollama on the LAN** works over plain HTTP. Android 17+ also asks for
"nearby devices" (local network) access before an app can reach a LAN
address; Settings shows an Allow button when the endpoint needs it. The
Daylight's Android 13 doesn't have that rule.

## Layout

| Path | What |
|---|---|
| `app/` | The Android app (Kotlin, Compose). `app/build.gradle.kts` runs `zig build` per variant and packages the result as a jniLibs directory. HTTP is OkHttp (`Network.kt`); cards go through AnkiDroid's `AddContentApi` (`Anki.kt`, from JitPack). |
| `native/` | The Zig side: `jni.zig` (the JNI surface and logcat glue), `library.zig` (listing the books folder), `book.zig` (an open book and its OCR), `ebook.zig` (an open EPUB and sentence splitting), `dictionaries.zig` (installing and looking up), `assistant.zig` (AI requests, the quiz, follow-up chat and the answer cache), `study.zig` (the learner log and bubble scan), `cards.zig` (Anki fields and the picture crop), `bookmarks.zig` (bookmarks in the app database), `diag.zig` (the diagnostics screen). |
| `native/testdata/` | Fixtures: `probe.cbz` with a mokuro sidecar, a tiny Yomitan term dictionary and frequency list, and the script that makes them; `mini.epub`, a two-chapter vertical EPUB, and `make_epub.py`, which writes it. |
| `app/src/main/assets/ebook/` | `reader.js` and `reader.css`, added to every EPUB chapter: pagination, tap mapping and highlights. |

## Requirements

- A gw-yomi checkout beside this one (`../gw-yomi`); `native/build.zig.zon`
  depends on it by path until it has a published URL
- Zig 0.17.0
- Android SDK with platform 37 and NDK 30.0.16248370 (`ANDROID_HOME` set,
  or `sdk.dir` in `local.properties`, which Android Studio writes)
- JDK 21 somewhere Gradle can find it (`/usr/lib/jvm/java-21-openjdk` is
  picked up automatically); the daemon is pinned to 21 by
  `gradle/gradle-daemon-jvm.properties`

Gradle runs `zig` from `PATH`. If Android Studio's `PATH` doesn't include
it, set `wns.zig=/full/path/to/zig` in `~/.gradle/gradle.properties`.

## Building and installing

```sh
./gradlew :app:assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:installDebug      # build and install on the connected device
adb logcat -s wnscore            # Zig's std.log and panics
```

The native code's tests run on the host, which is quicker for working on
the Zig side:

```sh
cd native && zig build test
# also install and query a real dictionary (about 15 s for Jitendex):
WNS_TEST_DICTIONARY=/path/to/jitendex-yomitan.zip zig build test -Doptimize=ReleaseSafe
```

Only `arm64-v8a` is built. An x86_64 emulator image from API 30 on still
runs the app through its ARM translation layer.

## Native build notes

`native/build.zig` cross-compiles against the NDK's sysroot, because
SQLite and stb need a libc and Zig doesn't ship Android's bionic. Three
quirks of Zig 0.17 + NDK r30 are handled there:

- Zig's libc paths file for Android needs `crt_dir` and `cc_dir` both set
  to the sysroot's `usr/lib/aarch64-linux-android/<api>`.
- NDK r30's headers require `__ANDROID_MIN_SDK_VERSION__`, which clang
  derives from a versioned target triple that Zig doesn't pass, so it and
  `__ANDROID_API__` are defined by hand.
- `addTranslateC` has no libc-file option and falls back to the host's
  glibc headers, so Android headers are translated by running
  `zig translate-c --libc` as a Run step. `<android/log.h>` is left out
  entirely (its `limits.h` chain still reaches the host's copy) and its
  one function is declared in `jni.zig`.

Strings cross JNI as UTF-8 byte arrays, never `jstring`: JNI's modified
UTF-8 breaks non-BMP characters such as 𠮷, which the SQLite check
round-trips on purpose.

## License

GPL-3.0-or-later. See `LICENSE`.
