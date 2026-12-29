package testigo.logs

import testigo.TestigoException
import testigo.process.Cleanup
import testigo.process.CommandResult
import testigo.process.CommandRunner
import testigo.redact.RedactRules
import testigo.redact.Redactor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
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

class LogCaptureTest {

    @TempDir
    lateinit var tmp: Path

    /** Buffer de crashes con un crash de otra app y uno de la nuestra. */
    private val crashBuffer = """
        --------- beginning of crash
        10-16 15:10:01.100  4321  4321 E AndroidRuntime: FATAL EXCEPTION: main
        10-16 15:10:01.100  4321  4321 E AndroidRuntime: Process: com.otra.app, PID: 4321
        10-16 15:10:01.100  4321  4321 E AndroidRuntime: java.lang.NullPointerException: otra app
        10-16 15:10:05.200  5555  5555 E AndroidRuntime: FATAL EXCEPTION: main
        10-16 15:10:05.200  5555  5555 E AndroidRuntime: Process: com.empresa.app, PID: 5555
        10-16 15:10:05.200  5555  5555 E AndroidRuntime: android.app.RemoteServiceException${'$'}CrashedByAdbException: shell-induced crash
        10-16 15:10:05.200  5555  5555 E AndroidRuntime: 	at android.app.ActivityThread.throwRemoteServiceException(ActivityThread.java:2111)
    """.trimIndent()

    @Test
    fun `del buffer de crashes toma solo el crash de la app`() {
        val crash = CrashLog.extract(crashBuffer, "com.empresa.app")!!

        assertEquals(4, crash.lines().size, crash)
        assertFalse(crash.contains("com.otra.app"), crash)
        assertEquals(
            "android.app.RemoteServiceException\$CrashedByAdbException: shell-induced crash",
            CrashLog.summary(crash),
        )
        assertNull(CrashLog.extract(crashBuffer, "com.sin.crash"))
    }

    @Test
    fun `reconoce un crash nativo`() {
        val buffer = """
            10-16 15:20:00.000  7777  7777 F DEBUG   : pid: 6666, tid: 6666, name: empresa.app  >>> com.empresa.app <<<
            10-16 15:20:00.000  7777  7777 F DEBUG   : signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0
        """.trimIndent()

        assertEquals("signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0", CrashLog.summary(CrashLog.extract(buffer, "com.empresa.app")!!))
    }

    private fun java(pid: Int, process: String, vararg trace: String) =
        (listOf("FATAL EXCEPTION: main", "Process: $process, PID: $pid") + trace)
            .joinToString("\n") { "10-16 15:10:05.200  $pid  $pid E AndroidRuntime: $it" }

    @Test
    fun `el resumen trae la excepcion aunque este ofuscada, y su causa si el mensaje no la repite`() {
        assertEquals("b4.f: HTTP 500", CrashLog.summary(java(1, "com.empresa.app", "b4.f: HTTP 500", "\tat a.b.c(SourceFile:1)")))

        // Android 17 ya no repite la causa en el mensaje; antes sí.
        val service = "java.lang.RuntimeException: Unable to start service com.empresa.app.Sync@1 with Intent { cmp=com.empresa.app/.Sync }"
        val causes = arrayOf("\tat android.app.ActivityThread.x(ActivityThread.java:1)", "Caused by: java.io.IOException: red", "Caused by: java.lang.IllegalStateException: sin token")
        val summary = CrashLog.summary(java(1, "com.empresa.app", service, *causes))
        assertEquals("$service · causa: java.lang.IllegalStateException: sin token", summary)
        assertEquals("IllegalStateException", CrashLog.label(summary))
        val repeated = "java.lang.RuntimeException: Unable to start activity: java.lang.IllegalStateException: sin token"
        assertEquals(repeated, CrashLog.summary(java(1, "com.empresa.app", repeated, *causes)))
    }

    @Test
    fun `con dos crashes, la causa es la del primero`() {
        val twice = java(1, "com.empresa.app", "a.b: uno") + "\n" + java(2, "com.empresa.app", "a.c: dos", "Caused by: a.d: tres")

        assertEquals("a.b: uno", CrashLog.summary(twice))
    }

    @Test
    fun `un crash nativo trae la senal y el mensaje con el que aborto`() {
        val buffer = """
            10-16 15:20:00.000  7777  7777 F DEBUG   : pid: 6666, tid: 6666, name: empresa.app  >>> com.empresa.app <<<
            10-16 15:20:00.000  7777  7777 F DEBUG   : signal 6 (SIGABRT), code -1 (SI_QUEUE), fault addr --------
            10-16 15:20:00.000  7777  7777 F DEBUG   : Abort message: 'sin memoria'
        """.trimIndent()

        val summary = CrashLog.summary(buffer)
        assertEquals("signal 6 (SIGABRT), code -1 (SI_QUEUE), fault addr -------- · Abort message: 'sin memoria'", summary)
        assertEquals("signal 6 (SIGABRT)", CrashLog.label(summary))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `un proceso de la app con otro nombre se reconoce por su uid`() {
        val own = java(7001, "com.otro.nombre", "a.b: boom")
        val adb = FakeAdb(crash = java(4321, "com.otra.app", "x.y: ajeno") + "\n" + own, own = own)

        val outcome = outcome(adb)

        assertEquals("a.b: boom", outcome.crash)
        assertFalse(outcome.crashFile!!.readText().contains("com.otra.app"))
    }

    /** adb simulado: devuelve [crash] para `logcat -b crash`, u [own] si se pide solo lo de la app, y anota cada comando. */
    private class FakeAdb(private val crash: String, private val own: String = "") : CommandRunner {
        val commands = mutableListOf<List<String>>()

        override fun run(command: List<String>, timeout: Duration): CommandResult {
            commands += command
            val stdout = when {
                "-g" in command -> EMULATOR_SIZES
                "crash" !in command -> ""
                command.any { it.startsWith("--uid=") } -> own
                else -> crash
            }
            return CommandResult(0, stdout, "")
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `logcat filtrado por uid, enmascarado y con crash txt si la app crasheo`() {
        val adb = FakeAdb(crashBuffer)
        val launched = mutableListOf<List<String>>()
        val capture = LogCapture(
            adb = Path.of("/sdk/platform-tools/adb"),
            serial = "NJ4",
            packageName = "com.empresa.app",
            uid = 10234,
            sdk = 33,
            runner = adb,
            startProcess = { command, output ->
                launched += command
                output.writeText(
                    "10-16 15:10:00.000  5555  5555 I MiApp: login con Secreto123\n" +
                        "10-16 15:10:00.100  5555  5555 D OkHttp : Authorization: Bearer abcdefghijklmnopqrstuvwxyz012345\n",
                )
                ProcessBuilder("sleep", "30").start()
            },
        )

        capture.start(tmp)
        val outcome = capture.finish(tmp, Redactor(RedactRules.DEFAULT, mapOf("PASSWORD" to "Secreto123")))

        val logcat = adb.commands.map { it.drop(3) }.filter { it.firstOrNull() == "logcat" }
        assertEquals(listOf("logcat", "-g"), logcat[0], "primero lee el tamaño del buffer para devolverlo")
        assertEquals(listOf("logcat", "-G", "16M"), logcat[1])
        assertEquals(listOf("logcat", "-c"), logcat[2], "limpia después de agrandar el buffer")
        assertTrue("--uid=10234" in launched.single(), launched.toString())
        assertEquals(tmp.resolve("logcat.txt"), outcome.logcat)
        val text = outcome.logcat!!.readText()
        assertTrue(text.contains("login con ****"), text)
        assertTrue(text.contains("Authorization: ***"), text)
        assertEquals(listOf("crash.txt", "logcat.txt"), tmp.toFile().list()!!.sorted(), "el crudo no queda en la carpeta")
        assertEquals(tmp.resolve("crash.txt"), outcome.crashFile)
        assertTrue(outcome.crash!!.contains("CrashedByAdbException"), outcome.crash)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `sin crash no hay crash txt, y en Android 11 no se filtra por uid`() {
        val launched = mutableListOf<List<String>>()
        val capture = LogCapture(
            adb = Path.of("/sdk/platform-tools/adb"),
            serial = "NJ4",
            packageName = "com.empresa.app",
            uid = 10234,
            sdk = 30,
            runner = FakeAdb(""),
            startProcess = { command, output ->
                launched += command
                output.writeText("")
                ProcessBuilder("sleep", "30").start()
            },
        )

        capture.start(tmp)
        val outcome = capture.finish(tmp, Redactor(RedactRules.NONE))

        assertFalse(launched.single().any { it.startsWith("--uid") }, launched.toString())
        assertNull(outcome.crash)
        assertFalse(tmp.resolve("crash.txt").exists())
    }

    /** adb simulado que contesta `logcat -g` como un emulador con 256 KiB (o con [sizes], o con un fallo) y anota lo demás. */
    private class SizedAdb(private val setWorks: Boolean = true, private val sizes: String? = EMULATOR_SIZES) : CommandRunner {
        val commands = mutableListOf<List<String>>()

        override fun run(command: List<String>, timeout: Duration): CommandResult {
            commands += command
            return when {
                command.contains("-g") -> if (sizes != null) CommandResult(0, sizes, "") else CommandResult(1, "", "logcat: permission denied")
                command.contains("-G") -> if (setWorks) CommandResult(0, "", "") else CommandResult(1, "", "failed to set the buffer size")
                else -> CommandResult(0, "", "")
            }
        }

        /** Los argumentos de logcat de cada comando, sin `adb -s <serial>`. */
        val logcat: List<List<String>> get() = commands.map { it.drop(3) }.filter { it.firstOrNull() == "logcat" }
    }

    private fun capture(runner: CommandRunner) = LogCapture(
        adb = Path.of("/sdk/platform-tools/adb"),
        serial = "NJ4",
        packageName = "com.empresa.app",
        uid = 10234,
        sdk = 33,
        runner = runner,
        startProcess = { _, output ->
            output.writeText("")
            ProcessBuilder("sleep", "30").start()
        },
    )

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `agranda el buffer de logcat y al terminar lo deja como estaba`() {
        val adb = SizedAdb()
        val capture = capture(adb)

        capture.start(tmp)
        capture.finish(tmp, Redactor(RedactRules.NONE))

        val sizes = adb.logcat.filter { "-G" in it }
        assertEquals(
            listOf(listOf("logcat", "-G", "16M"), listOf("logcat", "-b", "main", "-b", "system", "-G", "256K")),
            sizes,
            "sube a 16M y vuelve a los 256 KiB que tenía",
        )
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `si el dispositivo no deja cambiar el buffer lo avisa y sigue`() {
        val adb = SizedAdb(setWorks = false)
        val capture = capture(adb)

        capture.start(tmp)
        val outcome = capture.finish(tmp, Redactor(RedactRules.NONE))

        assertTrue(outcome.note!!.contains("no dejó agrandar el buffer"), outcome.note)
        assertEquals(1, adb.commands.count { "-G" in it }, "no intenta restaurar lo que no cambió")
        assertTrue(outcome.logcat!!.exists(), "la captura sigue funcionando")
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `si adb no contesta al agrandar el buffer tambien lo avisa`() {
        val outcome = outcome { command, _ ->
            if ("16M" in command) throw TestigoException("adb logcat no terminó en 30s.")
            CommandResult(0, if ("-g" in command) EMULATOR_SIZES else "", "")
        }

        assertTrue(outcome.note!!.contains("no dejó agrandar el buffer"), outcome.note)
    }

    /** Un `adb logcat` que escribe [raw] y termina solo, como cuando se corta la conexión. */
    private fun cutAfter(raw: String, beforeFinish: () -> Unit = {}): LogOutcome {
        lateinit var started: Process
        val capture = LogCapture(
            adb = Path.of("/sdk/platform-tools/adb"), serial = "NJ4", packageName = "com.empresa.app", uid = 10234, sdk = 33, runner = SizedAdb(),
            startProcess = { _, output ->
                output.writeText(raw)
                ProcessBuilder("true").start().also { started = it }
            },
        )
        capture.start(tmp)
        started.waitFor()
        beforeFinish()
        return capture.finish(tmp, Redactor(RedactRules.NONE))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `si adb se corta durante el flow, la nota dice que a logcat le falta el final`() {
        val outcome = cutAfter("10-16 15:10:00.000  5555  5555 I MiApp: error: hola\n")

        assertTrue(outcome.disconnected)
        assertTrue(outcome.note!!.contains("adb perdió la conexión"), outcome.note)
        assertTrue(outcome.note.contains("a logcat.txt le falta"), outcome.note)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `si la corrida se corta con Ctrl+C, la nota no culpa a la conexion`() {
        val outcome = try {
            cutAfter("10-16 15:10:00.000  5555  5555 I MiApp: hola\n") { Cleanup.closing = true }
        } finally {
            Cleanup.closing = false
        }

        assertFalse(outcome.disconnected)
        assertNull(outcome.note)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `si logcat termina con un error propio, la nota lo trae y no culpa a la conexion`() {
        val outcome = cutAfter("10-16 15:10:00.000  5555  5555 I MiApp: hola\nlogcat: Unexpected EOF!\n\n")

        assertFalse(outcome.disconnected)
        assertTrue(outcome.note!!.contains("logcat: Unexpected EOF!"), outcome.note)
    }

    @Test
    fun `lee el tamano de cada buffer de logcat -g`() {
        assertEquals(mapOf("main" to "256K", "system" to "256K"), LogBuffer.parseSizes(EMULATOR_SIZES))
        assertEquals(mapOf("main" to "4M"), LogBuffer.parseSizes("main: ring buffer is 4 MiB (1 MiB consumed)"))
        assertEquals(mapOf("main" to "256K"), LogBuffer.parseSizes("main: ring buffer is 256Kb (12Kb consumed)"), "Android 9 y anteriores")
        assertEquals(mapOf("main" to "1536K", "crash" to "1G"), LogBuffer.parseSizes("main: ring buffer is 1.5 MiB (1 MiB consumed)\ncrash: ring buffer is 1 GiB (0 B consumed)"))
        assertTrue(LogBuffer.parseSizes("no es la salida de logcat").isEmpty())
    }

    /** Lo que imprime `logcat -g` en Android 17 (API 37), capturado de un emulador: cuatro buffers, no solo `main`. */
    @Test
    fun `lee la salida real de logcat -g de un emulador con cuatro buffers`() {
        val real = """
            main: ring buffer is 2 MiB (1 MiB consumed, 6 MiB readable), max entry is 5120 B, max payload is 4068 B
            system: ring buffer is 2 MiB (743 KiB consumed, 1 MiB readable), max entry is 5120 B, max payload is 4068 B
            crash: ring buffer is 2 MiB (0 B consumed, 0 B readable), max entry is 5120 B, max payload is 4068 B
            kernel: ring buffer is 2 MiB (0 B consumed, 0 B readable), max entry is 5120 B, max payload is 4068 B
        """.trimIndent()

        assertEquals(mapOf("main" to "2M", "system" to "2M", "crash" to "2M", "kernel" to "2M"), LogBuffer.parseSizes(real))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `cada buffer vuelve a su propio tamano, no al de main`() {
        val adb = SizedAdb(
            sizes = "main: ring buffer is 256 KiB (13 KiB consumed)\nsystem: ring buffer is 256 KiB (1 KiB consumed)\n" +
                "crash: ring buffer is 64 KiB (0 B consumed)\n",
        )
        val capture = capture(adb)

        capture.start(tmp)
        capture.finish(tmp, Redactor(RedactRules.NONE))

        val restored = adb.logcat.filter { "-G" in it && "16M" !in it }
        assertEquals(
            listOf(listOf("logcat", "-b", "main", "-b", "system", "-G", "256K"), listOf("logcat", "-b", "crash", "-G", "64K")),
            restored,
            "el buffer de crashes de 64 KiB no se sube a 256 KiB",
        )
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `lee el buffer de crashes antes de devolver el tamano, que poda lo mas viejo`() {
        val adb = SizedAdb()
        val capture = capture(adb)

        capture.start(tmp)
        capture.finish(tmp, Redactor(RedactRules.NONE))

        val crashRead = adb.logcat.indexOfFirst { "crash" in it && "-d" in it }
        val restore = adb.logcat.indexOfLast { "-G" in it }
        assertTrue(crashRead in 0 until restore, "primero leer los crashes ($crashRead), luego achicar ($restore): ${adb.logcat}")
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `si no puede leer el tamano del buffer no lo agranda, porque no podria devolverlo, y lo avisa`() {
        val adb = SizedAdb(sizes = null)
        val capture = capture(adb)

        capture.start(tmp)
        val outcome = capture.finish(tmp, Redactor(RedactRules.NONE))

        assertEquals(0, adb.commands.count { "-G" in it }, "sin saber cómo estaba, el buffer no se toca: logcat -G persiste")
        assertTrue(outcome.note!!.contains("no pude leer el tamaño del buffer"), outcome.note)
        assertTrue(outcome.logcat!!.exists(), "la captura sigue funcionando")
    }

    private companion object {
        const val EMULATOR_SIZES = "main: ring buffer is 256 KiB (13 KiB consumed), max entry is 5120 B, max payload is 4068 B\n" +
            "system: ring buffer is 256 KiB (1 KiB consumed), max entry is 5120 B, max payload is 4068 B\n"
    }

    @Test
    fun `un crash en otro proceso de la app tambien es de la app`() {
        val java = """
            10-16 15:10:05.200  1299  1299 E AndroidRuntime: FATAL EXCEPTION: main
            10-16 15:10:05.200  1299  1299 E AndroidRuntime: Process: com.empresa.app:push, PID: 1299
            10-16 15:10:05.200  1299  1299 E AndroidRuntime: java.lang.IllegalStateException: sin token
        """.trimIndent()
        assertEquals("java.lang.IllegalStateException: sin token", CrashLog.summary(CrashLog.extract(java, "com.empresa.app")!!))

        val native = "10-16 15:20:00.000  7777  7777 F DEBUG   : pid: 6666, tid: 6666, name: app  >>> com.empresa.app:video <<<"
        assertTrue(CrashLog.extract(native, "com.empresa.app") != null)
        assertNull(CrashLog.extract(java.replace("com.empresa.app:push", "com.empresa.app.demo:push"), "com.empresa.app"), "otra app")
    }

    /** Un dispositivo que no deja limpiar logcat ([clearOk] en false) o que deja de responder al final ([hangs]). */
    private class StubbornAdb(private val crashes: List<String>, private val clearOk: Boolean = true, private val hangs: Boolean = false) : CommandRunner {
        private var reads = 0

        override fun run(command: List<String>, timeout: Duration): CommandResult = when {
            "-g" in command -> CommandResult(0, EMULATOR_SIZES, "")
            "-c" in command -> CommandResult(if (clearOk) 0 else 1, "", if (clearOk) "" else "failed to clear the 'main' log")
            hangs && "-d" in command -> throw TestigoException("adb logcat no terminó en 30s.")
            command.last() == "threadtime" -> CommandResult(0, crashes[reads++.coerceAtMost(crashes.lastIndex)], "")
            else -> CommandResult(0, "", "")
        }
    }

    private fun outcome(adb: CommandRunner): LogOutcome {
        val capture = LogCapture(
            adb = Path.of("/sdk/platform-tools/adb"), serial = "NJ4", packageName = "com.empresa.app", uid = 10234, sdk = 33, runner = adb,
            startProcess = { _, output -> output.writeText("linea de la app\n").let { ProcessBuilder("sleep", "30").start() } },
        )
        capture.start(tmp)
        return capture.finish(tmp, Redactor(RedactRules.NONE))
    }

    private val anrBuffer = listOf("ANR in com.empresa.app (com.empresa.app/.Main)", "PID: 1", "Reason: Broadcast of Intent")
        .joinToString("\n") { "10-16 15:10:05.200   566   901 E ActivityManager: $it" }

    /** Contesta [anr] al leer el buffer del sistema. */
    private fun systemBuffer(clearOk: Boolean = true, anr: () -> CommandResult) = CommandRunner { command, _ ->
        when {
            "-g" in command -> CommandResult(0, EMULATOR_SIZES, "")
            "-c" in command -> CommandResult(if (clearOk) 0 else 1, "", "")
            "ActivityManager:E" in command -> anr()
            "-d" in command -> CommandResult(0, crashBuffer, "")
            else -> CommandResult(0, "", "")
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `un ANR deja su archivo y su motivo, y uno de antes del flow no cuenta`() {
        val outcome = outcome(systemBuffer { CommandResult(0, anrBuffer, "") })
        assertEquals("Broadcast of Intent", outcome.anr)
        assertEquals(anrBuffer, outcome.anrFile!!.readText())
        assertEquals(tmp.resolve("anr.txt"), outcome.anrFile)

        assertNull(outcome(systemBuffer(clearOk = false) { CommandResult(0, anrBuffer, "") }).anr)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `solo cuenta los cierres de la app que pasaron durante el flow`() {
        fun exit(pid: Int) = "ApplicationExitInfo #0:\n timestamp=2026-12-29 10:46:20.047 pid=$pid user=0\n process=x reason=1 (EXIT_SELF) subreason=0 (UNKNOWN) status=$pid\n importance=100"
        fun device(vararg dumps: String) = object : CommandRunner {
            private var reads = 0

            override fun run(command: List<String>, timeout: Duration) =
                CommandResult(0, if ("exit-info" in command.last()) dumps[reads++] else if ("-g" in command) EMULATOR_SIZES else "", "")
        }

        assertNull(outcome(device(exit(1), exit(1))).exit)
        assertEquals("la app se cerró sola, sin un crash (System.exit, código 2)", outcome(device(exit(1), exit(2) + "\n" + exit(1))).exit)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `si no se puede leer si hubo un ANR, el crash no se pierde`() {
        val outcome = outcome(systemBuffer { throw TestigoException("adb logcat no terminó en 30s.") })

        assertTrue(outcome.crash != null)
        assertTrue(outcome.note!!.contains("no pude revisar si la app dejó de responder (ANR)"), outcome.note)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `si logcat no se pudo limpiar, un crash anterior al flow no se le carga`() {
        val old = outcome(StubbornAdb(listOf(crashBuffer, crashBuffer), clearOk = false))
        assertNull(old.crash)
        assertTrue(old.note!!.contains("logcat -c"), old.note)

        val fresh = crashBuffer.replace("5555", "6001").replace("15:10:05", "15:12:00")
        assertTrue(outcome(StubbornAdb(listOf(crashBuffer, crashBuffer + "\n" + fresh), clearOk = false)).crash != null, "uno nuevo sí cuenta")
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `si adb no responde al leer los crashes, el logcat queda y la nota lo dice`() {
        val outcome = outcome(StubbornAdb(emptyList(), hangs = true))

        assertEquals("linea de la app\n", outcome.logcat!!.readText())
        assertNull(outcome.crash)
        assertTrue(outcome.note!!.contains("no pude revisar si la app se cerró por un error"), outcome.note)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `con el disco lleno el crash no se pierde, aunque no se guarde ni un archivo`() {
        // Una carpeta con el nombre del archivo: escribir ahí falla, como con el disco lleno.
        listOf("logcat.txt/x", "crash.txt/x").forEach { tmp.resolve(it).createDirectories() }

        val outcome = outcome(FakeAdb(java(1, "com.empresa.app", "a.b: boom")))

        assertEquals("a.b: boom", outcome.crash)
        assertNull(outcome.logcat)
        assertNull(outcome.crashFile)
        assertTrue(outcome.unsaved != null)
        assertTrue("no se guardó entero: " in outcome.note!! && "crash.txt" in outcome.note, outcome.note)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `un volcado de crashes que falla a medias no lleva datos de la app a la nota`() {
        val outcome = outcome { command, _ ->
            if ("-d" in command) CommandResult(1, "I MiApp: token=abc123", "") else CommandResult(0, if ("-g" in command) EMULATOR_SIZES else "", "")
        }

        assertFalse(outcome.note!!.contains("abc123"), outcome.note)
        assertTrue(outcome.note!!.contains("adb terminó con código 1"), outcome.note)
    }
}
