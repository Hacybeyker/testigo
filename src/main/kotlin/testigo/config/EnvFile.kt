package testigo.config

import testigo.TestigoException
import testigo.policy.FlowVariable
import testigo.policy.JsExpressions
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.readText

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
    private val QUOTES = setOf('"', '\'')
    private val COMMENT = Regex("\\s#")

    /** `"` seguida de un comentario: la última comilla de la línea puede ser del comentario. */
    private val AFTER_QUOTE = Regex("[\"']\\s+#")
    private val REST = Regex("\\s*(#.*)?")

    fun isValidKey(key: String): Boolean = KEY.matches(key)

    fun parse(text: String, origin: String): Map<String, String> =
        assignments(text).associate { (line, key, raw) ->
            if (!isValidKey(key)) throw TestigoException("$origin, línea $line: se esperaba KEY=VALOR")
            key to unquote(raw.trim())
        }

    /** Lo que se lee, pero quizá no como se quiso escribir: un `#` o una comilla dentro del valor, o una variable repetida. */
    fun warnings(text: String, origin: String): List<String> {
        val seen = mutableMapOf<String, Int>()
        return assignments(text).flatMap { (line, key, raw) ->
            val value = raw.trim()
            val quoted = value.firstOrNull() in QUOTES
            val previous = seen.put(key, line)
            listOfNotNull(
                "el # y lo que sigue son parte del valor. Si era un comentario, pon el valor entre comillas o el comentario en otra línea."
                    .takeIf { !quoted && COMMENT.containsMatchIn(raw) },
                "las comillas quedan como parte del valor, porque no lo encierran entero. Ciérralas al final o quítalas."
                    .takeIf { quoted && unquote(value) == value },
                previous?.let { "$key ya estaba en la línea $it. Vale la de la línea $line." },
            ).map { "$origin, línea $line: $it" }
        }
    }

    /** [raw]: lo que sigue al `=`, con sus espacios: ` # nota` es un comentario y `#fff`, un valor. */
    private data class Assignment(val line: Int, val key: String, val raw: String)

    /** Las líneas con contenido, con su número. Sin `=`, la clave queda vacía. */
    private fun assignments(text: String): List<Assignment> =
        text.removePrefix(BOM).lines().mapIndexedNotNull { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@mapIndexedNotNull null
            val content = line.removePrefix("export ").trim()
            Assignment(index + 1, content.substringBefore('=', "").trim(), content.substringAfter('=', ""))
        }

    /** Variables con un `${…}` en su valor: al flow no llega ese texto, sino el resultado. */
    fun evaluated(values: Map<String, String>): List<String> = values.filterValues { JsExpressions.extract(it).isNotEmpty() }.keys.map {
        "el valor de `$it` trae una expresión \${…}, que Maestro ejecuta: al flow llega su resultado. Si es solo texto, escribe \\\${ en vez de \${."
    }

    /** Las de [file], para revisar los flows con ellas. Si no existe o no se entiende, ninguna: eso lo dice quien lo necesita. */
    fun variables(file: Path): List<FlowVariable> = try {
        parse(file.readText(), file.toString()).map { (name, value) -> FlowVariable(name, value, file) }
    } catch (_: IOException) {
        emptyList()
    } catch (_: TestigoException) {
        emptyList()
    }

    /** El valor entre comillas, sin ellas ni el comentario que siga. Si no se entiende así, queda como está escrito. */
    private fun unquote(value: String): String {
        val quote = value.firstOrNull()?.takeIf { it in QUOTES } ?: return value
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
