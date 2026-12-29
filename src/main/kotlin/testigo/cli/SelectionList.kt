package testigo.cli

import com.github.ajalt.mordant.input.KeyboardEvent
import com.github.ajalt.mordant.input.isCtrlC
import com.github.ajalt.mordant.rendering.OverflowWrap
import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.rendering.Whitespace
import com.github.ajalt.mordant.rendering.Widget
import com.github.ajalt.mordant.table.verticalLayout
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.widgets.SelectList
import com.github.ajalt.mordant.widgets.Text

/** Qué sigue después de una tecla. */
internal sealed interface SelectionStep {
    data class Continue(val state: SelectionState) : SelectionStep

    /** Los índices elegidos, en orden. */
    data class Done(val picked: List<Int>) : SelectionStep

    data object Cancelled : SelectionStep
}

/**
 * Una lista de selección, sin terminal. No es la de Mordant porque esa dibuja todas las opciones: con más de las que entran
 * en la pantalla, el título y el cursor quedan afuera y se marca a ciegas.
 */
internal data class SelectionState(
    val choices: List<Choice>,
    /** Se pueden marcar varias. */
    val multi: Boolean,
    /** Posición en [visible]. */
    val cursor: Int = 0,
    val filter: String = "",
    /** Las letras van a la búsqueda. */
    val typing: Boolean = false,
) {
    /** Una lista corta se lee de un vistazo: no hace falta buscar ni marcar todas de una vez. */
    private val long = choices.size > SHORT

    /** Los índices que pasan la búsqueda. */
    val visible: List<Int> = choices.indices.filter { filter.isBlank() || choices[it].title.contains(filter.trim(), ignoreCase = true) }

    /** Las teclas que sirven ahora, como se muestran bajo el título. */
    val keys: List<Pair<String, String>> = buildList {
        if (multi && !typing) add("espacio" to "marca o desmarca")
        if (multi && !typing && long) add("a" to "todos o ninguno")
        add("↑ ↓" to "mueve")
        add("enter" to if (!multi) "elige" else if (typing) "vuelve a la lista" else "confirma")
        if (long && !typing) add("/" to "busca (esc sale)")
        if (typing) add("esc" to "borra la búsqueda")
        add("ctrl+c" to "cancela")
    }

    fun press(key: KeyboardEvent): SelectionStep = when {
        key.isCtrlC -> SelectionStep.Cancelled
        key.key == "ArrowUp" -> to(cursor - 1)
        key.key == "ArrowDown" -> to(cursor + 1)
        key.key == "Escape" -> next(copy(filter = "", typing = false, cursor = visible.getOrElse(cursor) { 0 }))
        key.key == "Enter" -> enter()
        typing -> search(key)
        long && key.key == "/" -> next(copy(typing = true))
        multi && key.key == " " -> next(mark(visible.drop(cursor).take(1)))
        multi && long && key.key == "a" -> next(mark(visible))
        else -> next(this)
    }

    private fun next(state: SelectionState) = SelectionStep.Continue(state)

    private fun to(position: Int) = next(copy(cursor = position.coerceIn(0, maxOf(0, visible.lastIndex))))

    private fun enter(): SelectionStep = when {
        multi && typing -> next(copy(typing = false))
        multi -> SelectionStep.Done(choices.indices.filter { choices[it].selected })
        else -> visible.getOrNull(cursor)?.let { SelectionStep.Done(listOf(it)) } ?: next(this)
    }

    private fun search(key: KeyboardEvent): SelectionStep {
        val text = when {
            key.alt || key.ctrl -> filter
            key.key == "Backspace" -> filter.dropLast(1)
            key.key.length == 1 -> filter + key.key
            else -> filter
        }
        val found = copy(filter = text)
        return next(found.copy(cursor = cursor.coerceIn(0, maxOf(0, found.visible.lastIndex))))
    }

    /** Marca [indices]; si ya lo están todos, los desmarca. */
    private fun mark(indices: List<Int>): SelectionState {
        val value = !indices.all { choices[it].selected }
        return copy(choices = choices.mapIndexed { i, choice -> if (i in indices) choice.copy(selected = value) else choice })
    }

    private companion object {
        const val SHORT = 7
    }
}

/** Cómo se dibuja una [SelectionState]: siempre dentro del alto y del ancho de la terminal. */
internal object SelectionView {
    /** `❯ ✓ ` a la izquierda de cada opción, y una columna libre a la derecha. */
    private const val MARGIN = 5
    private const val MIN_ROWS = 3

    fun render(title: String, state: SelectionState, terminal: Terminal): Widget = verticalLayout {
        val width = terminal.size.width
        val top = listOfNotNull(
            heading(title, state.keys, width),
            wrapped("${TextStyles.bold("/")} ${state.filter}", width).takeIf { state.typing || state.filter.isNotEmpty() },
        )
        top.forEach { cell(it) }
        // Quedan libres la línea del conteo y la del cursor de la terminal.
        val rows = maxOf(MIN_ROWS, terminal.size.height - top.sumOf { it.render(terminal, width).height } - 2)
        val first = (state.cursor - rows / 2).coerceIn(0, maxOf(0, state.visible.size - rows))
        val shown = state.visible.drop(first).take(rows)
        if (shown.isNotEmpty()) {
            cell(
                SelectList(
                    entries = shown.map { SelectList.Entry(clip(state.choices[it].title, width - MARGIN), selected = state.multi && state.choices[it].selected) },
                    cursorIndex = state.cursor - first,
                    styleOnHover = !state.multi,
                    selectedMarker = if (state.multi) null else "",
                    unselectedMarker = if (state.multi) null else "",
                ),
            )
        }
        if (shown.size < state.choices.size) {
            val range = if (shown.isEmpty()) "Nada coincide" else "${first + 1} a ${first + shown.size} de ${state.visible.size}"
            val marked = if (state.multi) " · ${state.choices.count { it.selected }} marcados" else ""
            cell(wrapped("  $range$marked", width))
        }
    }

    /** El título en negrita y, debajo, las teclas en negrita con su descripción en el color normal del texto. */
    fun heading(title: String, keys: List<Pair<String, String>>, width: Int): Widget =
        wrapped(TextStyles.bold(title) + "\n" + keys.joinToString(" · ") { (key, description) -> "${TextStyles.bold(key)} $description" }, width)

    /**
     * Con los cortes de línea puestos aquí: si los pone la terminal, Mordant no los cuenta, vuelve a dibujar más abajo y cada
     * tecla deja una copia del título.
     */
    private fun wrapped(text: String, width: Int): Widget =
        Text(text, whitespace = Whitespace.PRE_WRAP, overflowWrap = OverflowWrap.BREAK_WORD, width = width)

    private fun clip(text: String, width: Int) = if (text.length <= width) text else text.take(maxOf(1, width - 1)) + "…"
}
