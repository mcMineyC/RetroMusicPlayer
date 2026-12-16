# AGENTS.md

Guidance for coding agents working in this repository.

## Project Shape

- This is an Android music player, not a Compose or SwiftUI app.
- Work from the repository root and use the checked-in Gradle wrapper.
- Main modules are `:app` and `:appthemehelper`.
- App code lives under `app/src/main/java/code/name/monkey/retromusic`.
- There are no product flavors; all app code and resources live in `app/src/main`. Do not add Google Play-only dependencies (Play Services, Cast SDK, Billing, Play Core).
- Spotify mode lives in `app/src/main/java/code/name/monkey/retromusic/spotify`: `LibrespotEngine` wraps the gomobile `mobilebind.Librespot` from `app/libs/librespot.aar` (source: `embedded-librespot/go-librespot`, `mobilebind/`), `SpotifyRepository` serves cached Spotify tracks as Retro `Song`s (`Song.data` is the `spotify:track:` URI), and librespot owns the play queue while `MusicService` mirrors it.
- Remote playback uses AndroidX MediaRouter: `cast/MediaRouteController` (owned by `MusicService`) handles the Cast button and the system output switcher, and a `RemotePlaybackFactory` registered in `MainModule.kt` supplies the remote `Playback`.
- Sendspin output (branch `sendspin`, see `HANDOFF.md`) lives in `sendspin/`: Retro is a Sendspin server, `SendspinRouteProvider` publishes clients as routes, and `SendspinPlaybackFactory` is the `RemotePlaybackFactory`. It is an output target, not a new streaming source.

## Build And Verification

- Use Java 21.
- Prefer these checks before handing off code changes:
  - `./gradlew lint`
  - `./gradlew app:assemble`
- For a faster local loop, use focused module tasks such as:
  - `./gradlew :app:assembleDebug`
- CI currently validates wrapper integrity, `./gradlew lint`, and `./gradlew app:assemble`.
- There is no substantial test suite in this checkout right now; do not invent broad test scaffolding for a narrow fix unless the change needs it.

## Architecture Rules

- `App.kt` owns app startup, Koin startup, crash handling, shortcuts, wallpaper accent setup, and default preferences.
- `MainModule.kt` is the dependency injection map. Add new repositories, services, and ViewModels there instead of constructing them ad hoc in UI code.
- `Repository` and `RealRepository` are the app-level data facade. Prefer repository/ViewModel changes over direct data access from fragments or adapters.
- Room state is in `RetroDatabase` and related DAOs/entities under `db/`. If a schema changes, add a real migration and wire it into `Room.databaseBuilder(...).addMigrations(...)`.
- MediaStore, Room, tag editing, backup/restore, image decoding, and playlist operations must stay off the main thread. Prefer `viewModelScope` or lifecycle-aware scopes with `Dispatchers.IO`.
- Avoid unowned background work from adapters, dialogs, or menu helpers. If existing code uses it, keep new work tighter and lifecycle-aware.
- Keep UI state in ViewModels where possible. Fragments should coordinate views, navigation, and observers rather than becoming data/business logic owners.

## Android UI Rules

- This app uses XML layouts, Fragments, ViewBinding, Material Components, and Navigation/Safe Args. Match those patterns.
- Reuse existing base fragments, adapters, dialogs, extensions, and helper utilities before adding new framework patterns.
- Keep `app/src/main/res/navigation/*.xml` in sync with fragment argument changes.
- Put user-visible strings in resources. Use `donottranslate.xml` only for non-translatable constants.
- Respect the existing theme system: `appthemehelper`, Material attrs, `values/colors*.xml`, `values/styles*.xml`, dimensions, and night/resource qualifiers.
- Avoid introducing Jetpack Compose for isolated screens unless the user explicitly asks for a larger UI migration.

## Playback, Artwork, And Performance

- Treat `MusicPlayerRemote`, `service/`, player fragments, widgets, Android Auto, notifications, and remote playback as hot paths.
- Do not block playback or service callbacks with disk, network, MediaStore, Room, or artwork work.
- Use the existing Glide integration and `RetroGlideExtension` patterns for album art, artist art, palettes, widgets, and notifications.
- Clear or replace long-lived Glide targets when updating widgets/notifications to avoid leaking stale targets.
- Be cautious with large libraries: avoid repeated full-list sorting/filtering on the main thread and avoid decoding large artwork directly in render paths.
- The app plays local files, and in Spotify mode streams through the bundled go-librespot binding (`spotify/`). Do not add other downloading or streaming sources.

## Dependencies And Generated Files

- Keep dependency versions in `gradle/libs.versions.toml`.
- Use KSP-backed processors already configured for Room and Glide.
- Do not edit generated outputs, `.gradle/`, build folders, IDE metadata, or signing/local property files.
- Do not commit secrets such as `retro.properties`, `public.properties`, keystores, or API keys.

## Change Hygiene

- Start with `git status --short` and preserve unrelated user changes.
- Keep changes scoped; do not perform broad rewrites, dependency upgrades, or style-only churn unless requested.
- Match surrounding Kotlin/Java style and resource organization. This repo has both Kotlin and Java; prefer the local file's existing language and style.
- For significant features or refactors, follow `CONTRIBUTING.md`: confirm the direction before investing in a large implementation.
