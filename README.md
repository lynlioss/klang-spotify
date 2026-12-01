# Sync for Klang

An independently updated Android plugin for [Klang](https://github.com/lynlioss/klang). Spotify supplies your account, catalog and playlists; matching recordings stream from YouTube Music or your connected Qobuz account. The plugin handles service APIs, account storage, recording matching and audio downloads. Klang supplies playback, its Material 3 Expressive interface and a reusable Plugin API 1 music source host.

The installed package, plugin ID and signing alias retain their Spotify-era identities so updates preserve accounts and host library references. The product and release APK are named Sync.

The implementation reuses [YumaPlayer's Spotify core](https://github.com/MuwMx/YumaPlayer) and Klang Music Import's recording and download engine. It does not contain Spotify's APK code, decrypt Spotify audio or act as an official Spotify client.

Spotify is available now. YouTube Music, SoundCloud, Apple Music and Tidal are disabled placeholders for future catalog integrations. YouTube recording playback remains available independently of those catalog integrations.

## Features

- Spotify search across songs, albums, artists and playlists; home recommendations, liked songs, saved albums, followed artists and playlist folders.
- Albums and artist releases, user playlists, playlist creation, names/descriptions, public/private settings, collaborative settings, cover images, following and copying.
- Add/remove/reorder playlist entries using Spotify's playlist UIDs, preserving repeated songs. Editing controls require ownership or explicit current-user permission.
- YouTube Music recording search and original audio formats; Qobuz matching by ISRC or recording identity and signed FLAC URLs using your account's app credentials.
- Song properties show cached playback bytes, the Spotify link and the matched YouTube Music recording, or the current matching state for songs that aren't linked yet.
- Downloads through Klang's existing queue, duplicate checks, notifications and MediaStore publication. Tiny Spotify/On Device badges and “Copy Spotify link” actions.
- Spotify login in the plugin's account settings, with AES-256-GCM/Tink and Android Keystore storage. Account credentials remain in the plugin.

Spotify Premium is not required by this plugin for YouTube playback. Qobuz playback depends on the connected account's access, region and matching app credentials. A matching recording may be unavailable; previews and low-confidence recordings are rejected. Changes to third-party web APIs can require a plugin update.

## Install

Use a Klang build containing the API 1 music source extension. Both APKs target Android 16 and newer; the phone release packages ARM64. Emulator builds can select `-PruntimeAbi=x86_64`.

1. Open Klang → Settings → Plugins → Recommended plugins → **Sync** → Open GitHub.
2. Download **sync.apk** from the release page in your browser and install it.
3. Return to Klang and enable Sync.
4. Open the plugin's detail page → **Accounts & playback settings** → **Spotify** → **Connect Spotify**.
5. Your Spotify music appears in Klang’s Home, Search and Library pages. YouTube Music is the default; connect Qobuz in account settings to use lossless recordings, with optional YouTube fallback.

If YouTube requests sign-in, open **Accounts & playback settings → Playback → YouTube session → Import YouTube session**. Select a Netscape-format cookies.txt exported from your own signed-in YouTube browser session. The plugin keeps only YouTube cookies in its encrypted account store. You can update or disconnect the session there. [yt-dlp cookie export instructions](https://github.com/yt-dlp/yt-dlp/wiki/FAQ#how-do-i-pass-cookies-to-yt-dlp)

For Qobuz, enter your email/password and your app ID with its matching secret. Passwords are used to obtain a session token and are not saved. The app pair and token are encrypted; no shared account/token pool is included. Spotify browser cookies and local browser storage are cleared when the login screen closes; only the verified session is retained in the encrypted vault.

Account settings follow Klang’s Material 3 Expressive layout, with grouped service rows and expandable account and playback controls. Spotify login uses a full-screen browser inside the plugin, including sign-in popups. The header follows Klang's theme, page loading shows progress, and connection failures offer Retry. After signing in, the plugin captures the Spotify session automatically; **Finish login** checks it again if needed.

Tap a song's download button to keep the matched recording on device. Downloads use the source's existing codec and apply Spotify catalog tags and artwork. Available offline songs play from Klang's MediaStore file, including after restarting Klang. The Spotify link remains available from the song menu.

The stable [GitHub release](https://github.com/lynlioss/klang-sync/releases/latest) supplies `sync.apk`, `plugin.json` and their SHA-256 files. Android verifies signing continuity when updating. CI artifacts are validation builds; install the signed release for normal use.

## Build and release

Builds, tests and lint run in [GitHub CI](https://github.com/lynlioss/klang-sync/actions/workflows/checks.yml) on commits to `main`. CI uses Java 21 for Android 16 database regression tests; release builds and bytecode target Java 17. Android platform 37.2 and build tools 37.0.0 are required. The core is a separate JVM module.

```bash
python3 scripts/check-plugin.py
python3 scripts/test-import-packaging.py
./gradlew :spotify-core:test :plugin:testDebugUnitTest :plugin:lintRelease :plugin:assembleRelease --no-daemon
python3 scripts/verify-import-packaging.py plugin/build/outputs/apk/release/plugin-release.apk --mapping plugin/build/outputs/mapping/release/mapping.txt
```

The manual Release workflow requires passing Checks on the same `main` commit and repository secrets `PLUGIN_KEYSTORE_B64` and `PLUGIN_KEYSTORE_PASSWORD`. The alias is `klang-spotify`; preserve the private key for future updates. Release builds require that signing configuration. Update `version` in both manifests and `versionName`/`versionCode` before another release.

Spotify-to-YouTube links are saved by Spotify track ID and account. Opening a catalog page queues its songs for a single background matcher, which can run on a connected phone with sufficient battery. The full-library scan also runs while the device is idle and charging. A tap checks saved recording IDs immediately and searches on demand when needed. A failed audio request keeps the public link available for properties and retry.

Playback checks a short byte range of the selected progressive AAC or Opus stream and hands Klang the same URL and headers. Temporary addresses stay in memory. Klang buffers the next queue song after playback is ready and retains previously read audio in its 192 MiB cache. Settings show recording links and buffered audio separately. Clear cache retains explicit downloads and account credentials.

Matching device files take priority for Spotify songs, including inside provider playlists and restored queues. Search and library rows merge while Spotify IDs and playlist occurrences remain available for provider actions. Cached catalog pages render before background network refreshes, with more rows loaded on scroll. Artwork is reused by cover identity. Cold service requests still take time, and Klang shows its expressive loading indicator while preparing or buffering. Daily extractor updates remain outside playback. The APK uses Android’s default application icon; the Spotify mark remains in Klang’s plugin UI.

The tests exercise catalog metadata, playlist identity/permissions, matching, Qobuz signatures and preview rejection. CI checks release ZIP reflection, the bundled Python runtime and ABI-matched native libraries. The default release is ARM64; build an x86_64 emulator APK with `./gradlew :plugin:assembleDebug -PruntimeAbi=x86_64`. Authenticated Spotify/Qobuz login, playback, seeking, background playback and airplane-mode downloads still need device verification; passing compilation does not establish current service behavior. Spotify's collaborative/public/cover endpoints also depend on server permissions. This repository makes no claim of Spotify approval or Terms of Service compliance.

## Community plugins and research

See [API.md](API.md) for the generic **Plugin API 1** music source protocol, including catalog pages, accounts, mutations, temporary streams and downloads. The host extension retains API version 1 and accepts independently installed service plugins.

The original Spotify Android research is preserved under [docs](docs/README.md). APKs, raw decompilation and tool downloads remain ignored in `analysis/`; the plugin uses independently reused source described in [licenses/UPSTREAM.md](licenses/UPSTREAM.md).

## License

GPL-3.0. Upstream headers and dependency attribution are retained in [licenses](licenses/UPSTREAM.md). Source archives accompany published plugin releases.


## Podcasts

Sync 1.4 supports Klang’s separate Podcasts experience. Find Spotify shows and episodes in Search → Podcasts, browse all episodes and download an episode or a full show. Podcast playback uses full YouTube recordings with progressive video and audio, with title, show and duration checks to reject clips and other episodes. Video availability depends on a matching accessible YouTube upload. Qobuz remains a music source.
