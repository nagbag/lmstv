package lmstv.app

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer

/** key = "1" (numbers/symbols) or "A".."Z", used by the alphabet index. */
data class LmsPlayer(val id: String, val name: String, val connected: Boolean)
data class Artist(val id: Int, val name: String, val key: String)
data class Album(val id: Int, val title: String, val artist: String, val year: Int, val coverId: String?)
data class Track(val id: Int, val title: String, val number: Int, val durationSec: Double)
data class Song(
    val id: Int,
    val title: String,
    val artist: String,
    val album: String,
    val coverId: String?,
    val durationSec: Double,
)
data class SearchResults(
    val songs: List<Song>,
    val albumArtists: List<Artist>,
    val artists: List<Artist>,
    val albums: List<Album>,
)
data class QueueItem(
    val index: Int,
    val id: Int,
    val title: String,
    val artist: String,
    val album: String,
    val durationSec: Double,
    val coverId: String?,
)

data class NowPlaying(
    val mode: String = "stop",
    val elapsedSec: Double = 0.0,
    val durationSec: Double = 0.0,
    val currentIndex: Int = -1,
    val queue: List<QueueItem> = emptyList(),
    val receivedAtMs: Long = System.currentTimeMillis(),
) {
    val current: QueueItem? get() = queue.firstOrNull { it.index == currentIndex }
    val isPlaying: Boolean get() = mode == "play"
}

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else List(length()) { getJSONObject(it) }

/** "A;B ; C" -> "A, B, C" */
fun cleanArtist(s: String): String =
    s.split(';').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")

private fun letterKey(name: String, articles: List<String>): String {
    var n = name.trim()
    for (a in articles) {
        if (n.startsWith("$a ", ignoreCase = true)) {
            n = n.substring(a.length + 1).trim()
            break
        }
    }
    val c = Normalizer.normalize(n.take(1), Normalizer.Form.NFD).firstOrNull()?.uppercaseChar() ?: return "1"
    return if (c in 'A'..'Z') c.toString() else "1"
}

private class Cand(val rank: Int, val load: suspend () -> Lyrics?)

/** Thin client for LMS's JSON-RPC interface (http://host:port/jsonrpc.js). */
class LmsApi(host: String, port: Int, val playerId: String, private val lyricsBase: String? = null) {
    private val base = "http://$host:$port"

    fun coverUrl(coverId: String?, size: Int): String? =
        if (coverId.isNullOrEmpty()) null else "$base/music/$coverId/cover_${size}x$size.jpg"

    private suspend fun rpc(player: String, vararg cmd: Any): JSONObject = withContext(Dispatchers.IO) {
        val params = JSONArray().put(player).put(JSONArray(cmd.toList()))
        val body = JSONObject().put("id", 1).put("method", "slim.request").put("params", params)
        val conn = URL("$base/jsonrpc.js").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 5_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            JSONObject(text).optJSONObject("result") ?: JSONObject()
        } finally {
            conn.disconnect()
        }
    }

    // ---- browse ------------------------------------------------------------

    suspend fun artists(): List<Artist> {
        val articles = runCatching { rpc("-", "pref", "ignoredarticles", "?").optString("_p2") }
            .getOrDefault("")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .ifEmpty { listOf("The") }

        // role_id:5 = ALBUMARTIST; tags:s asks LMS for each artist's alphabet key (textkey) if it supports it
        val r = rpc("-", "artists", 0, 100000, "role_id:5", "tags:s")
        return r.optJSONArray("artists_loop").objects().map {
            val name = it.optString("artist")
            val tk = it.optString("textkey").trim().uppercase()
            val key = when {
                tk.length == 1 && tk[0] in 'A'..'Z' -> tk
                tk.isNotEmpty() -> "1"
                else -> letterKey(name, articles)
            }
            Artist(it.optInt("id"), name, key)
        }
    }

    suspend fun artistCoverId(artistId: Int): String? {
        val r = rpc("-", "albums", 0, 1, "artist_id:$artistId", "role_id:5", "tags:j")
        return r.optJSONArray("albums_loop").objects().firstOrNull()
            ?.optString("artwork_track_id")?.ifEmpty { null }
    }

    /** Newest first; albums with no year last. */
    suspend fun albumsByArtist(artist: Artist): List<Album> {
        val r = rpc("-", "albums", 0, 2000, "artist_id:${artist.id}", "role_id:5", "tags:lyj")
        return r.optJSONArray("albums_loop").objects().map {
            Album(
                id = it.optInt("id"),
                title = it.optString("album"),
                artist = artist.name,
                year = it.optInt("year"),
                coverId = it.optString("artwork_track_id").ifEmpty { null },
            )
        }.sortedWith(compareByDescending<Album> { it.year }.thenBy { it.title.lowercase() })
    }

    suspend fun tracks(albumId: Int): List<Track> {
        val r = rpc("-", "titles", 0, 500, "album_id:$albumId", "sort:tracknum", "tags:dt")
        return r.optJSONArray("titles_loop").objects().map {
            Track(it.optInt("id"), it.optString("title"), it.optInt("tracknum"), it.optDouble("duration", 0.0))
        }
    }

    // ---- home rows ---------------------------------------------------------

    private fun coverOf(o: JSONObject): String? =
        o.optString("artwork_track_id").ifEmpty { o.optString("coverid") }.ifEmpty { null }

    private fun albumOf(o: JSONObject) = Album(
        id = o.optInt("id"),
        title = o.optString("album"),
        artist = cleanArtist(o.optString("artist")),
        year = o.optInt("year"),
        coverId = coverOf(o),
    )

    private fun songOf(o: JSONObject): Song {
        val artist = o.optString("trackartist").ifEmpty { o.optString("artist") }
        return Song(
            id = o.optInt("id"),
            title = o.optString("title"),
            artist = cleanArtist(artist),
            album = o.optString("album"),
            coverId = coverOf(o),
            durationSec = o.optDouble("duration", 0.0),
        )
    }

    private suspend fun albumsSorted(sort: String, n: Int, start: Int = 0): List<Album> =
        rpc("-", "albums", start, n, "sort:$sort", "tags:lyja").optJSONArray("albums_loop").objects().map { albumOf(it) }

    /** LMS 9.1+ only ("recentlyplayed"); older servers drop the connection on it, so explain that instead. */
    suspend fun recentlyPlayed(n: Int = 20): List<Album> =
        try {
            albumsSorted("recentlyplayed", n)
        } catch (e: java.io.IOException) {
            throw java.io.IOException("LMS didn't answer. Recently played needs LMS 9.1 or newer (Settings > Information shows your version).", e)
        }
    suspend fun recentlyAdded(n: Int = 20) = albumsSorted("new", n)
    suspend fun randomAlbums(n: Int = 20) = albumsSorted("random", n)

    /**
     * Newest release year first. LMS sorts by year in one direction only, so take both ends of the
     * year-sorted list and keep the highest years (albums without a year are dropped).
     */
    suspend fun recentlyReleased(n: Int = 20): List<Album> {
        val count = rpc("-", "albums", 0, 1, "sort:yearalbum").optInt("count")
        val head = albumsSorted("yearalbum", n)
        val tail = if (count > n) albumsSorted("yearalbum", n, count - n) else emptyList()
        return (head + tail).distinctBy { it.id }.filter { it.year > 0 }.sortedByDescending { it.year }.take(n)
    }

    // ---- search ------------------------------------------------------------

    suspend fun search(term: String): SearchResults = coroutineScope {
        val t = "search:$term"
        val songs = async { rpc("-", "titles", 0, 40, t, "tags:acldJ") }
        val albumArtists = async { rpc("-", "artists", 0, 30, t, "role_id:5") }
        val artists = async { rpc("-", "artists", 0, 30, t) }
        val albums = async { rpc("-", "albums", 0, 40, t, "tags:lyja") }

        fun artistsOf(r: JSONObject) = r.optJSONArray("artists_loop").objects()
            .map { Artist(it.optInt("id"), it.optString("artist"), "1") }

        val aa = artistsOf(albumArtists.await())
        val aaIds = aa.map { it.id }.toSet()
        SearchResults(
            songs = songs.await().optJSONArray("titles_loop").objects().map { songOf(it) },
            albumArtists = aa,
            artists = artistsOf(artists.await()).filter { it.id !in aaIds },
            albums = albums.await().optJSONArray("albums_loop").objects().map { albumOf(it) },
        )
    }

    /** One page of every track with its tagged lyrics (blank when none). Returns (total tracks, page). */
    suspend fun lyricsPage(start: Int, n: Int): Pair<Int, List<Pair<Song, String>>> {
        val r = rpc("-", "titles", start, n, "tags:acldJw")
        val page = r.optJSONArray("titles_loop").objects().map { songOf(it) to it.optString("lyrics") }
        return r.optInt("count") to page
    }

    // ---- play / queue ------------------------------------------------------

    suspend fun playSong(id: Int) { rpc(playerId, "playlistcontrol", "cmd:load", "track_id:$id") }
    suspend fun playSongNext(id: Int) { rpc(playerId, "playlistcontrol", "cmd:insert", "track_id:$id") }
    suspend fun queueSong(id: Int) { rpc(playerId, "playlistcontrol", "cmd:add", "track_id:$id") }

    suspend fun playAlbum(id: Int) { rpc(playerId, "playlistcontrol", "cmd:load", "album_id:$id") }
    suspend fun playAlbumNext(id: Int) { rpc(playerId, "playlistcontrol", "cmd:insert", "album_id:$id") }
    suspend fun queueAlbum(id: Int) { rpc(playerId, "playlistcontrol", "cmd:add", "album_id:$id") }

    // ---- transport ---------------------------------------------------------

    suspend fun togglePlay(mode: String) {
        when (mode) {
            "play" -> rpc(playerId, "pause", 1)
            "pause" -> rpc(playerId, "pause", 0)
            else -> rpc(playerId, "play")
        }
    }

    suspend fun next() { rpc(playerId, "button", "jump_fwd") }

    /** Play a URL (on the whole sync group), saving the queue so [endPreview] can bring it back. */
    suspend fun preview(url: String, title: String) { rpc(playerId, "playlist", "preview", "url:$url", "title:$title") }
    suspend fun endPreview() { rpc(playerId, "playlist", "preview", "cmd:stop") }

    // ---- players / sync ----------------------------------------------------

    suspend fun players(): List<LmsPlayer> =
        rpc("-", "players", 0, 100).optJSONArray("players_loop").objects().map {
            LmsPlayer(it.optString("playerid"), it.optString("name"), it.optInt("connected") == 1)
        }

    /** Ids of the players this one is synced with (empty if not synced). */
    suspend fun syncedWith(): Set<String> =
        rpc(playerId, "sync", "?").optString("_sync").split(',').map { it.trim() }
            .filter { it.isNotEmpty() && it != "-" }.toSet()

    /** Join [other]'s sync group, so this player follows what it plays. */
    suspend fun syncTo(other: String) { rpc(other, "sync", playerId) }
    suspend fun unsync() { rpc(playerId, "sync", "-") }

    /** Name LMS shows for this player. */
    suspend fun setName(name: String) { rpc(playerId, "name", name) }

    /** LMS "Player audio delay" (ms) used when this player is synced; positive = this player sounds late. */
    suspend fun playDelay(): Int = rpc(playerId, "playerpref", "playDelay", "?").optString("_p2").toIntOrNull() ?: 0
    // LMS only takes a whole number of 0 or more (anything else is silently ignored). A negative
    // delay is done by the player itself (PcmEngine.holdMs), so LMS gets 0 for it.
    suspend fun setPlayDelay(ms: Int) { rpc(playerId, "playerpref", "playDelay", maxOf(0, ms).toString()) }

    suspend fun setSyncTolerance(ms: Int) { rpc(playerId, "playerpref", "minSyncAdjust", ms.toString()) }

    /** Throws if the server can't be reached; used to test a manually entered address. */
    suspend fun ping() { rpc("-", "version", "?") }
    suspend fun previous() { rpc(playerId, "button", "jump_rew") }
    suspend fun seek(sec: Double) { rpc(playerId, "time", sec.toInt()) }
    suspend fun jumpTo(index: Int) { rpc(playerId, "playlist", "index", index) }

    // ---- status ------------------------------------------------------------

    private var lastStamp = -1.0
    private var cachedQueue: List<QueueItem> = emptyList()

    private fun parseQueue(r: JSONObject): List<QueueItem> =
        r.optJSONArray("playlist_loop").objects().map {
            // trackartist (if tagged) or artist; never the album artist
            val artist = it.optString("trackartist").ifEmpty { it.optString("artist") }
            QueueItem(
                index = it.optInt("playlist index"),
                id = it.optInt("id"),
                title = it.optString("title"),
                artist = cleanArtist(artist),
                album = it.optString("album"),
                durationSec = it.optDouble("duration", 0.0),
                coverId = it.optString("coverid").ifEmpty { it.optString("artwork_track_id") }.ifEmpty { null },
            )
        }

    /** Cheap poll; the full queue is only re-fetched when LMS says the playlist changed. */
    suspend fun status(): NowPlaying {
        val head = rpc(playerId, "status", "-", 1, "tags:alcdJ")
        val stamp = head.optDouble("playlist_timestamp", 0.0)
        if (stamp != lastStamp) {
            cachedQueue = parseQueue(rpc(playerId, "status", 0, 500, "tags:aAlcdJ"))
            lastStamp = stamp
        }
        return NowPlaying(
            mode = head.optString("mode", "stop"),
            elapsedSec = head.optDouble("time", 0.0),
            durationSec = head.optDouble("duration", 0.0),
            currentIndex = head.optInt("playlist_cur_index", -1),
            queue = cachedQueue,
            receivedAtMs = System.currentTimeMillis(),
        )
    }

    // ---- lyrics ------------------------------------------------------------

    private var musicRoots: List<String>? = null

    private suspend fun roots(): List<String> {
        musicRoots?.let { return it }
        val out = mutableListOf<String>()
        runCatching { rpc("-", "pref", "audiodir", "?").optString("_p2") }
            .getOrNull()?.takeIf { it.isNotBlank() }?.let { out += it }
        runCatching {
            val arr = rpc("-", "pref", "mediadirs", "?").optJSONArray("_p2")
            if (arr != null) for (i in 0 until arr.length()) out += arr.optString(i)
        }
        musicRoots = out
        return out
    }

    /** "file:///music/A/B/01 x.flac" -> "A/B/01 x" (relative to the LMS music folder, no extension). */
    private suspend fun fileBase(url: String?): String? {
        if (url == null || !url.startsWith("file:")) return null
        val path = Uri.decode(url.removePrefix("file://"))
        val root = roots().map { it.trimEnd('/') }
            .filter { it.isNotEmpty() && path.startsWith("$it/") }
            .maxByOrNull { it.length }
        val rel = (if (root != null) path.removePrefix(root) else path).trimStart('/')
        val dot = rel.lastIndexOf('.')
        return if (dot > rel.lastIndexOf('/')) rel.substring(0, dot) else rel
    }

    private suspend fun httpGetText(url: String): String? = withContext(Dispatchers.IO) {
        try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 3_000
            c.readTimeout = 5_000
            try {
                if (c.responseCode == 200) c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() } else null
            } finally {
                c.disconnect()
            }
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun sidecar(base: String, ext: String): Lyrics? {
        val root = lyricsBase ?: return null
        val path = base.split('/').joinToString("/") { Uri.encode(it) }
        return httpGetText("${root.trimEnd('/')}/$path.$ext")?.let { parseLyrics(it, fromTag = false) }
    }

    /**
     * Best lyrics for a track. Rank: enhanced LRC > LRC > plain; on equal type, tagged beats file.
     *   tagged enhanced 5 > .elrc 4 > tagged LRC 3 > .lrc 2 > tagged plain 1 > .txt 0
     */
    suspend fun lyrics(trackId: Int, readFileTags: Boolean = false): Lyrics? {
        if (trackId <= 0) return null
        val r = rpc("-", "songinfo", 0, 100, "track_id:$trackId", "tags:wu")
        val info = HashMap<String, String>()
        for (o in r.optJSONArray("songinfo_loop").objects()) {
            for (k in o.keys()) info[k] = o.optString(k)
        }

        val cands = mutableListOf<Cand>()
        val tagged = info["lyrics"]?.let { parseLyrics(it, fromTag = true) }
        if (tagged != null) cands += Cand(tagged.tagRank) { tagged }

        // Experimental: LMS returned nothing from the tag, so read the file's tags ourselves.
        if (tagged == null && readFileTags) {
            val own = TagLyrics.read(base, trackId)?.let { parseLyrics(it, fromTag = true) }
            if (own != null) cands += Cand(own.tagRank) { own }
        }

        val rel = if (lyricsBase != null) fileBase(info["url"]) else null
        if (rel != null) {
            cands += Cand(4) { sidecar(rel, "elrc") }
            cands += Cand(2) { sidecar(rel, "lrc") }
            cands += Cand(0) { sidecar(rel, "txt") }
        }

        for (c in cands.sortedByDescending { it.rank }) {
            c.load()?.let { return it }
        }
        return null
    }
}
