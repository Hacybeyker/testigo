package testigo.logs

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import testigo.TestigoException
import testigo.maestro.FlowExecutor
import testigo.maestro.FlowFile
import testigo.maestro.FlowHeader
import testigo.maestro.MaestroCli
import testigo.process.Cleanup
import testigo.process.CommandResult
import testigo.process.CommandRunner
import testigo.redact.RedactRules
import testigo.redact.Redactor
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.time.Duration

/**
 * Lo que pasa con el dispositivo cuando una corrida muere a la mitad de una captura de logcat: el buffer agrandado y el
 * `adb logcat` abierto no deben quedar ahí, ni confundir a la corrida siguiente.
 */
@DisabledOnOs(OS.WINDOWS)
class LogCaptureRecoveryTest {

    @TempDir
    lateinit var tmp: Path

    private val original = mapOf("main" to "256K", "system" to "256K", "crash" to "256K")
    private val processes = mutableListOf<Process>()
    private val store get() = CaptureStore(tmp.resolve("run/logcat-NJ4"))

    @AfterEach
    fun cleanUp() {
        Cleanup.runAll()
        processes.forEach { it.destroyForcibly() }
    }

    /** logd simulado: `logcat -g` dice el tamaño de cada buffer y `logcat -G` lo cambia. */
    private class FakeLogd(initial: Map<String, String>) : CommandRunner {
        val sizes = initial.toMutableMap()
        val commands = mutableListOf<List<String>>()

        /** adb contesta a `logcat -G` con un error. */
        var failsOnSet = false

        /** Ctrl+C mata a adb cuando el dispositivo ya cambió. */
        var killedOnSet = false

        /** adb no contesta a `logcat -G`: lanza como lo hace `ProcessCommandRunner` al agotar el tiempo. */
        var unreachableOnSet = false

        override fun run(command: List<String>, timeout: Duration): CommandResult {
            commands += command
            val args = command.drop(3)
            return when {
                "-g" in args -> CommandResult(
                    0,
                    sizes.entries.joinToString("\n") { (name, size) ->
                        "$name: ring buffer is ${size.dropLast(1)} ${size.last()}iB (0 B consumed), max entry is 5120 B, max payload is 4068 B"
                    },
                    "",
                )
                "-G" in args -> {
                    if (unreachableOnSet) throw TestigoException("adb no terminó en 15s.")
                    if (failsOnSet) return CommandResult(1, "", "adb: device 'NJ4' not found")
                    val names = args.zipWithNext().filter { it.first == "-b" }.map { it.second }.ifEmpty { sizes.keys.toList() }
                    names.forEach { sizes[it] = args.last() }
                    if (killedOnSet) return CommandResult(130, "", "")
                    CommandResult(0, "", "")
                }
                else -> CommandResult(0, "", "")
            }
        }

        fun enlarged() = sizes.replaceAll { _, _ -> "16M" }
    }

    /**
     * Un proceso que se hace pasar por `adb -s <serial> logcat`: tiene esos argumentos en su línea de comando. Espera con el
     * `read` del propio shell, sin lanzar un hijo que quedaría huérfano al matarlo; si la prueba termina, su stdin se cierra
     * y sale solo.
     */
    private fun fakeLogcat(serial: String = "NJ4"): Process =
        ProcessBuilder("sh", "-c", "read x", "adb", "-s", serial, "logcat").start().also { process ->
            processes += process
            // Recién lanzado, el sistema todavía muestra los argumentos del proceso que lo creó.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (process.info().arguments().orElse(emptyArray()).lastOrNull() != "logcat" && System.nanoTime() < deadline) Thread.sleep(10)
        }

    private fun sleeper(): Process = ProcessBuilder("sleep", "60").start().also { processes += it }

    private fun startOf(process: Process): Long = Identity.startOf(process.toHandle())!!

    /** La anotación de una corrida cuyo dueño es [owner], con la hora de arranque real de cada proceso. */
    private fun recordOf(owner: Long, ownerStart: Long?, logcat: Process? = null, buffers: Map<String, String> = emptyMap()) =
        CaptureRecord(ownerPid = owner, ownerStart = ownerStart, logcatPid = logcat?.pid(), logcatStart = logcat?.let { startOf(it) }, buffers = buffers)

    /** El pid del dueño muerto: ningún sistema operativo llega a asignar un pid tan alto. */
    private val deadOwner = 2147483000L

    /** Una captura sobre NJ4; `raws` recoge dónde escribe el logcat crudo. */
    private fun capture(logd: CommandRunner, raws: MutableList<Path> = mutableListOf(), launched: MutableList<Process> = mutableListOf()) =
        LogCapture(
            adb = Path.of("/sdk/platform-tools/adb"),
            serial = "NJ4",
            packageName = "com.empresa.app",
            uid = 10234,
            sdk = 33,
            runner = logd,
            stateDir = tmp.resolve("run"),
            startProcess = { _, output ->
                raws.add(output) // `+=` agregaría las partes de la ruta: un Path también es Iterable<Path>
                output.writeText("10-16 15:10:00.000  5555  5555 I MiApp: hola\n")
                fakeLogcat().also { launched += it }
            },
        )

    private fun records() = store.entries().map { it.first.fileName.toString() }

    @Test
    fun `si Maestro lanza una excepcion devuelve los buffers, cierra logcat y borra lo que dejo`() {
        val logd = FakeLogd(original)
        val raws = mutableListOf<Path>()
        val launched = mutableListOf<Process>()
        val flowPath = tmp.resolve("flows").createDirectories().resolve("uno.yaml").also { it.writeText("appId: com.empresa.app\n---\n- launchApp\n") }
        val flow = FlowFile(flowPath, FlowHeader(appId = "com.empresa.app", name = null))
        // Un maestro que no existe: no es un flow fallido, y la corrida no llega a finish().
        val executor = FlowExecutor(MaestroCli(tmp.resolve("no-hay-maestro")), logs = { capture(logd, raws, launched) })

        val result = executor.run(listOf(flow), "NJ4", emptyMap(), tmp.resolve("evidence"), "com.empresa.app")

        assertTrue(result.aborted!!.startsWith("No se pudo ejecutar Maestro"), result.aborted)

        assertEquals(original, logd.sizes, "los buffers vuelven a como estaban: la corrida no llegó a finish()")
        assertTrue(launched.single().waitFor(5, TimeUnit.SECONDS), "el adb logcat se cerró")
        assertFalse(raws.single().exists(), "el logcat crudo no queda en /tmp")
        assertEquals(emptyList<String>(), records(), "no queda nada anotado")
    }

    @Test
    fun `con Ctrl+C devuelve los buffers, cierra logcat y borra lo que dejo`() {
        val logd = FakeLogd(original)
        val raws = mutableListOf<Path>()
        val launched = mutableListOf<Process>()
        val capture = capture(logd, raws, launched)

        capture.start(tmp)
        assertEquals(setOf("16M"), logd.sizes.values.toSet(), "durante el flow los buffers están agrandados")
        assertEquals(1, records().size, "y la corrida lo tiene anotado")

        Cleanup.runAll() // lo que corre el shutdown hook de la JVM al cortar con Ctrl+C

        assertEquals(original, logd.sizes)
        assertTrue(launched.single().waitFor(5, TimeUnit.SECONDS), "el adb logcat se cerró")
        assertFalse(raws.single().exists())
        assertEquals(emptyList<String>(), records())
    }

    @Test
    fun `una corrida que murio sin limpiar no deja el buffer en 16M como tamano original de la siguiente`() {
        val logd = FakeLogd(original)
        val rawOfFirst = mutableListOf<Path>()
        val first = capture(logd, rawOfFirst)
        first.start(tmp)
        Cleanup.unregister(first) // kill -9: ningún shutdown hook corre
        val record = store.entries().single().second!!
        store.delete(store.file(ProcessHandle.current().pid()))
        store.write(store.file(deadOwner), record.copy(ownerPid = deadOwner)) // el dueño ya no existe
        assertEquals(setOf("16M"), logd.sizes.values.toSet())

        val second = capture(logd)
        second.start(tmp)
        second.finish(tmp, Redactor(RedactRules.NONE))

        assertEquals(original, logd.sizes, "la segunda corrida devolvió los 256 KiB de verdad, no los 16M que encontró")
        assertFalse(rawOfFirst.single().exists(), "y borró el logcat crudo que dejó la primera")
        assertEquals(emptyList<String>(), records())
    }

    @Test
    fun `cierra una captura vieja cuya corrida ya no existe`() {
        val stale = fakeLogcat()
        store.write(store.file(deadOwner), recordOf(deadOwner, null, stale))
        val capture = capture(FakeLogd(original))

        capture.start(tmp)
        val outcome = capture.finish(tmp, Redactor(RedactRules.NONE))

        assertTrue(stale.waitFor(5, TimeUnit.SECONDS), "la captura vieja se cerró")
        assertTrue(outcome.note!!.contains("captura de logcat de una corrida anterior"), outcome.note)
        assertEquals(emptyList<String>(), records(), "al terminar no queda nada")
    }

    @Test
    fun `borra el logcat crudo que dejo una corrida muerta, y solo si tiene el nombre de los que crea testigo`() {
        val raw = tmp.resolve("testigo-logcat-123.txt").also { it.writeText("10-16 15:10:00.000  5555  5555 I MiApp: login con Secreto123") }
        val other = tmp.resolve("importante.txt").also { it.writeText("no es del runner") }
        store.write(store.file(deadOwner), CaptureRecord(ownerPid = deadOwner, rawFile = raw.toString()))
        store.write(store.file(deadOwner - 1), CaptureRecord(ownerPid = deadOwner - 1, rawFile = other.toString()))

        StaleCapture.close(store, "NJ4") { true }

        assertFalse(raw.exists(), "el logcat sin sanitizar de la corrida muerta no se queda en /tmp")
        assertTrue(other.exists(), "una anotación no puede hacer que se borre cualquier archivo")
    }

    @Test
    fun `no toca la captura de otra corrida que sigue viva`() {
        val live = fakeLogcat()
        val me = ProcessHandle.current()
        val liveFile = store.file(me.pid())
        store.write(liveFile, recordOf(me.pid(), Identity.startOf(me), live)) // el dueño (esta JVM) está vivo

        assertEquals(emptyList<String>(), StaleCapture.close(store, "NJ4") { true })

        assertTrue(live.isAlive, "es de una corrida en marcha")
        assertTrue(liveFile.exists(), "y su anotación sigue ahí")
        assertEquals(emptyList<String>(), StaleCapture.close(CaptureStore(tmp.resolve("no-existe")), "NJ4") { true })
    }

    @Test
    fun `si el pid de la captura ya es de otro proceso no lo cierra, aunque sea un adb logcat de otra hora`() {
        val reused = fakeLogcat() // un adb -s NJ4 logcat de verdad, pero no el que anotó la corrida muerta
        val deadFile = store.file(deadOwner)
        store.write(deadFile, recordOf(deadOwner, null, reused).copy(logcatStart = startOf(reused) - 3_600_000))

        assertEquals(emptyList<String>(), StaleCapture.close(store, "NJ4") { true })

        assertTrue(reused.isAlive, "arrancó una hora después de lo anotado: el pid se reusó")
        assertFalse(deadFile.exists(), "la anotación vieja sí se borra")
    }

    @Test
    fun `sin la hora de arranque anotada no cierra nada`() {
        val logcat = fakeLogcat()
        store.write(store.file(deadOwner), recordOf(deadOwner, null, logcat).copy(logcatStart = null))

        assertEquals(emptyList<String>(), StaleCapture.close(store, "NJ4") { true })

        assertTrue(logcat.isAlive, "no se puede saber que es el mismo proceso: se deja")
    }

    @Test
    fun `no cierra el adb logcat de otro dispositivo`() {
        val other = fakeLogcat("OTRO")
        store.write(store.file(deadOwner), recordOf(deadOwner, null, other))

        assertEquals(emptyList<String>(), StaleCapture.close(store, "NJ4") { true })

        assertTrue(other.isAlive, "es el logcat de OTRO, aunque el pid y la hora calcen")
    }

    @Test
    fun `no cierra un tail de logcat txt ni un proceso que no es adb logcat`() {
        val log = tmp.resolve("logcat.txt").also { it.writeText("") }
        val tail = ProcessBuilder("tail", "-f", log.toString()).start().also { processes += it }
        val unrelated = sleeper()
        store.write(store.file(deadOwner), recordOf(deadOwner, null, tail))
        store.write(store.file(deadOwner - 1), recordOf(deadOwner - 1, null, unrelated))

        assertEquals(emptyList<String>(), StaleCapture.close(store, "NJ4") { true })

        assertTrue(tail.isAlive, "tail -f logcat.txt tiene \"logcat\" en su línea de comando, pero no es un adb logcat")
        assertTrue(unrelated.isAlive)
    }

    @Test
    fun `un dueno cuyo pid ahora es de otro proceso ya no existe, y uno que arranco a la misma hora sigue vivo`() {
        val owner = sleeper() // el pid está vivo, pero lo tiene un proceso que arrancó mucho después de la corrida anotada
        val orphan = fakeLogcat()
        store.write(store.file(owner.pid()), recordOf(owner.pid(), startOf(owner) - 3_600_000, orphan))
        // Falló una vez en una corrida completa y no se pudo repetir: los datos del proceso, para saber por qué si vuelve a pasar.
        val facts = Identity.facts(orphan.toHandle())
        assertEquals(1, StaleCapture.close(store, "NJ4") { true }.size, "su dueño de verdad ya no existe: cierra el logcat. ${store.entries()} $facts")
        assertTrue(orphan.waitFor(5, TimeUnit.SECONDS))

        val stillOrphan = fakeLogcat()
        store.write(store.file(owner.pid()), recordOf(owner.pid(), startOf(owner), stillOrphan))
        assertEquals(emptyList<String>(), StaleCapture.close(store, "NJ4") { true }, "este dueño sí es el que arrancó a esa hora")
        assertTrue(stillOrphan.isAlive)
    }

    @Test
    fun `dos corridas sobre el mismo dispositivo no se pisan, y la segunda no devuelve los buffers mientras la primera sigue`() {
        val logd = FakeLogd(original)
        val ownerA = sleeper() // otra corrida de testigo, viva
        val logcatA = fakeLogcat()
        val fileA = store.file(ownerA.pid())
        store.write(fileA, recordOf(ownerA.pid(), startOf(ownerA), logcatA, original))
        logd.enlarged() // A ya agrandó los buffers

        val b = capture(logd)
        b.start(tmp)
        assertTrue(fileA.exists(), "B no borra la anotación de A al empezar")
        assertTrue(logcatA.isAlive, "ni cierra su logcat")
        assertFalse(logd.commands.any { "-g" in it.drop(3) }, "lo que dice logcat -g ya no es lo original: B toma lo que anotó A")
        b.finish(tmp, Redactor(RedactRules.NONE))

        assertTrue(fileA.exists(), "B no borra la anotación de A al terminar")
        assertTrue(logcatA.isAlive)
        assertEquals(setOf("16M"), logd.sizes.values.toSet(), "A sigue necesitando los buffers agrandados")
        assertEquals(listOf(fileA.fileName.toString()), records(), "B solo borró la suya")
    }

    @Test
    fun `la ultima corrida en salir devuelve los buffers, con el tamano original que anoto la primera`() {
        val logd = FakeLogd(original)
        val ownerA = sleeper()
        store.write(store.file(ownerA.pid()), recordOf(ownerA.pid(), startOf(ownerA), fakeLogcat(), original))
        logd.enlarged()
        val b = capture(logd)
        b.start(tmp)

        ownerA.destroyForcibly() // A termina antes que B
        ownerA.waitFor()
        b.finish(tmp, Redactor(RedactRules.NONE))

        assertEquals(original, logd.sizes, "B era la última: devuelve los 256 KiB, no los 16M que veía")
    }

    @Test
    fun `dos corridas que terminan a la vez devuelven los buffers, y tambien si la otra no los tiene anotados`() {
        val other = sleeper()
        for (record in listOf(recordOf(other.pid(), startOf(other), buffers = original).copy(leaving = true), recordOf(other.pid(), startOf(other)))) {
            val logd = FakeLogd(original)
            store.write(store.file(other.pid()), record)
            val capture = capture(logd)
            capture.start(tmp)
            assertEquals("16M", logd.sizes["main"])

            capture.finish(tmp, Redactor(RedactRules.NONE))

            assertEquals(original, logd.sizes, "$record")
            assertEquals(listOf("${other.pid()}.capture"), records())
        }
    }

    @Test
    fun `antes de devolver los buffers anota que se va`() {
        val leaving = mutableListOf<Boolean>()
        val logd = object : CommandRunner {
            val inner = FakeLogd(original)
            override fun run(command: List<String>, timeout: Duration): CommandResult {
                if ("-b" in command && "-G" in command) leaving += store.entries().single().second!!.leaving
                return inner.run(command, timeout)
            }
        }
        capture(logd).also { it.start(tmp) }.finish(tmp, Redactor(RedactRules.NONE))

        assertEquals(listOf(true), leaving)
    }

    @Test
    fun `si otra corrida agranda los buffers mientras se leen, vale lo que ella anoto`() {
        val other = sleeper()
        val logd = object : CommandRunner {
            val inner = FakeLogd(original)
            override fun run(command: List<String>, timeout: Duration): CommandResult {
                if ("-g" in command.drop(3) && records().isEmpty()) {
                    store.write(store.file(other.pid()), recordOf(other.pid(), startOf(other), buffers = original))
                    inner.enlarged()
                }
                return inner.run(command, timeout)
            }
        }
        capture(logd).start(tmp)

        assertEquals(listOf(original, original), store.entries().map { it.second!!.buffers })
    }

    @Test
    fun `lo anotado se conserva si la corrida viva no sabe devolverlo, y vale lo mas viejo`() {
        val logd = FakeLogd(original).also { it.enlarged() }
        val other = sleeper()
        store.write(store.file(other.pid()), recordOf(other.pid(), startOf(other)))
        store.write(store.file(deadOwner), recordOf(deadOwner, null, buffers = original))
        java.nio.file.Files.setLastModifiedTime(store.file(deadOwner), java.nio.file.attribute.FileTime.fromMillis(1_000))
        capture(logd).closeStale()
        assertEquals(2, records().size, "nadie más sabe cómo estaban")

        store.write(store.file(other.pid()), recordOf(other.pid(), startOf(other), buffers = logd.sizes.toMap()))
        assertEquals(original, store.recordedBuffers())
    }

    @Test
    fun `si adb no contesta al devolver los buffers lo avisa, lo deja anotado y la siguiente lo devuelve`() {
        val logd = FakeLogd(original)
        val first = capture(logd)
        first.start(tmp)

        logd.unreachableOnSet = true
        val outcome = first.finish(tmp, Redactor(RedactRules.NONE))
        assertTrue(outcome.note!!.contains("no pude devolver los buffers"), outcome.note)
        assertEquals(1, records().size, "queda anotado cómo estaban")
        assertEquals(null, store.entries().single().second!!.logcatPid, "pero ya no apunta a un adb logcat que terminó: el pid podría reusarse")
        logd.unreachableOnSet = false

        val second = capture(logd)
        second.start(tmp)
        second.finish(tmp, Redactor(RedactRules.NONE))

        assertEquals(original, logd.sizes, "la siguiente no toma los 16M por originales")
        assertEquals(emptyList<String>(), records())
    }

    @Test
    fun `un error de adb al devolver los buffers tambien queda anotado, y lo arregla una corrida sin logs`() {
        val logd = FakeLogd(original)
        val first = capture(logd)
        first.start(tmp)
        logd.failsOnSet = true
        assertTrue(first.finish(tmp, Redactor(RedactRules.NONE)).note!!.contains("no pude devolver los buffers"))
        logd.failsOnSet = false
        assertEquals(1, records().size)

        // Lo que hace `testigo run` al empezar, también sin --logs.
        val dead = store.entries().single().let { (file, record) -> file to record!!.copy(ownerPid = deadOwner) }
        store.write(dead.first, dead.second)
        capture(logd).closeStale()

        assertEquals(original, logd.sizes)
        assertEquals(emptyList<String>(), records())
    }

    @Test
    fun `si adb falla dos corridas seguidas no se pierde el tamano original`() {
        val logd = FakeLogd(original)
        capture(logd).start(tmp)
        val (file, record) = store.entries().single()
        store.delete(file)
        Cleanup.runAll()
        logd.enlarged()
        // La primera murió sin devolverlos, y adb sigue sin aceptar el cambio cuando empieza la segunda.
        store.write(store.file(deadOwner), record!!.copy(ownerPid = deadOwner))
        logd.failsOnSet = true
        val second = capture(logd)
        second.closeStale()
        second.start(tmp)
        assertTrue(second.finish(tmp, Redactor(RedactRules.NONE)).note!!.contains("no pude devolver los buffers"))
        assertTrue(store.entries().all { it.second!!.buffers == original }, store.entries().toString())

        logd.failsOnSet = false
        store.entries().forEach { (entry, left) -> store.write(entry, left!!.copy(ownerPid = deadOwner)) }
        capture(logd).closeStale()
        assertEquals(original, logd.sizes)
        assertEquals(emptyList<String>(), records())
    }

    @Test
    fun `una senal justo al agrandar los buffers no los da por no cambiados`() {
        val logd = FakeLogd(original).also { it.killedOnSet = true }
        val capture = capture(logd)
        capture.start(tmp)
        logd.killedOnSet = false

        capture.abort()

        assertEquals(original, logd.sizes)
        assertEquals(emptyList<String>(), records())
    }

    @Test
    fun `una senal mientras se prepara no deja un adb logcat que nadie cierre`() {
        val logd = object : CommandRunner {
            val inner = FakeLogd(original)
            override fun run(command: List<String>, timeout: Duration): CommandResult {
                if ("-c" in command.drop(3)) {
                    Cleanup.closing = true
                    Cleanup.runAll()
                }
                return inner.run(command, timeout)
            }
        }
        val launched = java.util.concurrent.CopyOnWriteArrayList<Process>()
        val capture = capture(logd, launched = launched)
        val run = kotlin.concurrent.thread { capture.start(tmp) }
        try {
            Thread.sleep(500)
            assertEquals(0, launched.size, "la limpieza ya pasó: ese proceso quedaría para siempre")
            assertEquals(original, logd.inner.sizes)
            assertEquals(emptyList<String>(), records())
        } finally {
            Cleanup.closing = false
            run.join(15_000)
            capture.abort()
        }
    }

    @Test
    fun `si falla el arranque de la captura tambien devuelve los buffers`() {
        val logd = object : CommandRunner {
            val inner = FakeLogd(original)
            override fun run(command: List<String>, timeout: Duration): CommandResult {
                if ("-c" in command.drop(3)) throw TestigoException("adb no terminó en 30s.")
                return inner.run(command, timeout)
            }
        }
        val capture = capture(logd)

        assertThrows(TestigoException::class.java) { capture.start(tmp) }

        assertEquals(original, logd.inner.sizes, "logcat -c falló después de agrandar los buffers")
        assertEquals(emptyList<String>(), records())
    }
}
