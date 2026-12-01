# Klang music source plugins — Plugin API 1

Music sources are separately installed Android APKs using `apiVersion: 1` and `type: "musicSource"`. API 1's lyric, import and native extension contracts continue to work. Service APIs, accounts, matching and downloading run under the plugin's UID. Klang renders native Material 3 Expressive catalog screens and owns playback, queues, caches and file publication.

## Manifest and discovery

Publish `plugin.json` and embed the same JSON as the service's `klang.plugin` raw resource. The exported service advertises `io.github.lynlioss.klang.MUSIC_SOURCE_V1`. Add:

```json
"musicSource": {
  "package": "com.example.music",
  "service": "com.example.music.SourceService",
  "settingsActivity": "com.example.music.AccountSettingsActivity",
  "badge": "music", "linkLabel": "Example",
  "capabilities": ["catalog.home", "catalog.search", "catalog.library", "catalog.lookup", "stream.resolve", "accounts"],
  "hosts": ["music.example.com"], "schemes": ["example"]
}
```

Package, service and optional settings activity must agree with the APK. `badge` is `spotify`, `music`, `cloud` or `device`; `linkLabel` labels link actions. Unknown capabilities are rejected. Account settings open from the plugin detail page. Optional `klang.theme` (`system`/`dark`/`light`) and `klang.dynamicColor` Intent extras let the activity match the host's appearance.

For `offline.download`, also declare `musicImport` with the same package/service and advertise `io.github.lynlioss.klang.MUSIC_IMPORT_V1`. Downloads reuse [Music Import API 1](https://github.com/lynlioss/music-import-klang/blob/main/API.md). The host packages no plugin APK or Python/FFmpeg runtime.

## Messenger envelope

Klang binds explicitly to the service. Each request uses `Message.what = 20`, a fresh opaque `Bundle["token"]`, a reply Messenger, and JSON in `Bundle["json"]`:

```json
{"operation":"search","args":{"query":"artist song","kind":"track","offset":0,"limit":50}}
```

The plugin checks `Message.sendingUid` against its supported host package and identifies work by `(uid, token)`. The host validates the installed plugin UID and request token on responses. Reply with `what = 10`, the token, and either bounded JSON or a `ParcelFileDescriptor` in `Bundle["metadata"]`. After sending the read descriptor, close its local copy and write UTF-8 JSON to the paired pipe. Metadata is limited to 16 MiB. `what = 12` returns a short user-readable failure in `json`; never return secrets or raw diagnostics.

`what = 3` with the same token cancels work. Cancel jobs on Binder death, close descriptors and terminate extractor processes. The host unbinds after completion. Catalog requests time out after 90 seconds; stream resolution after 50 seconds. This implementation runs up to 12 concurrent requests, with a hard limit of 20 so foreground playback is not blocked by speculative work. `stream.resolve` requests that declare `args.playback` as `false` are speculative and may be rejected with `what = 12` while that limit is reached, so hosts should treat that failure as skippable prefetch. Requests without the flag are foreground and take priority: this implementation cancels a speculative job to make room. Request JSON is limited to 400,000 characters.

## Catalog pages

`home`, `search`, `library` and `lookup` require `catalog.home`, `catalog.search`, `catalog.library` and `catalog.lookup`. Arguments include `offset` and `limit`; `search` adds `query`/`kind`, `library` adds `kind`, and `lookup` adds opaque `id`.

```json
{
  "title":"Playlist", "offset":0, "total":120, "nextOffset":50,
  "entity":{"id":"opaque-playlist","kind":"playlist","title":"Playlist","owned":true,"editable":true},
  "items":[{
    "id":"opaque-track", "kind":"track", "title":"Song", "artist":"Artist",
    "album":"Album", "albumArtist":"Album artist", "durationMs":210000,
    "url":"https://music.example.com/song", "artwork":"https://images.example.com/cover.jpg",
    "available":true, "saved":false, "uid":"playlist-entry-1",
    "albumId":"opaque-album", "artists":[{"id":"opaque-artist","name":"Artist"}]
  }]
}
```

Kinds are `track`, `album`, `artist`, `playlist` and `folder`. IDs are opaque strings up to 1024 characters; titles, artist and album strings up to 1000. Duration is milliseconds, bounded to one day. Pages contain at most 1000 entities. `nextOffset` is null when complete, otherwise greater than this page's `offset` and less than `total`. Empty pages may advance past unavailable entries. Klang starts playback from the visible page and appends the rest of the collection without restarting the selected song. Full copy/download and queue expansion are bounded to 10,000 entries, preserving duplicate track positions. `uid` identifies each occurrence for playlist mutations.

Optional `lookup` argument `statusOnly: true` asks only for cached playback-link state, without account, network or pagination work. Its `item` argument carries the retained track JSON. Return `{"sourceStatus":{...}}` instead of a page:

```json
{"state":"linked","verified":true,"retryAt":0,
 "spotify":"https://open.spotify.com/track/…","youtube":"https://music.youtube.com/watch?v=…",
 "recording":{"id":"…","title":"Song","artist":"Artist","album":"Album","durationMs":210000}}
```

`state` is `none`, `queued`, `matching`, `waiting`, `linked` or `expired`. Klang shows these values in song properties, so they must never include credentials, signed audio URLs or cookies. Hosts must tolerate a plugin that ignores `statusOnly`.

Optional `added` is the library save timestamp in Unix seconds, allowing the host to sort source and device tracks together. Optional track fields include `isrc`, `releaseDate`, `trackNumber`, `discNumber`, `explicit`, `local` and service metadata. The host sends track JSON back as opaque playback/download input. Playlist fields include `description`, `public`, `collaborative`, `snapshot`, `owned` and `editable`. `editable` is a current-user permission, never inferred merely from membership or collaboration. Other fields include `subtitle`, `artwork`, `url`, `total`, `releaseDate` and `albumType`.

Klang creates stable `klang-source://<plugin-id>/<encoded-entity-id>` media identities and retains metadata separately from stream URLs. Library membership is synchronized in the background and merged into the existing Home, Search and Library pages. Search results remain separate from saved library membership. Source songs work in host favorites, local playlists and queues; provider mutations still run in the plugin. Source albums, artists, folders and playlists reuse native collection cards and detail controls. Bounded pages are cached for immediate browsing before background refresh. Additional pages load on scroll. Cached occurrence tails remain visible only while the fresh first page keeps the same account and occurrence order. Offline mappings persist across restarts. Source songs match device title/artist/duration conservatively; a matching local file always takes priority, while the source ID and provider actions remain available. Library/search rows merge across device aliases, and existing local favorites/playlist references still resolve. Intentional provider playlist occurrences retain their UIDs. Account revisions clear library membership while preserving downloaded files. Host-only offline content URIs are removed from metadata returned to plugins.

## Accounts

`accounts` requires the `accounts` capability and returns quickly without network access. Return a stable opaque `revision` that changes after login, switching accounts or logout; Klang clears cached pages when it changes. Return `connected` for the primary catalog account and an optional display `profile`. `playbackRevision` is an opaque, nonsecret value that changes with recording source, playback quality or audio account; prepared streams are scoped to both revisions and plugin version. Revisions must contain no token, cookie, password or email. `account.logout` clears the plugin-owned session. Offline files remain available.

## Mutations

| Operation | Capability | Arguments |
| --- | --- | --- |
| `library.save`, `library.remove` | `library.write` | `ids`: entity IDs |
| `playlist.create` | `playlist.create` | `name`, `description`, `public` |
| `playlist.edit` | `playlist.edit` | `id`, changed `name`/`description`/`public`/`collaborative` |
| `playlist.add` | `playlist.items` | `id`, ordered track `ids` |
| `playlist.remove` | `playlist.items` | `id`, `items`: `{id, uid}` occurrences |
| `playlist.move` | `playlist.items` | `id`, `uids`, `beforeUid`: occurrence or null for end |
| `playlist.follow`, `playlist.unfollow` | `playlist.follow` | `id`, optional `public` |
| `playlist.cover` | `playlist.cover` | `id`, `imageBase64`: JPEG ≤250 KB before encoding |

Creation returns `{"entity":{...}}`; other mutations return `{"ok":true}`. `playlist.collaboration` enables the collaborative control for owned playlists. The host guards duplicate submissions and batches additions into 100 IDs. The plugin rechecks editing rights and avoids replay after ambiguous failures. Large copies may partially complete if a later batch fails; refresh before retrying. Successful mutations invalidate cached pages.

## Temporary playback

`stream.resolve` requires that capability. Arguments contain `item`, the retained track JSON. Return:

```json
{"url":"https://audio.example.com/file?expires=1800000000","headers":{"User-Agent":"Example"},"expiresAt":1800000000000,"format":"FLAC","source":"example","recordingMetadata":{"id":"matched-recording"}}
```

URLs must be HTTPS with a host and no userinfo, within 16,384 characters. Up to 20 headers are allowed, without CR/LF, `Host`, `Content-Length` or `Connection`. Hosts may call `stream.resolve` speculatively; Klang currently resolves on demand and prepares only the next queued song with one worker. Optional `args.playback` is `true` for a user-starting song and `false` for speculative preparation; hosts that omit it are treated as foreground. Optional `args.refresh: true` requests a fresh URL after a previous address was rejected; providers must bypass their temporary URL cache for that request. Optional response `cacheKey` identifies the exact encoded audio bytes, including recording ID, format and encoding version. It must change when the bytes change; omit it when unknown. Klang hashes this value with account, playback and plugin scope to reuse audio safely after URL refresh. Speculation must not fetch a full audio file or perform account/library mutations. Klang can prefetch at most 192 KiB for the next song after current playback is ready, and keeps received audio in a bounded 192 MiB cache separate from explicit offline downloads. Account cookies stay in the plugin. YouTube playback forwards the public User-Agent, Referer, Origin, Accept and Accept-Language headers used for its byte-range check. Stream responses are transient and never persisted by the host. Host memory caching has a bounded size, expires entries before URL expiry and reuses completed prefetch results on a tap. A foreground request can proceed independently of an unfinished prefetch. Returning from account settings invalidates prepared streams. Playback gets priority while buffering. Rejected addresses refresh once at the same byte position; network failures have bounded retries and recovery that preserves user pause intent.

When Developer mode is enabled, Klang can include `args.playbackDiagnostics: true` in a foreground `stream.resolve` request. The provider can send optional progress messages with `what = 11`, the original `token`, and a `diagnostic` Bundle. A step start includes a fixed `stage` code, a per-request integer `stepId`, and `startMs` from Android’s elapsed real-time clock. The completion repeats those fields and adds `durationMs` and a fixed `result` code. Send only timing and defined status codes. URLs, HTTP headers, account data, track metadata, and raw error text stay out of the timeline. Klang can time the overall request with older providers that do not emit steps.

Media3 resolves on its loader thread immediately before opening/seeking. Offline content takes precedence and can play with the plugin disabled or unavailable. Return a complete playable recording or a useful failure; never label previews as full streams.

## Background preparation and cache settings

Optional `stream.prepare` is an additive API 1 capability. Its arguments contain `items`, up to 100 retained track JSON objects. Return `{"ok":true}` after enqueuing durable recording-link work, without downloading audio or performing library/account mutations. This plugin uses SQLite with an account-scoped Spotify track ID. It migrates older metadata-keyed rows and feeds the same queue from liked, search and collection pages. Matching requires a connection and sufficient battery. Full library discovery also waits for charging and device idle. Library scanning and recording matching each use one worker; matching reuses one album search for tracks on that album, fully validates candidates on playback, yields to foreground playback and applies retry backoff. Credentials and signed playback URLs are never stored in this database. YouTube playback first tries a lightweight public player request; the yt-dlp runtime is initialized lazily only when that path or a cached match fails. Stream playback reads the audio progressively through the host and does not download a complete song; full-file transfers use the explicit download operation.

Klang passes `klang.cacheBridge` (a content URI) and `klang.providerId` to source settings. Call that URI with `cache.stats`, provider ID as `arg`, and null extras. The response Bundle includes `audioBytes` (Long) and `audioSongs` (Int). `cache.clear` clears the caller's buffered playback audio and temporary preparation, returning updated stats. The host checks the Binder caller's UID against the installed provider package and exposes no file paths. Older hosts may omit the URI. Downloaded MediaStore songs and catalog pages are separate from this playback cache. This plugin combines host audio stats with its database size and linked, verified, pending and known song counts in settings.

## Downloads and distribution

`offline.download` reuses Music Import's `what = 1` (link preview), `2` (download to a host output descriptor), `3` (cancel), `10` (result), `11` (progress), and `12` (failure). Download input is retained track JSON. Return `extension`, final `song` metadata with the same opaque ID, `audioFormat`, and optional `recording` link. Permitted containers are FLAC, M4A, Opus, Ogg and MP3. Klang owns duplicate checks, scheduling, notifications, cancellation and atomic MediaStore publication; the plugin receives no filesystem paths.

Stable GitHub releases attach `plugin.json`, `plugin.json.sha256`, `sync.apk` and `sync.apk.sha256`. The release tag is `v<manifest-version>` and APK package/version must match. Preserve the signing key and plugin ID across updates. Klang canonicalizes the legacy lynlioss/klang-spotify repository to lynlioss/klang-sync.

## Catalog providers

`SyncProviders` registers catalog identities, logos and optional `SyncCatalog` factories. Only Spotify has a factory; unavailable services cannot be opened through the registry. Catalog adapters implement `call` and `preview`, returning API 1 entities for the shared `RecordingSources` playback/download engine.

A future adapter must define provider-qualified entity IDs, independent vault/account revisions, link routing, codec conversion and background library/matching scopes before enabling its row. The existing Spotify IDs, vault keys and database scopes remain stable. Placeholder providers advertise no capabilities, URLs or accounts and do not route requests to Spotify.
