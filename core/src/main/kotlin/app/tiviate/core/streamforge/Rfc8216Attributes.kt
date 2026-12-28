package app.tiviate.core.streamforge

/**
 * RFC 8216 Section 4.2 attribute-list parser for HLS / StreamForge directives such as
 * `#EXT-X-BACKUP-SPEC`, `#EXT-X-STREAM-META`, `#EXT-X-BACKUP-STREAM`, and `#EXT-X-ACTIVE-STREAM`.
 *
 * Supports quoted strings with `\"` and `\\` escapes (preserving commas, spaces, and `=` inside quotes)
 * as well as unquoted numeric/token values. Unknown attributes are preserved cleanly without error.
 */
object Rfc8216Attributes {

    fun parse(input: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var i = 0
        val n = input.length

        while (i < n) {
            while (i < n && (input[i].isWhitespace() || input[i] == ',')) i++
            if (i >= n) break

            val keyStart = i
            while (i < n && input[i] != '=' && input[i] != ',') i++
            if (i >= n || input[i] != '=') {
                // Malformed token without '=' — skip to next comma.
                while (i < n && input[i] != ',') i++
                continue
            }
            val key = input.substring(keyStart, i).trim().uppercase()
            i++ // skip '='

            while (i < n && input[i].isWhitespace()) i++
            val value: String
            if (i < n && input[i] == '"') {
                i++ // opening quote
                val sb = StringBuilder()
                while (i < n) {
                    val c = input[i++]
                    if (c == '\\' && i < n) {
                        val next = input[i++]
                        when (next) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            else -> {
                                sb.append('\\')
                                sb.append(next)
                            }
                        }
                    } else if (c == '"') {
                        break
                    } else {
                        sb.append(c)
                    }
                }
                value = sb.toString()
                while (i < n && input[i] != ',') i++
            } else {
                val valStart = i
                while (i < n && input[i] != ',') i++
                value = input.substring(valStart, i).trim()
            }

            if (key.isNotEmpty()) {
                out[key] = value
            }
            if (i < n && input[i] == ',') i++
        }
        return out
    }
}
