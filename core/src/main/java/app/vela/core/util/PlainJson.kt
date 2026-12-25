package app.vela.core.util

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

/**
 * Reads a reply into the same tree the JSON library makes, several times faster: half a megabyte of
 * nested arrays, mostly nulls and numbers, stands between each of Google's answers and the screen.
 * It knows plain JSON only. Anything else goes to the library, with its leniency and its errors.
 */
object PlainJson {
    /** Deeper than any reply; past it the library, which does not nest calls, reads it. */
    private const val MAX_DEPTH = 200

    @OptIn(ExperimentalSerializationApi::class)
    private val SMALL = Array<JsonPrimitive>(100) { JsonUnquotedLiteral("$it") }
    @OptIn(ExperimentalSerializationApi::class)
    private val TRUE: JsonPrimitive = JsonUnquotedLiteral("true")
    @OptIn(ExperimentalSerializationApi::class)
    private val FALSE: JsonPrimitive = JsonUnquotedLiteral("false")
    private val NONE = JsonArray(emptyList())
    private val EMPTY = JsonPrimitive("")

    /** [text] as [library] reads it. */
    fun parse(text: String, library: Json = Json): JsonElement = read(text) ?: library.parseToJsonElement(text)

    /** [text]'s tree, or null when it is not plain JSON. */
    internal fun read(text: String): JsonElement? {
        val r = Reader(text)
        val root = r.value(0) ?: return null
        return if (r.atEnd()) root else null
    }

    private class Reader(private val text: String) {
        private val c = text.toCharArray()
        private val n = c.size
        private var i = 0

        private fun space() { while (i < n) { val x = c[i]; if (x == ' ' || x == '\n' || x == '\r' || x == '\t') i++ else return } }

        fun atEnd(): Boolean { space(); return i == n }

        /** The value at [i], or null when this is not plain JSON. */
        fun value(depth: Int): JsonElement? {
            space()
            if (i >= n || depth > MAX_DEPTH) return null
            return when (val x = c[i]) {
                '[' -> array(depth)
                '"' -> string()?.let { if (it.isEmpty()) EMPTY else JsonPrimitive(it) }
                'n' -> if (word("null")) JsonNull else null
                't' -> if (word("true")) TRUE else null
                'f' -> if (word("false")) FALSE else null
                '{' -> obj(depth)
                else -> if (x == '-' || x in '0'..'9') number() else null
            }
        }

        private fun word(w: String): Boolean {
            if (!text.startsWith(w, i)) return false
            i += w.length
            return ended()
        }

        /** A number or a word ends at a comma, a bracket or space. */
        private fun ended(): Boolean {
            if (i >= n) return true
            val x = c[i]
            return x == ',' || x == ']' || x == '}' || x == ' ' || x == '\n' || x == '\r' || x == '\t'
        }

        private fun array(depth: Int): JsonElement? {
            i++
            space()
            if (i < n && c[i] == ']') { i++; return NONE }
            val out = ArrayList<JsonElement>()
            while (true) {
                out.add(value(depth + 1) ?: return null)
                space()
                if (i >= n) return null
                when (c[i++]) {
                    ',' -> {}
                    ']' -> return JsonArray(out)
                    else -> return null
                }
            }
        }

        private fun obj(depth: Int): JsonElement? {
            i++
            val out = LinkedHashMap<String, JsonElement>()
            space()
            if (i < n && c[i] == '}') { i++; return JsonObject(out) }
            while (true) {
                space()
                if (i >= n || c[i] != '"') return null
                val key = string() ?: return null
                space()
                if (i >= n || c[i++] != ':') return null
                out[key] = value(depth + 1) ?: return null
                space()
                if (i >= n) return null
                when (c[i++]) {
                    ',' -> {}
                    '}' -> return JsonObject(out)
                    else -> return null
                }
            }
        }

        @OptIn(ExperimentalSerializationApi::class)
        private fun number(): JsonElement? {
            val from = i
            if (c[i] == '-') i++
            val digits = i
            while (i < n && c[i] in '0'..'9') i++
            if (i == digits) return null
            if (digits == from && ended()) {
                if (i - from == 1) return SMALL[c[from] - '0']
                if (i - from == 2 && c[from] != '0') return SMALL[(c[from] - '0') * 10 + (c[from + 1] - '0')]
            }
            while (i < n && (c[i] in '0'..'9' || c[i] == '.' || c[i] == 'e' || c[i] == 'E' || c[i] == '+' || c[i] == '-')) i++
            return if (ended()) JsonUnquotedLiteral(text.substring(from, i)) else null
        }

        private fun string(): String? {
            val from = ++i
            while (i < n) {
                val x = c[i]
                if (x == '"') return text.substring(from, i++)
                if (x == '\\') return escaped(from)
                i++
            }
            return null
        }

        private fun escaped(from: Int): String? {
            val out = StringBuilder(i - from + 32).append(c, from, i - from)
            while (i < n) {
                val x = c[i++]
                if (x == '"') return out.toString()
                if (x != '\\') { out.append(x); continue }
                if (i >= n) return null
                when (val e = c[i++]) {
                    '"', '\\', '/' -> out.append(e)
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'u' -> {
                        if (i + 4 > n) return null
                        var code = 0
                        repeat(4) {
                            val d = Character.digit(c[i++], 16)
                            if (d < 0) return null
                            code = code * 16 + d
                        }
                        out.append(code.toChar())
                    }
                    else -> return null
                }
            }
            return null
        }
    }
}
