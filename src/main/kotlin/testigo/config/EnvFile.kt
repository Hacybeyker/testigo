package testigo.config

import testigo.TestigoException
import testigo.policy.JsExpressions

/**
 * Lee archivos de variables con formato KEY=VALOR (por ejemplo, .env.testigo).
 * Los mensajes nunca incluyen valores, porque suelen ser credenciales.
 *
 * Un `# comentario` después de un valor entre comillas se descarta. Sin comillas, el `#` queda en el valor: puede ser parte
 * de una contraseña, y cortarla en silencio sería peor. [warnings] lo avisa.
 */
object EnvFile {
    /** Lo que algunos editores de Windows ponen al principio de un archivo UTF-8. */
    internal const val BOM = "\uFEFF"
    private val KEY = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val COMMENT = Regex("\\s#")

    /** `"` seguida de un comentario: la última comilla de la línea puede ser del comentario. */
    private val AFTER_QUOTE = Regex("[\"']\\s+#")
    private val REST = Regex("\\s*(#.*)?")

    fun isValidKey(key: String): Boolean = KEY.matches(key)

    fun parse(text: String, origin: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        text.removePrefix(BOM).lineSequence().forEachIndexed { index, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed

            val content = line.removePrefix("export ").trim()
            val separator = content.indexOf('=')
            val key = if (separator > 0) content.substring(0, separator).trim() else ""
            if (!isValidKey(key)) {
                throw TestigoException("$origin, línea ${index + 1}: se esperaba KEY=VALOR")
            }
            result[key] = unquote(content.substring(separator + 1).trim())
        }
        return result
    }

    /** Líneas con un valor sin comillas seguido de algo que parece un comentario. */
    fun warnings(text: String, origin: String): List<String> =
        text.lineSequence().withIndex()
            .filter { (_, raw) ->
                val line = raw.trim()
                val value = line.substringAfter('=', "")
                !line.startsWith("#") && value.trimStart().firstOrNull() !in setOf('"', '\'') && COMMENT.containsMatchIn(value)
            }
            .map { (index, _) ->
                "$origin, línea ${index + 1}: el # y lo que sigue son parte del valor. Si era un comentario, pon el valor entre comillas o " +
                    "el comentario en otra línea."
            }
            .toList()

    /** Variables con un `${…}` en su valor: al flow no llega ese texto, sino el resultado. */
    fun evaluated(values: Map<String, String>): List<String> = values.filterValues { JsExpressions.extract(it).isNotEmpty() }.keys.map {
        "el valor de `$it` trae una expresión \${…}, que Maestro ejecuta: al flow llega su resultado. Si es solo texto, escribe \\\${ en vez de \${."
    }

    /** El valor entre comillas, sin ellas ni el comentario que siga. Si no se entiende así, queda como está escrito. */
    private fun unquote(value: String): String {
        val quote = value.firstOrNull()?.takeIf { it in "\"'" } ?: return value
        if (value.length >= 2 && value.last() == quote && !AFTER_QUOTE.containsMatchIn(value)) return value.substring(1, value.length - 1)
        val close = value.indexOf(quote, 1)
        return when {
            close > 0 && REST.matches(value.substring(close + 1)) -> value.substring(1, close)
            // Con comillas adentro: valen las de los extremos.
            value.length >= 2 && value.last() == quote -> value.substring(1, value.length - 1)
            else -> value
        }
    }
}
