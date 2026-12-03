package io.github.lynlioss.klang.spotify

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteDatabase
import app.lynli.klang.importing.ImportSong
import app.lynli.klang.importing.recordingScore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Only catalog identities/credits live on disk. Expiring audio URLs stay in memory. */
internal fun recordingMatchKey(song: ImportSong, account: String) = "$account:${song.sourceId}"

private fun legacyMatchKey(song: ImportSong, account: String): String = MessageDigest.getInstance("SHA-256")
    .digest(JSONArray(listOf(account, song.sourceId, song.title, song.artist, song.album, song.durationMs, song.explicit))
        .toString().toByteArray()).joinToString("") { "%02x".format(it) }

internal fun recordingCredits(info: JSONObject): JSONObject = JSONObject().apply {
    listOf("id", "title", "track", "artist", "artists", "album", "duration", "channel", "uploader", "explicit", "catalog")
        .forEach { name -> if (info.has(name)) put(name, info.get(name)) }
    require(getString("id").matches(Regex("[A-Za-z0-9_-]{11}")))
}

internal data class MatchTask(val key: String, val account: String, val item: JSONObject, val attempts: Int)
internal data class MatchStats(val songs: Int, val matched: Int, val verified: Int, val pending: Int, val bytes: Long)
internal data class MatchStatus(val state: String, val verified: Boolean, val retryAt: Long, val candidates: List<JSONObject>)
internal data class LibraryTask(val key: String, val account: String, val kind: String, val id: String, val offset: Int, val attempts: Int, val leaseUntil: Long = 0)
internal data class PodcastMatch(val episodeId: String, val videoId: String, val thumbnail: String?, val hasVideo: Boolean, val updatedAt: Long)

/** Durable queue and per-song updates avoid rewriting a whole library for each recording match. */
internal class RecordingDatabase(private val context: Context) : SQLiteOpenHelper(context, NAME, null, 4) {
    private val legacy = File(context.filesDir, "playback/recording-matches.json")
    private val cacheState = context.getSharedPreferences("recording_cache_state", Context.MODE_PRIVATE)
    @Volatile var generation = cacheState.getLong("generation", 0)
        private set

    private var hasLegacyKeys: Boolean? = null

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(SCHEMA)
        db.execSQL("CREATE INDEX matching_work ON songs(account, priority DESC, retryAt, touched)")
        db.execSQL("CREATE TABLE migrations (name TEXT PRIMARY KEY)")
        createLibrary(db)
        createPodcastMatches(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE songs ADD COLUMN leaseUntil INTEGER NOT NULL DEFAULT 0")
            createLibrary(db)
        }
        if (oldVersion < 3) {
            // The same Spotify ID can have different album, duration and credit fields on different pages.
            // Collapse duplicates in one upgrade transaction, keeping the best saved match for each ID.
            db.execSQL("CREATE TEMP TABLE old_matches AS SELECT * FROM songs")
            db.execSQL("DELETE FROM songs")
            db.execSQL("""INSERT OR REPLACE INTO songs(key,account,item,candidates,verified,matchedAt,touched,priority,attempts,retryAt,leaseUntil)
                SELECT COALESCE(account || ':' || json_extract(item,'$.id'),key), account,item,candidates,verified,matchedAt,touched,priority,attempts,retryAt,0
                FROM old_matches ORDER BY (candidates!='[]'),verified,matchedAt,touched""")
            db.execSQL("DROP TABLE old_matches")
        }
        if (oldVersion < 4) {
            createPodcastMatches(db)
        }
    }
    private fun createPodcastMatches(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS podcast_matches (episodeId TEXT PRIMARY KEY, videoId TEXT NOT NULL, thumbnail TEXT NOT NULL DEFAULT '', hasVideo INTEGER NOT NULL DEFAULT 0, updatedAt INTEGER NOT NULL DEFAULT 0)")
    }
    private fun createLibrary(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE library_pages (key TEXT PRIMARY KEY, account TEXT NOT NULL, kind TEXT NOT NULL, id TEXT NOT NULL, offset INTEGER NOT NULL DEFAULT 0, scannedAt INTEGER NOT NULL DEFAULT 0, retryAt INTEGER NOT NULL DEFAULT 0, attempts INTEGER NOT NULL DEFAULT 0, leaseUntil INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX library_work ON library_pages(account, scannedAt, retryAt, leaseUntil)")
    }

    @Synchronized private fun migrate(account: String) {
        val db = writableDatabase
        db.rawQuery("SELECT name FROM migrations WHERE name='json'", null).use { if (it.moveToFirst()) return }
        db.beginTransaction()
        try {
            if (legacy.isFile && legacy.length() <= 4 * 1024 * 1024) runCatching {
                val entries = JSONObject(legacy.readText()).getJSONArray("entries")
                for (index in 0 until entries.length()) {
                    val entry = entries.getJSONObject(index)
                    val credits = recordingCredits(entry.getJSONObject("recording")).put("catalog", true)
                    val values = ContentValues().apply {
                        put("key", entry.getString("key")); put("account", account); put("item", "{}")
                        put("candidates", JSONArray().put(credits).toString()); put("verified", 1)
                        put("matchedAt", entry.optLong("savedAt")); put("touched", entry.optLong("savedAt"))
                    }
                    db.insertWithOnConflict("songs", null, values, SQLiteDatabase.CONFLICT_IGNORE)
                }
            }
            db.execSQL("INSERT OR IGNORE INTO migrations(name) VALUES('json')")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        legacy.delete(); File(legacy.parentFile, "${legacy.name}.tmp").delete()
    }

    // JSON-cache imports have only the former hash. Adopt them on the first visit with matching metadata.
    private fun songKey(song: ImportSong, account: String): String {
        val key = recordingMatchKey(song, account)
        val db = writableDatabase
        if (hasLegacyKeys == null) hasLegacyKeys = db.rawQuery("SELECT 1 FROM songs WHERE item='{}' LIMIT 1", null).use { it.moveToFirst() }
        if (hasLegacyKeys == true) {
            val oldKey = legacyMatchKey(song, account)
            db.execSQL("UPDATE OR IGNORE songs SET key=? WHERE key=? AND account=? AND item='{}'", arrayOf(key, oldKey, account))
        }
        return key
    }

    @Synchronized fun enqueue(items: List<JSONObject>, account: String, priority: Int = 0, expectedGeneration: Long = generation): Boolean {
        if (expectedGeneration != generation) return false
        migrate(account)
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            items.filter { it.optString("kind") == "track" && it.optBoolean("available", true) && !it.optBoolean("local") }
                .forEach { item ->
                    val song = runCatching { CatalogCodec.importSong(item) }.getOrNull() ?: return@forEach
                    val key = songKey(song, account)
                    val clean = JSONObject().apply {
                        listOf("id", "kind", "url", "title", "artist", "album", "durationMs", "explicit", "available", "local")
                            .forEach { name -> if (item.has(name)) put(name, item.get(name)) }
                    }
                    val values = ContentValues().apply {
                        put("key", key); put("account", account); put("item", clean.toString())
                        put("priority", priority.coerceIn(0, 2)); put("touched", now)
                    }
                    db.insertWithOnConflict("songs", null, values, SQLiteDatabase.CONFLICT_IGNORE)
                    db.execSQL("UPDATE songs SET item=?, priority=MAX(priority,?), touched=? WHERE key=?",
                        arrayOf<Any>(clean.toString(), priority.coerceIn(0, 2), now, key))
                }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return true
    }

    @Synchronized fun candidates(song: ImportSong, account: String): List<JSONObject> {
        return status(song, account).candidates
    }
    @Synchronized fun save(task: MatchTask, candidates: List<JSONObject>, verified: Boolean, expectedGeneration: Long = generation) {
        if (expectedGeneration != generation) return
        val values = ContentValues().apply {
            put("candidates", JSONArray(candidates.take(4).map(::recordingCredits)).toString())
            put("verified", if (verified) 1 else 0); put("matchedAt", System.currentTimeMillis())
            put("retryAt", 0); put("attempts", 0); put("leaseUntil", 0)
        }
        val clause = if (verified) "key=? AND account=?" else "key=? AND account=? AND verified=0"
        writableDatabase.update("songs", values, clause, arrayOf(task.key, task.account))
    }
    @Synchronized fun saveCandidates(item: JSONObject, account: String, candidates: List<JSONObject>, expectedGeneration: Long) {
        if (candidates.isEmpty() || !enqueue(listOf(item), account, 2, expectedGeneration)) return
        save(MatchTask(recordingMatchKey(CatalogCodec.importSong(item), account), account, item, 0), candidates, false, expectedGeneration)
    }
    @Synchronized fun saveVerified(item: JSONObject, account: String, recording: JSONObject, expectedGeneration: Long) {
        if (expectedGeneration != generation) return
        enqueue(listOf(JSONObject(item.toString()).put("kind", "track")), account, 2)
        val song = CatalogCodec.importSong(item)
        save(MatchTask(recordingMatchKey(song, account), account, item, 0), listOf(recordingCredits(recording).put("catalog", true)), true, expectedGeneration)
    }
    @Synchronized fun next(account: String): MatchTask? {
        migrate(account)
        val now = System.currentTimeMillis()
        return readableDatabase.rawQuery(NEXT_TASK, arrayOf(account, now.toString(), now.toString())).use { cursor ->
            if (!cursor.moveToFirst()) null else MatchTask(cursor.getString(0), account, JSONObject(cursor.getString(1)), cursor.getInt(2))
        }
    }
    /** Claim distinct songs atomically. Expired leases recover work after a process restart. */
    @Synchronized fun claimMatches(account: String, limit: Int, expectedGeneration: Long): List<MatchTask> {
        if (expectedGeneration != generation) return emptyList()
        migrate(account)
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val tasks = db.rawQuery(NEXT_TASK.substringBefore(" LIMIT") + " LIMIT ?",
                arrayOf(account, now.toString(), now.toString(), limit.coerceIn(1, 8).toString())).use { cursor ->
                buildList { while (cursor.moveToNext()) add(MatchTask(cursor.getString(0), account, JSONObject(cursor.getString(1)), cursor.getInt(2))) }
            }
            tasks.forEach { db.execSQL("UPDATE songs SET leaseUntil=? WHERE key=? AND account=?", arrayOf<Any>(now + LEASE_TIME, it.key, account)) }
            db.setTransactionSuccessful()
            return tasks
        } finally { db.endTransaction() }
    }
    @Synchronized fun release(task: MatchTask, expectedGeneration: Long) {
        if (expectedGeneration == generation) writableDatabase.execSQL("UPDATE songs SET leaseUntil=0 WHERE key=? AND account=?", arrayOf(task.key, task.account))
    }
    @Synchronized fun failed(task: MatchTask, expectedGeneration: Long) {
        if (expectedGeneration != generation) return
        val backoff = if (task.attempts == 0) 60_000L else if (task.attempts == 1) 15 * 60_000L else 24 * 60 * 60_000L
        writableDatabase.execSQL("UPDATE songs SET attempts=attempts+1, retryAt=?, leaseUntil=0 WHERE key=? AND account=? AND candidates='[]'",
            arrayOf<Any>(System.currentTimeMillis() + backoff, task.key, task.account))
    }

    @Synchronized fun seedLibrary(account: String, expectedGeneration: Long, force: Boolean = false) {
        if (expectedGeneration != generation) return
        if (force) writableDatabase.execSQL("UPDATE library_pages SET offset=0, scannedAt=0, retryAt=0, attempts=0, leaseUntil=0 WHERE account=? AND scannedAt>0", arrayOf(account))
        listOf("liked", "playlists", "albums").forEach { enqueueLibrary(account, it, "") }
    }
    private fun enqueueLibrary(account: String, kind: String, id: String) {
        val key = JSONArray(listOf(account, kind, id)).toString()
        writableDatabase.execSQL("INSERT OR IGNORE INTO library_pages(key,account,kind,id) VALUES(?,?,?,?)", arrayOf(key, account, kind, id))
        writableDatabase.execSQL("UPDATE library_pages SET offset=0, scannedAt=0, retryAt=0, attempts=0, leaseUntil=0 WHERE key=? AND scannedAt>0 AND scannedAt<?",
            arrayOf<Any>(key, System.currentTimeMillis() - LIBRARY_AGE))
    }
    @Synchronized fun claimLibrary(account: String, limit: Int, expectedGeneration: Long): List<LibraryTask> {
        if (expectedGeneration != generation) return emptyList()
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val tasks = db.rawQuery("SELECT key,kind,id,offset,attempts FROM library_pages WHERE account=? AND scannedAt=0 AND retryAt<=? AND leaseUntil<=? ORDER BY CASE kind WHEN 'liked' THEN 0 WHEN 'playlists' THEN 1 WHEN 'albums' THEN 2 ELSE 3 END, rowid LIMIT ?",
                arrayOf(account, now.toString(), now.toString(), limit.coerceIn(1, 3).toString())).use { cursor ->
                buildList { while (cursor.moveToNext()) add(LibraryTask(cursor.getString(0), account, cursor.getString(1), cursor.getString(2), cursor.getInt(3), cursor.getInt(4), now + LEASE_TIME)) }
            }
            tasks.forEach { db.execSQL("UPDATE library_pages SET leaseUntil=? WHERE key=? AND account=?", arrayOf<Any>(now + LEASE_TIME, it.key, account)) }
            db.setTransactionSuccessful()
            return tasks
        } finally { db.endTransaction() }
    }
    /** Persist songs, discovered collections and the next cursor together, before requesting another page. */
    @Synchronized fun saveLibraryPage(task: LibraryTask, items: List<JSONObject>, nextOffset: Int?, expectedGeneration: Long) {
        if (expectedGeneration != generation) return
        require(nextOffset == null || nextOffset > task.offset) { "Spotify returned a repeated library page." }
        val db = writableDatabase
        db.beginTransaction()
        try {
            enqueue(items, task.account, if (task.kind == "liked") 1 else 0, expectedGeneration)
            items.forEach { item ->
                val kind = item.optString("kind")
                if (kind in setOf("playlist", "album")) enqueueLibrary(task.account, kind, item.getString("id"))
            }
            val values = ContentValues().apply {
                put("offset", nextOffset ?: task.offset); put("scannedAt", if (nextOffset == null) System.currentTimeMillis() else 0L)
                put("retryAt", 0); put("attempts", 0); put("leaseUntil", 0)
            }
            db.update("library_pages", values, "key=? AND account=?", arrayOf(task.key, task.account))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    @Synchronized fun release(task: LibraryTask, expectedGeneration: Long) {
        if (expectedGeneration == generation) writableDatabase.execSQL("UPDATE library_pages SET leaseUntil=0 WHERE key=? AND account=? AND offset=? AND leaseUntil=?",
            arrayOf<Any>(task.key, task.account, task.offset, task.leaseUntil))
    }
    @Synchronized fun failed(task: LibraryTask, expectedGeneration: Long, retryAfterMs: Long = 60_000) {
        if (expectedGeneration != generation) return
        writableDatabase.execSQL("UPDATE library_pages SET attempts=attempts+1, retryAt=?, leaseUntil=0 WHERE key=? AND account=?",
            arrayOf<Any>(System.currentTimeMillis() + retryAfterMs.coerceIn(30_000, LIBRARY_AGE), task.key, task.account))
    }
    @Synchronized fun libraryPending(account: String): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM library_pages WHERE account=? AND scannedAt=0 LIMIT 1", arrayOf(account)).use { it.moveToFirst() }
    /** Per-song link state for song properties; never touches the network or playback URLs. */
    @Synchronized fun status(song: ImportSong, account: String): MatchStatus {
        migrate(account)
        val now = System.currentTimeMillis()
        return readableDatabase.rawQuery(
            "SELECT candidates, verified, matchedAt, retryAt, leaseUntil FROM songs WHERE key=? AND account=?",
            arrayOf(songKey(song, account), account)).use { cursor ->
            if (!cursor.moveToFirst()) return MatchStatus("none", false, 0, emptyList())
            val list = runCatching { JSONArray(cursor.getString(0)) }.getOrDefault(JSONArray())
            val candidates = (0 until list.length()).mapNotNull(list::optJSONObject).filter { recordingScore(song, it) >= .8 }
            val verified = cursor.getInt(1) == 1 && candidates.isNotEmpty()
            val state = when {
                candidates.isNotEmpty() -> "linked"
                cursor.getLong(4) > now -> "matching"
                cursor.getLong(3) > now -> "waiting"
                else -> "queued"
            }
            MatchStatus(state, verified, cursor.getLong(3), candidates)
        }
    }
    @Synchronized fun stats(account: String): MatchStats {
        migrate(account)
        return readableDatabase.rawQuery("SELECT COUNT(*), SUM(candidates!='[]'), SUM(verified=1), SUM(candidates='[]') FROM songs WHERE account=?",
            arrayOf(account)).use { cursor ->
            cursor.moveToFirst()
            MatchStats(cursor.getInt(0), cursor.getInt(1), cursor.getInt(2), cursor.getInt(3),
                listOf("", "-wal", "-shm", "-journal").sumOf { File(context.getDatabasePath(NAME).path + it).length() })
        }
    }
    @Synchronized fun podcastMatch(episodeId: String): PodcastMatch? {
        if (episodeId.isBlank()) return null
        return readableDatabase.rawQuery(
            "SELECT videoId, thumbnail, hasVideo, updatedAt FROM podcast_matches WHERE episodeId=?",
            arrayOf(episodeId),
        ).use { cursor ->
            if (!cursor.moveToFirst()) null
            else PodcastMatch(
                episodeId = episodeId,
                videoId = cursor.getString(0),
                thumbnail = cursor.getString(1).takeIf { it.startsWith("https://") },
                hasVideo = cursor.getInt(2) != 0,
                updatedAt = cursor.getLong(3),
            )
        }
    }
    @Synchronized fun podcastMatches(episodeIds: List<String>): Map<String, PodcastMatch> {
        val clean = episodeIds.filter { it.isNotBlank() }.distinct()
        if (clean.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, PodcastMatch>()
        clean.chunked(100).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            readableDatabase.rawQuery(
                "SELECT episodeId, videoId, thumbnail, hasVideo, updatedAt FROM podcast_matches WHERE episodeId IN ($placeholders)",
                chunk.toTypedArray(),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    result[id] = PodcastMatch(
                        episodeId = id,
                        videoId = cursor.getString(1),
                        thumbnail = cursor.getString(2).takeIf { it.startsWith("https://") },
                        hasVideo = cursor.getInt(3) != 0,
                        updatedAt = cursor.getLong(4),
                    )
                }
            }
        }
        return result
    }
    @Synchronized fun savePodcastMatch(episodeId: String, videoId: String, thumbnail: String?, hasVideo: Boolean) {
        if (episodeId.isBlank() || !videoId.matches(Regex("[A-Za-z0-9_-]{11}"))) return
        val values = ContentValues().apply {
            put("episodeId", episodeId)
            put("videoId", videoId)
            put("thumbnail", thumbnail?.takeIf { it.startsWith("https://") }.orEmpty())
            put("hasVideo", if (hasVideo) 1 else 0)
            put("updatedAt", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("podcast_matches", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }
    @Synchronized fun clear() {
        generation++
        check(cacheState.edit().putLong("generation", generation).commit()) { "Couldn't reset the playback cache." }
        writableDatabase.delete("songs", null, null)
        writableDatabase.delete("library_pages", null, null)
        writableDatabase.delete("podcast_matches", null, null)
        writableDatabase.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { it.moveToFirst() }
        writableDatabase.execSQL("VACUUM")
        legacy.delete(); File(legacy.parentFile, "${legacy.name}.tmp").delete()
    }
    companion object {
        const val SCHEMA = "CREATE TABLE songs (key TEXT PRIMARY KEY, account TEXT NOT NULL, item TEXT NOT NULL, candidates TEXT NOT NULL DEFAULT '[]', verified INTEGER NOT NULL DEFAULT 0, matchedAt INTEGER NOT NULL DEFAULT 0, touched INTEGER NOT NULL DEFAULT 0, priority INTEGER NOT NULL DEFAULT 0, attempts INTEGER NOT NULL DEFAULT 0, retryAt INTEGER NOT NULL DEFAULT 0, leaseUntil INTEGER NOT NULL DEFAULT 0)"
        const val NEXT_TASK = "SELECT key,item,attempts FROM songs WHERE account=? AND retryAt<=? AND candidates='[]' AND leaseUntil<=? AND item!='{}' ORDER BY priority DESC, touched DESC LIMIT 1"
        private const val NAME = "recording-links.db"
        private const val LIBRARY_AGE = 24L * 60 * 60 * 1000
        private const val LEASE_TIME = 2L * 60 * 1000
        private var instance: RecordingDatabase? = null
        @Synchronized fun get(context: Context) = instance ?: RecordingDatabase(context.applicationContext).also { instance = it }
    }
}
