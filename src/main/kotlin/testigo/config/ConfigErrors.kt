package testigo.config

import com.charleskorn.kaml.DuplicateKeyException
import com.charleskorn.kaml.ForbiddenAnchorOrAliasException
import com.charleskorn.kaml.IncorrectTypeException
import com.charleskorn.kaml.MalformedYamlException
import com.charleskorn.kaml.MissingRequiredPropertyException
import com.charleskorn.kaml.UnexpectedNullValueException
import com.charleskorn.kaml.UnknownPropertyException
import com.charleskorn.kaml.YamlException
import com.charleskorn.kaml.YamlScalarFormatException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.StructureKind

/** Un error del parser de `testigo.yaml`, en español y con lo que se puede poner en su lugar. */
internal object ConfigErrors {
    private const val CHOICES = "permitted choices are: "
    private const val ROOT = "<root>"

    /** Si [key], dentro de [section], lleva otras claves debajo. `flows` y `version` llevan un valor. */
    @OptIn(ExperimentalSerializationApi::class) // descriptor
    private fun isSection(section: String, key: String): Boolean = runCatching {
        (section.split('.').filter { it.isNotEmpty() } + key)
            .fold(ProjectConfig.serializer().descriptor) { parent, name -> parent.getElementDescriptor(parent.getElementIndex(name)) }
            .kind == StructureKind.CLASS
    }.getOrDefault(false)

    /** Si no reconoce el error, deja el mensaje del parser: es mejor que perder el detalle. */
    fun explain(error: YamlException): String {
        // El parser envuelve el error en uno por cada nivel: el último es el que dice qué pasó.
        val cause = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<YamlException>().last()
        val key = cause.path.toHumanReadableString()
        val detail = cause.message
        return when (cause) {
            is UnknownPropertyException -> {
                val section = key.removeSuffix(cause.propertyName).removeSuffix(".")
                val known = cause.validPropertyNames.sorted()
                val place = if (section.isEmpty()) "" else " dentro de $section"
                // `app.artifact: x`, como la nombra la documentación.
                val parent = cause.propertyName.substringBefore('.')
                val nested = if (parent != cause.propertyName && parent in known && isSection(section, parent)) {
                    " Escribe $parent: y debajo, con sangría, ${cause.propertyName.substringAfter('.')}:."
                } else {
                    suggestion(cause.propertyName, known)
                }
                "no existe la clave «${cause.propertyName}»$place.$nested Van: ${known.joinToString()}"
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
            is MissingRequiredPropertyException -> "falta $key${if (key.endsWith(cause.propertyName)) "" else ".${cause.propertyName}"}"
            is ForbiddenAnchorOrAliasException -> "testigo.yaml no admite anclas ni alias (& y *): repite el valor"
            is UnexpectedNullValueException -> if (key == ROOT) "el archivo no tiene ninguna clave" else "$key está sin valor: escribe uno o quita la línea"
            is IncorrectTypeException -> when {
                "Expected an object" in detail && key == ROOT -> "el archivo lleva claves con su valor, como version: 1 (con un espacio después de los dos puntos)"
                "Expected an object" in detail && "a list" in detail -> "$key lleva sus claves debajo, con sangría y sin el guion de una lista"
                "Expected an object" in detail -> "$key lleva sus claves debajo, con sangría, y no un valor al lado"
                "Expected a list" in detail -> "$key va con una lista, aunque sea de uno: [valor]"
                "Expected a string" in detail || "but got a" in detail -> "$key va con un solo valor, no con una lista ni con claves debajo"
                else -> detail
            }
            // El detalle trae también un trozo del archivo: el motivo es la primera línea.
            is MalformedYamlException -> when {
                "(TAB)" in detail.lineSequence().first() -> "hay un tabulador: en YAML la sangría va con espacios"
                "unknown escape character" in detail.lineSequence().first() -> "entre comillas dobles, la \\ es especial: usa comillas simples"
                else -> "el YAML está mal escrito cerca de aquí: revisa la sangría y que cada comilla, llave y corchete se cierre. El detalle: $detail"
            }
            else -> detail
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
