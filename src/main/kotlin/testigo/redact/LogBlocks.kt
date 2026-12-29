package testigo.redact

/**
 * Lo que sigue en el mensaje siguiente de logcat. OkHttp escribe un body de varias líneas en un mensaje por línea, y parte los
 * de más de 4000 caracteres: un objeto, un campo multipart o un valor quedan repartidos, y cada parte lleva su propio prefijo
 * (hora, proceso, hilo, nivel y tag). Aquí se juntan los mensajes seguidos de un mismo hilo y tag, se buscan las claves en
 * ellos y se devuelve qué hay que enmascarar en cada línea.
 */
internal object LogBlocks {
    private val PREFIX = Regex("""(?:\d{4}-)?\d\d-\d\d \d\d:\d\d:\d\d\.\d+ +\d+ +\d+ [VDIWEFA] """)
    private const val MAX_PREFIX = 48
    private val LINE = Regex("""^(?:\d{4}-)?\d\d-\d\d \d\d:\d\d:\d\d\.\d+ +(\d+ +\d+ [VDIWEFA] [^:\n]*): ?""", RegexOption.MULTILINE)

    /** Un mensaje de este largo o más está cortado: el siguiente continúa la misma línea. */
    private const val SPLIT = 4000

    /** Con más líneas de otros en medio, ya es otra cosa. */
    private const val MAX_GAP = 200

    /** [position] cae en la hora, el proceso o el hilo de una línea de logcat. */
    fun inPrefix(text: String, position: Int): Boolean {
        var start = position
        while (start > 0 && text[start - 1] != '\n') if (position - --start > MAX_PREFIX) return false
        return PREFIX.matchAt(text, start)?.let { position <= it.range.last } == true
    }

    /** [start]..[end] del texto y lo que va en su lugar. [first]: la parte de la línea donde está la clave. */
    class Part(val start: Int, val end: Int, val replacement: String, val key: String, val first: Boolean)

    /** Un mensaje: dónde empieza en el texto y en [Thread.joined], y su largo. */
    private class Message(val original: Int, val joined: Int, val length: Int)

    private class Thread {
        val joined = StringBuilder()
        val messages = ArrayList<Message>()
        var lastLine = 0
    }

    fun find(text: String, rules: RedactRules): List<Part> {
        if (rules.keys.isEmpty()) return emptyList()
        val threads = HashMap<String, Thread>()
        val parts = mutableListOf<Part>()
        LINE.findAll(text).forEachIndexed { line, match ->
            val name = match.groupValues[1]
            val start = match.range.last + 1
            val newline = text.indexOf('\n', start).let { if (it < 0) text.length else it }
            val end = if (newline > start && text[newline - 1] == '\r') newline - 1 else newline
            val open = threads[name]?.takeIf { line - it.lastLine <= MAX_GAP }
            val thread = open ?: Thread().also { new -> threads.put(name, new)?.let { parts += parts(it, rules) } }
            if (open != null && open.messages.last().length < SPLIT) thread.joined.append('\n')
            thread.messages += Message(start, thread.joined.length, end - start)
            thread.joined.append(text, start, end)
            thread.lastLine = line
        }
        threads.values.forEach { parts += parts(it, rules) }
        return parts
    }

    /** Solo de los valores que pasan de un mensaje a otro: los demás ya los ve [TextKeys] en su línea. */
    private fun parts(thread: Thread, rules: RedactRules): List<Part> {
        val messages = thread.messages
        if (messages.size < 2) return emptyList()
        val joined = thread.joined.toString()
        var from = 0
        return TextKeys.find(joined, rules, cut = false).filterNot { it.masked }.flatMap { hit ->
            while (from + 1 < messages.size && messages[from + 1].joined <= hit.start) from++
            val touched = generateSequence(from) { it + 1 }.takeWhile { it < messages.size && messages[it].joined < hit.end }
            touched.mapNotNull { index ->
                val message = messages[index]
                val start = maxOf(hit.start, message.joined)
                val end = minOf(hit.end, message.joined + message.length)
                val written = if (start < end) joined.substring(start, end) else ""
                val first = index == from
                if (!first && (written.isBlank() || KeyValues.isMasked(written.trim()))) return@mapNotNull null
                val replacement = if (first) hit.replacement else written.takeWhile { it == ' ' } + Redactor.MASK
                Part(message.original + start - message.joined, message.original + end - message.joined, replacement, hit.key, first)
            }.toList()
        }
    }
}
