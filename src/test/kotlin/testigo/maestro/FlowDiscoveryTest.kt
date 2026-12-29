package testigo.maestro

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import testigo.TestigoException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.isReadable
import kotlin.io.path.writeText

class FlowDiscoveryTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `solo los yaml de casos de prueba son flows`() {
        assertTrue(FlowDiscovery.isFlowFile(Path.of("perfil/actualizar_datos.yaml")))
        assertTrue(FlowDiscovery.isFlowFile(Path.of("registro.yml")))
        assertFalse(FlowDiscovery.isFlowFile(Path.of("subflows/login.yaml")))
        assertFalse(FlowDiscovery.isFlowFile(Path.of("perfil/subflows/abrir.yaml")))
        assertFalse(FlowDiscovery.isFlowFile(Path.of("config.yaml")))
        assertFalse(FlowDiscovery.isFlowFile(Path.of(".borradores/wip.yaml")))
        assertFalse(FlowDiscovery.isFlowFile(Path.of("scripts/helper.js")))
    }

    @Test
    fun `separa el header de los comandos`() {
        val text = "appId: com.empresa.app\ntags: [smoke]\n---\n- launchApp\n"

        assertEquals("appId: com.empresa.app\ntags: [smoke]", FlowHeaderText.extract(text))
        assertEquals("", FlowHeaderText.extract("- launchApp\n"))
    }

    @Test
    fun `lee appId, name y tags e ignora el resto del header`() {
        val flow = tmp.resolve("registro.yaml")
        flow.writeText(
            """
            appId: ${'$'}{APP_ID}
            name: registro
            tags:
              - onboarding
              - smoke
            onFlowStart:
              - runFlow: subflows/login.yaml
            env:
              USER: ${'$'}{USER}
            ---
            - launchApp
            """.trimIndent(),
        )

        val header = YamlFlowHeaderReader().read(flow)

        assertEquals(FlowHeader(appId = "\${APP_ID}", name = "registro", tags = listOf("onboarding", "smoke")), header)
    }

    @Test
    fun `un header invalido se reporta sin detener el descubrimiento`() {
        val flows = tmp.resolve("flows").createDirectories()
        flows.resolve("bueno.yaml").writeText("appId: com.empresa.app\n---\n- launchApp\n")
        flows.resolve("roto.yaml").writeText("appId: [sin cerrar\n---\n- launchApp\n")

        val result = FlowDiscovery.discover(listOf(flows, tmp.resolve("no-existe")), YamlFlowHeaderReader())

        assertEquals(2, result.flows.size)
        assertEquals(1, result.unreadable.size)
        assertEquals(listOf(tmp.resolve("no-existe")), result.missingRoots)
    }

    @Test
    fun `include pide al menos un tag en comun y exclude descarta`() {
        val a = FlowFile(Path.of("a.yaml"), FlowHeader(tags = listOf("smoke", "perfil")))
        val b = FlowFile(Path.of("b.yaml"), FlowHeader(tags = listOf("regresion")))
        val c = FlowFile(Path.of("c.yaml"), FlowHeader())

        assertEquals(listOf(a, b, c), FlowDiscovery.filterByTags(listOf(a, b, c), emptyList(), emptyList()))
        assertEquals(listOf(a), FlowDiscovery.filterByTags(listOf(a, b, c), listOf("smoke"), emptyList()))
        assertEquals(listOf(b, c), FlowDiscovery.filterByTags(listOf(a, b, c), emptyList(), listOf("perfil")))
    }

    @Test
    fun `lee el header como lo hace Maestro, empiece como empiece el archivo`() {
        val expected = FlowHeader(appId = "com.empresa.app", name = "pago", tags = listOf("smoke"))
        val body = "appId: com.empresa.app\nname: pago\ntags: [smoke]\n"
        listOf(
            "---\n$body---\n- launchApp",
            "# un comentario\n---\n$body---\n- launchApp",
            "$body--- # los comandos\n- launchApp",
            "# sin sangría\nappId: com.empresa.app\nname: pago\ntags:\n- smoke\n---\n- launchApp",
            "env: &e\n  A: 1\n${body}onFlowStart:\n  - runFlow:\n      file: x.yaml\n      env: *e\n---\n- launchApp",
        ).forEachIndexed { index, text ->
            val flow = tmp.resolve("$index.yaml").also { it.writeText(text) }
            assertEquals(expected, YamlFlowHeaderReader().read(flow), text)
        }

        val noTags = tmp.resolve("sin_tags.yaml").also { it.writeText("appId: com.empresa.app\nname: pago\ntags:\n---\n- launchApp") }
        assertEquals(expected.copy(tags = emptyList()), YamlFlowHeaderReader().read(noTags))
        assertEquals("", FlowHeaderText.extract("---\n- launchApp\n"))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `entra a las carpetas enlazadas una sola vez y sin perderse en un ciclo`() {
        val shared = tmp.resolve("compartidos").createDirectories()
        shared.resolve("login.yaml").writeText("appId: a\n---\n- launchApp")
        val flows = tmp.resolve("flows/pagos").createDirectories().parent
        flows.resolve("pagos/pago.yaml").writeText("appId: a\n---\n- launchApp")
        Files.createSymbolicLink(flows.resolve("equipo"), shared)
        Files.createSymbolicLink(flows.resolve("alias"), flows.resolve("pagos"))
        Files.createSymbolicLink(flows.resolve("pagos/ciclo"), flows)

        val names = FlowDiscovery.discover(listOf(flows)) { FlowHeader() }.flows.map { flows.relativize(it.path).toString() }
        assertEquals(listOf("equipo/login.yaml", "pagos/pago.yaml"), names)

        // Un enlace a subflows/ son piezas, no casos, se llame como se llame.
        flows.resolve("subflows/comun").createDirectories().resolve("entrar.yaml").writeText("appId: a\n---\n- launchApp")
        Files.createSymbolicLink(flows.resolve("pagos/comunes"), flows.resolve("subflows"))
        Files.createSymbolicLink(flows.resolve("pagos/piezas"), flows.resolve("subflows/comun"))
        assertEquals(2, FlowDiscovery.discover(listOf(flows)) { FlowHeader() }.flows.size)

        Files.createSymbolicLink(tmp.resolve("enlace"), flows)
        assertEquals(2, FlowDiscovery.discover(listOf(tmp.resolve("enlace"))) { FlowHeader() }.flows.size)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `una carpeta sin permiso termina con un mensaje, salvo que igual no se ejecute`() {
        val flows = tmp.resolve("flows").createDirectories()
        val closed = listOf(flows.resolve(".git"), flows.resolve("pagos")).onEach { it.createDirectories().toFile().setReadable(false) }
        assumeTrue(!closed.first().isReadable(), "root lee todo")
        try {
            val error = assertThrows(TestigoException::class.java) { FlowDiscovery.discover(listOf(flows)) { FlowHeader() } }
            assertTrue("pagos: no tienes permiso" in error.message.orEmpty(), error.message)

            closed.last().toFile().setReadable(true)
            assertEquals(0, FlowDiscovery.discover(listOf(flows)) { FlowHeader() }.flows.size)
        } finally {
            closed.forEach { it.toFile().setReadable(true) }
        }
    }
}
