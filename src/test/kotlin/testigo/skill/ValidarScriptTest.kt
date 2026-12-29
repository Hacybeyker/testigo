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
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * `validar.py` de la skill `testigo-flows`, corrido con el Python de la máquina contra un `testigo` y un `maestro` falsos que
 * dicen que todo está bien: así solo se prueban las revisiones del propio script.
 */
@DisabledOnOs(OS.WINDOWS)
class ValidarScriptTest {

    @TempDir
    lateinit var tmp: Path

    private val script: Path = Path.of("skills/testigo-flows/scripts/validar.py").toAbsolutePath()

    private fun flow(name: String, steps: String): String {
        val dir = tmp.resolve("flows").createDirectories()
        dir.resolve(name).writeText("appId: com.empresa.app\n---\n$steps")
        return "flows/$name"
    }

    /** El código de salida y la salida de `validar.py <flow>`. */
    private fun validar(vararg flows: String, withTestigo: Boolean = true, withMaestro: Boolean = true, plan: String = ""): Pair<Int, String> {
        val python = Python.find()
        assumeTrue(python != null, "no hay python3 en esta máquina")
        val bin = tmp.resolve("bin").createDirectories()
        bin.resolve("testigo").also { it.writeText("#!/bin/sh\ncat <<'FIN'\nPolítica local-only: OK\n$plan\nFIN\n") }.toFile().setExecutable(true)
        if (withMaestro) bin.resolve("maestro").also { it.writeText("#!/bin/sh\nexit 0\n") }.toFile().setExecutable(true)
        val output = tmp.resolve("salida.txt")
        val builder = ProcessBuilder(listOf(python!!, "-I", script.toString()) + flows)
            .directory(tmp.toFile())
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
        // Quien desarrolla puede tener testigo instalado: para el caso sin él, solo las herramientas del sistema.
        builder.environment()["PATH"] = when {
            !withTestigo -> "/usr/bin:/bin"
            !withMaestro -> "$bin:/usr/bin:/bin"
            else -> "$bin:" + System.getenv("PATH")
        }
        if (!withMaestro) builder.environment().apply { remove("MAESTRO_DIR"); put("HOME", tmp.toString()) }
        val process = builder.start()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "validar.py no terminó")
        return process.exitValue() to output.readText()
    }

    @Test
    fun `detecta las tres formas de takeScreenshot con una ruta que Maestro rechaza`() {
        val flow = flow(
            "capturas.yaml",
            """
            |- launchApp
            |- takeScreenshot:
            |    path: ../afuera
            |- takeScreenshot:
            |    label: paso
            |    path: /absoluta
            |- takeScreenshot: {label: b, path: ../en-linea}
            |- takeScreenshot: ../corta
            |- takeScreenshot:
            |    path: "../entre-comillas"
            |
            """.trimMargin(),
        )

        val (code, out) = validar(flow)

        assertEquals(1, code, out)
        for ((line, target) in listOf(5 to "../afuera", 8 to "/absoluta", 9 to "../en-linea", 10 to "../corta", 12 to "../entre-comillas")) {
            assertTrue("capturas.yaml:$line takeScreenshot con ruta fuera de la carpeta de la corrida ($target)" in out, "falta $target (línea $line):\n$out")
        }
    }

    @Test
    fun `un flow que no existe o una carpeta no quedan como validados`() {
        val good = flow("bien.yaml", "- launchApp\n")

        for (bad in listOf("flows/no.yaml", "flows")) {
            val (code, out) = validar(good, bad)
            assertEquals(1, code, out)
            assertTrue("No es un archivo: $bad." in out && "OK" !in out, out)
        }
    }

    @Test
    fun `revisa la sintaxis de cada subflow, se llame como se llame`() {
        for (name in 'a'..'f') flow("sub_$name.yaml", "- launchApp\n")
        val flow = flow(
            "llama.yaml",
            """
            |- runFlow: sub_a.yaml
            |- runFlow: { file: sub_b.yaml }
            |- runFlow: {env: {A: b}, file: "sub_c.yaml"}
            |- runFlow:
            |    file: 'sub_d.yaml'
            |- retry: {maxRetries: 2, file: sub_e.yaml}
            |- retry:
            |    maxRetries: 2
            |    file: sub_f.yaml
            |
            """.trimMargin(),
        )

        val (code, out) = validar(flow)

        assertEquals(0, code, out)
        assertEquals(listOf("llama") + ('a'..'f').map { "sub_$it" }, Regex("sintaxis OK: flows/(\\w+)").findAll(out).map { it.groupValues[1] }.toList())
    }

    @Test
    fun `revisa un subflow con espacios, en un bloque o con la clave entre comillas, y no uno comentado`() {
        for (name in listOf("con espacio", "otro espacio", "bloque", "clave", "debajo", "mas abajo", "comentado", "no")) flow("$name.yaml", "- launchApp\n")
        val flow = flow(
            "llama.yaml",
            """
            |- runFlow: "con espacio.yaml"
            |- runFlow: otro espacio.yaml
            |- runFlow: >-
            |    bloque.yaml
            |- "runFlow": clave.yaml
            |- runFlow:
            |    debajo.yaml
            |- retry:
            |    file:
            |      "mas abajo.yaml"
            |- runFlow: # el login
            |    comentado.yaml
            |# - runFlow: no.yaml
            |
            """.trimMargin(),
        )
        tmp.resolve("flows/bloque.yaml").writeBytes("appId: x\n---\n- tapOn: \"Contrase\u00f1a\"\n".toByteArray(Charsets.ISO_8859_1))

        val (code, out) = validar(flow)

        assertEquals(0, code, out)
        assertEquals(listOf("llama", "con espacio", "otro espacio", "bloque", "clave", "debajo", "mas abajo", "comentado"), Regex("sintaxis OK: flows/(.+)\\.yaml").findAll(out).map { it.groupValues[1] }.toList())
    }

    @Test
    fun `sin testigo en el PATH lo dice y termina con 2`() {
        val (code, out) = validar(flow("a.yaml", "- launchApp\n"), withTestigo = false)

        assertEquals(2, code, out)
        assertTrue("No encuentro testigo" in out && "Traceback" !in out, out)
    }

    @Test
    fun `no se queja de lo que Maestro acepta ni de lo comentado`() {
        val flow = flow(
            "bien.yaml",
            """
            |- launchApp
            |- takeScreenshot: paso1
            |- takeScreenshot: antes/paso2
            |- takeScreenshot:
            |    label: tres
            |    path: antes/paso3
            |- takeScreenshot: {label: cuatro, path: paso4}
            |- takeScreenshot
            |# - takeScreenshot: ../comentado
            |- tapOn:
            |    text: "Guardar"
            |    path: ../esto-no-es-una-captura
            |
            """.trimMargin(),
        )

        val (code, out) = validar(flow)

        assertEquals(0, code, out)
        assertFalse("captura FALLA" in out, out)
    }

    @Test
    fun `sin maestro lo dice una vez y termina con 2, sin culpar al flow`() {
        val (code, out) = validar(flow("a.yaml", "- launchApp\n"), flow("b.yaml", "- launchApp\n"), withMaestro = false)

        assertEquals(2, code, out)
        assertEquals(1, Regex("No encuentro maestro").findAll(out).count(), out)
        assertTrue("sintaxis FALLA" !in out && "Traceback" !in out, out)
    }

    @Test
    fun `muestra los avisos del plan que son del flow y de sus subflows`() {
        flow("sub.yaml", "- back\n")
        val plan = """
            |Avisos
            |  ! La app todavía no existe: build/app.apk
            |  ! No hay versión de Maestro fijada (maestro.version en testigo.yaml).
            |  ! flows/a.yaml:3 usa ${'$'}{USER}, que no tiene valor
            |  ! flows/sub.yaml:2 es un subflow y su onFlowStart puede no cambiar nada
        """.trimMargin()
        val (code, out) = validar(flow("a.yaml", "- runFlow: sub.yaml\n"), plan = plan)

        assertEquals(0, code, out)
        val shown = out.lines().filter { "aviso:" in it }.map { it.trim() }
        assertEquals(
            listOf("aviso: flows/a.yaml:3 usa ${'$'}{USER}, que no tiene valor", "aviso: flows/sub.yaml:2 es un subflow y su onFlowStart puede no cambiar nada"),
            shown,
        )
    }
}
