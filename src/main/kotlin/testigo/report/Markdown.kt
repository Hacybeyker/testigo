package testigo.report

/**
 * Un texto que no escribió testigo (un motivo, un endpoint, el nombre de un flow) dentro de `summary.md`, que se pega en GitHub:
 * ahí `#2` enlaza otro issue, `@me` menciona a una persona y `<id>` desaparece. Si trae algo así, va como código.
 */
internal object Markdown {
    private val FORMATTED = Regex("""[`*<>|~\\]|]\(|(?<![\p{L}\p{N}])_|_(?![\p{L}\p{N}])|#\d|@\w|&#?\w+;""")
    private val FENCE = Regex("`+")

    fun text(value: String): String = oneLine(value).let { if (FORMATTED.containsMatchIn(it)) code(it) else it }

    /** En una tabla, `|` separa celdas también dentro de un código. */
    fun cell(value: String): String = text(value).replace("|", "\\|")

    /** Entre más comillas invertidas que las que trae. */
    fun code(value: String): String {
        val fence = "`".repeat((FENCE.findAll(value).maxOfOrNull { it.value.length } ?: 0) + 1)
        val margin = if (value.startsWith('`') || value.endsWith('`')) " " else ""
        return "$fence$margin$value$margin$fence"
    }

    private fun oneLine(value: String): String = value.replace("\r", "").replace('\n', ' ')
}
