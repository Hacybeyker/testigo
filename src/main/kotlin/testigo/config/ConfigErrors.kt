package testigo.config

import com.charleskorn.kaml.DuplicateKeyException
import com.charleskorn.kaml.IncorrectTypeException
import com.charleskorn.kaml.UnexpectedNullValueException
import com.charleskorn.kaml.UnknownPropertyException
import com.charleskorn.kaml.YamlException
import com.charleskorn.kaml.YamlScalarFormatException

/** Un error del parser de `testigo.yaml`, en español y con lo que se puede poner en su lugar. */
internal object ConfigErrors {
    private const val CHOICES = "permitted choices are: "

    /** Si no reconoce el error, deja el mensaje del parser: es mejor que perder el detalle. */
    fun explain(error: YamlException): String {
        // El parser envuelve el error en uno por cada nivel: el último es el que dice qué pasó.
        val cause = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<YamlException>().last()
        val key = cause.path.toHumanReadableString()
        val detail = cause.message
        return when (cause) {
            is UnknownPropertyException -> {
                val section = key.substringBeforeLast('.', "")
                val known = cause.validPropertyNames.sorted()
                val place = if (section.isEmpty()) "" else " dentro de $section"
                "no existe la clave «${cause.propertyName}»$place.${suggestion(cause.propertyName, known)} Van: ${known.joinToString()}"
            }
            is YamlScalarFormatException -> {
                val choices = detail.substringAfter(CHOICES, "").split(", ").filter { it.isNotBlank() }
                when {
                    choices == listOf("true or false") -> "$key va con true o false, no «${cause.originalValue}»"
                    choices.isNotEmpty() ->
                        "$key no puede ser «${cause.originalValue}».${suggestion(cause.originalValue, choices)} Se acepta: ${choices.joinToString()}"
                    else -> "$key va con un número entero, no «${cause.originalValue}»"
                }
            }
            is DuplicateKeyException -> "la clave «${cause.key.trim('\'')}» está dos veces: ya estaba en la línea ${cause.originalLocation.line}"
            is UnexpectedNullValueException -> "$key está sin valor: escribe uno o quita la línea"
            is IncorrectTypeException -> when {
                "Expected an object" in detail -> "$key lleva sus claves debajo, con sangría, y no un valor al lado"
                "Expected a list" in detail -> "$key va con una lista, aunque sea de uno: [valor]"
                "Expected a string" in detail || "but got a" in detail -> "$key va con un solo valor, no con una lista ni con claves debajo"
                else -> detail
            }
            else -> if ("TAB" in detail) "hay un tabulador: en YAML la sangría va con espacios" else detail
        }
    }

    private fun suggestion(written: String, options: List<String>): String {
        val near = options.minByOrNull { distance(written.lowercase(), it.lowercase()) } ?: return ""
        val limit = if (near.length <= 4) 1 else 2
        return if (distance(written.lowercase(), near.lowercase()) <= limit) " ¿Querías escribir $near?" else ""
    }

    /** Cuántas letras hay que cambiar, agregar, quitar o intercambiar con la de al lado para pasar de [a] a [b]. */
    private fun distance(a: String, b: String): Int {
        val rows = Array(a.length + 1) { i -> IntArray(b.length + 1) { j -> if (i == 0) j else if (j == 0) i else 0 } }
        for (i in 1..a.length) for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            rows[i][j] = minOf(rows[i - 1][j] + 1, rows[i][j - 1] + 1, rows[i - 1][j - 1] + cost)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) rows[i][j] = minOf(rows[i][j], rows[i - 2][j - 2] + 1)
        }
        return rows[a.length][b.length]
    }
}
