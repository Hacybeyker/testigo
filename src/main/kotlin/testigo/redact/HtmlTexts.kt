package testigo.redact

/**
 * Las partes de un HTML que llevan datos: el texto entre etiquetas, los atributos, los comentarios y los scripts. Se revisan una
 * por una y ya decodificadas. Sobre el documento entero, `Cookie: …` se llevaría las etiquetas que siguen en su línea y el
 * reporte de Maestro quedaría roto.
 */
internal object HtmlTexts {
    /** [start]..[end] del documento. [content] está decodificado, salvo que sea de un script o un comentario ([raw]). */
    class Part(val start: Int, val end: Int, val content: String, private val raw: Boolean) {
        fun written(text: String): String = if (raw) text else escape(text)
    }

    private val HTML = Regex("""^\s*<(?:!doctype\s+html|html)\b""", RegexOption.IGNORE_CASE)
    private val TAG_NAME = Regex("""</?([A-Za-z][\w:.\-]*)""")
    private val RAW_TAGS = setOf("script", "style")
    private val ENTITY = Regex("""&(?:#(\d{1,7})|#[xX]([0-9A-Fa-f]{1,6})|(amp|lt|gt|quot|apos|nbsp));""")
    private val NAMED = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to "\u00a0")

    fun isHtml(text: String): Boolean = HTML.containsMatchIn(text)

    fun of(html: String): List<Part> {
        val parts = mutableListOf<Part>()
        fun add(start: Int, end: Int, raw: Boolean = false) {
            val written = html.substring(start, end)
            if (written.isNotBlank()) parts += Part(start, end, if (raw) written else unescape(written), raw)
        }
        fun until(mark: String, from: Int, ignoreCase: Boolean = false) = html.indexOf(mark, from, ignoreCase).let { if (it < 0) html.length else it }
        var pos = 0
        while (pos < html.length) {
            val tag = until("<", pos)
            add(pos, tag)
            if (tag == html.length) break
            val name = TAG_NAME.matchAt(html, tag)
            if (html.startsWith("<!--", tag)) {
                pos = until("-->", tag + 4)
                add(tag + 4, pos, raw = true)
            } else if (name == null) {
                // `<!doctype …>` o un `<` suelto, que no abre nada.
                pos = tag + 1
            } else {
                val (attributes, end) = TextKeys.attributes(html, name.range.last + 1)
                attributes.values.forEach { add(it.first, it.last + 1) }
                pos = end
                if (name.groupValues[1].lowercase() in RAW_TAGS && html[tag + 1] != '/') {
                    pos = until("</" + name.groupValues[1], end, ignoreCase = true)
                    add(end, pos, raw = true)
                }
            }
        }
        return parts
    }

    fun unescape(text: String): String = if ('&' !in text) text else ENTITY.replace(text) { match ->
        val (decimal, hex, name) = match.destructured
        val code = if (hex.isEmpty()) decimal.toIntOrNull() else hex.toInt(16)
        NAMED[name] ?: code?.takeIf(Character::isValidCodePoint)?.let(Character::toString) ?: match.value
    }

    private fun escape(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
}
