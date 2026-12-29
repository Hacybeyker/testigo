package testigo.policy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class FlowAdvisorTest {
    @TempDir
    lateinit var tmp: Path

    private fun file(relative: String, text: String): Path =
        tmp.resolve(relative).also {
            it.parent.createDirectories()
            it.writeText(text.trimIndent().replace("$[", "\${") + "\n")
        }

    /** Los avisos, sin su arreglo: `login.yaml:4 usa …`. En los YAML, `$[X}` es `${X}`. */
    private fun warnings(vararg flows: Path, env: Map<String, String> = emptyMap()): List<String> {
        val variables = env.map { (name, value) -> FlowVariable(name, value, tmp.resolve(".env.testigo")) }
        return FlowLinter().lint(flows.toList(), variables = variables).warnings.map { it.title(tmp) }
    }

    private fun undefined(name: String) = "usa \${$name}, que no tiene valor: Maestro escribirá «undefined»"

    @Test
    fun `avisa de una variable sin valor, una vez y con cuantos lugares mas`() {
        val flow = file(
            "login.yaml",
            """
            appId: com.empresa.app
            ---
            - inputText: $[USER}
            - tapOn:
                text: "Hola $[ USER }"
            - inputText: $[CLAVE}
            """,
        )

        assertEquals(listOf("login.yaml:3 (y 1 lugar más) ${undefined("USER")}", "login.yaml:6 ${undefined("CLAVE")}"), warnings(flow))
        assertEquals(listOf("login.yaml:6 ${undefined("CLAVE")}"), warnings(flow, env = mapOf("USER" to "ana")))
    }

    @Test
    fun `no avisa de lo que ya cuenta con que falte ni de lo que pone Maestro`() {
        val flow = file(
            "a.yaml",
            """
            appId: com.empresa.app
            ---
            - inputText: $[USER || 'ana'}
            - inputText: $[output.id}
            - inputText: $[faker.name().firstName()}
            - inputText: $[MAESTRO_FILENAME}
            - inputText: \$[PRECIO}
            - inputText: $[undefined}
            - assertTrue: $[LISTO}
            - runFlow:
                when:
                  true: $[OPCIONAL}
                commands:
                  - back
            """,
        )

        assertEquals(emptyList<String>(), warnings(flow))
    }

    @Test
    fun `cada subflow ve las variables de quien lo llama y las suyas, que no vuelven`() {
        file(
            "subflows/login.yaml",
            """
            appId: com.empresa.app
            env:
              PROPIA: x
            ---
            - inputText: $[USUARIO} $[PROPIA} $[DE_AFUERA} $[NADIE}
            """,
        )
        val flow = file(
            "a.yaml",
            """
            appId: com.empresa.app
            env:
              DE_AFUERA: x
            ---
            - runFlow:
                file: subflows/login.yaml
                env:
                  USUARIO: $[ADMIN}
            - runFlow:
                env:
                  LOCAL: x
                commands:
                  - inputText: $[LOCAL}
            - inputText: $[PROPIA}
            - inputText: $[LOCAL}
            """,
        )

        assertEquals(
            listOf(
                "subflows/login.yaml:5 ${undefined("NADIE")}", "a.yaml:8 ${undefined("ADMIN")}",
                "a.yaml:14 ${undefined("PROPIA")}", "a.yaml:15 ${undefined("LOCAL")}",
            ),
            warnings(flow),
        )
    }

    @Test
    fun `los valores de un mismo env no se ven entre si, y los hooks ven los del archivo`() {
        val flow = file(
            "a.yaml",
            """
            appId: $[APP}
            env:
              A: x
              B: $[A}
            onFlowStart:
              - inputText: $[A}
            ---
            - inputText: $[B}
            """,
        )

        assertEquals(listOf("a.yaml:4 ${undefined("A")}"), warnings(flow, env = mapOf("APP" to "com.empresa.app")))
    }

    @Test
    fun `dos subflows que se llaman uno al otro no dan vueltas`() {
        val a = file("a.yaml", "appId: a\n---\n- runFlow: b.yaml\n- inputText: $[X}")
        file("b.yaml", "appId: a\n---\n- runFlow:\n    file: a.yaml\n    env:\n      X: 1")

        assertEquals(listOf("a.yaml:4 ${undefined("X")}"), warnings(a))
    }

    @Test
    fun `avisa de un env del flow que gana al valor que se le pasa, sin decir el valor`() {
        val flow = file(
            "a.yaml",
            """
            appId: com.empresa.app
            env:
              MODO: normal
              IDIOMA: $[IDIOMA || 'es'}
              PAIS: PE
            ---
            - launchApp
            """,
        )

        val expected = "a.yaml:3 fija MODO en su env, que gana a --env y a .env.testigo: el valor que le pasas no se usa"
        assertEquals(listOf(expected), warnings(flow, env = mapOf("MODO" to "rapido", "IDIOMA" to "en", "PAIS" to "PE")))
        assertEquals(emptyList<String>(), warnings(flow))
    }

    @Test
    fun `avisa de un subflow que se puede saltar sus comandos`() {
        fun subflow(start: String) = file("sub.yaml", "appId: a\nonFlowStart:\n$start\n---\n- launchApp")
        val flow = file("a.yaml", "appId: a\n---\n- runFlow: sub.yaml")
        val expected = "sub.yaml:2 es un subflow y su onFlowStart puede no cambiar nada en el dispositivo: si pasa, Maestro se salta los demás comandos sin avisar"

        listOf(
            "  - assertVisible: Hola",
            "  - takeScreenshot: inicio\n  - tapOn:\n      text: Cerrar\n      optional: true",
            "  - runFlow:\n      when:\n        visible: Cerrar\n      commands:\n        - tapOn: Cerrar",
            "  - runFlow:\n      commands:\n        - assertVisible: Hola",
        ).forEach {
            val sub = subflow(it)
            assertEquals(listOf(expected), warnings(flow), it)
            // Suelto, no se salta nada.
            assertEquals(emptyList<String>(), warnings(sub), it)
        }
        listOf("  - launchApp", "  - assertVisible: Hola\n  - back", "  - runFlow:\n      commands:\n        - back").forEach {
            subflow(it)
            assertEquals(emptyList<String>(), warnings(flow), it)
        }
    }

    @Test
    fun `avisa de un enlace a una web que lleva el valor de una variable`() {
        val flow = file(
            "a.yaml",
            """
            appId: com.empresa.app
            ---
            - openLink: https://empresa.example/pedido/$[ID}
            - openLink:
                link: "http://$[HOST}/x"
            - openLink: https://empresa.example/ayuda
            - openLink: miapp://pedido/$[ID}
            - openLink: http://10.0.2.2:8080/$[ID}
            """,
        )

        assertEquals(
            listOf(
                "a.yaml:3 abre un enlace a empresa.example con el valor de una variable: ese valor sale del dispositivo",
                "a.yaml:5 abre un enlace a una web con el valor de una variable: ese valor sale del dispositivo",
            ),
            warnings(flow, env = mapOf("ID" to "1", "HOST" to "x")),
        )
    }

    @Test
    fun `el aviso completo dice que hacer`() {
        val warning = FlowWarning(tmp.resolve("a.yaml"), 9, "usa \${USER}, que no tiene valor", "Ponla en .env.testigo o pásala con --env", more = 2)

        assertEquals("a.yaml:9 (y 2 lugares más) usa \${USER}, que no tiene valor. Ponla en .env.testigo o pásala con --env.", warning.text(tmp))
    }
}
