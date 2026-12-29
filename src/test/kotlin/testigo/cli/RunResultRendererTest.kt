package testigo.cli

import testigo.ExitCode
import testigo.config.RedactPreset
import testigo.maestro.FlowFile
import testigo.maestro.FlowHeader
import testigo.maestro.FlowResult
import testigo.maestro.FlowStatus
import testigo.maestro.RunResult
import testigo.redact.EvidenceStatus
import testigo.redact.Leak
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

class RunResultRendererTest {

    private val cwd = Path.of("/suite")

    private fun flow(leaks: List<Leak> = emptyList()) = FlowResult(
        name = "login",
        flow = FlowFile(cwd.resolve("flows/login.yaml"), FlowHeader(appId = "com.empresa.app", name = "login")),
        dir = cwd.resolve("evidence/20261016-170000/login"),
        status = FlowStatus.PASSED,
        duration = 12.seconds,
        report = null,
        reason = null,
        leaks = leaks,
    )

    @Test
    fun `con leaks la evidencia queda no apta, dice donde y que regla, y sale con codigo 4`() {
        val leaks = listOf(Leak(Path.of("logcat.txt"), 120, "jwt"), Leak(Path.of("maestro/console.txt"), 3, "clave password"))
        val result = RunResult(cwd.resolve("evidence/20261016-170000"), listOf(flow(leaks)), 13.seconds, sanitized = true)

        val text = RunResultRenderer.render(result, cwd)

        assertEquals(ExitCode.LEAK, result.exitCode)
        assertTrue(text.contains("! leak scan: 2 datos sin enmascarar"), text)
        assertTrue(text.contains("        logcat.txt:120  jwt"), text)
        assertTrue(text.contains("        maestro/console.txt:3  clave password"), text)
        assertTrue(text.contains("Evidencia NO APTA"), text)
    }

    @Test
    fun `una corrida interrumpida abre con el motivo y dice cuantas corridas no se ejecutaron`() {
        val result = RunResult(
            cwd.resolve("evidence/20261016-170000"),
            listOf(flow().copy(deviceNote = "el dispositivo se reinició antes de este flow")),
            13.seconds,
            aborted = "emulator-5554 no estuvo listo en 3m: Android todavía está arrancando.",
            notRun = 4,
        )

        val text = RunResultRenderer.render(result, cwd)

        assertEquals(ExitCode.ENVIRONMENT, result.exitCode)
        assertTrue(text.contains("! Corrida interrumpida: emulator-5554 no estuvo listo en 3m"), text)
        assertTrue(text.contains("No corrieron 4 corridas por eso."), text)
        assertTrue(text.contains("      ! el dispositivo se reinició antes de este flow"), "un flow que pasó muestra su nota: $text")
    }

    @Test
    fun `con repeat muestra cuantas veces paso cada flow y el detalle de las corridas que fallaron`() {
        val dir = cwd.resolve("evidence/20261016-170000")
        val failed = flow().copy(
            status = FlowStatus.FAILED,
            reason = "[Failed] login (5s) (Element not found: Hola)",
            attempt = 2,
            dir = dir.resolve("login/2"),
            report = dir.resolve("login/2/report.html"),
        )
        val result = RunResult(dir, listOf(flow().copy(attempt = 1), failed, flow().copy(attempt = 3)), 40.seconds, repeat = 3)

        val text = RunResultRenderer.render(result, cwd)

        assertEquals(ExitCode.FLOW_FAILED, result.exitCode)
        assertTrue(text.contains("Resultado: 2 de 3 corridas pasaron · 1 flow × 3 · 1 intermitente · 40.0 s"), text)
        assertTrue(text.contains("  ! login    2/3  intermitente  media 12.0 s"), text)
        assertTrue(text.contains("      #2  falló · 12.0 s"), text)
        assertTrue(text.contains("          [Failed] login (5s) (Element not found: Hola)"), text)
        assertTrue(text.contains("          evidence/20261016-170000/login/2/report.html"), text)
        assertFalse(text.contains("#1") || text.contains("#3"), "las corridas que pasaron no se detallan")
    }

    @Test
    fun `dice que evidencia falta, y con repeat una sola vez por motivo`() {
        val dir = cwd.resolve("evidence/20261016-170000")
        val incomplete = flow().copy(logsNote = "no se pudo revisar si la app se cerró por un error", videoNote = "el video está incompleto")

        val single = RunResultRenderer.render(RunResult(dir, listOf(incomplete), 12.seconds), cwd)
        assertTrue("      ! video: el video está incompleto\n      ! logs: no se pudo revisar si la app" in single, single)

        val runs = listOf(incomplete.copy(attempt = 1), incomplete.copy(attempt = 2), flow().copy(attempt = 3))
        val repeated = RunResultRenderer.render(RunResult(dir, runs, 40.seconds, repeat = 3), cwd)
        assertEquals(1, Regex("  ! logs: no se pudo revisar si la app se cerró por un error \\(2 de 3 corridas\\)").findAll(repeated).count(), repeated)
    }

    @Test
    fun `una corrida con repeat que se corto no cuenta como si hubiera terminado`() {
        val runs = listOf(flow().copy(attempt = 1))
        val text = RunResultRenderer.render(RunResult(cwd.resolve("evidence/1"), runs, 13.seconds, repeat = 2, aborted = "pide un PIN", notRun = 5), cwd)

        assertTrue("1 de 1 corridas pasaron · 5 sin correr · " in text, text)
        assertTrue("× 2" !in text, text)
    }

    @Test
    fun `dice la linea de redact que falta, y no la sugiere para lo que redact ya cubre`() {
        fun render(vararg leaks: Leak, presets: Set<RedactPreset>) =
            RunResultRenderer.render(RunResult(cwd.resolve("evidence/1"), listOf(flow(leaks.toList())), 13.seconds, sanitized = true, presets = presets), cwd)
        val jwt = Leak(Path.of("logcat.txt"), 120, "jwt")
        val bearer = Leak(Path.of("logcat.txt"), 121, "bearer")
        val key = Leak(Path.of("maestro/console.txt"), 3, "clave password")

        val missing = render(jwt, bearer, jwt, presets = setOf(RedactPreset.PII))
        assertTrue("  Para enmascarar jwt y bearer, deja así esta línea de redact en testigo.yaml:\n    presets: [base, pii]" in missing, missing)
        assertFalse("redact ya cubre" in missing, missing)

        val covered = render(key, jwt, presets = RedactPreset.entries.toSet())
        assertFalse("presets:" in covered, covered)
        assertTrue("  redact ya cubre clave password y jwt, pero no lo reconoció ahí: bórralo a mano antes de compartir." in covered, covered)

        val both = render(key, jwt, presets = emptySet())
        assertTrue("    presets: [base]" in both && "redact ya cubre clave password, pero" in both, both)
    }

    @Test
    fun `con redact dice cuantas imagenes y videos quedaron sin revisar`() {
        val images = flow().copy(unscanned = listOf(Path.of("timeout.png"), Path.of("video.mp4")))
        fun render(flow: FlowResult, sanitized: Boolean = true) =
            RunResultRenderer.render(RunResult(cwd.resolve("evidence/1"), listOf(flow), 13.seconds, sanitized = sanitized), cwd)

        assertTrue("! 2 imágenes o videos sin enmascarar: --redact no puede revisarlos. Míralos antes de compartir la evidencia." in render(images), render(images))
        assertTrue("! 1 imagen o video sin enmascarar: --redact no puede revisarlo. Míralo" in render(images.copy(unscanned = images.unscanned.take(1))))
        assertFalse("sin enmascarar" in render(flow()))
        assertFalse("sin enmascarar" in render(images, sanitized = false), "sin --redact todo va tal cual")
    }

    @Test
    fun `sin leaks no hay aviso`() {
        val result = RunResult(cwd.resolve("evidence/20261016-170000"), listOf(flow()), 13.seconds)

        val text = RunResultRenderer.render(result, cwd, cwd.resolve("evidence/20261016-170000/summary.md"))

        assertEquals(ExitCode.OK, result.exitCode)
        assertTrue(text.contains("Resumen:   evidence/20261016-170000/summary.md"), text)
        assertFalse(text.contains("leak scan") || text.contains("NO APTA"), text)
    }

    @Test
    fun `un dato posible se lista para mirarlo y no cambia el estado ni el codigo de salida`() {
        val possible = List(7) { Leak(Path.of("logcat.txt"), it + 1, "posible clave password") }
        val single = RunResult(cwd.resolve("evidence/1"), listOf(flow().copy(possibleLeaks = possible)), 13.seconds, sanitized = true)

        val text = RunResultRenderer.render(single, cwd)

        assertEquals(ExitCode.OK, single.exitCode)
        assertEquals(EvidenceStatus.OK, single.evidenceStatus)
        assertTrue(text.contains("      ? leak scan: 7 datos posibles, sin confirmar\n        logcat.txt:1  posible clave password\n"), text)
        assertTrue(text.contains("        … y 2 más"), text)
        assertTrue(text.contains("! 7 datos posibles sin enmascarar: míralos antes de compartir la evidencia."), text)
        assertFalse(text.contains("NO APTA"), text)

        val repeated = RunResultRenderer.render(
            single.copy(repeat = 2, flows = listOf(flow().copy(possibleLeaks = possible.take(1)), flow().copy(attempt = 2))),
            cwd,
        )
        assertTrue(repeated.contains("      #1  pasó"), repeated)
        assertTrue(repeated.contains("? leak scan: 1 dato posible, sin confirmar"), repeated)
        assertTrue(repeated.contains("! 1 dato posible sin enmascarar: míralo antes de compartir la evidencia."), repeated)
    }
}
