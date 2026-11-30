package com.dormpanel.app.dashboard

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** The platform JSONTokener accepts non-JSON syntax. Check the grammar and duplicate keys at the file boundary. */
internal class BackupJson(private val text: String) {
    private var offset = 0

    fun read(): JSONObject {
        val root = value(0) as? JSONObject ?: error("Expected object")
        require(peek() == null)
        return root
    }

    private fun value(depth: Int): Any {
        require(depth <= 12)
        return when (peek()) {
            '{' -> JSONObject().apply {
                container('}') {
                    val key = string()
                    require(!has(key))
                    consume(':')
                    put(key, value(depth + 1))
                }
            }
            '[' -> JSONArray().apply { container(']') { put(value(depth + 1)) } }
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", JSONObject.NULL)
            else -> {
                val match = NUMBER.matchAt(text, offset) ?: error("Expected JSON value")
                val number = match.value
                offset += number.length
                number.toIntOrNull() ?: number.toLongOrNull() ?: number.toDouble().also { require(it.isFinite()) }
            }
        }
    }

    private fun container(end: Char, item: () -> Unit) {
        offset++
        if (peek() != end) {
            do {
                item()
                if (peek() != ',') break
                offset++
            } while (true)
        }
        consume(end)
    }

    private fun string(): String {
        consume('"')
        val start = offset - 1
        while (offset < text.length) {
            val next = text[offset++]
            if (next == '"') return JSONTokener(text.substring(start, offset)).nextValue() as String
            require(next >= ' ')
            if (next == '\\') {
                require(offset < text.length)
                when (text[offset++]) {
                    'u' -> repeat(4) { require(offset < text.length && text[offset++] in HEX) }
                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                    else -> error("Invalid escape")
                }
            }
        }
        error("Unterminated string")
    }

    private fun peek(): Char? {
        while (offset < text.length && text[offset] in " \t\r\n") offset++
        return text.getOrNull(offset)
    }

    private fun consume(char: Char) {
        require(peek() == char)
        offset++
    }

    private fun literal(pattern: String, value: Any): Any {
        require(text.startsWith(pattern, offset))
        offset += pattern.length
        return value
    }

    private companion object {
        val NUMBER = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
        const val HEX = "0123456789abcdefABCDEF"
    }
}
