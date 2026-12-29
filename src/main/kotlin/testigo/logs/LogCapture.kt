package testigo.logs

import testigo.TestigoException
import testigo.process.Cleanup
import testigo.process.CommandResult
import testigo.process.CommandRunner
import testigo.redact.EvidenceFiles
import testigo.redact.RawEvidence
import testigo.redact.Redactor
import testigo.util.detail
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.copyTo
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.useLines
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/**
 * Lo que quedó de logs de un flow. [crash] es el resumen del crash de la app, si hubo. [note] avisa de algo que el dev
 * debe saber de la captura, como una anterior que había quedado abierta.
 */
data class LogOutcome(
    val logcat: Path?,
    val crashFile: Path?,
    val crash: String?,
    val note: String? = null,
    /** adb perdió el dispositivo mientras corría el flow: si el flow falló, puede ser por eso y no por la app. */
    val disconnected: Boolean = false,
    /** Por qué Android dijo que la app no respondía (ANR), si pasó, y el archivo con su mensaje. */
    val anr: String? = null,
    val anrFile: Path? = null,
    /** Por qué terminó la app, si se cerró sin un crash ni un ANR. Solo explica un fallo: cerrarse puede ser lo esperado. */
    val exit: String? = null,
    /** El disco no dejó escribir algo de esto, con el motivo y el archivo. */
    val unsaved: IOException? = null,
)

/** Captura de logs alrededor de un flow. Una interfaz para poder probar sin dispositivo. */
interface LogCollector {
    fun start(dir: Path)

    /** Todo lo que se escribe pasa antes por [redactor]. */
    fun finish(dir: Path, redactor: Redactor): LogOutcome

    /**
     * La corrida se cortó antes de [finish] (Maestro lanzó una excepción): deja el dispositivo como estaba y borra lo que
     * escribió fuera de `evidence/`. No escribe evidencia y no falla.
     */
    fun abort() {}
}

/**
 * logcat de la app durante el flow y el buffer de crashes al final.
 * - Antes del flow, los buffers de logcat suben a [bufferSize] (`logcat -G`): `adb shell input` y los reinicios de la app
 *   lo llenan, y con el buffer chico se pierden líneas antes de que se lean. Al final cada buffer vuelve a su tamaño.
 * - Luego `logcat -c`: así un crash en el buffer es de este flow.
 * - Durante el flow, un solo `logcat -v threadtime --uid=<uid de la app>` corriendo hacia `logcat.txt`: solo los logs de
 *   la app, no los de otras apps del dispositivo. Leer con `logcat -d` en un bucle pierde líneas; esto no. Android 11 o
 *   anterior no tiene `--uid`: ahí se guarda todo.
 * - Al final, `logcat -b crash -d`: si hay un crash de la app, va a `crash.txt` y el flow queda marcado. Un ANR, que está en
 *   el buffer `system`, va a `anr.txt`.
 * - La corrida puede morir con los buffers agrandados y el `adb logcat` abierto. Para que eso no pase: [Cleanup] lo deshace
 *   si se corta con Ctrl+C, [abort] si Maestro falla, y [stateDir] guarda lo necesario para que la siguiente corrida lo
 *   deshaga si la anterior murió sin poder hacerlo (`kill -9`). Ver [StaleCapture].
 * El logcat crudo se escribe fuera de `evidence/`; solo entra sanitizado. Con [keepRaw] queda en `raw/`.
 */
class LogCapture(
    private val adb: Path,
    private val serial: String,
    private val packageName: String,
    private val uid: Int?,
    private val sdk: Int?,
    private val runner: CommandRunner,
    private val keepRaw: Boolean = false,
    /** Dónde anota cada corrida su captura en curso (`~/.testigo/run`). null: no se anota ni se busca una anterior. */
    private val stateDir: Path? = null,
    /** Tamaño de los buffers de logcat durante el flow, como lo pide `logcat -G` (`16M`). null: no se cambian. */
    private val bufferSize: String? = DEFAULT_BUFFER,
    private val startProcess: (List<String>, Path) -> Process = { command, output ->
        ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start()
    },
) : LogCollector {
    private val store = stateDir?.let { CaptureStore(it.resolve("logcat-" + serial.replace(Regex("[^A-Za-z0-9._-]"), "_"))) }
    private val self = ProcessHandle.current().pid()

    /** Lo que esta captura le debe al dispositivo: sus buffers originales y su `adb logcat`. */
    private var record = CaptureRecord(ownerPid = self, ownerStart = Identity.startOf(ProcessHandle.current()))
    private var process: Process? = null
    private var raw: Path? = null
    private val notes = mutableListOf<String>()

    /** Para que logcat solo dé lo de la app; vacío si no se puede. */
    private val uidFilter = if (uid != null && (sdk ?: 0) >= UID_FILTER_MIN_SDK) listOf("--uid=$uid") else emptyList()

    /** Los crashes y ANR que ya estaban en los buffers, si no se pudieron limpiar: no son de este flow. */
    private var earlier: Set<String> = emptySet()

    /** Los cierres de la app de antes del flow. */
    private var earlierExits: Set<String> = emptySet()

    override fun start(dir: Path) {
        try {
            begin()
        } catch (e: Throwable) {
            abort()
            throw e
        }
    }

    private fun begin() {
        Cleanup.register(this) { abort() }
        notes += closeStale()
        enlargeBuffer()
        if (!runner.run(adb(listOf("logcat", "-c")), 30.seconds).ok) {
            earlier = (crashBuffer().stdout.lines() + anrBuffer().stdout.lines()).toSet()
            notes += "el dispositivo no dejó limpiar logcat (logcat -c): logcat.txt puede traer líneas de antes del flow"
        }
        earlierExits = exits().map { it.id }.toSet()
        val _ = Cleanup.start(
            open = {
                val file = Files.createTempFile("testigo-logcat-", ".txt").also { raw = it }
                update(record.copy(rawFile = file.toString()))
                startProcess(adb(listOf("logcat", "-v", "threadtime") + uidFilter), file).also { started ->
                    process = started
                    update(record.copy(logcatPid = started.pid(), logcatStart = Identity.startOf(started.toHandle())))
                }
            },
            close = { it.destroyForcibly() },
        )
    }

    /** Lo que dejó en este dispositivo una corrida que murió sin limpiar, aunque esta no guarde logs. Devuelve qué hizo. */
    fun closeStale(): List<String> = store?.let { StaleCapture.close(it, serial, ::restore) }.orEmpty()

    override fun finish(dir: Path, redactor: Redactor): LogOutcome {
        // `adb logcat` no termina solo: si ya no vive, se cortó y lo que vino después no está. Con Ctrl+C, la señal también lo mata a él.
        val cut = process?.isAlive == false && !Cleanup.closing
        process?.let {
            it.destroy()
            if (!it.waitFor(5, TimeUnit.SECONDS)) it.destroyForcibly()
        }
        val cutBy = if (cut) raw?.let(::ownError) else null
        if (cut) {
            val cause = cutBy?.let { "logcat se cortó durante el flow ($it)" } ?: "adb perdió la conexión con el dispositivo durante el flow"
            notes += "$cause: a logcat.txt le falta lo que vino después"
        }
        val disconnected = cut && cutBy == null

        // Primero se leen los buffers: devolverlos a un tamaño menor poda lo más viejo de cada uno.
        var crash: String? = null
        var anr: String? = null
        var exit: String? = null
        var checking = "si la app se cerró por un error, ni si dejó de responder"
        try {
            crash = readCrash()
            checking = "si la app dejó de responder (ANR)"
            anr = readAnr()
            exit = AppExits.explain(exits().filter { it.id !in earlierExits })
        } catch (e: TestigoException) {
            notes += "no pude revisar $checking: ${redactor.text(e.message.orEmpty())}"
        } finally {
            if (!release()) notes += "no pude devolver los buffers de logcat a su tamaño (adb no lo hizo): la próxima corrida lo intenta"
            process?.let(Cleanup::unregister)
            Cleanup.unregister(this)
        }
        // Con el disco lleno se pierde el archivo, no lo que ya se sabe: un crash sigue siendo un fallo. El logcat, que es lo que pesa, al final.
        var unsaved: IOException? = null
        fun <T> saving(action: () -> T): T? = try {
            action()
        } catch (e: IOException) {
            unsaved = unsaved ?: e
            null
        }
        fun write(name: String, text: String) = saving { dir.resolve(name).also { it.writeText(redactor.text(text)) } }
        val crashFile = crash?.let { write("crash.txt", it) }
        val anrFile = anr?.let { write("anr.txt", it) }
        val logcat = raw?.takeIf { it.exists() }?.let { file ->
            saving {
                dir.resolve("logcat.txt").also {
                    // Sin sanitizar, byte a byte: un log puede traer bytes que no son UTF-8.
                    if (redactor.active) it.writeText(redactor.text(EvidenceFiles.read(file))) else file.copyTo(it, overwrite = true)
                }
            }
        }
        raw?.let { file ->
            saving { RawEvidence.keepOrDelete(file, dir, "logcat.txt", keepRaw) }
            val _ = runCatching { file.deleteIfExists() }
        }
        unsaved?.let { notes += "no se guardó entero: ${it.detail(dir.parent)}" }
        return LogOutcome(
            logcat = logcat,
            crashFile = crashFile,
            crash = crash?.let { redactor.text(CrashLog.summary(it)) },
            note = notes.takeIf { it.isNotEmpty() }?.joinToString(" · "),
            disconnected = disconnected,
            anr = anr?.let { redactor.text(AnrLog.summary(it)) },
            anrFile = anrFile,
            exit = exit,
            unsaved = unsaved,
        )
    }

    private fun readCrash(): String? {
        val buffer = read(crashBuffer())
        // El uid es el mismo en todos los procesos de la app, también en uno con otro nombre.
        val own = if (uidFilter.isEmpty()) emptyList() else crashBuffer(uidFilter).takeIf { it.ok }?.stdout.orEmpty().lines()
        return CrashLog.extract(buffer, packageName, CrashLog.pids(own.filter { it !in earlier }))
    }

    /** Los cierres que Android recuerda de la app. Vacío si no los guarda (antes de Android 11) o no contesta: es solo una ayuda. */
    private fun exits(): List<AppExits.Exit> {
        if ((sdk ?: 0) < AppExits.MIN_SDK) return emptyList()
        return runCatching { runner.run(adb(listOf("shell", "dumpsys activity exit-info $packageName")), 15.seconds) }
            .getOrNull()?.takeIf { it.ok }?.let { AppExits.parse(it.stdout) }.orEmpty()
    }

    private fun readAnr(): String? = AnrLog.extract(read(anrBuffer()), packageName)

    /** Lo de un volcado que es de este flow. */
    private fun read(dump: CommandResult): String {
        // Solo stderr: en stdout puede haber parte del volcado, con datos de la app.
        if (!dump.ok) throw TestigoException(dump.stderr.trim().lines().last().ifEmpty { "adb terminó con código ${dump.exitCode}" })
        return dump.stdout.lines().filter { it !in earlier }.joinToString("\n")
    }

    /**
     * El error propio con el que terminó `adb logcat` (`logcat: Unexpected EOF!`, si no pudo leer tan rápido como se escribía).
     * null si solo hay líneas de la app: entonces el que se cortó fue adb.
     */
    private fun ownError(file: Path): String? = runCatching {
        file.useLines(Charsets.ISO_8859_1) { lines -> lines.lastOrNull { it.isNotBlank() } }?.trim()?.takeIf { OWN_ERROR.containsMatchIn(it) }
    }.getOrNull()

    private fun crashBuffer(filter: List<String> = emptyList()) =
        runner.run(adb(listOf("logcat", "-b", "crash", "-d", "-v", "threadtime") + filter), 30.seconds)

    /** Lo que el sistema dice de las apps que no responden. */
    private fun anrBuffer() =
        runner.run(adb(listOf("logcat", "-b", "system", "-d", "-v", "threadtime", "-s", "ActivityManager:E")), 30.seconds)

    override fun abort() {
        val _ = runCatching {
            process?.let {
                it.destroyForcibly()
                it.waitFor(5, TimeUnit.SECONDS)
            }
        }
        val _ = runCatching { release() }
        val _ = runCatching { raw?.deleteIfExists() }
        process?.let(Cleanup::unregister)
        Cleanup.unregister(this)
    }

    /**
     * Sube los buffers a [bufferSize]. Un dispositivo que no lo deja cambiar (algunos de fábrica) sigue con el suyo: no es
     * un error, solo hay más riesgo de perder líneas. Si no se puede leer el tamaño que tenían, no se agrandan: no habría
     * cómo devolverlos, y `logcat -G` dura hasta que el dispositivo se reinicie.
     */
    private fun enlargeBuffer() {
        val size = bufferSize ?: return
        // Si otra corrida ya los agrandó, viva o que no pudo devolverlos, lo que dice `logcat -g` no es lo original: vale lo anotado.
        // Se mira también después de leer: otra pudo agrandarlos en ese momento, y lo anota antes de hacerlo.
        val original = recordedBuffers().ifEmpty { currentBuffers().let { read -> recordedBuffers().ifEmpty { read } } }
        if (original.isEmpty()) {
            notes += "no pude leer el tamaño del buffer de logcat (logcat -g), así que no lo agrandé: si faltan líneas, es por eso"
            return
        }
        // Se anota antes de tocar el dispositivo: si la corrida muere justo después, la siguiente sabe cómo estaba.
        update(record.copy(buffers = original))
        val set = runCatching { runner.run(adb(listOf("logcat", "-G", size)), 30.seconds) }.getOrNull()
        if (set?.ok != true) {
            // Un Ctrl+C también corta a adb, con el dispositivo ya cambiado: solo se olvidan si de verdad siguen iguales.
            if (currentBuffers() == original) update(record.copy(buffers = emptyMap()))
            notes += "el dispositivo no dejó agrandar el buffer de logcat a $size: si faltan líneas, es por eso"
        }
    }

    private fun recordedBuffers(): Map<String, String> = store?.recordedBuffers().orEmpty()

    private fun currentBuffers(): Map<String, String> =
        runCatching { runner.run(adb(listOf("logcat", "-g")), 30.seconds) }.getOrNull()?.takeIf { it.ok }?.let { LogBuffer.parseSizes(it.stdout) }.orEmpty()

    /**
     * Devuelve el dispositivo a como estaba y borra lo anotado. Los buffers solo los devuelve la última corrida en salir:
     * si otra sigue viva sobre este dispositivo, los necesita agrandados. Antes de mirar a las demás anota que se va: dos que
     * terminan a la vez los devuelven las dos. false si adb no contestó: queda anotado.
     */
    private fun release(): Boolean {
        val sizes = record.buffers
        if (sizes.isNotEmpty()) update(record.copy(leaving = true))
        if (sizes.isNotEmpty() && store?.othersWillReturn(store.file(self)) != true && !restore(sizes)) {
            update(record.copy(logcatPid = null, logcatStart = null, rawFile = null))
            return false
        }
        record = record.copy(logcatPid = null, logcatStart = null, rawFile = null, buffers = emptyMap(), leaving = false)
        store?.delete(store.file(self))
        return true
    }

    /**
     * Cada buffer vuelve a su propio tamaño; los que tenían el mismo se piden juntos, con un `-b` por buffer: Android 7.0 no
     * acepta `-b main,system`. false si adb no contestó o no pudo.
     */
    private fun restore(sizes: Map<String, String>): Boolean {
        var reached = true
        sizes.entries.groupBy({ it.value }, { it.key }).forEach { (size, buffers) ->
            val ran = runCatching { runner.run(adb(listOf("logcat") + buffers.flatMap { listOf("-b", it) } + listOf("-G", size)), 15.seconds) }
            if (ran.getOrNull()?.ok != true) reached = false
        }
        return reached
    }

    private fun update(updated: CaptureRecord) {
        record = updated
        val _ = store?.let { runCatching { it.write(it.file(self), updated) } }
    }

    private fun adb(args: List<String>) = listOf(adb.toString(), "-s", serial) + args

    companion object {
        /** `logcat --uid` existe desde Android 12: antes, logcat termina con `Unknown option` y no guarda nada. */
        const val UID_FILTER_MIN_SDK = 31

        private val OWN_ERROR = Regex("^(logcat|adb|error): ")

        /** Los emuladores y muchos teléfonos traen 256 KiB: una ráfaga de `input` lo llena antes de que se lea. */
        const val DEFAULT_BUFFER = "16M"
    }
}

/** Lee lo que imprime `logcat -g`. */
internal object LogBuffer {
    private val SIZE = Regex("""^\s*(\w+):\s*ring buffer is (\d+(?:\.\d+)?)\s*([KMG])i?[Bb]""", RegexOption.MULTILINE)

    /**
     * Una línea por buffer: `main: ring buffer is 256 KiB (13 KiB consumed)…` → `main` a `256K`, el tamaño como lo acepta
     * `logcat -G`. Vacío si no se entiende nada.
     */
    fun parseSizes(output: String): Map<String, String> {
        val sizes = linkedMapOf<String, String>()
        for (match in SIZE.findAll(output)) {
            val amount = match.groupValues[2].toDoubleOrNull() ?: continue
            val unit = when (match.groupValues[3]) {
                "G" -> 1024 * 1024
                "M" -> 1024
                else -> 1
            }
            val kib = Math.round(amount * unit)
            sizes[match.groupValues[1]] = when {
                kib % (1024 * 1024) == 0L -> "${kib / (1024 * 1024)}G"
                kib % 1024 == 0L -> "${kib / 1024}M"
                else -> "${kib}K"
            }
        }
        return sizes
    }
}
