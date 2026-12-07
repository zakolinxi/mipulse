package com.mipulse.ai.engine

/** Only [accept]'s return value can go to the UI, history or JSON parser.
 * One instance per generation; retains at most a delimiter prefix, never hidden prose.
 * Model protocol markers are not markup inside a Markdown code span or a JSON string.
 */
internal class AnswerStream(startsInThought: Boolean = false, private val json: Boolean = false,
                           private val legacyWholeAnswer: Boolean = false) {
    private var depth = if (startsInThought) 1 else 0
    private var possibleEcho = startsInThought
    private var carry = ""
    private var codeTicks = 0
    private var ticks = 0
    private var quoted = false
    private var escaped = false
    var sawThought = startsInThought
        private set

    fun accept(piece: String): String {
        val text = carry + piece
        carry = ""
        return buildString {
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (depth == 0) {
                    if (json) {
                        if (quoted) {
                            append(c); i++
                            if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
                            continue
                        }
                        if (c == '"') { quoted = true; append(c); i++; continue }
                    } else {
                        if (c == '`') { ticks++; append(c); i++; continue }
                        if (ticks != 0) {
                            if (codeTicks == 0) codeTicks = ticks else if (ticks == codeTicks) codeTicks = 0
                            ticks = 0
                        }
                        if (codeTicks != 0) { append(c); i++; continue }
                    }
                }
                if (c == '<') {
                    val marker = MARKERS.firstOrNull { tag ->
                        text.regionMatches(i, tag, 0, minOf(text.length-i, tag.length), ignoreCase = true)
                    }
                    if (marker != null) {
                        if (text.length-i < marker.length) { carry = text.substring(i); break }
                        if (marker == OPEN) {
                            if (!possibleEcho) depth++
                            sawThought = true
                        } else if (depth > 0) depth--
                        else if (!sawThought && legacyWholeAnswer) {
                            // Old clients did not record openers prefilled by the prompt.
                            // Here the entire message is still local, so discard the prefix.
                            setLength(0); sawThought = true
                        }
                        possibleEcho = false
                        i += marker.length
                        continue
                    }
                }
                if (depth == 0) append(c) else if (!c.isWhitespace()) possibleEcho = false
                i++
            }
        }
    }

    // Never flush a prefix like "<thi" on cancellation, EOG or budget exhaustion.
    fun finish() { carry = "" }

    companion object {
        private const val OPEN = "<think>"
        private val MARKERS = listOf(OPEN, "</think>")
        fun startsInThought(prompt: String) = prompt.trimEnd().endsWith(OPEN, ignoreCase = true)

        fun cleanLegacy(text: String): String {
            if (!text.contains("<th", true) && !text.contains("</th", true)) return text
            val first = text.firstOrNull { !it.isWhitespace() }
            return AnswerStream(json = first == '{' || first == '[', legacyWholeAnswer = true).accept(text).trim()
        }
    }
}
