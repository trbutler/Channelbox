package io.github.axon07.channelbox.data

import org.xmlpull.v1.XmlPullParser

/**
 * Streaming XMLTV reader. Works on guides with hundreds of thousands of programmes
 * without loading the whole file into memory.
 */
class XmlTvParser(private val parser: XmlPullParser) {

    fun interface ChannelCallback {
        fun onChannel(id: String, displayNames: List<String>)
    }

    fun interface ProgrammeCallback {
        fun onProgramme(channelId: String, start: Long, stop: Long, title: String, description: String?)
    }

    /** Entries read so far (a guide that breaks part-way keeps what came before the mistake). */
    var read = 0
        private set

    /**
     * Reads the whole guide. A mistake in the file (e.g. an extra `</tv>` at the end of a merged
     * guide, or a download cut short) ends the reading but keeps everything before it; it's only
     * an error when nothing could be read at all.
     */
    fun parse(onChannel: ChannelCallback, onProgramme: ProgrammeCallback) {
        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "channel" -> { readChannel(onChannel); read++ }
                        "programme" -> { readProgramme(onProgramme); read++ }
                    }
                }
                event = parser.next()
            }
        } catch (e: org.xmlpull.v1.XmlPullParserException) {
            if (read == 0) throw java.io.IOException("Not a valid XMLTV guide (error on line ${parser.lineNumber})")
        } catch (e: java.io.EOFException) {
            if (read == 0) throw e
        }
    }

    private fun readChannel(cb: ChannelCallback) {
        val id = parser.getAttributeValue(null, "id")
        val names = ArrayList<String>(2)
        val depth = parser.depth
        while (true) {
            val e = parser.next()
            if (e == XmlPullParser.END_DOCUMENT) break
            if (e == XmlPullParser.END_TAG && parser.depth == depth) break
            if (e == XmlPullParser.START_TAG && parser.name == "display-name") {
                safeText()?.let { names += it }
            }
        }
        if (!id.isNullOrBlank()) cb.onChannel(id.trim(), names)
    }

    private fun readProgramme(cb: ProgrammeCallback) {
        val channel = parser.getAttributeValue(null, "channel")
        val start = parseTime(parser.getAttributeValue(null, "start"))
        val stop = parseTime(parser.getAttributeValue(null, "stop"))
        var title: String? = null
        var desc: String? = null
        val depth = parser.depth
        while (true) {
            val e = parser.next()
            if (e == XmlPullParser.END_DOCUMENT) break
            if (e == XmlPullParser.END_TAG && parser.depth == depth) break
            if (e == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "title" -> if (title == null) title = safeText()
                    "desc" -> if (desc == null) desc = safeText()
                }
            }
        }
        if (channel.isNullOrBlank() || start == null || stop == null || stop <= start) return
        cb.onProgramme(channel.trim(), start, stop, title?.takeIf { it.isNotBlank() } ?: "No title", desc)
    }

    private fun safeText(): String? = try {
        parser.nextText()?.trim()
    } catch (e: Exception) {
        null
    }

    companion object {
        /** Parses XMLTV times like "20261116183000 +0000" (offset optional, seconds optional).
         *  Pure integer math (days-from-civil): the old version allocated a
         *  GregorianCalendar plus half a dozen substrings per timestamp, and a full
         *  guide carries ~15k timestamps. Same results, no allocations. */
        fun parseTime(value: String?): Long? {
            val t = value?.trim() ?: return null
            var digitCount = 0
            while (digitCount < t.length && t[digitCount].isDigit()) digitCount++
            if (digitCount < 12) return null
            fun num(a: Int, b: Int): Int {
                var v = 0
                for (i in a until b) v = v * 10 + (t[i] - '0')
                return v
            }
            val month = num(4, 6)
            val day = num(6, 8)
            // Days from civil date (Howard Hinnant's algorithm), epoch 1970-01-01.
            var y = num(0, 4)
            if (month <= 2) y -= 1
            // API-21-safe floorDiv(y, 400): Math.floorDiv requires Android API 24.
            val era = (if (y >= 0) y else y - 399) / 400
            val yoe = y - era * 400
            val mp = if (month > 2) month - 3 else month + 9
            val doy = (153 * mp + 2) / 5 + day - 1
            val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
            val days = era * 146_097L + doe - 719_468L
            var millis = (((days * 24 + num(8, 10)) * 60 + num(10, 12)) * 60 +
                (if (digitCount >= 14) num(12, 14) else 0)) * 1_000L
            val tz = t.substring(digitCount).trim()
            if (tz.length >= 5 && (tz[0] == '+' || tz[0] == '-')) {
                val hours = tz.substring(1, 3).toIntOrNull() ?: 0
                val minutes = tz.substring(3, 5).toIntOrNull() ?: 0
                val offset = (hours * 60L + minutes) * 60_000L
                millis -= if (tz[0] == '+') offset else -offset
            }
            return millis
        }
    }
}
