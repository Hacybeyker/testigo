package testigo.maestro

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Una corrida que murió con `kill -9` deja a Maestro corriendo: la siguiente lo cierra. */
@DisabledOnOs(OS.WINDOWS)
class StaleMaestroTest {

    @TempDir
    lateinit var tmp: Path

    private val orphan = ProcessBuilder("sleep", "60").start()
    private val deleted = mutableListOf<String>()
    private val state get() = StaleMaestro.of(tmp, "emulator-5554", home = tmp) { deleted.add(it) }
    private val folder get() = tmp.resolve("maestro-emulator-5554")

    @AfterEach
    fun kill() {
        orphan.destroyForcibly()
    }

    /** Anota [orphan] como lo haría una corrida cuyo dueño ya no existe. */
    private fun leftBehind(edit: (String) -> String = { it }): Path {
        val work = tmp.resolve("testigo-maestro-123").createDirectories()
        work.resolve("console.txt").writeText("PASSWORD sin sanitizar")
        tmp.resolve(".testigo-video-1-login.yaml").writeText("appId: a")
        state.record(orphan.toHandle(), work, "/sdcard/testigo-video-1a2b3c4d", tmp.resolve(".testigo-video-1-login.yaml"))
        val dead = ProcessBuilder("true").start().also { it.waitFor() }.pid()
        val file = folder.listDirectoryEntries().single()
        file.writeText(edit(file.readText().replace(Regex("owner=\\d+"), "owner=$dead")))
        return work
    }

    @Test
    fun `si adb no contesta al borrar el video, lo dice y queda anotado para la siguiente`() {
        leftBehind()

        val notes = StaleMaestro.of(tmp, "emulator-5554", home = tmp) { null }.close().notes
        assertTrue(notes.any { "no pude borrar del dispositivo el video" in it }, notes.toString())
        assertEquals(1, folder.listDirectoryEntries().size)

        assertTrue(state.close().notes.any { "borré del dispositivo el video" in it })
        assertEquals(listOf("/sdcard/testigo-video-1a2b3c4d"), deleted)
        assertEquals(0, folder.listDirectoryEntries().size)
    }

    @Test
    fun `cierra el Maestro que quedo sin dueño y borra lo que habia sin sanitizar`() {
        val work = leftBehind()

        val closed = state.close()

        assertFalse(orphan.isAlive)
        assertFalse(closed.forced)
        assertTrue(closed.notes.first().contains("pid ${orphan.pid()}"), closed.notes.toString())
        assertEquals("borré del dispositivo el video que dejó una corrida anterior", closed.notes.last())
        assertEquals(listOf("/sdcard/testigo-video-1a2b3c4d"), deleted)
        assertFalse(work.exists())
        assertFalse(tmp.resolve(".testigo-video-1-login.yaml").exists())
        assertEquals(emptyList<Path>(), folder.listDirectoryEntries())
        assertEquals(emptyList<String>(), state.close().notes, "la segunda vez no hay nada")
    }

    @Test
    fun `si Maestro murio con su corrida, espera solo mientras su sesion siga anotada en este dispositivo`() {
        fun session(serial: String, ageMs: Long) = tmp.resolve(".maestro").createDirectories().resolve("sessions")
            .writeText("ANDROID_${serial}_5fdf6c8d-f3b7=${System.currentTimeMillis() - ageMs}\n")
        orphan.destroyForcibly().waitFor()

        for ((serial, age, held) in listOf(Triple("emulator-5554", 3_000L, true), Triple("emulator-5554", 60_000L, false), Triple("emulator-5556", 3_000L, false))) {
            leftBehind()
            session(serial, age)
            assertEquals(held, state.close().forced, "$serial hace $age ms")
        }
        session("emulator-5554", 0)
        assertFalse(state.close().forced, "sin una corrida que haya muerto, no se espera")
    }

    @Test
    fun `deja la barra del puntero como la habia encontrado una corrida que murio al final de un video`() {
        val restored = mutableListOf<String>()
        fun state(answers: Boolean = true) = StaleMaestro.of(tmp, "emulator-5554", home = tmp, restorePointer = { restored += it; answers })
        state().pointer("0")
        val file = folder.listDirectoryEntries().single()

        assertEquals(emptyList<String>(), state().close().notes)
        assertEquals(emptyList<String>(), restored, "la de una corrida en marcha no se toca")

        val dead = ProcessBuilder("true").start().also { it.waitFor() }.pid()
        file.writeText(file.readText().replace(Regex("owner=\\d+"), "owner=$dead"))
        assertTrue("Ubicación del puntero" in state(answers = false).close().notes.single())
        assertEquals(emptyList<String>(), state().close().notes)
        assertEquals(listOf("0", "0"), restored)
        assertEquals(emptyList<Path>(), folder.listDirectoryEntries())

        state().pointer("1")
        state().pointer(null)
        assertEquals(emptyList<Path>(), folder.listDirectoryEntries())
    }

    @Test
    fun `no toca el de una corrida en marcha`() {
        state.record(orphan.toHandle(), tmp.resolve("testigo-maestro-123").createDirectories())

        assertEquals(emptyList<String>(), state.close().notes)
        assertTrue(orphan.isAlive)
        assertEquals(emptyList<String>(), deleted)
        state.clear()
        assertEquals(emptyList<Path>(), folder.listDirectoryEntries())
    }

    @Test
    fun `un pid que ahora es de otro proceso no se cierra, ni se borra una carpeta que no es de testigo`() {
        val other = tmp.resolve("documentos").createDirectories()
        leftBehind { text -> text.replace(Regex("maestroStart=\\d+"), "maestroStart=1000").replace(Regex("work=.*"), "work=$other") }

        val closed = state.close()

        assertTrue(closed.notes.none { "pid" in it }, closed.notes.toString())
        assertTrue(orphan.isAlive)
        assertTrue(other.exists())
    }
}
