package testigo.process

import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import kotlin.concurrent.thread
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.time.Duration
import testigo.maestro.FlowFile
import testigo.maestro.FlowHeader
import testigo.video.Recorder
import testigo.video.VideoSession
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class CleanupTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `al cortarse ejecuta lo pendiente de lo ultimo a lo primero, aunque una accion falle`() {
        Cleanup.runAll()
        val order = mutableListOf<String>()
        Cleanup.register("a") { order += "a" }
        Cleanup.register("b") { error("falla") }
        Cleanup.register("c") { order += "c" }
        Cleanup.register("d") { order += "d" }
        Cleanup.unregister("d")

        Cleanup.runAll()

        assertEquals(listOf("c", "a"), order)
        assertEquals(0, Cleanup.pending())
    }

    @Test
    fun `lo que no puede quedar a la mitad termina antes de limpiar`() {
        Cleanup.runAll()
        val order = CopyOnWriteArrayList<String>()
        Cleanup.register("work") { order.add("limpieza") }
        val started = CountDownLatch(1)
        val change = thread {
            Cleanup.uninterrupted {
                started.countDown()
                Thread.sleep(200)
                order.add("cambio")
            }
        }
        started.await()

        Cleanup.runAll()

        change.join()
        assertEquals(listOf("cambio", "limpieza"), order)
    }

    private class IdleRecorder : Recorder {
        override fun start() = Unit

        override fun stop() = Unit

        override fun pull(dir: Path): List<Path> = emptyList()
    }

    @Test
    fun `si la corrida se corta, el wrapper de video no queda junto al flow`() {
        Cleanup.runAll()
        val flow = tmp.resolve("flows").createDirectories().resolve("home.yaml").also { it.writeText("appId: com.empresa.app\n---\n- launchApp\n") }
        val session = VideoSession(IdleRecorder(), FlowFile(flow, FlowHeader(appId = "com.empresa.app")), "com.empresa.app")
        assertTrue(session.wrapper!!.exists())

        Cleanup.runAll()

        assertFalse(session.wrapper!!.exists(), "Ctrl+C a mitad del flow")
    }

    @Test
    fun `al terminar bien no queda nada pendiente`() {
        Cleanup.runAll()
        val flow = tmp.resolve("flows").createDirectories().resolve("home.yaml").also { it.writeText("appId: com.empresa.app\n---\n- launchApp\n") }

        VideoSession(IdleRecorder(), FlowFile(flow, FlowHeader()), "com.empresa.app").close()

        assertEquals(0, Cleanup.pending())
    }

    @Test
    fun `si ya se esta cerrando no abre un proceso, y el hilo de la corrida espera`() {
        Cleanup.runAll()
        val opened = CopyOnWriteArrayList<Process>()
        Cleanup.closing = true
        val run = try {
            thread { Cleanup.start({ ProcessBuilder("sleep", "60").start().also { opened += it } }) { it.destroyForcibly() } }.also {
                Thread.sleep(300)
                assertEquals(0, opened.size, "nadie lo cerraría")
            }
        } finally {
            Cleanup.closing = false
        }
        run.join(5_000)
        assertEquals(1, opened.size)

        Cleanup.runAll()

        assertTrue(opened.single().waitFor(5, java.util.concurrent.TimeUnit.SECONDS), "queda registrado al abrirse")
    }

    @Test
    fun `una accion puede esperar a un hilo que todavia registra o quita algo, y lo registrado tarde tambien se deshace`() {
        Cleanup.runAll()
        val order = CopyOnWriteArrayList<String>()
        // Como el video: cerrar la grabación registra un ajuste del dispositivo mientras la limpieza espera a que termine.
        Cleanup.register("grabador") {
            val closing = thread {
                Cleanup.register("tarde") { order += "tarde" }
                Cleanup.register("bien") { order += "bien" }
                Cleanup.unregister("bien")
            }
            closing.join()
            order += "grabador"
        }

        assertTimeoutPreemptively(Duration.ofSeconds(10)) { Cleanup.runAll() }

        assertEquals(listOf("grabador", "tarde"), order)
        assertEquals(0, Cleanup.pending())
    }

    @Test
    fun `al cerrarse primero guarda lo que ya corrio, y despues deshace lo que siga pendiente`() {
        Cleanup.runAll()
        val order = CopyOnWriteArrayList<String>()
        Cleanup.register("flow") { order += "deshacer el flow" }
        Cleanup.register("app") { order += "deshacer la app" }
        val ready = CountDownLatch(1)
        val run = thread {
            Cleanup.watch()
            Cleanup.saving = true
            ready.countDown()
            // Lo que hace la corrida cuando Maestro termina por el cierre: guarda lo del flow y se detiene.
            while (!Cleanup.closing) Thread.sleep(5)
            Thread.sleep(100)
            order += "guardar"
            Cleanup.unregister("flow")
            Cleanup.saving = false
            Cleanup.stopIfClosing()
        }
        Cleanup.beforeClosing { order += if (Cleanup.awaitRun(10.seconds)) "resumen" else "no llegó" }
        try {
            ready.await()
            assertTimeoutPreemptively(Duration.ofSeconds(20)) { Cleanup.close() }
        } finally {
            Cleanup.closing = false
            Cleanup.beforeClosing(null)
        }
        run.join(5_000)

        assertEquals(listOf("guardar", "resumen", "deshacer la app"), order)
    }

    @Test
    fun `si lo que hay que guardar no termina a tiempo, el cierre sigue`() {
        Cleanup.runAll()
        Cleanup.watch()

        assertFalse(Cleanup.awaitRun(50.milliseconds))
    }
}
