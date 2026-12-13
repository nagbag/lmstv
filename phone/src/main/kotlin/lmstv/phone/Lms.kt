package lmstv.phone

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class OtherPlayer(val id: String, val name: String, val connected: Boolean)

data class PlayerStatus(
    val mode: String,                 // play / pause / stop
    val title: String?,
    val artist: String?,
    val syncedWith: List<String>,     // names of the other players in our sync group
)

/** The few LMS JSON-RPC calls the phone player needs, for player [playerId]. */
class Lms(host: String, port: Int, private val playerId: String) {
    private val base = "http://$host:$port"

    suspend fun rpc(player: String, vararg cmd: Any): JSONObject = withContext(Dispatchers.IO) {
        val params = JSONArray().put(player).put(JSONArray(cmd.toList()))
        val body = JSONObject().put("id", 1).put("method", "slim.request").put("params", params)
        val conn = URL("$base/jsonrpc.js").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 4_000
            conn.readTimeout = 8_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            JSONObject(text).optJSONObject("result") ?: JSONObject()
        } finally {
            conn.disconnect()
        }
    }

    suspend fun setName(name: String) { rpc(playerId, "name", name) }

    suspend fun playDelay(): Int = rpc(playerId, "playerpref", "playDelay", "?").optString("_p2").toDoubleOrNull()?.toInt() ?: 0
    /** LMS only takes a whole number of 0 or more; a negative delay is done by the engine (PcmEngine.holdMs). */
    suspend fun setPlayDelay(ms: Int) { rpc(playerId, "playerpref", "playDelay", maxOf(0, ms).toString()) }
    suspend fun setSyncTolerance(ms: Int) { rpc(playerId, "playerpref", "minSyncAdjust", ms.toString()) }

    suspend fun players(): List<OtherPlayer> {
        val loop = rpc("", "players", 0, 100).optJSONArray("players_loop") ?: return emptyList()
        return (0 until loop.length()).map { loop.getJSONObject(it) }
            .filter { it.optInt("isplayer", 1) == 1 }
            .map { OtherPlayer(it.optString("playerid"), it.optString("name"), it.optInt("connected", 0) == 1) }
    }

    suspend fun play() { rpc(playerId, "play") }

    suspend fun syncTo(other: String) { rpc(other, "sync", playerId) }
    suspend fun unsync() { rpc(playerId, "sync", "-") }

    suspend fun status(): PlayerStatus {
        val s = rpc(playerId, "status", "-", 1, "tags:a")
        val cur = s.optJSONArray("playlist_loop")?.optJSONObject(0)
        // Names of the others in our sync group.
        val groups = runCatching { rpc("", "syncgroups", "?").optJSONArray("syncgroups_loop") }.getOrNull()
        var others = emptyList<String>()
        if (groups != null) for (i in 0 until groups.length()) {
            val g = groups.getJSONObject(i)
            val ids = g.optString("sync_members").split(',').map { it.trim() }
            val names = g.optString("sync_member_names").split(',').map { it.trim() }
            val me = ids.indexOf(playerId)
            if (me >= 0) others = names.filterIndexed { k, _ -> k != me }
        }
        return PlayerStatus(
            mode = s.optString("mode", "stop"),
            title = cur?.optString("title")?.takeIf { it.isNotBlank() },
            artist = cur?.optString("artist")?.takeIf { it.isNotBlank() },
            syncedWith = others,
        )
    }

    /** Play [url] on the whole sync group, saving the queue so [endPreview] brings it back. */
    suspend fun preview(url: String, title: String) { rpc(playerId, "playlist", "preview", "url:$url", "title:$title") }
    suspend fun endPreview() { rpc(playerId, "playlist", "preview", "cmd:stop") }
}
