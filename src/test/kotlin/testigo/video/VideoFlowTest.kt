package testigo.video

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VideoFlowTest {
    private val start = "evalScript: \"\${http.get('http://127.0.0.1:41234/start?token=abc')}\""
    private val stop = "evalScript: \"\${http.get('http://127.0.0.1:41234/stop?token=abc')}\""

    private fun copy(text: String): String? = VideoFlow.copy(
        text, "abrir_app", "com.empresa.app", "http://127.0.0.1:41234/start?token=abc", "http://127.0.0.1:41234/stop?token=abc",
    )

    /** Sin la primera línea, el comentario de testigo. */
    private fun body(text: String): String = checkNotNull(copy(text)) { "no armó la copia de:\n$text" }.substringAfter('\n').trimEnd()

    @Test
    fun `un flow sin hooks conserva sus comandos y recibe los avisos, su nombre y MAESTRO_FILENAME`() {
        assertEquals(
            """
            # abre la app
            appId: com.empresa.app
            onFlowStart:
              - $start
            onFlowComplete:
              - $stop
            env:
              MAESTRO_FILENAME: "abrir_app"
            name: "abrir_app"
            ---
            - launchApp
            - assertVisible: "Inicio" # nada de esto cambia
            """.trimIndent(),
            body("# abre la app\nappId: com.empresa.app\n---\n- launchApp\n- assertVisible: \"Inicio\" # nada de esto cambia\n"),
        )
    }

    @Test
    fun `con hooks propios el aviso de inicio va primero y el de fin al final, y el resto del header queda igual`() {
        val copy = body(
            """
            appId: com.empresa.app
            name: login
            androidWebViewHierarchy: devtools
            onFlowComplete:
              - runFlow: subflows/salir.yaml

            # variables
            onFlowStart:
            - runFlow:
                when: { visible: "Permitir" }
                commands:
                  - tapOn: "Permitir"
            tags: [smoke]
            env:
              MODO: 007
            ---
            - launchApp
            """.trimIndent(),
        )

        assertEquals(
            """
            appId: com.empresa.app
            name: login
            androidWebViewHierarchy: devtools
            onFlowComplete:
              - runFlow: subflows/salir.yaml

            # variables
              - $stop
            onFlowStart:
            - $start
            - runFlow:
                when: { visible: "Permitir" }
                commands:
                  - tapOn: "Permitir"
            tags: [smoke]
            env:
              MAESTRO_FILENAME: "abrir_app"
              MODO: 007
            ---
            - launchApp
            """.trimIndent(),
            copy,
        )
    }

    @Test
    fun `las otras formas de escribir los hooks y el env tambien`() {
        val formas = listOf(
            "onFlowStart: [back]\nonFlowComplete: [back, { stopApp: a }]\nenv: { A: 1 }",
            "onFlowStart: []\nonFlowComplete: []\nenv: {}",
            "onFlowStart:\nonFlowComplete: # luego\nenv:",
            "onFlowComplete:\n  - back",
            "onFlowComplete:\n    - evalScript: |\n        output.a = 1\n",
            "env:\n  MAESTRO_FILENAME: otro",
            "onFlowStart:\n  - back # ]\n  -\n    tapOn: a",
        )

        formas.forEach { hooks -> assertNotNull(copy("appId: a\n$hooks\n---\n- back"), hooks) }
        assertNotNull(copy("\uFEFFappId: a\r\nonFlowStart:\r\n  - back\r\n---\r\n- back\r\n"), "con BOM y CRLF")
        assertNotNull(copy("---\nappId: a\n---\n- back\n"), "con --- al empezar")
        assertEquals(1, Regex("MAESTRO_FILENAME").findAll(body("appId: a\nenv:\n  MAESTRO_FILENAME: otro\n---\n- back")).count(), "el del flow manda")
    }

    @Test
    fun `un name o un appId vacios se completan en su linea`() {
        assertEquals("appId: a\nname: \"abrir_app\" # pendiente\nenv:", copy("appId: a\nname: # pendiente\nenv:\n  A: b\n---\n- back")!!.lines().filter { !it.startsWith("#") }.take(3).joinToString("\n"))
        assertTrue("\nappId: \"com.empresa.app\"\n" in copy("appId:\ntags: [a]\n---\n- back")!!)
    }

    @Test
    fun `si no sabe editar la configuracion no hay copia`() {
        listOf(
            "{ appId: a }\n---\n- back",
            "appId: a\nonFlowStart: ~\n---\n- back",
            "appId: a\nname: ~\n---\n- back",
            "appId: a\nx: &h [back]\nonFlowStart: *h\n---\n- back",
            "- back",
            "",
        ).forEach { assertNull(copy(it), it) }
    }
}
