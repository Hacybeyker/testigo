package testigo.cli

import testigo.ExitCode
import testigo.artifact.Artifact
import testigo.artifact.ArtifactFormat
import testigo.artifact.ArtifactInfo
import testigo.config.NetworkMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class InitFlowTest {

    @TempDir
    lateinit var tmp: Path

    private class FakeAsker(private val picks: MutableList<Int?> = mutableListOf(), private val texts: MutableList<String?> = mutableListOf()) : Asker {
        val asked = mutableListOf<String>()
        val shown = mutableListOf<String>()

        override fun one(title: String, choices: List<Choice>, cursor: Int): Int? = picks.removeAt(0).also { asked += title }

        override fun many(title: String, choices: List<Choice>): List<Int>? = error("init no usa listas múltiples")

        override fun text(title: String): String? = texts.removeAt(0).also { asked += title }

        override fun answered(label: String, value: String) {
            shown += "$label: $value"
        }
    }

    private val suite get() = tmp.resolve("proyectos/MiApp-e2e")
    private val apk get() = tmp.resolve("proyectos/MiApp/app/build/outputs/apk/debug/app-debug.apk")
    private val output = mutableListOf<String>()

    private fun flow(asker: Asker?, chucker: Boolean? = true, builds: List<Path> = listOf(apk), readable: Boolean = true) = InitFlow(
        dir = suite,
        cwd = suite,
        asker = asker,
        inspect = { path ->
            if (!readable) null else ArtifactInfo(Artifact(path, ArtifactFormat.APK), "com.miempresa.app.qa", 70, "7.0.0-qa", true, "abc")
        },
        maestroVersion = { "2.11.0" },
        chucker = { chucker },
        builds = { builds },
        out = { output += it },
    )

    private fun createApk() {
        apk.parent.createDirectories()
        apk.writeText("apk")
    }

    @Test
    fun `elige un build encontrado, lee su package y detecta Chucker`() {
        createApk()
        val asker = FakeAsker(picks = mutableListOf(0))

        assertEquals(ExitCode.OK, flow(asker).run(app = null, network = null))

        val config = suite.resolve("testigo.yaml").readText()
        assertTrue("  artifact: ../MiApp/app/build/outputs/apk/debug/app-debug.apk" in config, config)
        assertTrue("  capture: chucker" in config)
        assertTrue("appId: com.miempresa.app.qa\n" in suite.resolve("flows/demo/abrir_app.yaml").readText())
        assertEquals(listOf("App que vas a probar (APK o AAB) · builds encontrados cerca de esta carpeta"), asker.asked)
        assertTrue(asker.shown.any { it.startsWith("Red: con Chucker") }, asker.shown.toString())
        assertTrue("Siguiente: testigo doctor" in output, output.toString())
    }

    @Test
    fun `sin build ni package queda pendiente y lo dice`() {
        val asker = FakeAsker(picks = mutableListOf(2), texts = mutableListOf(null, null))

        assertEquals(ExitCode.OK, flow(asker, chucker = null, builds = emptyList()).run(app = null, network = null))

        assertTrue(Regex("(?m)^  artifact: +# pendiente").containsMatchIn(suite.resolve("testigo.yaml").readText()))
        assertTrue("  capture: none" in suite.resolve("testigo.yaml").readText(), "respondió que sin red")
        assertTrue(output.any { "Falta la app" in it })
        assertTrue(output.any { "appId com.example.app" in it })
    }

    @Test
    fun `si el build no trae Chucker ofrece el proxy de testigo, y sin terminal no captura`() {
        createApk()
        val asker = FakeAsker(picks = mutableListOf(0, 0))

        assertEquals(ExitCode.OK, flow(asker, chucker = false).run(app = null, network = null))
        assertTrue("  capture: proxy" in suite.resolve("testigo.yaml").readText())
        assertEquals("El build no trae Chucker. ¿Cómo capturo la red?", asker.asked.last())

        java.nio.file.Files.delete(suite.resolve("testigo.yaml"))
        assertEquals(ExitCode.OK, flow(asker = null, chucker = false).run(app = apk, network = null))
        assertTrue("  capture: none" in suite.resolve("testigo.yaml").readText())
    }

    @Test
    fun `sin terminal no pregunta nada, y con --app lo usa`() {
        createApk()

        assertEquals(ExitCode.OK, flow(asker = null, chucker = false).run(app = apk, network = NetworkMode.CHUCKER))

        val config = suite.resolve("testigo.yaml").readText()
        assertTrue("  artifact: ../MiApp/app/build/outputs/apk/debug/app-debug.apk" in config)
        assertTrue("  capture: chucker" in config, "--network gana sobre lo detectado")
    }

    @Test
    fun `con testigo yaml usa su carpeta de flows y dice qué flags no aplicó`() {
        createApk()
        suite.createDirectories().resolve("testigo.yaml").writeText("flows: casos/\n")
        suite.resolve("casos").createDirectories().resolve("login.yml").writeText("appId: a\n---\n- launchApp\n")

        assertEquals(ExitCode.OK, flow(asker = null).run(app = apk, network = NetworkMode.CHUCKER))

        assertEquals("flows: casos/\n", suite.resolve("testigo.yaml").readText())
        assertTrue(!suite.resolve("flows").exists(), "casos/ ya tiene un flow")
        val text = output.joinToString("\n")
        assertTrue("casos/   (ya tiene flows" in text, text)
        assertTrue(
            "--app y --network no se aplicaron: testigo.yaml ya existía. Para guardarlo: " +
                "testigo run --app ../MiApp/app/build/outputs/apk/debug/app-debug.apk --save y escribe network.capture: chucker" in text,
            text,
        )
        assertTrue("Falta la app" in text, "sigue pendiente en testigo.yaml")
        assertTrue("flow de demo" !in text, text)
    }

    @Test
    fun `si flows es un archivo que falta no crea una carpeta con su nombre, y el comando que sugiere va entre comillas`() {
        createApk()
        val spaced = tmp.resolve("mi app.apk").also { it.writeText("x") }
        suite.createDirectories().resolve("testigo.yaml").writeText("flows: smoke/login.yaml\n")

        assertEquals(ExitCode.OK, flow(asker = null).run(app = spaced, network = null))

        assertTrue(!suite.resolve("smoke").exists(), "login.yaml no es una carpeta")
        val text = output.joinToString("\n")
        assertTrue("flows apunta a smoke/login.yaml, que no existe" in text, text)
        assertTrue("testigo run --app '../../mi app.apk' --save" in text, text)
        assertTrue("flow de demo:" !in text, text)
    }

    @Test
    fun `un testigo yaml con errores o una carpeta donde no se puede escribir se dicen sin stacktrace`() {
        suite.createDirectories().resolve("testigo.yaml").writeText("netwrok: x\n")
        assertEquals(ExitCode.OK, flow(asker = null).run(app = null, network = null))
        assertTrue(output.any { "testigo.yaml tiene un error: testigo doctor dice cuál" in it }, output.toString())
        assertTrue(suite.resolve(".env.testigo").exists(), "completa lo que falta")
        assertTrue(!suite.resolve("flows").exists(), "no sabe cuál es su carpeta de flows")

        output.clear()
        val file = tmp.resolve("un-archivo").also { it.writeText("x") }
        val code = InitFlow(dir = file, cwd = tmp, asker = null, inspect = { null }, maestroVersion = { null }, out = { output += it }).run(null, null)
        assertEquals(ExitCode.ENVIRONMENT, code)
        assertTrue("Error: no pude crear la suite en un-archivo: ya existe y no es una carpeta" in output, output.toString())
    }

    @Test
    fun `un --app que no existe es un error y cancelar no crea nada`() {
        assertEquals(ExitCode.ENVIRONMENT, flow(asker = null).run(app = tmp.resolve("no.apk"), network = null))
        createApk()
        assertEquals(ExitCode.CANCELLED, flow(FakeAsker(picks = mutableListOf(null))).run(app = null, network = null))
        assertTrue(!suite.resolve("testigo.yaml").exists())
    }
}
