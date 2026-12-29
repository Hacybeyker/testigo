package testigo.skill

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import testigo.BuildInfo
import testigo.maestro.CommandsFixture
import testigo.maestro.StepTimeline
import testigo.network.ClockOffset
import testigo.network.NetworkCall
import testigo.network.StepNetwork
import testigo.policy.FlowLinter
import testigo.policy.YamlDocuments
import testigo.setup.MaestroRelease
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Lo que dice la documentación tiene que funcionar: las recetas se corren y las versiones se comparan con la del build. */
class DocsTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `la receta de awk de la skill cuenta desde el paso hasta el final del flow y no las llamadas fuera de los pasos`() {
        val recipe = Path.of("skills/testigo-flows/references/testigo.md").readText().lines()
            .map { it.trim() }
            .single { it.startsWith("awk '") && it.contains("confirmar_pago") }
        // El flow del fixture, con el paso del tapOn etiquetado como en la receta. El reloj del dispositivo va 100 ms adelante.
        val steps = StepTimeline.parse(CommandsFixture.JSON).map { if (it.label == "confirmar") it.copy(label = "confirmar_pago") else it }
        fun pago(id: Int, host: Long) = NetworkCall(id, "POST", "/pagos", 200, 120, requestMs = host + 100, failed = false)
        val calls = listOf(
            pago(1, host = 1_500), // en launchApp, antes del paso etiquetado: no cuenta
            pago(2, host = 3_500), // dentro del paso etiquetado: cuenta
            pago(3, host = 43_100), // en un paso posterior: cuenta
            pago(4, host = 60_000), // fuera de todos los pasos, mucho después de terminar: no cuenta
        )
        val steplog = tmp.resolve("network-steps.txt")
        steplog.writeText(StepNetwork.render("pago", steps, calls, ClockOffset(100, 40))!!)
        assertTrue("Fuera de los pasos (1)" in steplog.readText(), "el fixture debe dejar una llamada fuera de los pasos:\n${steplog.readText()}")

        val command = recipe.replace("evidence/<corrida>/<flow>/network-steps.txt", steplog.toString())
        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).redirectOutput(tmp.resolve("awk.txt").toFile()).start()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS))

        assertEquals("2", tmp.resolve("awk.txt").readText().trim(), "desde confirmar_pago hasta el final del flow hay 2 POST /pagos; el de «Fuera de los pasos» no cuenta")
    }

    @Test
    fun `el comando para instalar el archivo recien compilado apunta a la version actual`() {
        for (doc in listOf("README.md", "docs/GUIA.md")) {
            val versions = Regex("""build/distributions/testigo-(\S+?)\.tar\.gz""").findAll(Path.of(doc).readText()).map { it.groupValues[1] }.toSet()

            assertEquals(setOf(BuildInfo.VERSION), versions, "$doc: el archivo que deja ./gradlew build es testigo-${BuildInfo.VERSION}.tar.gz")
        }
    }

    @Test
    fun `los ejemplos que se copian fijan la version de Maestro por defecto`() {
        val pinned = Regex("""(?:MAESTRO_VERSION=|^\s*(?:maestro: \{ )?version: ")(\d+\.\d+\.\d+)""", RegexOption.MULTILINE)
        for (doc in listOf("docs/USO.md", "docs/GUIA.md", "examples/demo-suite/testigo.yaml")) {
            val versions = pinned.findAll(Path.of(doc).readText()).map { it.groupValues[1] }.toSet()

            assertEquals(setOf(MaestroRelease.DEFAULT_VERSION), versions, doc)
        }
    }

    /** Quien lee la documentación, o la IA que lee la skill, copia estos bloques tal cual. */
    @Test
    fun `cada YAML de la documentacion y de la skill se puede leer, y los flows tienen la forma de Maestro`() {
        val docs = listOf(Path.of("README.md")) + listOf("docs", "skills").flatMap { folder ->
            Files.walk(Path.of(folder)).use { files -> files.filter { it.extension == "md" && "modules" !in it.toString() }.sorted().toList() }
        }
        val blocks = docs.flatMap { doc -> yamlBlocks(doc.readText()).map { (line, text) -> "$doc:$line" to text } }
        assertTrue(blocks.size > 20, "encontré solo ${blocks.size} bloques")

        val wrong = blocks.flatMap { (place, text) ->
            // Un trozo de un flow, sin su configuración, se revisa como si la tuviera.
            val flow = if (text.lines().first { it.isNotBlank() && !it.startsWith("#") }.startsWith("- ")) "appId: a\n---\n$text" else text
            val file = tmp.resolve("bloque.yaml").also { it.writeText(flow) }
            val result = FlowLinter().lint(listOf(file))
            val isFlow = flow.lines().any(YamlDocuments::isSeparator)
            result.violations.filter { "YAML inválido" in it.message }.map { "$place: ${it.message}" } +
                if (isFlow) result.problems.map { "$place: ${it.message}" } else emptyList()
        }
        assertEquals(emptyList<String>(), wrong)
    }

    /** Los bloques ```yaml de [text], con su línea y sin la sangría de la lista donde estén. */
    private fun yamlBlocks(text: String): List<Pair<Int, String>> {
        val lines = text.lines()
        return lines.indices.filter { lines[it].trim() == "```yaml" }.map { start ->
            val body = lines.drop(start + 1).takeWhile { it.trim() != "```" }
            start + 2 to body.joinToString("\n").trimIndent()
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `la receta que mide los ids encuentra los modulos aunque el include ocupe varias lineas`() {
        val text = Path.of("skills/testigo-flows/references/sin-ids.md").readText()
        val recipe = text.substringAfter("```sh\n").substringBefore("```")
        tmp.resolve("settings.gradle.kts").writeText("include(\":app\")\ninclude(\n    \":core:ui\",\n    \":feature\", // la principal\n)\n")
        tmp.resolve("core/ui/src").createDirectories().resolve("a.xml").writeText("<View android:id=\"@+id/a\"/>")

        val output = tmp.resolve("salida.txt")
        val process = ProcessBuilder("sh", "-c", recipe).directory(tmp.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS))

        val modules = output.readText().lines().filter { it.isNotBlank() }.map { it.replace(Regex(" +"), " ") }
        assertEquals(listOf("/app", "/core/ui", "/feature"), modules.map { it.substringBefore(" ") })
        assertTrue("ids= 1" in modules[1] || "ids=1" in modules[1], modules[1])
    }
}
