package testigo.maestro

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class SuiteWarningsTest {
    @TempDir
    lateinit var tmp: Path

    private fun flow(path: String, name: String? = null, appId: String? = null) = FlowFile(tmp.resolve(path), FlowHeader(appId = appId, name = name))

    @Test
    fun `avisa de lo que config yaml decide en Maestro y testigo no aplica`() {
        val root = tmp.resolve("flows").createDirectories()
        root.resolve("config.yaml").writeText("env:\n  A: 1\nincludeTags: [smoke]\nexecutionOrder:\n  flowsOrder: [b, a]\n")

        assertEquals(
            listOf(
                "flows/config.yaml:3 define includeTags, executionOrder, que testigo no aplica. " +
                    "Para elegir por tag, usa --tags; los flows corren en el orden de sus rutas.",
            ),
            SuiteWarnings.of(listOf(root), emptyList(), tmp).map { it.text(tmp) },
        )
        listOf("env:\n  A: 1\n", "# nada\n", "a: [", "- a\n").forEach {
            root.resolve("config.yaml").writeText(it)
            assertEquals(emptyList<Any>(), SuiteWarnings.of(listOf(root), emptyList(), tmp), it)
        }
    }

    @Test
    fun `avisa de dos flows con el mismo nombre y de como queda la evidencia`() {
        val flows = listOf(flow("a/login.yaml"), flow("b/entrar.yaml", name = "Login"), flow("c.yaml", name = "otro"))

        assertEquals(
            listOf("b/entrar.yaml se llama Login, igual que a/login.yaml. En la evidencia quedan como login y Login-2: cambia el name de uno."),
            SuiteWarnings.of(emptyList(), flows, tmp).map { it.text(tmp) },
        )
    }

    @Test
    fun `junta los flows que apuntan a otra app`() {
        val flows = listOf(flow("a.yaml", appId = "com.otra"), flow("b.yaml", appId = "com.otra"), flow("c.yaml", appId = "com.app"), flow("d.yaml", appId = "\${APP}"), flow("e.yaml"))

        assertEquals(
            listOf("a.yaml (y 1 lugar más) usa appId com.otra, distinto de la app que se prueba (com.app)"),
            SuiteWarnings.otherApp(flows, "com.app").map { it.title(tmp) },
        )
    }
}
