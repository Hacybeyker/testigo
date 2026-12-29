package testigo.cli

import com.github.ajalt.mordant.input.KeyboardEvent
import com.github.ajalt.mordant.input.MouseTracking
import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.terminal.TerminalInterface
import com.github.ajalt.mordant.terminal.TerminalRecorder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SelectionListTest {

    private val down = KeyboardEvent("ArrowDown")
    private val enter = KeyboardEvent("Enter")

    private fun flows(count: Int, selected: Boolean = true) =
        (1..count).map { Choice("f$it.yaml   [${if (it % 10 == 0) "smoke" else "regresion"}]", selected) }

    /** Las teclas de [keys], una por letra, y las de [events]; devuelve el último paso. */
    private fun SelectionState.press(vararg events: Any): SelectionStep {
        var step: SelectionStep = SelectionStep.Continue(this)
        events.flatMap { event -> if (event is String) event.map { KeyboardEvent(it.toString()) } else listOf(event as KeyboardEvent) }.forEach {
            step = (step as SelectionStep.Continue).state.press(it)
        }
        return step
    }

    private fun SelectionStep.state() = (this as SelectionStep.Continue).state

    /** Lo que se ve en una terminal de [width] x [height], línea por línea. */
    private fun screen(state: SelectionState, width: Int, height: Int): List<String> {
        val recorder = TerminalRecorder(AnsiLevel.NONE, width = width, height = height, outputInteractive = true)
        val terminal = Terminal(terminalInterface = recorder)
        return terminal.render(SelectionView.render("Flows a ejecutar · los .yaml de flows/ (flows en testigo.yaml)", state, terminal)).lines()
    }

    @Test
    fun `ninguna linea pasa del ancho de la terminal, para que el cursor vuelva al principio de la lista`() {
        for (width in listOf(30, 40, 80, 120)) {
            val choices = flows(9) + Choice("una/carpeta/muy/larga/".repeat(6) + "caso.yaml", true)
            val lines = screen(SelectionState(choices, multi = true), width, 40)

            assertEquals(emptyList<String>(), lines.filter { it.trimEnd().length > width }, "con $width columnas")
            assertEquals(10, lines.count { "yaml" in it && ("✓" in it) || "una/carpeta" in it }, "una línea por opción")
        }
    }

    @Test
    fun `con mas opciones que filas muestra una ventana que sigue al cursor`() {
        var state = SelectionState(flows(40), multi = true)
        repeat(41) {
            val lines = screen(state, 80, 24)
            assertTrue(lines.size < 24, "${lines.size} líneas en 24 filas")
            assertTrue(lines.first().startsWith("Flows a ejecutar"), lines.first())
            assertEquals(1, lines.count { it.startsWith("❯") }, "el cursor siempre se ve")
            assertTrue(lines.last().contains("de 40 · 40 marcados"), lines.last())
            state = state.press(down).state()
        }
        assertEquals(39, state.cursor)
    }

    @Test
    fun `si todo entra no dice cuantas hay`() {
        val lines = screen(SelectionState(flows(3), multi = true), 80, 24)

        assertEquals(5, lines.size)
        assertTrue(lines.none { "marcados" in it })
    }

    @Test
    fun `a marca o desmarca todos los que se ven, tambien con una busqueda`() {
        val state = SelectionState(flows(40), multi = true)

        assertEquals(SelectionStep.Done(emptyList()), state.press("a", enter), "todos marcados: los desmarca")
        // Desmarca todo, busca un tag, marca lo que quedó y confirma.
        assertEquals(SelectionStep.Done(listOf(9, 19, 29, 39)), state.press("a/smoke", enter, "a", enter))
    }

    @Test
    fun `espacio marca la opcion del cursor, y al buscar es una letra mas`() {
        val state = SelectionState(flows(9, selected = false), multi = true)

        assertEquals(SelectionStep.Done(listOf(1)), state.press(down, " ", enter))
        assertEquals("f1 x", state.press("/f1 x").state().filter)
        assertEquals("f1", state.press("/f1 x", KeyboardEvent("Backspace"), KeyboardEvent("Backspace")).state().filter)
    }

    @Test
    fun `esc quita la busqueda y deja el cursor en la misma opcion`() {
        val state = SelectionState(flows(40), multi = false).press("/smoke", down, KeyboardEvent("Escape")).state()

        assertEquals("", state.filter)
        assertEquals(19, state.cursor)
    }

    @Test
    fun `en una lista de una sola opcion enter elige, tambien durante la busqueda, y sin resultados no hace nada`() {
        val state = SelectionState(flows(40), multi = false, cursor = 2)

        assertEquals(SelectionStep.Done(listOf(2)), state.press(enter))
        assertEquals(SelectionStep.Done(listOf(19)), state.press("/f20", enter))
        assertEquals("nada", state.press("/nada", enter).state().filter)
        assertEquals(SelectionStep.Cancelled, state.press(KeyboardEvent("c", ctrl = true)))
    }

    @Test
    fun `una lista corta no ofrece buscar ni marcar todos`() {
        val state = SelectionState(flows(3), multi = true)

        assertEquals(state, state.press("/a").state())
        assertEquals(listOf("espacio", "↑ ↓", "enter", "ctrl+c"), state.keys.map { it.first })
        assertEquals(listOf("espacio", "a", "↑ ↓", "enter", "/", "ctrl+c"), SelectionState(flows(9), multi = true).keys.map { it.first })
        val typing = SelectionState(flows(9), multi = true).press("/").state()
        assertEquals(listOf("↑ ↓", "enter", "esc", "ctrl+c"), typing.keys.map { it.first }, "al buscar, espacio y a son letras")
    }

    @Test
    fun `en la terminal lee las teclas, devuelve lo marcado y limpia la lista`() {
        val recorder = TerminalRecorder(width = 80, height = 24)
        recorder.inputEvents += listOf(KeyboardEvent("a"), down, KeyboardEvent(" "), enter)
        val asker = MordantAsker.open(Terminal(terminalInterface = recorder))!!

        assertEquals(listOf(1), asker.many("Flows a ejecutar", flows(40)))

        recorder.inputEvents += KeyboardEvent("c", ctrl = true)
        assertNull(asker.one("Perfil", flows(3)))
    }

    @Test
    fun `si la terminal no deja leer tecla por tecla no hay listas, en vez de un stacktrace`() {
        val recorder = TerminalRecorder()
        val readOnly = object : TerminalInterface by recorder {
            override fun enterRawMode(mouseTracking: MouseTracking): AutoCloseable = throw UnsupportedOperationException("Cannot find terminal interface")
        }

        assertNull(MordantAsker.open(Terminal(terminalInterface = readOnly)))
        assertNull(MordantAsker.open(Terminal(terminalInterface = TerminalRecorder(AnsiLevel.NONE))))
    }
}
