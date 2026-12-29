package testigo.maestro

import java.time.Duration
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import testigo.config.RedactConfig
import testigo.redact.RedactRules
import testigo.redact.Redactor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class LastStepTest {

    @TempDir
    lateinit var tmp: Path

    private fun describe(vararg events: String, env: Map<String, String> = emptyMap(), redact: (String) -> String = { it }): String? {
        val log = events.joinToString("\n", postfix = "\n") { event ->
            val call = if (event.endsWith("RUNNING")) "onCommandStart" else "onCommandFinished"
            "23:48:23.113 [ INFO] maestro.cli.runner.CliConsoleListener.$call: $event"
        }
        tmp.resolve("2026-10-16/login/logs").createDirectories().resolve("maestro.log")
            .writeText("23:48:20.001 [ INFO] maestro.cli.util.Otro: Launching RUNNING app\n$log")
        return LastStep.describe(tmp, "login.yaml", env, redact)
    }

    @Test
    fun `dice el paso mas profundo que seguia corriendo`() {
        assertEquals(
            "se quedó en el paso «Assert that \"Mi cuenta\" is visible»",
            describe(
                "Run login.yaml RUNNING", "Run subflows/abrir.yaml RUNNING", "Launch app RUNNING", "Launch app COMPLETED",
                "Run subflows/abrir.yaml COMPLETED", "Assert that \"Mi cuenta\" is visible RUNNING",
            ),
        )
        assertEquals(
            "se quedó en el paso «Run subflows/abrir.yaml»",
            describe("Run login.yaml RUNNING", "Run subflows/abrir.yaml RUNNING", "Launch app RUNNING", "Launch app FAILED"),
        )
    }

    @Test
    fun `sirve con video, donde el flow corre dentro del wrapper, y sin video`() {
        val step = "Assert that \"No existe\" is visible"
        val hook = "Run \${http.get('http://127.0.0.1:58898/start?token=7db3')}"

        assertEquals("se quedó en el paso «$step»", describe("Apply configuration RUNNING", "Apply configuration COMPLETED", "$step RUNNING"))
        assertEquals("se quedó en el paso «$step»", describe("$hook RUNNING", "$hook COMPLETED", "Run login.yaml RUNNING", "$step RUNNING"))
        assertNull(describe("$hook RUNNING"), "ese paso es de testigo, no del flow")
    }

    @Test
    fun `un paso con saltos de linea en el texto es uno solo`() {
        val step = "Assert that \"Servicio RUNNING\nhasta mañana\" is visible"

        assertEquals("se quedó en el paso «${step.replace('\n', ' ')}»", describe("Launch app RUNNING", "Launch app COMPLETED", "$step RUNNING"))
        assertNull(describe("$step RUNNING", "$step COMPLETED"), "ya terminó")
        assertEquals("se quedó en el paso «Tap on \"Inicio 10:30:00 a. m.\"»", describe("Tap on \"Inicio\n10:30:00 a. m.\" RUNNING"), "la segunda línea empieza con una hora")
        assertNull(describe("Launch app RUNNING", "Launch app FAILED\njava.lang.IllegalStateException: boom\n\tat a.b.C"), "con el error debajo")
    }

    @Test
    fun `no muestra el valor de una variable`() {
        val env = mapOf("PASSWORD" to "clave-secreta", "USER" to "clave", "VACIA" to "", "N" to "1")

        assertEquals("se quedó en el paso «Input text \${PASSWORD}»", describe("Input text clave-secreta RUNNING", env = env))
        assertEquals("se quedó en el paso «Input text \${CLAVE}»", describe("Input text uno\ndos RUNNING", env = mapOf("CLAVE" to "uno\r\ndos")))
        assertEquals("se quedó en el paso «Tap on \"Paso 1\"»", describe("Tap on \"Paso 1\" RUNNING", env = env))
        assertEquals("se quedó en el paso «Input text \${CLAVE}»", describe("Input text uno\${x}dos RUNNING", env = mapOf("CLAVE" to "uno\\\${x}dos")), "como lo deja Maestro")
    }

    @Test
    fun `enmascara antes de recortar, para no dejar a la vista el comienzo de un token`() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U"
        val step = "Assert that \"${"a".repeat(70)} $jwt\" is visible"

        val text = describe("$step RUNNING", redact = Redactor(RedactRules.of(RedactConfig()), emptyMap())::text)!!

        assertFalse("eyJ" in text, text)
    }

    @Test
    fun `un bloque muy largo no tarda`() {
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            assertEquals("se quedó en el paso «Launch app»", describe("Launch app RUNNING\n" + "{ \"clave\": \"valor de una respuesta\" }\n".repeat(150_000)))
        }
    }

    @Test
    fun `sin pasos lo dice, y sin log no inventa nada`() {
        assertNull(LastStep.describe(tmp, "login.yaml"))
        assertNull(LastStep.describe(tmp.resolve("no-existe"), "login.yaml"))
        assertEquals("Maestro no llegó a ejecutar ningún paso", describe())
        assertNull(describe("Run login.yaml RUNNING", "Launch app RUNNING", "Launch app COMPLETED"), "entre un paso y otro")
    }
}
