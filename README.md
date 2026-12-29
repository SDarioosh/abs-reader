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
| 3. ABS progress sync: two-way, offline queue, epub.js CFI interop, live updates | Done |
| 4. Full reader: highlights, notes, bookmarks, search, TTS, dictionary, stats | Done |
| 5. Trackers: Hardcover | Done |
| 6. Polish: widget, accessibility, release builds, F-Droid metadata | Done |

## Features so far

- Sign in to one or more Audiobookshelf servers (supports the ABS 2.26+ access/refresh tokens
  and older long-lived tokens). Tokens are encrypted with the Android Keystore.
- If a sign-in expires, a "Sign in again" banner appears above the tabs (also in Settings and on the
  library screen). It signs the same account back in on the same server, with its certificate and
  custom headers, and keeps its downloads, progress, highlights and settings.
- Self-signed servers: the app shows the certificate's fingerprint and, if you approve, trusts
  exactly that certificate for that server. Custom headers (for Cloudflare Access or other
  authenticating proxies) can be set at sign-in or later in Settings; they're stored encrypted.
  Servers under a sub-path (`https://host/audiobookshelf`) work.
- Browse book libraries by title, author or series; search; sort; continue-reading shelf.
- Choose the library the app opens to (Settings > Default library), or keep the last one you browsed.
- Long-press a book on the continue-reading shelf to remove it from the shelf (it comes back when
  you open it again) or to mark it unread. Both sync with the server; marking unread deletes the
  book's progress there, like "Discard progress" in the ABS web app, and works offline.
- Download EPUB, PDF and CBZ files for offline reading.
- Reader: paged or scrolling, light/sepia/dark/black themes, font, size, margins, line spacing,
  alignment, hyphenation, table of contents, page slider, tap-edge and volume-key page turns,
  text width (standard, wide or full) and one or two columns, so text fills foldables and tablets
  in either orientation,
  and a page-curl animation that follows your finger.
- E-ink mode (Settings > Appearance), on by default on Onyx Boox, MobiScribe, Bigme and other e-ink
  readers: black-and-white colors, instant page turns, no toolbar slides, ripples, cover fades or
  spinners, and highlights drawn as shades and underlines so the five colors stay distinct.
- Highlights in five colors with notes, and bookmarks. Browse them from the contents sheet, share
  them as Markdown, or back them up and restore them as JSON. They're stored on the device only
  (Audiobookshelf has no API for ebook annotations) and survive signing out.
- Full-text search inside EPUBs, with matches shown in context and marked on the page.
- Dictionary lookup for selected text (English, via dictionaryapi.dev; only the selected word is
  sent), plus Wikipedia and any installed dictionary or translation app.
- Read aloud with the device's text-to-speech voices: follows along on the page, keeps playing in
  the background with lock-screen controls, adjustable speed and pitch, and a sleep timer
  (15/30/60 minutes or end of chapter).
- Reading stats: time today, streaks, last seven days, time per book, books finished. Idle time is
  not counted.
- "Continue reading" home-screen widget: your current book (or three on a wide widget) with cover
  and progress; tap to open it in the reader.
- Book cover on the sleep screen, like a Kindle, on MobiScribe and other Netronix-made readers that
  show images from the `Sleep` folder: turn it on in Settings › Appearance and pick that folder.
- Accessibility: one spoken description per book tile, labelled theme and color swatches, and
  previous/next page buttons in the reader for TalkBack users.
- Progress sync with Audiobookshelf:
  - Every page turn is saved locally first, then pushed in the background (WorkManager), so
    reading offline is safe.
  - On open, the app fetches the server's position; whichever change is newest wins.
  - While the app is open it keeps a live socket to the server, so a position saved on another
    device arrives within seconds. If you're reading that book, the reader offers to jump there.
  - EPUB positions are written as epub.js CFIs (chapter plus first visible element), which the
    ABS web reader understands. Positions coming from the web reader are mapped back using the
    chapter in the CFI and ABS's progress percentage.

## Reading trackers

- **Hardcover:** in Settings → Reading trackers, tap **Connect** and paste your API token from
  Hardcover's account settings (hardcover.app/account/api). Builds with a Hardcover OAuth client id
  also offer **Sign in with Hardcover**. The app sets the book to Currently Reading,
  updates the page you're on (from your percentage and the edition's page count), and marks it Read
  when you finish. Books are matched by ISBN, or by exact title and author; you can change or remove
  a match on the book's page.

Updates are batched: at most one per minute, and only when the status changes or progress moves
by 1% or more.

### Hardcover OAuth sign-in (optional, for whoever builds the app)

Connecting with an API token works in every build. To also offer browser sign-in, the app needs
its own Hardcover OAuth client:

1. Go to Hardcover's developer apps page and create an app with **Application type: Mobile,
   desktop, or CLI**.
2. Add the redirect URI `absreader://oauth/hardcover`, and allow the scopes `read:me:content`,
   `read:catalog`, `read:library` and `write:library`. Turn off **Device Authorization Grant**
   (the app doesn't use it).
3. Put the client id in `~/.gradle/gradle.properties` as `hardcoverClientId=...` (or set the
   `HARDCOVER_CLIENT_ID` environment variable / CI secret). It's a public identifier, not a secret.

Without it, the app builds normally and Hardcover connects with an API token only.

## Building

Requirements: JDK 17+ and the Android SDK with platform `android-37.2`.

```bash
./gradlew :app:assembleFossDebug
```

The APK is written to `app/build/outputs/apk/foss/debug/`.

The app has two build flavors with the same application id and signing, so either installs over
the other:

- `foss` (the default): no Google libraries. This is the main release APK and the one for F-Droid
  (an F-Droid recipe builds it with `gradle: [foss]`).
- `play`: adds Google Cast for audiobooks (Media3's Cast player on Google's Default Media Receiver),
  which needs Google Play Services on the phone. Build it with `./gradlew :app:assemblePlayDebug`;
  the APK is in `app/build/outputs/apk/play/debug/`.

Cast code lives in `app/src/play/`, a stand-in that never casts in `app/src/foss/`, and
`app/src/main/` imports neither; CI checks that the foss build depends on no Google Play Services.

## Releasing

Release builds are signed from Gradle properties or environment variables, never from the repo:
`absReaderKeystore` / `ABS_READER_KEYSTORE`, `absReaderKeystorePassword` /
`ABS_READER_KEYSTORE_PASSWORD`, `absReaderKeyAlias` / `ABS_READER_KEY_ALIAS`,
`absReaderKeyPassword` / `ABS_READER_KEY_PASSWORD`. Without them the release APK is unsigned.

To publish from GitHub, add these repository secrets: `ABS_READER_KEYSTORE_BASE64` (the keystore,
base64-encoded), `ABS_READER_KEYSTORE_PASSWORD`, `ABS_READER_KEY_ALIAS`, `ABS_READER_KEY_PASSWORD`,
and optionally `HARDCOVER_CLIENT_ID`. Then push a tag:

```bash
git tag v0.5.0
```

```bash
git push origin v0.5.0
```

The Release workflow runs the tests, builds both signed APKs and attaches them to a GitHub release,
using `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` as the notes:
`abs-reader-<tag>.apk` is the foss build and `abs-reader-with-cast-<tag>.apk` the play build.

### App updates

The app updates itself from this repository's latest GitHub release. Release builds check when
they start, at most twice a day; anyone can check from Settings > About. The app compares the
release tag (`v0.8.0`) with its `versionName`, downloads the release's APK for its own flavor (the
foss build takes `abs-reader-<tag>.apk`, the play build `abs-reader-with-cast-<tag>.apk`), verifies it against
GitHub's SHA-256 digest, and hands it to Android's installer. Android checks that the APK is
signed with the same key, so updates only install over builds signed with the release key.
Bump `versionName` and `versionCode` before tagging. To update from a fork's releases, set the
`updateRepo` Gradle property (`owner/name`); an empty value turns updates off.

Store and F-Droid listing text, the icon and screenshots are in `fastlane/metadata/android/en-US/`.
F-Droid also requires an open-source license, which this repository doesn't have yet.

## Screenshots

`fastlane/.../phoneScreenshots` are rendered on the JVM with Robolectric, no device needed:

```bash
SCREENSHOTS_DIR=/tmp/shots ./gradlew :app:testFossDebugUnitTest --tests '*Screenshots*'
```

## Tests

```bash
./gradlew :app:testFossDebugUnitTest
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
  annotations/ Highlights, notes and bookmarks; Markdown/JSON export
  tts/         Read-aloud controller and background media service
  lookup/      Dictionary client
  stats/       Reading-session tracking and stats
  trackers/    Hardcover sync (API token or OAuth, GraphQL)
  net/         Per-server TLS pinning and custom headers
  widget/      Continue-reading home-screen widget
  sleep/       Book cover for the device's sleep screen (Netronix readers)
  download/    Offline downloads
  feature/     Compose screens: login, library, book details, downloads, stats, settings
  reader/      Readium-based reader activity and its UI
```
