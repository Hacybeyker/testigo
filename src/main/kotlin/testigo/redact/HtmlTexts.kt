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

    /** `div`, `h1`, `DIV`, `linearGradient`, `o:p`, `app-root`. `<Zx9QwK7v>` es un valor que nadie escapó, no una etiqueta. */
    private val REAL_TAG = Regex("""[a-z]+[1-6]?|[A-Z]+[1-6]?|[a-z]+(?:[A-Z][a-z]*)+|[A-Za-z][\w.]*[:\-][\w:.\-]*""")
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
        // Dónde empieza el texto que se está leyendo: un `<` que no abre una etiqueta (`clave=ab<cd`) es parte de él.
        var text = 0
        var pos = 0
        while (true) {
            val tag = until("<", pos)
            if (tag == html.length) break
            if (html.startsWith("<!--", tag)) {
                add(text, tag)
                pos = until("-->", tag + 4)
                add(tag + 4, pos, raw = true)
                text = pos
                continue
            }
            if (html.startsWith("<!", tag)) {
                add(text, tag)
                pos = tag + 1
                text = pos
                continue
            }
            val name = TAG_NAME.matchAt(html, tag)?.takeIf { REAL_TAG.matches(it.groupValues[1]) }
            val (attributes, end) = name?.let { TextKeys.attributes(html, it.range.last + 1) } ?: (emptyMap<String, IntRange>() to tag + 1)
            pos = end
            if (name == null || html.getOrNull(end) == '<' && html[end - 1] != '>') continue
            add(text, tag)
            attributes.values.forEach { add(it.first, it.last + 1) }
            if (name.groupValues[1].lowercase() in RAW_TAGS && html[tag + 1] != '/') {
                pos = until("</" + name.groupValues[1], end, ignoreCase = true)
                add(end, pos, raw = true)
            }
            text = pos
        }
        add(text, html.length)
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
