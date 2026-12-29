package testigo.network

import testigo.TestigoException
import testigo.android.AppFiles
import testigo.config.NetworkFormat
import testigo.process.BinaryOutput
import testigo.process.Cleanup
import testigo.process.CommandRunner
import testigo.redact.RawEvidence
import testigo.redact.Redactor
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.deleteIfExists
import kotlin.io.path.fileSize
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.time.Duration.Companion.seconds

/** Lo que quedó de la red de un flow. [note] explica por qué no hay HAR, si no lo hay. */
data class NetworkOutcome(
    val har: Path? = null,
    val text: Path? = null,
    val summaryFile: Path? = null,
    val summary: NetworkSummary? = null,
    val note: String? = null,
    /** Las alertas del resumen, en una línea cada una, para mostrarlas en la consola. */
    val highlights: List<String> = emptyList(),
    /** Las llamadas del flow, para cruzarlas con los pasos de Maestro. */
    val calls: List<NetworkCall> = emptyList(),
    /** Desfase entre el reloj del dispositivo y el de la máquina, medido al empezar el flow. */
    val clock: ClockOffset? = null,
    /** `network-steps.txt`: las llamadas agrupadas por paso del flow. */
    val steps: Path? = null,
)

/** Captura de red alrededor de un flow. Una interfaz para poder probar sin dispositivo. */
interface NetworkCollector {
    fun start()

    /** Todo lo que se escribe pasa antes por [redactor]. */
    fun finish(dir: Path, redactor: Redactor): NetworkOutcome
}

/**
 * Red del flow leída de la base de Chucker de la app: con `run-as` si el build es debuggable o, si no, cuando adbd
 * ya corre como root (ver [AppFiles]).
 * 1. Al empezar, guarda la hora del dispositivo (Chucker usa ese reloj) y hasta dónde llegaba la base.
 * 2. Al terminar, espera a que la base deje de cambiar (Room escribe en segundo plano).
 * 3. La copia con su `-wal` y `-shm` (sin el WAL faltarían las últimas llamadas) con `adb exec-out`, y si la app escribió
 *    justo en ese momento y la copia salió dañada, la copia otra vez.
 * 4. Toma solo las transacciones del flow, las sanitiza y escribe `network.txt` y/o `network.har` según [format], más
 *    `network-summary.json`.
 * La copia cruda queda fuera de `evidence/` y se borra, salvo con `--keep-raw` (queda en `raw/`).
 */
class ChuckerCapture(
    private val adb: Path,
    private val serial: String,
    private val packageName: String,
    /** `auto` o el nombre del archivo, como `chucker.db`. */
    private val database: String,
    hosts: List<String>,
    slowMs: Long,
    private val keepRaw: Boolean,
    private val runner: CommandRunner,
    format: NetworkFormat = NetworkFormat.DEFAULT,
    /** Ejecuta un comando y guarda su salida binaria en el archivo. true si terminó bien. */
    private val copy: (List<String>, Path) -> Boolean = { command, target -> BinaryOutput.save(command, target) },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    /** La hora de esta máquina, para medir el desfase con el reloj del dispositivo. */
    private val hostClock: () -> Long = System::currentTimeMillis,
) : NetworkCollector {
    private val files = NetworkFiles(hosts, slowMs, format)
    private var since: Long? = null
    private var clock: ClockOffset? = null
    private var zone: ZoneId? = null
    private var baseline: ChuckerBaseline? = null

    /**
     * Guarda la hora del dispositivo y su desfase con la de esta máquina: con la hora de aquí justo antes y después de
     * preguntarla, el reloj del dispositivo se compara con el punto medio, y la incertidumbre es media vuelta de adb.
     */
    override fun start() {
        val before = hostClock()
        val device = deviceMillis()
        val after = hostClock()
        since = device?.first
        clock = device?.let { (millis, precision) -> ClockOffset(millis - (before + after) / 2, (after - before) / 2 + precision) }
        zone = runCatching { ZoneOffset.of(runner.run(adb("shell", "date", "+%z"), 10.seconds).stdout.trim()) }.getOrNull()
        baseline = baseline()
    }

    /** null si no se pudo leer: queda el filtro por fecha. */
    private fun baseline(): ChuckerBaseline? = try {
        val app = AppFiles.detect(packageName) { args -> runner.run(adb("shell") + args, 30.seconds) }.files
        when (val found = app?.let(::databases)) {
            is Databases.Found -> databaseName(found.names, database)?.let { name ->
                withCopy(app, name, found.names) { raw, _ -> ChuckerDatabase.baseline(raw.resolve(name)) }
            } ?: ChuckerBaseline.EMPTY.takeIf { databaseName(found.names, "auto") == null }
            else -> null
        }
    } catch (_: TestigoException) {
        null
    } catch (_: SQLException) {
        null
    }

    override fun finish(dir: Path, redactor: Redactor): NetworkOutcome {
        val access = AppFiles.detect(packageName) { args -> runner.run(adb("shell") + args, 30.seconds) }
        val app = access.files ?: return NetworkOutcome(
            note = "run-as falló en $packageName (${access.runAsError}): el build tiene que ser debuggable, " +
                "o adbd correr como root (adb root en un emulador con imagen Google APIs)",
        )
        val found = when (val databases = databases(app)) {
            is Databases.Found -> databases.names
            is Databases.Failed -> return NetworkOutcome(note = "no se pudo listar databases/ de $packageName con ${app.mode.label}: ${databases.reason}")
        }
        val name = databaseName(found, database) ?: return NetworkOutcome(note = missingDatabase(found, database))

        waitUntilStable(app, name)
        return try {
            read(app, name, found, dir, redactor, last = false) ?: read(app, name, found, dir, redactor, last = true)
        } catch (e: SQLException) {
            NetworkOutcome(note = "no se pudo leer la base de Chucker: ${e.message}")
        } ?: NetworkOutcome(note = "no se pudo copiar la base de Chucker con ${app.mode.label}")
    }

    /**
     * Copia la base y escribe la red del flow. null si no se pudo copiar o, si no es la [last] vez, si había llamadas en curso
     * y la base cambió un momento después: hay que leerla otra vez, para no dejar sin respuesta a una que llegó justo.
     */
    private fun read(app: AppFiles, name: String, found: List<String>, dir: Path, redactor: Redactor, last: Boolean): NetworkOutcome? =
        withCopy(app, name, found) { raw, healthy ->
            val transactions = ChuckerDatabase.read(raw.resolve(name), since, baseline)
            if (!last && transactions.any { it.pending } && changes(app, name)) return@withCopy null
            val notes = listOfNotNull(
                "no se pudo leer la hora del dispositivo: puede haber llamadas de flows anteriores".takeIf { since == null && baseline == null },
                "la app no dejó de escribir en la base de Chucker mientras se copiaba: puede faltar o repetirse alguna llamada".takeIf { !healthy },
            )
            files.write(dir, transactions, redactor, NetworkSource.CHUCKER, clock, notes.joinToString("; ").ifEmpty { null }, zone = zone).also {
                raw.listDirectoryEntries().forEach { RawEvidence.keepOrDelete(it, dir, it.fileName.toString(), keepRaw) }
            }
        }

    private sealed interface Databases {
        class Found(val names: List<String>) : Databases
        class Failed(val reason: String) : Databases
    }

    private fun databases(app: AppFiles): Databases {
        val listing = runner.run(adb("shell") + app.command("ls", app.path("databases")), 30.seconds)
        return when {
            listing.ok -> Databases.Found(listing.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() })
            // Android crea databases/ con la primera base: si falta, la app todavía no guardó nada.
            "No such file" in listing.output -> Databases.Found(emptyList())
            else -> Databases.Failed(listing.output.lines().first())
        }
    }

    /** Hora del dispositivo en ms y su precisión. Si `date` no conoce los milisegundos, segundos × 1000 con 500 ms de precisión. */
    private fun deviceMillis(): Pair<Long, Long>? {
        val millis = runner.run(adb("shell", "date", "+%s%3N"), 10.seconds).stdout.trim().toLongOrNull()
        if (millis != null && millis > 100_000_000_000L) return millis to 0L
        return runner.run(adb("shell", "date", "+%s"), 10.seconds).stdout.trim().toLongOrNull()?.let { it * 1000 to 500L }
    }

    /**
     * Ejecuta [block] con la carpeta de una copia de la base y si salió sana; la borra al terminar. null si no se pudo copiar.
     * La base y su `-wal` se copian uno después del otro: si la app escribe entre los dos, no cuadran.
     */
    private fun <T> withCopy(app: AppFiles, name: String, found: List<String>, block: (Path, Boolean) -> T): T? {
        val raw = Files.createTempDirectory("testigo-chucker-")
        fun clear() = raw.listDirectoryEntries().forEach { it.deleteIfExists() }
        // La copia cruda no debe quedar en /tmp si la corrida se corta.
        Cleanup.register(raw) {
            clear()
            raw.deleteIfExists()
        }
        try {
            repeat(COPIES) { attempt ->
                if (attempt > 0) sleep(STABILITY_INTERVAL_MS)
                clear()
                val before = state(app, name)
                // Un -wal que nació después de listar la carpeta también cuenta.
                val names = before.map { it.name }.ifEmpty { listOf(name, "$name-wal", "$name-shm").filter { it in found } }
                val whole = names.map { file ->
                    val target = raw.resolve(file)
                    val copied = copy(adb("exec-out") + app.command("cat", app.path("databases/$file")), target)
                    if (!copied) target.deleteIfExists()
                    // `adb exec-out` sale con 0 aunque `cat` falle: el tamaño dice si llegó entero.
                    copied && before.firstOrNull { it.name == file }?.size.let { it == null || it == target.fileSize() }
                }.all { it }
                val still = whole && before == state(app, name)
                if (raw.resolve(name).isRegularFile() && ChuckerDatabase.healthy(raw.resolve(name)) && (still || attempt == COPIES - 1)) return block(raw, true)
            }
            return if (raw.resolve(name).isRegularFile()) block(raw, false) else null
        } finally {
            clear()
            raw.deleteIfExists()
            Cleanup.unregister(raw)
        }
    }

    /** Un archivo de la base en el dispositivo. [text] trae su tamaño y su hora; con `stat`, con fracciones de segundo. */
    private data class FileState(val name: String, val size: Long?, val text: String)

    /** El WAL se reusa sin cambiar de tamaño y `ls -l` da solo el minuto: con eso, una base que cambia parece quieta. */
    private fun state(app: AppFiles, name: String): List<FileState> {
        val names = listOf(name, "$name-wal", "$name-shm")
        val paths = names.map { app.path("databases/$it") }.toTypedArray()
        fun lines(vararg command: String) = runner.run(adb("shell") + app.command(*command, *paths), 30.seconds).stdout.lines().map { it.trim() }
            .mapNotNull { line -> names.firstOrNull { line.endsWith("databases/$it") }?.let { it to line } }
        return lines("stat", "-c", "%s:%y:%n").map { (file, line) -> FileState(file, line.substringBefore(':').toLongOrNull(), line) }
            .ifEmpty { lines("ls", "-l").map { (file, line) -> FileState(file, null, line) } }
    }

    /** Espera hasta que la base y su WAL no cambien entre dos lecturas (máximo ~10 s). */
    private fun waitUntilStable(app: AppFiles, name: String) {
        var previous: List<FileState>? = null
        repeat(STABILITY_CHECKS) {
            val current = state(app, name)
            if (current == previous) return
            previous = current
            sleep(STABILITY_INTERVAL_MS)
        }
    }

    /** Con una llamada en curso, espera hasta 2 s, lo mismo que el proxy. true si la base cambió. */
    private fun changes(app: AppFiles, name: String): Boolean {
        val before = state(app, name)
        repeat(PENDING_CHECKS) {
            sleep(STABILITY_INTERVAL_MS)
            if (state(app, name) != before) {
                waitUntilStable(app, name)
                return true
            }
        }
        return false
    }

    private fun adb(vararg args: String) = listOf(adb.toString(), "-s", serial) + args

    companion object {
        private val CHUCKER_DB = Regex("chucker.*\\.db")
        private const val STABILITY_CHECKS = 20
        private const val STABILITY_INTERVAL_MS = 500L
        private const val PENDING_CHECKS = 4
        private const val COPIES = 3

        /** La base de Chucker entre los archivos de `databases/`: la que pide [configured] o, con `auto`, `chucker*.db`. */
        fun databaseName(files: List<String>, configured: String): String? = when (configured) {
            "auto" -> files.firstOrNull { CHUCKER_DB.matches(it) }
            else -> configured.takeIf { it in files }
        }

        private fun missingDatabase(files: List<String>, configured: String): String {
            val found = files.filter { CHUCKER_DB.matches(it) }
            return if (configured != "auto" && found.isNotEmpty()) {
                "la app no tiene la base $configured (network.chucker_db); la de Chucker es ${found.joinToString(" o ")}: corrige la clave o déjala en auto"
            } else {
                "la app no tiene base de Chucker (¿hizo alguna llamada? Si este build no trae Chucker, captura la red con --network proxy)"
            }
        }
    }
}
