package testigo.maestro

import kotlin.concurrent.thread
import testigo.process.Cleanup
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Qué le pasa a lo que lanza Maestro cuando se agota el tiempo máximo del flow. */
@DisabledOnOs(OS.WINDOWS)
class MaestroCliTimeoutTest {

    @TempDir
    lateinit var tmp: Path

    @AfterEach
    fun killLeftovers() {
        // Si la prueba falla, los procesos del maestro falso no deben quedar corriendo.
        listOf("principal.pid", "hijo.pid", "nieto.pid").map { tmp.resolve("bin/$it") }.filter { it.exists() }.forEach { file ->
            file.readText().trim().toLongOrNull()?.let { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
        }
    }

    private fun alive(pidFile: Path): Boolean =
        ProcessHandle.of(pidFile.readText().trim().toLong()).map { it.isAlive }.orElse(false)

    @Test
    fun `al agotarse el tiempo mata tambien a los hijos y a los nietos de Maestro, no solo a Maestro`() {
        // Un «maestro» que lanza un hijo (un subshell) y este un nieto (sleep), y se queda esperando.
        val script = tmp.resolve("bin").createDirectories().resolve("maestro")
        script.writeText(
            """
            #!/bin/sh
            dir="${'$'}(dirname "${'$'}0")"
            ( sleep 300 & echo ${'$'}! > "${'$'}dir/nieto.pid"; wait ) &
            echo ${'$'}! > "${'$'}dir/hijo.pid"
            sleep 300 &
            echo ${'$'}! > "${'$'}dir/principal.pid"
            wait
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)
        val flow = tmp.resolve("flows").createDirectories().resolve("uno.yaml").also { it.writeText("appId: com.empresa.app\n---\n- launchApp\n") }

        val outcome = MaestroCli(script).test(
            MaestroTest(
                flow = flow,
                device = "emulator-5554",
                env = emptyMap(),
                report = tmp.resolve("report.html"),
                outputDir = tmp.resolve("out").createDirectories(),
                sessionDir = tmp.resolve("session"),
                console = tmp.resolve("console.txt"),
                reinstallDriver = true,
                timeout = 2.seconds,
            ),
        )

        assertTrue(outcome.timedOut)
        val child = tmp.resolve("bin/hijo.pid")
        val grandchild = tmp.resolve("bin/nieto.pid")
        assertTrue(child.exists() && grandchild.exists(), "el maestro falso alcanzó a lanzar a sus procesos")
        val deadline = System.nanoTime() + 5_000_000_000L
        while ((alive(child) || alive(grandchild)) && System.nanoTime() < deadline) Thread.sleep(50)
        assertFalse(alive(grandchild), "el nieto (un adb, un driver…) no queda corriendo")
        assertFalse(alive(child), "ni el hijo")
    }

    @Test
    fun `si testigo se corta con el flow en marcha, Maestro no sigue tocando el dispositivo`() {
        Cleanup.runAll()
        val script = tmp.resolve("bin").createDirectories().resolve("maestro")
        script.writeText("#!/bin/sh\necho $$ > \"$(dirname \"$0\")/principal.pid\"\nexec sleep 300\n")
        script.toFile().setExecutable(true)
        val flow = tmp.resolve("flows").createDirectories().resolve("uno.yaml").also { it.writeText("appId: com.empresa.app\n---\n- launchApp\n") }
        val pid = tmp.resolve("bin/principal.pid")

        val running = thread {
            MaestroCli(script).test(
                MaestroTest(
                    flow, "emulator-5554", emptyMap(), tmp.resolve("report.html"), tmp.resolve("out").createDirectories(),
                    tmp.resolve("session"), tmp.resolve("console.txt"), reinstallDriver = true, timeout = 60.seconds,
                ),
            )
        }
        val deadline = System.nanoTime() + 5_000_000_000L
        while ((!pid.exists() || pid.readText().isBlank()) && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(alive(pid))

        // Lo que corre el cierre de la JVM con un kill <pid>, que no le llega a Maestro.
        Cleanup.runAll()

        assertFalse(alive(pid))
        running.join(5_000)
        assertFalse(running.isAlive)
    }

    @Test
    fun `si testigo ya se esta cerrando no abre otro Maestro`() {
        Cleanup.runAll()
        val opened = tmp.resolve("bin/principal.pid")
        Cleanup.closing = true
        val running = thread { hung("echo $$ > \"$(dirname \"$0\")/principal.pid\"", 1.seconds) }
        try {
            Thread.sleep(500)
            assertFalse(opened.exists(), "la limpieza ya pasó: nadie lo cerraría")
        } finally {
            Cleanup.closing = false
            running.join(10_000)
        }
        assertTrue(opened.exists())
    }

    private fun hung(script: String, grace: Duration): MaestroOutcome {
        val maestro = tmp.resolve("bin").createDirectories().resolve("maestro")
        maestro.writeText("#!/bin/sh\n$script\n")
        maestro.toFile().setExecutable(true)
        val flow = tmp.resolve("flows").createDirectories().resolve("uno.yaml").also { it.writeText("appId: com.empresa.app\n---\n- launchApp\n") }
        return MaestroCli(maestro, closeGrace = grace).test(
            MaestroTest(
                flow, "emulator-5554", emptyMap(), tmp.resolve("report.html"), tmp.resolve("out").createDirectories(),
                tmp.resolve("session"), tmp.resolve("console.txt"), reinstallDriver = true, timeout = 1.seconds,
            ),
        )
    }

    @Test
    fun `al agotarse el tiempo le pide a Maestro que se cierre, para que suelte el dispositivo`() {
        val outcome = hung("trap 'touch \"$(dirname \"$0\")/cerrado\"; exit 143' TERM\nwhile :; do sleep 0.1; done", grace = 5.seconds)

        assertTrue(outcome.timedOut)
        assertFalse(outcome.forced)
        assertTrue(tmp.resolve("bin/cerrado").exists(), "Maestro borra su sesión del dispositivo al cerrarse")
    }

    @Test
    fun `si no se cierra a tiempo lo mata y lo dice`() {
        val outcome = hung("trap '' TERM\necho $$ > \"$(dirname \"$0\")/principal.pid\"\nwhile :; do sleep 0.1; done", grace = 500.milliseconds)

        assertTrue(outcome.forced)
        assertFalse(alive(tmp.resolve("bin/principal.pid")))
    }
}
