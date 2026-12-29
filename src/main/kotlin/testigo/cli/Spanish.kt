package testigo.cli

import com.github.ajalt.clikt.output.Localization

/**
 * Los textos de Clikt en español: la ayuda y los errores de uso. Están todos; un test falla si una versión de Clikt agrega
 * otro. «Error:» se queda como está: hay scripts que lo buscan al principio de la línea.
 */
internal object Spanish : Localization {
    override fun usageError() = "Error:"

    override fun badParameter() = "valor inválido"

    override fun badParameterWithMessage(message: String) = "valor inválido: $message"

    override fun badParameterWithParam(paramName: String) = "valor inválido para $paramName"

    override fun badParameterWithMessageAndParam(paramName: String, message: String) = "valor inválido para $paramName: $message"

    override fun missingOption(paramName: String) = "falta la opción $paramName"

    override fun missingArgument(paramName: String) = "falta el argumento $paramName"

    override fun noSuchSubcommand(name: String, possibilities: List<String>) = "no existe el comando $name." + suggestion(possibilities)

    override fun noSuchOption(name: String, possibilities: List<String>) = "no existe la opción $name." + suggestion(possibilities)

    override fun noSuchOptionWithSubCommandPossibility(name: String, subcommand: String) =
        "no existe la opción $name aquí: es del comando $subcommand y va después de él."

    override fun incorrectOptionValueCount(name: String, count: Int) = valueCount(name, count)

    override fun incorrectArgumentValueCount(name: String, count: Int) = valueCount(name, count)

    override fun mutexGroupException(name: String, others: List<String>) = "$name no se puede usar con ${either(others)}"

    override fun fileNotFound(filename: String) = "no existe el archivo $filename"

    override fun invalidFileFormat(filename: String, message: String) = "no entiendo el archivo $filename: $message"

    override fun invalidFileFormat(filename: String, lineNumber: Int, message: String) = "no entiendo el archivo $filename, línea $lineNumber: $message"

    override fun unclosedQuote() = "una comilla no cierra"

    override fun fileEndsWithSlash() = "el archivo termina en \\"

    // Llegan entre paréntesis: `(b)`. Ningún comando tiene argumentos: casi siempre es el segundo valor de una opción.
    override fun extraArgumentOne(name: String) = "sobra «${name.removeSurrounding("(", ")")}». $REPEAT_OPTION"

    override fun extraArgumentMany(name: String, count: Int) = "sobran $count valores: ${name.removeSurrounding("(", ")")}. $REPEAT_OPTION"

    override fun invalidFlagValueInFile(name: String) = "valor inválido en el archivo para la opción $name"

    override fun switchOptionEnvvar() = "esta opción no se puede definir con una variable de entorno"

    override fun requiredMutexOption(options: String) = "hace falta una de estas opciones: $options"

    override fun invalidGroupChoice(value: String, choices: List<String>) = invalidChoice(value, choices)

    override fun floatConversionError(value: String) = "«$value» no es un número."

    override fun intConversionError(value: String) = "«$value» no es un número entero."

    override fun uintConversionError(value: String) = "«$value» no es un número entero desde 0."

    override fun boolConversionError(value: String) = "«$value» no es true ni false."

    override fun rangeExceededMax(value: String, limit: String) = "$value es más que el máximo, $limit."

    override fun rangeExceededMin(value: String, limit: String) = "$value es menos que el mínimo, $limit."

    override fun rangeExceededBoth(value: String, min: String, max: String) = "$value no está entre $min y $max."

    override fun countedOptionExceededLimit(count: Int, limit: Int) = "la opción está $count veces, y el máximo es $limit"

    override fun invalidChoice(choice: String, choices: List<String>) = "«$choice» no es una opción. Elige ${either(choices)}."

    override fun pathTypeFile() = "el archivo"

    override fun pathTypeDirectory() = "la carpeta"

    override fun pathTypeOther() = "la ruta"

    override fun pathDoesNotExist(pathType: String, path: String) = "$pathType «$path» no existe."

    override fun pathIsFile(pathType: String, path: String) = "$pathType «$path» es un archivo."

    override fun pathIsDirectory(pathType: String, path: String) = "$pathType «$path» es una carpeta."

    override fun pathIsNotWritable(pathType: String, path: String) = "$pathType «$path» no se puede escribir."

    override fun pathIsNotReadable(pathType: String, path: String) = "$pathType «$path» no se puede leer."

    override fun pathIsSymlink(pathType: String, path: String) = "$pathType «$path» es un enlace."

    override fun defaultMetavar() = "valor"

    override fun stringMetavar() = "texto"

    override fun floatMetavar() = "decimal"

    override fun intMetavar() = "número"

    override fun pathMetavar() = "ruta"

    override fun fileMetavar() = "archivo"

    override fun usageTitle() = "Uso:"

    override fun optionsTitle() = "Opciones"

    override fun argumentsTitle() = "Argumentos"

    override fun commandsTitle() = "Comandos"

    override fun optionsMetavar() = "opciones"

    override fun commandMetavar() = "comando"

    override fun argumentsMetavar() = "argumentos"

    override fun helpTagDefault() = "por defecto"

    override fun helpTagRequired() = "obligatorio"

    override fun helpOptionMessage() = "Muestra esta ayuda y termina."

    private const val REPEAT_OPTION = "Cada opción lleva un solo valor; para dar más, repítela: --flows a --flows b."

    private fun suggestion(possibilities: List<String>) = if (possibilities.isEmpty()) "" else " ¿Querías escribir ${either(possibilities)}?"

    private fun valueCount(name: String, count: Int) = when (count) {
        0 -> "$name no lleva un valor."
        1 -> "a $name le falta su valor."
        else -> "$name lleva $count valores."
    }

    private fun either(items: List<String>) =
        if (items.size < 2) items.joinToString() else items.dropLast(1).joinToString() + " o " + items.last()
}
