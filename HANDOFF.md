# Sendspin output — handoff

Branch: `sendspin` (cut from `spotify-mode`, carrying that branch's uncommitted work).
Goal: Retro acts as a **Sendspin server** and plays to Sendspin clients (speakers/players),
which appear in the standard MediaRouter (Cast button) dialog and the system output switcher,
next to Spotify Connect devices when Spotify mode is on. Settings → Audio → Sendspin holds the
detailed configuration.

> Do not put IP addresses, hostnames, client ids, keys, PSKs or pairing tokens in this file.

## Testing build

- `applicationId` is temporarily `code.name.monkey.retromusic.sendspintest` (debug adds
  `.debug`), the launcher name is "Retro Music (Sendspin test)", and `versionNameSuffix` is
  ` sendspin-test`. It installs next to the normal app. **Revert both before merging.**
- The Kotlin `namespace` (R class, packages) is unchanged.

## Protocol notes (spec: github.com/Sendspin/spec README, read 2026-11-29)

The current spec is not plain JSON over WebSocket any more:

- Every connection runs a Noise `KKpsk2` handshake (`25519_ChaChaPoly_SHA256` or
  `25519_AESGCM_SHA256`, both required on servers). The server is always the Noise initiator.
  Order: `client/init` → `server/init` + `noise/handshake` (msg 1) → `noise/handshake` (msg 2) →
  encrypted binary frames: `server/hello`, `client/hello`, `server/activate`, …
- Prologue = raw `client/init` bytes + raw `server/init` bytes.
- PSK: long-term (from pairing), pairing PSK (from a `SP:0…` pairing token), or the public
  Sentinel PSK for unpaired sessions. Unpaired playback needs the client's
  `unpaired_access.enabled` and operator approval; selecting the route counts as approval
  (the spec allows "starting playback on it" as implied approval).
- Server-initiated discovery: browse `_sendspin._tcp` (TXT `path`, `name`), connect with no
  `Origin` header.
- Audio: binary type 4 = `[4][int64 BE timestamp µs][uint32 BE send_ahead µs][payload]`, server
  clock = monotonic µs. Max 150 ms per chunk. Pause = `stream/end`; seek/track jump =
  `stream/clear`; track transition = nothing.

## Design

All Sendspin code is in `app/src/main/java/code/name/monkey/retromusic/sendspin/`.

| File | Role |
|---|---|
| `NoiseKKpsk2.kt` | Noise CipherState/SymmetricState and the KKpsk2 initiator (BouncyCastle X25519 + ChaChaPoly, JCA AES-GCM/HMAC/SHA-256), PSK ids, Sentinel PSK. |
| `CPace.kt` | CPACE-X25519-SHA512 initiator (draft-irtf-cfrg-cpace-21) with MCF tags, for code-based pairing. |
| `SendspinStore.kt` | Private JSON file in `noBackupFilesDir`: server static key, group id, long-term PSKs, approvals, known clients, manual clients, speaker groups. Also `PairingToken` (v0 `SP:0…` decoder). |
| `SendspinTransport.kt` | `OkHttpTransport` (Retro connects out) and `AcceptedSocketTransport` (minimal RFC 6455 server side for speakers that connect in). |
| `SendspinServerSocket.kt` | Listens on 8927 (or any free port) at `/sendspin`, advertises `_sendspin-server._tcp` with TXT `path`/`name`. |
| `SendspinConnection.kt` | One connection over a transport: handshake + Sentinel fallback, hello/activate, `server/time`, fragmentation, every role (player, metadata, controller, artwork, visualizer, color, source), availability, all pairing flows (token, static code, dynamic code as digits or `SP:1` QR) with the in-band re-handshakes. Pairing runs on a dedicated connection or in place on an open one (`beginPairing`: idle incoming, or while playing; token pairing re-handshakes to the pairing PSK first). Messages sent during a re-handshake are queued and flushed after the new `server/activate` (`server/time` is dropped). `roleFilter` limits activation (source-only listening). |
| `SendspinDiscovery.kt` | NsdManager browse/resolve of `_sendspin._tcp` (serial resolves, multicast lock). |
| `SendspinManager.kt` | Koin single: enabled flag, server name, device list (discovered + manual + connected-in + known offline), speaker groups, pairing sessions, the server socket, and the playing `SendspinGroup` (one `SendspinLink` per speaker; reconnect/backoff; spec group volume/mute; controller state/commands mapped to `MusicPlayerRemote`). |
| `SendspinRouteProvider.kt` | `MediaRouteProviderService` (MediaRouter2-only binding, like Spotify Connect) publishing one route per speaker and per speaker group, `CATEGORY_SENDSPIN`, member keys in route extras; route volume → per-speaker or group volume. Browses mDNS only during active scans. |
| `SendspinPlaybackFactory.kt` | The app's `RemotePlaybackFactory` (MainModule): Sendspin routes → `SendspinPlayback` (local) or `SendspinSpotifyPlayback` (Spotify mode). |
| `PcmStreamer.kt` | Real-time sender for a group on one timeline (players and visualizer-only members; visualizer streams start/end/clear with the player streams, late joiners get the already-analysed future frames; `setOverride()` plays a live source instead of the queue while it stays paused underneath): per-player format/encoder/conversion, startup lead = max over players (`max(min_buffer, required_lead, 250 ms) + output_delay`), per-player `buffer_capacity` accounting, 40 ms chunks, pause = `stream/end` (unplayed audio kept and re-sent), seek = `stream/clear`, late joiners get only future audio, gapless track-change detection. |
| `AudioEncoder.kt` | PCM 16/24-bit and a streaming FLAC encoder (16/24-bit; constant/verbatim/fixed-predictor subframes, partitioned Rice). |
| `PcmConverter.kt` | Channel mapping + streaming linear resampler; `PcmBuffer`. |
| `FileDecoderSource.kt` | MediaExtractor/MediaCodec decode (16-bit, float, 24/32-bit, 8-bit output), seek, gapless "next" file. |
| `SendspinPlayback.kt` | `Playback` for local mode. MusicService still owns the queue. |
| `SendspinArtwork.kt` | Artwork + color rendering through the app's Glide models (album via `getSongModel`, artist via `getArtistModel`/Spotify images): fit inside the channel's exact size, black padding, JPEG/PNG; Palette → `SendspinColorState`. LRU caches. |
| `SendspinColors.kt` | Pure color math: primary/accent plus `background_dark/light`, `on_dark/light` searched in HSL lightness until every WCAG 4.5:1 rule of the spec holds. |
| `VisualizerAnalyzer.kt` | Pure: 60 fps Hann FFT on the group PCM, A-weighted, dB-scaled (−60…0 dB → 0…65535): `loudness`, `f_peak`, `spectrum` (mel/log/lin bands), `peak` (spectral-flux onsets). `VisualizerEncoder` = per-client types, rate decimation, bins. No `beat` (no beat tracker; the spec says omit it). |
| `SendspinSourceInput.kt` | Source role, server side: `SourceInput` decodes PCM (16/24/32-bit) or FLAC (MediaCodec, csd-0 = `codec_header`) into a short live buffer (drops backlog > 400 ms); `LocalSourcePlayer` plays it on the phone via AudioTrack. |
| `SpotifyPipeSource.kt` / `SendspinSpotifyPlayback.kt` | Spotify mode: `LibrespotEngine.switchPcmPipe()` restarts librespot with `audio_backend: pipe` (44.1 kHz s16le) into a FIFO we read; `LibrespotPlayback` still does all control. Skips (track change > 3 s before the end) clear the speakers' buffers. |

Wiring outside the package:

- `cast/MediaRouteController.kt`: selector adds `CATEGORY_SENDSPIN`; such routes count as remote; `refreshRemotePlayback()` rebuilds the remote playback for the selected route.
- `MainModule.kt`: `SendspinStore`, `SendspinManager` (takes `ArtistRepository` for artist art), `SendspinPlaybackFactory` (replaces `NoRemotePlaybackFactory`, which stays as the fallback; `LibrespotEngine` is resolved lazily).
- `service/PlaybackManager.kt`: `maybeSwitchToCrossFade` no longer swaps out a remote playback.
- `service/MusicService.kt`: after a local/Spotify mode switch, calls `refreshRemotePlayback()` so a selected Sendspin route keeps playing with the right backend.
- `spotify/LibrespotEngine.kt`: `pcmPipePath` / `switchPcmPipe()`; `buildConfig()` uses the pipe backend when set; `call()` waits while an output switch restarts librespot.
- Settings: Audio → "Sendspin" (`pref_audio.xml`, `AudioSettings.kt`) → `SendspinSettingsFragment` (`pref_sendspin.xml`, nav action in `settings_graph.xml`, dialogs `dialog_sendspin_*.xml`). Strings under `<!-- Sendspin -->` in `values/strings.xml`. Keys in `Constants.kt` (`SENDSPIN_*`).
- Manifest: `SendspinRouteProviderService`, `CHANGE_WIFI_MULTICAST_STATE`, `ACCESS_WIFI_STATE`.
- Gradle: `org.bouncycastle:bcprov-jdk18on:1.80` (`libs.bouncycastle.bcprov`), packaging excludes its OSGi manifest; `com.journeyapps:zxing-android-embedded:4.3.0` (`libs.zxing.android.embedded`, plain ZXing, no Play Services) for QR scanning. Manifest: optional camera feature, `CaptureActivity` overridden to `fullSensor`.
- Routes: single routes only for clients that offer `player@v1` (or whose roles are unknown yet); displays and controllers join through speaker groups; inputs are used from settings.

## User flow

1. Settings → Audio → Sendspin → turn on. Optionally rename the server, allow/deny speakers
   connecting in, add speakers by address, create speaker groups.
2. Open the Cast button or the system output switcher: speakers and groups are listed (with
   "not paired" / "new device" tags, as the spec requires), next to Spotify Connect devices in
   Spotify mode.
3. Picking one switches playback to it (implied approval for unpaired access). Picking the phone
   again switches back. Speakers with the controller role can play/pause/skip/seek/volume.
4. Speakers that refuse unpaired servers: tap them in Sendspin settings → scan the speaker's
   pairing QR code (`SP:0…` token), pair with the code the speaker shows (digits, or its `SP:1…`
   QR code when the speaker offers that and the phone has a camera), its fixed code, or type the
   token. Works for speakers that connected to Retro and for speakers that are playing.
5. Audio input (source role): tap a client marked "audio input" → "Play its audio input". Unpaired
   clients need an explicit "Allow" first (the spec doesn't let playback imply it). It plays on
   the selected Sendspin speakers, or on the phone; the queue pauses, and playing music again
   stops it. A "Playing the audio input of …" row at the top of the screen stops it too.
6. Displays (artwork, visualizer, color, metadata without a player): add them to a speaker group
   with the speakers; they show the current track's art, colors and visualization in sync.

## Verification so far

- Sentinel PSK and its `psk_id` match the spec's published constants.
- Pairing token decoder matches the spec's v0 and v1 reference vectors (plus lenient input).
- CPace: a Python prototype of exactly the Kotlin steps reproduces draft-21 B.1 test vectors.
- FLAC: a Python prototype of exactly the Kotlin encoder decodes bit-exact with `flac -d`.
- **End to end against the reference implementation (2026-11-29).** The Sendspin core files
  (Noise, CPace, store, transports, connection, encoder, converter, streamer, colors, visualizer)
  were compiled for the JVM with Android Studio's bundled `kotlinc` plus stubs for
  `Base64`/`Log`/`SystemClock`/`Process`/`Context`, and run against a headless test client built
  on `aiosendspin` 11.0.0 (the library behind the `sendspin` CLI). Passed:
  - Noise KKpsk2 handshake, hello/activate, FLAC stream, metadata, controller, seek
    (`stream/clear`), pause (`stream/end`), resume; both server- and client-initiated.
  - Pairing: `SP:0` token, dynamic digits, dynamic QR (`SP:1`), each followed by a paired
    long-term-PSK reconnect; in-place token pairing of a client that connected to us; in-place
    dynamic pairing while playing (audio kept flowing through the re-handshake).
  - Artwork (2 channels, paced fragmented parts, cancel-and-replace, clear), color states,
    visualizer (types without `beat`, rate, mel bins, buffer accounting, clear/end with player),
    a display-only client on a running timeline, source PCM (tone measured 999 Hz for 1 kHz),
    source FLAC stream start, stop, and unapproved source not activated.
  - Analyzer unit checks: full-scale 1 kHz → 0 dB, −20 dB → −20 dB, 100 Hz A-weighting −18.9 dB,
    `f_peak` within 2 Hz, onsets on bursts only; colors: 5000 random palettes, worst contrast 4.50.
- Bugs found that way and fixed: `server/time` replies sent under old keys during a re-handshake
  (client dropped the connection); readiness fired while the client was still `available: false`
  (reference clients report that until clock sync; the old code then paused playback); onset
  detector never fired (`Long.MIN_VALUE` overflow).
- **Not verified:** anything Android-side (Glide rendering, Palette, MediaCodec FLAC decoding of
  source input, AudioTrack output, MediaRouter, settings UI, QR scanner) and the whole app has not
  been compiled since these changes. The harness and test client live in the session scratchpad
  (not in the repo); ask to have them moved in if they should be kept.

## Status

- [x] Branch + temporary package name
- [x] Noise KKpsk2, PSK ids, store, pairing token
- [x] Connection / protocol state machine, transports
- [x] mDNS discovery, manual clients, client-initiated connections (server socket + advert)
- [x] Route provider (MediaRouter dialog + output switcher), alongside Spotify Connect
- [x] PCM streamer, local-file playback, Spotify-mode playback (librespot `pipe`)
- [x] FLAC and 24-bit output
- [x] Pairing: token, static code, dynamic code (CPace)
- [x] Controller role, metadata role, unavailable-client handling
- [x] Speaker groups (synced playback on one timeline, spec group volume/mute)
- [x] Settings screen
- [x] Artwork, color, visualizer roles; display-only group members
- [x] Source role (listen to a client's audio input on the speakers or the phone)
- [x] QR pairing (`SP:0` scan, dynamic `qr_code` format), pairing in place (incoming / playing)
- [x] Core protocol tested against aiosendspin (see above)
- [ ] **Build + lint not run yet on the Android side** (the user runs Gradle):
  `JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ANDROID_HOME=~/Library/Android/sdk ./gradlew lint app:assembleDebug`
- [ ] Device test against a real Sendspin player

## Not done / known gaps

- **Groups are saved groups, not MediaRouter dynamic groups.** The output switcher's "add
  speaker" checkboxes aren't wired; create groups in settings instead. The `switch` controller
  command (cycling groups) isn't offered.
- Pairing a client that's paired already (long-term session) isn't offered; forget it first.
  In-place token pairing while playing needs the client's unpaired access (spec's activation table).
- **Artwork/colors** are sent with present timestamps when the track changes (not scheduled ahead
  to the audible transition), so with a deep speaker buffer they switch a few seconds early on
  gapless transitions. No `artwork_url`.
- **Visualizer:** no `beat` type (no beat tracker). Late joiners get only frames for audio still
  queued; frames are computed as audio is queued (up to ~4 s ahead locally).
- **Source:** clock drift between the source and us is absorbed by dropping backlog, not by
  resampling (the spec's SHOULD). No `opus` input (optional). The local output doesn't take audio
  focus. A source already in the playing group must have been activated with the role, i.e.
  approved before the group connected.
- One shared PCM layout per group (the first speaker's rate/channels); other speakers get a
  per-speaker linear resample.
- **MediaRouter2 provider binding** means routes show only on Android 11+, like Spotify Connect.
- **Spotify mode:** switching to/from a Sendspin speaker restarts librespot (short gap), and
  MusicService restores the track via `playUri` (single track, not the librespot context).
  Position is librespot's, so it runs up to ~1 s ahead of the speaker.
- In a group, a speaker that reports `available: false` is dropped from the stream and not
  re-added until playback is restarted on the group.

## Before merging

- Revert `applicationId`/`versionNameSuffix` in `app/build.gradle.kts` and `app_name` in
  `values/donottranslate.xml`.
