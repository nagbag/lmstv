package lmstv.app

enum class LyricsKind(val label: String) {
    Enhanced("Enhanced LRC"),
    Synced("LRC"),
    Plain("Plain"),
}

class LyricWord(val ms: Long, val text: String)

class LyricLine(val ms: Long, val text: String, val words: List<LyricWord>? = null)

class Lyrics(
    val kind: LyricsKind,
    val fromTag: Boolean,
    val lines: List<LyricLine>,
    val plain: String,
) {
    val synced: Boolean get() = kind != LyricsKind.Plain

    /** Higher wins. Tagged beats file only when the kind is equal (see LmsApi.lyrics). */
    val tagRank: Int get() = when (kind) {
        LyricsKind.Enhanced -> 5
        LyricsKind.Synced -> 3
        LyricsKind.Plain -> 1
    }
}

private val stampRe = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
private val wordRe = Regex("""<(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?>""")
private val offsetRe = Regex("""^\[offset:\s*([+-]?\d+)]""", RegexOption.IGNORE_CASE)

private fun toMs(min: String, sec: String, frac: String?): Long {
    val f = if (frac.isNullOrEmpty()) 0L else ("0.$frac".toDouble() * 1000).toLong()
    return min.toLong() * 60_000 + sec.toLong() * 1000 + f
}

/** Parses plain text, LRC ([mm:ss.xx]line) or enhanced LRC (adds <mm:ss.xx>word markers). */
fun parseLyrics(raw: String, fromTag: Boolean): Lyrics? {
    val text = raw.replace("\r\n", "\n").replace('\r', '\n').trim('\uFEFF', '\n', ' ')
    if (text.isBlank()) return null

    var offset = 0L
    var sawWords = false
    val lines = mutableListOf<LyricLine>()

    for (rawLine in text.split('\n')) {
        val line = rawLine.trim()
        val off = offsetRe.find(line)
        if (off != null) {
            offset = off.groupValues[1].toLong()
            continue
        }

        // leading [mm:ss.xx] stamps (a line can carry several)
        val stamps = mutableListOf<Long>()
        var rest = line
        while (true) {
            val m = stampRe.find(rest)
            if (m == null || m.range.first != 0) break
            stamps += toMs(m.groupValues[1], m.groupValues[2], m.groupValues[3].ifEmpty { null })
            rest = rest.substring(m.range.last + 1)
        }
        if (stamps.isEmpty()) continue

        val marks = wordRe.findAll(rest).toList()
        var words: List<LyricWord>? = null
        val display: String
        if (marks.isNotEmpty()) {
            val list = mutableListOf<LyricWord>()
            val lead = rest.substring(0, marks[0].range.first)
            if (lead.isNotBlank()) list += LyricWord(stamps[0], lead)
            for ((i, m) in marks.withIndex()) {
                val start = m.range.last + 1
                val end = if (i + 1 < marks.size) marks[i + 1].range.first else rest.length
                val t = rest.substring(start, end)
                if (t.isNotEmpty()) {
                    list += LyricWord(toMs(m.groupValues[1], m.groupValues[2], m.groupValues[3].ifEmpty { null }), t)
                }
            }
            words = list
            display = list.joinToString("") { it.text }.trim()
            sawWords = true
        } else {
            display = rest.trim()
        }
        if (display.isBlank()) continue
        for (s in stamps) lines += LyricLine((s - offset).coerceAtLeast(0), display, words)
    }

    if (lines.isEmpty()) return Lyrics(LyricsKind.Plain, fromTag, emptyList(), text)
    lines.sortBy { it.ms }
    return Lyrics(if (sawWords) LyricsKind.Enhanced else LyricsKind.Synced, fromTag, lines, text)
}
