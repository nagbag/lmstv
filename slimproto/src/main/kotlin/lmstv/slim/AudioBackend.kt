package lmstv.slim

class StreamRequest(
    val host: String,
    val port: Int,
    val path: String,
    /** Exact HTTP request LMS wants sent to the stream server. */
    val rawRequest: String,
    val format: Char,
    /** Linear gain from LMS ReplayGain, 1.0 = unity. */
    val replayGain: Float,
) {
    val url: String get() = "http://$host:$port$path"
}

/**
 * Whatever actually fetches + decodes + outputs audio.
 * Methods are called from the SlimProto reader thread; implementations must hop threads themselves.
 * Report progress through [listener]; SlimClient turns each event into a STAT frame.
 * [snapshot] must be safe to call from any thread.
 */
interface AudioBackend {
    var listener: ((StatEvent) -> Unit)?
    fun start(req: StreamRequest, autostart: Boolean)
    fun pause()
    fun resume()
    fun stop()
    fun setGain(left: Float, right: Float)
    fun setEnabled(enabled: Boolean)
    fun snapshot(): PlaybackSnapshot

    // ---- sync (LMS sends these to keep a sync group in step) ----

    /** Resume [delayMs] from now (LMS "start at" for synced starts). */
    fun resumeAfter(delayMs: Long) = resume()
    /** Pause for [ms], then carry on by itself. */
    fun pauseFor(ms: Long) = pause()
    /** Get [ms] further ahead in the track. */
    fun skipAhead(ms: Long) {}
}
