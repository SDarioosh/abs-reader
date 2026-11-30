# ABS Reader

An Android ebook reader for [Audiobookshelf](https://www.audiobookshelf.org/). It browses your
ABS libraries, downloads ebooks for offline reading, and keeps your reading position in sync with
the server, so you can switch between this app and the ABS web reader.

Rendering is done by the [Readium Kotlin Toolkit](https://github.com/readium/kotlin-toolkit).

## Status

| Milestone | State |
|---|---|
| 1. Skeleton: login, library browsing, downloads, CI | Done |
| 2. Reader core: EPUB, PDF, CBZ, reader settings, local progress | Done |
| 3. ABS progress sync: two-way, offline queue, epub.js CFI interop | Mostly done (live socket updates to come) |
| 4. Full reader: highlights, notes, bookmarks, search, TTS, dictionary, stats | Planned |
| 5. Trackers: Hardcover, then Goodreads (opt-in, best effort) | Planned |
| 6. Polish: widget, accessibility, release builds, F-Droid metadata | Planned |

## Features so far

- Sign in to one or more Audiobookshelf servers (supports the ABS 2.26+ access/refresh tokens
  and older long-lived tokens). Tokens are encrypted with the Android Keystore.
- Browse book libraries by title, author or series; search; sort; continue-reading shelf.
- Download EPUB, PDF and CBZ files for offline reading.
- Reader: paged or scrolling, light/sepia/dark/black themes, font, size, margins, line spacing,
  alignment, hyphenation, table of contents, page slider, tap-edge and volume-key page turns.
- Progress sync with Audiobookshelf:
  - Every page turn is saved locally first, then pushed in the background (WorkManager), so
    reading offline is safe.
  - On open, the app fetches the server's position; whichever change is newest wins.
  - EPUB positions are written as epub.js CFIs (chapter plus first visible element), which the
    ABS web reader understands. Positions coming from the web reader are mapped back using the
    chapter in the CFI and ABS's progress percentage.

## Building

Requirements: JDK 17+ and the Android SDK with platform `android-37.2`.

```bash
./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`.

## Tests

```bash
./gradlew :app:testDebugUnitTest
```

To also run the integration tests against a real Audiobookshelf server, set:

```bash
export ABS_TEST_URL=http://127.0.0.1:13378 ABS_TEST_USER=root ABS_TEST_PASSWORD=...
```

## Layout

```
app/src/main/java/com/absreader/
  data/        Room database, settings (DataStore), accounts, books
  sync/abs/    Audiobookshelf API client and CFI conversion
  sync/        Progress merge rules and background sync workers
  download/    Offline downloads
  feature/     Compose screens: login, library, book details, downloads, settings
  reader/      Readium-based reader activity and its UI
```
