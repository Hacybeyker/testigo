package testigo.skill

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** `maestro-local.sh`, `pantalla.py` y `mapa.py` de la skill, contra un `maestro` y un `adb` falsos. */
@DisabledOnOs(OS.WINDOWS)
class SkillScriptsTest {

    @TempDir
    lateinit var tmp: Path

    private val scripts: Path = Path.of("skills/testigo-flows/scripts").toAbsolutePath()
    private val calls get() = tmp.resolve("llamadas.txt")

    private fun tool(name: String, body: String) {
        tmp.resolve("bin").createDirectories().resolve(name).also { it.writeText("#!/bin/sh\n$body\n") }.toFile().setExecutable(true)
    }

    private fun run(command: List<String>): Pair<Int, String> {
        val output = tmp.resolve("salida.txt")
        val builder = ProcessBuilder(command).directory(tmp.toFile()).redirectErrorStream(true).redirectOutput(output.toFile())
        builder.environment()["PATH"] = tmp.resolve("bin").toString() + ":" + System.getenv("PATH")
        val process = builder.start()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "no terminó: $command")
        return process.exitValue() to output.readText()
    }

    private fun python(script: String, vararg args: String): Pair<Int, String> {
        val python = Python.find()
        assumeTrue(python != null, "no hay python3 en esta máquina")
        return run(listOf(python!!, "-I", scripts.resolve(script).toString()) + args)
    }

    private fun maestro(vararg args: String): Pair<Int, String> {
        calls.deleteIfExists()
        tool("maestro", "echo \"$*\" > '$calls'")
        return run(listOf("bash", scripts.resolve("maestro-local.sh").toString()) + args)
    }

    @Test
    fun `maestro-local deja pasar solo lo que no sale de la maquina`() {
        val local = listOf(
            listOf("hierarchy", "--compact"), listOf("check-syntax", "flows/a.yaml"), listOf("--version"),
            listOf("--device", "emulator-5554", "test", "-e", "A=cloud", "flows/a.yaml"), listOf("--udid=x", "--verbose", "hierarchy"),
        )
        for (args in local) {
            val (code, out) = maestro(*args.toTypedArray())
            assertEquals(0, code, "$args: $out")
            assertEquals(args.joinToString(" "), calls.readLines().single())
        }

        val external = listOf(
            listOf("cloud", "app.apk", "flows"), listOf("record", "x.yaml"), listOf("login"), listOf("studio"), listOf("--device", "x", "cloud"),
            listOf("test", "--analyze", "x.yaml"), listOf("test", "x.yaml", "--api-key=k"), listOf("test", "--api-url", "https://x"), listOf("@argumentos"),
        )
        for (args in external) {
            val (code, out) = maestro(*args.toTypedArray())
            assertEquals(3, code, "$args: $out")
            assertFalse(calls.exists(), "$args no debe llegar a Maestro")
        }
        assertEquals(2, maestro().first)
    }

    @Test
    fun `pantalla no ignora una opcion mal escrita, que mostraria los textos`() {
        val node = """<node package="com.demo" text="Hola, Ana" content-desc="" resource-id="com.demo:id/saludo" bounds="[0,0][9,9]" enabled="true"/>"""
        fun screen(xml: String) = tool("adb", "case \"$*\" in *uiautomator*) echo 'UI hierchary dumped to: x';; *cat*) echo '$xml';; esac")
        screen("""<?xml version="1.0"?><hierarchy>$node</hierarchy>""")

        assertTrue("text=Hola, Ana" in python("pantalla.py", "com.demo").second)
        val masked = python("pantalla.py", "com.demo", "--serial", "x", "--sin-texto").second
        assertTrue("text=<9 caracteres> | desc=- | id=saludo" in masked, masked)

        for ((args, message) in listOf(listOf("--sintexto") to "No conozco --sintexto", listOf("--serial") to "--serial necesita")) {
            val (code, out) = python("pantalla.py", "com.demo", *args.toTypedArray())
            assertEquals(1, code)
            assertTrue(message in out && "Ana" !in out && "Traceback" !in out, out)
        }
        screen("""<?xml version="1.0"?><hierarchy><node """)
        assertTrue("llegó incompleto" in python("pantalla.py", "com.demo").second)
    }

    @Test
    fun `mapa entiende claves con comentarios o entre comillas`() {
        tmp.resolve("app-map.yaml").writeText(
            """
            |app:
            |  package: com.demo
            |screens:
            |  home:
            |    window: main        # main | dialog | bottom-sheet
            |    elements:
            |      buscar:           # la lupa
            |        confirmed: true
            |      "menu":
            |        confirmed: false
            |    flows:              # los que pasan por aquí
            |      - flows/a.yaml
            |  detalle:              # pantalla de detalle
            |    window: dialog      # se abre encima
            |    elements:
            |      cerrar:
            |        confirmed: true
            |    flows: [flows/a.yaml, flows/b.yaml]
            |gaps:
            |  - x
            |
            """.trimMargin(),
        )

        val index = python("mapa.py").second
        assertTrue("screens: 2\n  home: 2 elementos (1 confirmados) · 1 flows\n  detalle: 1 elementos (1 confirmados) · 2 flows · dialog\n" in index, index)
        assertTrue(python("mapa.py", "detalle").second.startsWith("  detalle:"))
        assertTrue("--mapa necesita un archivo" in python("mapa.py", "--mapa").second)
    }
}
