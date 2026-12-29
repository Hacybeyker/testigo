package testigo.maestro

import testigo.ExitCode
import testigo.android.DeviceGuard
import testigo.config.RedactPreset
import testigo.logs.LogCollector
import testigo.logs.LogOutcome
import testigo.network.NetworkCollector
import testigo.network.NetworkOutcome
import testigo.network.StepNetwork
import testigo.process.Cleanup
import testigo.TestigoException
import testigo.redact.EvidenceFiles
import testigo.redact.EvidenceStatus
import testigo.redact.Leak
import testigo.redact.LeakAdvice
import testigo.redact.LeakScanner
import testigo.redact.RawEvidence
import testigo.redact.RedactRules
import testigo.redact.Redactor
import testigo.report.SelfContainedReport
import testigo.util.deleteTree
import testigo.util.detail
import testigo.util.ensureDirectory
import testigo.util.reason
import testigo.video.Recorder
import testigo.video.VideoOutcome
import testigo.video.VideoSession
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.text.Normalizer
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.writeText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

enum class FlowStatus(val symbol: String, val label: String) {
    PASSED("✓", "pasó"),
    FAILED("✗", "falló"),
}

data class FlowResult(
    val name: String,
    val flow: FlowFile,
    val dir: Path,
    val status: FlowStatus,
    val duration: Duration,
    val report: Path?,
    /** Por qué falló, ya sin valores de variables. null si pasó. */
    val reason: String?,
    val videos: List<Path> = emptyList(),
    /** Por qué no hay video, si se pidió y no se pudo grabar. */
    val videoNote: String? = null,
    /** Lo que hay que saber de la captura de logcat: que faltan líneas o que no se pudo revisar si la app crasheó. */
    val logsNote: String? = null,
    val logcat: Path? = null,
    /** Resumen del crash de la app (la excepción), si hubo. */
    val crash: String? = null,
    val crashFile: Path? = null,
    /** Por qué Android dijo que la app no respondía (ANR), si pasó. */
    val anr: String? = null,
    val anrFile: Path? = null,
    /** Red del flow; null si no se pidió. */
    val network: NetworkOutcome? = null,
    /** Lo que el leak scan encontró sin enmascarar en la evidencia del flow. */
    val leaks: List<Leak> = emptyList(),
    /** Lo que parece un dato y no es seguro: se avisa, sin dejar la evidencia no apta. */
    val possibleLeaks: List<Leak> = emptyList(),
    /** Archivos binarios (video, capturas): no se pueden sanitizar. */
    val unscanned: List<Path> = emptyList(),
    /** Con `--repeat`: en qué ronda corrió, desde 1. */
    val attempt: Int = 1,
    /** Maestro no terminó en el tiempo máximo y testigo lo cortó. */
    val timedOut: Boolean = false,
    /** Lo que mostraba la pantalla al agotarse el tiempo. null si no se agotó o no se pudo tomar. */
    val screenshot: Path? = null,
    /** Algo del dispositivo que explica un fallo sin que sea de la app, como un reinicio. null si nada. */
    val deviceNote: String? = null,
    /** Cómo se muestra: el `name` tal cual. [name] es el de la carpeta. */
    val title: String = name,
    /** Por qué no se pudo guardar lo de Maestro (un disco lleno, por ejemplo). El resultado del flow vale igual. */
    val evidenceNote: String? = null,
    /** Lo primero que el disco de esta máquina no dejó guardar, sea de Maestro, de los logs o de la red: los flows siguientes tampoco se podrían guardar. */
    val unsaved: String? = null,
)

data class RunResult(
    val dir: Path,
    val flows: List<FlowResult>,
    val duration: Duration,
    /** `--keep-raw`: cada flow tiene datos sin sanitizar en `raw/`. */
    val keepRaw: Boolean = false,
    /** Con `--redact`: la evidencia se sanitizó y pasó el leak scan. */
    val sanitized: Boolean = false,
    /** Con `--redact`: los de `redact.presets`. */
    val presets: Set<RedactPreset> = emptySet(),
    val startedAt: ZonedDateTime = ZonedDateTime.now(),
    /** `--repeat`: cuántas rondas corrieron. [flows] trae una entrada por corrida, ronda tras ronda. */
    val repeat: Int = 1,
    /** Por qué la corrida se detuvo antes de terminar (el dispositivo dejó de estar listo); null si llegó al final. */
    val aborted: String? = null,
    /** Corridas que no llegaron a ejecutarse por [aborted]. */
    val notRun: Int = 0,
    /** La cortó Ctrl+C o una señal: [aborted] dice eso, y el proceso termina con el código de la señal. */
    val cancelled: Boolean = false,
    /** Con [cancelled]: el flow que quedó a medias, con lo que se pudo guardar. No cuenta en [flows]: no pasó ni falló. */
    val interrupted: FlowResult? = null,
) {
    /** Nombre de la carpeta de la corrida: `20261016-201344_PROJ-123_a1b2c3d`. */
    val id: String get() = dir.fileName.toString()
    val failed: Int get() = flows.size - passed

    val passed: Int get() = flows.count { it.status == FlowStatus.PASSED }

    /** Los que tienen evidencia: los que terminaron y el que quedó a medias. */
    val saved: List<FlowResult> get() = flows + listOfNotNull(interrupted)
    val leaks: List<Leak> get() = saved.flatMap { it.leaks }
    val leakAdvice: LeakAdvice get() = LeakAdvice.of(leaks, presets)

    /** Con `--redact`: cuántas imágenes y videos hay, que nadie enmascaró ni revisó. */
    val unscanned: Int get() = if (sanitized) saved.sumOf { it.unscanned.size } else 0

    /** Cada flow con sus corridas, en el orden de la primera ronda. */
    val stability: List<FlowStability> get() = flows.groupBy { it.name }.map { (name, runs) -> FlowStability(name, runs, runs.first().title) }

    /** Los flows que pasaron unas veces y fallaron otras. */
    val flaky: List<String> get() = stability.filter { it.flaky }.map { it.name }

    /** Cómo se nombra una corrida: `login` o, con `--repeat`, `login #2`. */
    fun label(flow: FlowResult): String = if (repeat > 1) "${flow.title} #${flow.attempt}" else flow.title

    /** Lo que se pidió y no se pudo guardar entero. El mismo motivo va una sola vez, con todas las corridas a las que les falta. */
    val missing: List<MissingEvidence>
        get() = saved.flatMap { flow ->
            listOfNotNull(
                flow.evidenceNote?.let { ("Maestro" to it) to flow },
                flow.network?.note?.let { ("Red" to it) to flow },
                flow.logsNote?.let { ("Logs" to it) to flow },
                flow.videoNote?.let { ("Video" to it) to flow },
            )
        }.groupBy({ it.first }, { it.second }).map { (evidence, flows) -> MissingEvidence(evidence.first, evidence.second, flows.map(::label)) }

    val evidenceStatus: EvidenceStatus
        get() = when {
            !sanitized -> EvidenceStatus.SIN_SANITIZAR
            leaks.isEmpty() -> EvidenceStatus.OK
            else -> EvidenceStatus.NO_APTA
        }

    /** Un leak pesa más que un flow fallido: la evidencia no se puede compartir. Una corrida interrumpida es del entorno. */
    val exitCode: ExitCode
        get() = when {
            cancelled -> ExitCode.CANCELLED
            leaks.isNotEmpty() -> ExitCode.LEAK
            aborted != null -> ExitCode.ENVIRONMENT
            passed == flows.size -> ExitCode.OK
            else -> ExitCode.FLOW_FAILED
        }
}

/** [what] (`Maestro`, `Red`, `Logs` o `Video`) no está completo en [runs], por [reason]. */
data class MissingEvidence(val what: String, val reason: String, val runs: List<String>)

/** Las corridas de un flow con `--repeat`: si pasó siempre, a veces o nunca. */
data class FlowStability(val name: String, val runs: List<FlowResult>, val title: String = name) {
    val passed: Int get() = runs.count { it.status == FlowStatus.PASSED }
    val stable: Boolean get() = passed == runs.size
    val flaky: Boolean get() = passed in 1 until runs.size
    val label: String get() = when {
        stable -> "estable"
        flaky -> "intermitente"
        else -> "falla siempre"
    }
    val meanDuration: Duration get() = runs.map { it.duration }.reduce(Duration::plus) / runs.size
}

/**
 * Paso 4 del ciclo de una corrida: un `maestro test` por flow, cada uno con su carpeta de evidencia.
 * Así la evidencia de cada flow queda aislada aunque otro falle.
 * Con [rules], todo lo de texto se sanitiza antes de entrar a `evidence/` y al final se pasa el leak scan.
 */
class FlowExecutor(
    private val maestro: MaestroCli,
    /** null: sin video. Si no, crea el grabador para el dispositivo de la corrida. */
    private val recorder: ((device: String) -> Recorder)? = null,
    /** null: sin logs. Si no, crea la captura de logcat y crashes para el dispositivo. */
    private val logs: ((device: String) -> LogCollector)? = null,
    /** null: sin red. Si no, crea la captura de red (Chucker) para el dispositivo. */
    private val network: ((device: String) -> NetworkCollector)? = null,
    /** null (por defecto): sin sanitizar, la evidencia queda tal cual para replicar los requests, y sin leak scan. */
    private val rules: RedactRules? = null,
    /** Las que Maestro toma de la terminal y pasa a los flows: su valor se trata como el de las variables de la corrida. */
    private val terminalEnv: Map<String, String> = emptyMap(),
    /** `--keep-raw`: los crudos de Maestro quedan en `<flow>/raw/maestro/`. */
    private val keepRaw: Boolean = false,
    /** Tiempo máximo de cada flow: pasado ese tiempo se corta Maestro y el flow falla. */
    private val timeout: Duration = MaestroCli.DEFAULT_TIMEOUT,
    /** Lo que se espera antes del flow siguiente si a Maestro hubo que matarlo. */
    private val sessionTtl: Duration = MaestroCli.SESSION_TTL,
    /** null: no se revisa el dispositivo. Si no, se revisa antes y después de cada flow. */
    private val guard: DeviceGuard? = null,
    /** Se pregunta antes de cada flow: por qué no hay espacio para otro, o null. */
    private val space: () -> String? = { null },
    /** null: sin captura. Si no, guarda la pantalla en el archivo que recibe; false si no pudo. */
    private val screenshot: ((Path) -> Boolean)? = null,
    /** null: no se anota el Maestro en curso ni se busca el de una corrida anterior. */
    private val stale: StaleMaestro? = null,
    /** Cierra la captura de logcat que dejó una corrida anterior; también si esta no guarda logs. */
    private val staleLogs: () -> List<String> = { emptyList() },
    /** Lo que se espera a que se guarde lo de un flow interrumpido. */
    private val saveLimit: Duration = SAVE_LIMIT,
    /** Con su zona: en la hora que se repite al cambiar el horario, la fecha sola no dice cuál es. */
    private val now: () -> ZonedDateTime = ZonedDateTime::now,
    private val progress: (String) -> Unit = {},
) {
    /** Al último Maestro hubo que matarlo: su sesión sigue anotada en el dispositivo por un rato. */
    private var heldSession = false

    /**
     * [appId] se usa en la copia para grabar cuando el flow no lo declara. [runSuffix] va después de la fecha en el
     * nombre de la carpeta de la corrida (ticket y commit). Con [repeat] mayor a 1, la lista entera corre esas veces, ronda
     * tras ronda, y cada corrida deja su evidencia en `<flow>/<ronda>/`. [report] recibe el resultado una sola vez, también si
     * testigo se cierra a la mitad: ahí, desde el hilo que lo cierra y con lo que ya corrió.
     */
    fun run(
        flows: List<FlowFile>,
        device: String,
        env: Map<String, String>,
        evidenceRoot: Path,
        appId: String,
        runSuffix: String = "",
        repeat: Int = 1,
        report: (RunResult) -> Unit = {},
    ): RunResult = try {
        runRounds(flows, device, env, evidenceRoot, appId, runSuffix, repeat, report)
    } finally {
        // Al salir bien también corre el cierre de la JVM: ya no hay nada que informar.
        Cleanup.beforeClosing(null)
    }

    private fun runRounds(
        flows: List<FlowFile>,
        device: String,
        env: Map<String, String>,
        evidenceRoot: Path,
        appId: String,
        runSuffix: String,
        repeat: Int,
        report: (RunResult) -> Unit,
    ): RunResult {
        require(repeat >= 1) { "repeat debe ser 1 o más: $repeat" }
        val started = System.nanoTime()
        val startedAt = now()
        val runDir = createRunDir(evidenceRoot, startedAt.format(RUN_ID) + runSuffix)
        val names = uniqueNames(flows)
        val titles = titles(flows, names)
        val redactor = rules?.let { Redactor(it, terminalEnv + env) } ?: Redactor.NONE
        val total = flows.size * repeat
        val ledger = Ledger()
        fun result(aborted: String?, cancelled: Boolean = false) = RunResult(
            dir = runDir,
            flows = ledger.results.toList(),
            duration = (System.nanoTime() - started).nanoseconds,
            keepRaw = keepRaw,
            sanitized = rules != null,
            presets = rules?.presets.orEmpty(),
            startedAt = startedAt,
            repeat = repeat,
            aborted = aborted,
            notRun = if (aborted != null) total - ledger.results.size - (if (ledger.running != null) 1 else 0) else 0,
            cancelled = cancelled,
            interrupted = ledger.interrupted?.let { it.copy(title = titles[names.indexOf(it.name)]) },
        )
        Cleanup.beforeClosing {
            report(result(saveInterrupted(ledger, runDir), cancelled = true))
            if (Cleanup.pending() > 0) progress("! Dejo el dispositivo como estaba (si adb no contesta, puede tardar)")
        }
        heldSession = stale?.close()?.let { closed ->
            closed.notes.forEach { progress("! $it") }
            closed.forced
        } == true
        staleLogs().forEach { progress("! $it") }
        var aborted: String? = null
        // Tras un timeout o un reinicio, el driver de Maestro puede haber quedado a medias: el flow siguiente lo reinstala.
        var freshDriver = false
        rounds@ for (attempt in 1..repeat) {
            for ((index, flow) in flows.withIndex()) {
                Cleanup.stopIfClosing()
                val name = names[index]
                val position = (attempt - 1) * flows.size + index + 1
                val round = if (repeat > 1) " · ronda $attempt de $repeat" else ""
                progress("▶ ${titles[index]} ($position/$total$round)")
                if (heldSession) {
                    progress("  ! Maestro se cortó sin soltar el dispositivo: espero ${format(sessionTtl)}")
                    Thread.sleep(sessionTtl.inWholeMilliseconds)
                    heldSession = false
                }
                val full = space()
                if (full != null) {
                    aborted = full
                    progress("  ✗ $full")
                    break@rounds
                }
                val check = guard?.beforeFlow()
                check?.notes?.forEach { progress("  ! $it") }
                if (check?.problem != null) {
                    aborted = check.problem
                    progress("  ✗ ${check.problem}")
                    break@rounds
                }
                val dir = if (repeat > 1) runDir.resolve(name).resolve(attempt.toString()) else runDir.resolve(name)
                val result = try {
                    runFlow(
                        flow, name, dir, device, env, redactor, appId,
                        reinstallDriver = position == 1 || freshDriver || check?.restarted == true,
                        attempt = attempt,
                        restartedBefore = check?.restarted == true,
                        ledger = ledger,
                    ).copy(title = titles[index])
                } catch (e: TestigoException) {
                    if (e.exitCode != ExitCode.ENVIRONMENT) throw e
                    // El flow no llegó a correr (adb no contesta, por ejemplo): los siguientes tampoco podrían.
                    Cleanup.settle()
                    aborted = e.message
                    progress("  ✗ ${e.message}")
                    break@rounds
                } catch (e: IOException) {
                    Cleanup.settle()
                    aborted = "$name no se pudo empezar: ${e.detail(evidenceRoot)}."
                    progress("  ✗ $aborted")
                    break@rounds
                }
                freshDriver = result.timedOut || result.deviceNote != null
                ledger.results += result
                ledger.running = null
                Cleanup.saving = false
                val crash = when {
                    result.crash != null -> " (crash de la app)"
                    result.anr != null -> " (la app dejó de responder)"
                    else -> ""
                }
                val leaks = if (result.leaks.isNotEmpty()) " · datos sin enmascarar" else ""
                val timedOut = if (result.timedOut) " · cortado por el tiempo máximo" else ""
                progress("  ${result.status.symbol} ${result.status.label}$crash$timedOut · ${format(result.duration)}$leaks")
                result.deviceNote?.let { progress("  ! $it") }
                if (result.unsaved != null) {
                    // Un disco lleno o una carpeta de solo lectura: los siguientes tampoco se podrían guardar.
                    aborted = "la evidencia de $name no se pudo guardar: ${result.unsaved}."
                    progress("  ✗ $aborted")
                    break@rounds
                }
            }
        }
        // Si testigo se está cerrando, ya lo informa el cierre, con lo mismo.
        return result(aborted).also { done ->
            Cleanup.uninterrupted {
                Cleanup.beforeClosing(null)
                report(done)
            }
        }
    }

    /** Lo que lleva la corrida. Lo escribe su hilo y lo lee el que cierra testigo. */
    private class Ledger {
        val results = CopyOnWriteArrayList<FlowResult>()

        /** La carpeta del flow cuyo Maestro ya arrancó y que todavía no está en [results]. */
        @Volatile
        var running: Path? = null

        @Volatile
        var maestro: ProcessHandle? = null

        @Volatile
        var interrupted: FlowResult? = null
    }

    /**
     * testigo se está cerrando con un flow en marcha: cierra Maestro y le da un momento al hilo de la corrida para que guarde
     * lo que haya. Devuelve cómo contarlo. Lo que no se llegó a sanitizar y revisar no se queda.
     */
    private fun saveInterrupted(ledger: Ledger, runDir: Path): String {
        val cut = "se cortó antes de terminar, con Ctrl+C o porque algo cerró testigo."
        val dir = ledger.running
        if (dir == null) {
            progress("! La corrida se cortó")
            return cut
        }
        // Con --repeat, la carpeta es la de la ronda: `entrar/2`.
        val name = runDir.relativize(dir)
        progress("! La corrida se cortó: guardo lo que hay de $name (puede tardar unos segundos)")
        ledger.maestro?.let { MaestroCli.close(it, MaestroCli.CLOSE_GRACE) }
        if (Cleanup.awaitRun(saveLimit) && (ledger.interrupted != null || ledger.running == null)) return cut
        // El hilo de la corrida sigue vivo: que no traiga nada más del dispositivo.
        Cleanup.saving = false
        if (rules != null) deleteTree(dir)
        return "$cut No se alcanzó a guardar la evidencia de $name, que estaba corriendo."
    }

    private fun runFlow(
        flow: FlowFile,
        name: String,
        dir: Path,
        device: String,
        env: Map<String, String>,
        redactor: Redactor,
        appId: String,
        reinstallDriver: Boolean,
        attempt: Int,
        restartedBefore: Boolean,
        ledger: Ledger,
    ): FlowResult {
        dir.createDirectories()
        // Maestro escribe fuera de evidence/: a la carpeta del flow solo entra lo ya sanitizado.
        val work = Files.createTempDirectory(StaleMaestro.WORK_PREFIX)
        val recording = recorder?.invoke(device)
        Cleanup.register(work) {
            deleteTree(work)
            // Si el video no se pudo borrar, la anotación se queda: con ella lo borra la corrida siguiente.
            if (recording?.leftover != true) stale?.clear()
        }
        val rawOutput = work.resolve(RAW_OUTPUT).createDirectories()
        val console = work.resolve(RAW_CONSOLE)
        var noVideo: String? = null
        val video = recording?.let {
            try {
                VideoSession(it, flow, appId)
            } catch (e: IOException) {
                noVideo = "no se grabó video: para grabar hay que escribir un archivo temporal junto al flow, y no se pudo (${e.reason()})"
                null
            }
        }
        stale?.record(process = null, work, video?.remote, video?.wrapper)
        val logCollector = logs?.invoke(device)
        val networkCollector = network?.invoke(device)
        var started = System.nanoTime()
        var captured: Path? = null
        val outcome = try {
            logCollector?.start(dir)
            networkCollector?.start()
            started = System.nanoTime()
            maestro.test(
                MaestroTest(
                    flow = video?.wrapper ?: flow.path,
                    device = device,
                    env = env,
                    report = work.resolve(RAW_REPORT),
                    outputDir = rawOutput,
                    sessionDir = work.resolve(RAW_SESSION),
                    console = console,
                    reinstallDriver = reinstallDriver,
                    timeout = timeout,
                ),
                onStart = {
                    stale?.record(it, work, video?.remote, video?.wrapper)
                    ledger.maestro = it
                    ledger.running = dir
                    Cleanup.saving = true
                },
                onTimeout = { captured = capture(work.resolve(SCREENSHOT)) },
            )
        } catch (e: Exception) {
            // La corrida se corta aquí y no llega a finish(): sin esto logcat seguiría corriendo y los buffers del dispositivo
            // quedarían agrandados.
            val _ = runCatching { logCollector?.abort() }
            deleteTree(work)
            Cleanup.unregister(work)
            if (recording?.leftover != true) stale?.clear()
            ledger.running = null
            Cleanup.saving = false
            throw e
        } finally {
            video?.close()
        }
        val duration = (System.nanoTime() - started).nanoseconds
        // Con Ctrl+C, Maestro termina un momento antes de que testigo empiece a cerrarse. Lo que haya se guarda como siempre.
        val cut = !outcome.timedOut && outcome.exitCode != 0 && Cleanup.interrupted()
        heldSession = outcome.forced
        val restartedDuring = !cut && guard?.restartedDuringFlow() == true
        val screenOff = !cut && !restartedDuring && guard?.screenOff() == true
        // El flow ya corrió: si adb deja de contestar o el disco se llena al guardar su evidencia, falta esa parte y se anota, pero
        // el resultado de este flow y los de los anteriores no se pierden.
        var unsaved: String? = null
        fun <T> orNote(failed: (String) -> T, action: () -> T): T = try {
            action()
        } catch (e: Exception) {
            if (e is IOException) unsaved = unsaved ?: e.detail(dir.parent)
            failed((e as? IOException)?.reason() ?: e.message ?: e.javaClass.simpleName)
        }
        val videoOutcome = video?.let { orNote({ note -> VideoOutcome(emptyList(), "no se pudo guardar el video: $note") }) { it.finish(dir) } }
        // Recién aquí: hasta traerlo, el video sigue en el dispositivo. Si tampoco se pudo borrar, lo borra la corrida siguiente.
        if (recording?.leftover != true) stale?.clear()
        val logOutcome = logCollector?.let { collector ->
            orNote({ note ->
                collector.abort()
                LogOutcome(null, null, null, "no se pudo guardar, ni revisar si la app se cerró por un error o dejó de responder: $note")
            }) { collector.finish(dir, redactor) }
        }
        logOutcome?.note?.let { progress("  ! logcat: $it") }
        logOutcome?.unsaved?.let { unsaved = unsaved ?: it.detail(dir.parent) }
        val networkOutcome = networkCollector?.let { orNote({ note -> NetworkOutcome(note = note) }) { it.finish(dir, redactor) } }
        var stepsFile: Path? = null
        // Desde aquí, un error de archivos no borra el resultado: el flow ya corrió.
        var evidenceNote: String? = null
        fun <T> saving(action: () -> T): T? = try {
            action()
        } catch (e: IOException) {
            evidenceNote = evidenceNote ?: e.detail(dir.parent)
            unsaved = unsaved ?: evidenceNote
            null
        }
        val screenshotFile = captured?.let { saving { Files.move(it, dir.resolve(SCREENSHOT), StandardCopyOption.REPLACE_EXISTING) } }
        val lastStep = if (outcome.timedOut || cut || outcome.exitCode >= SIGNALED) {
            LastStep.describe(rawOutput, terminalEnv + env, redactor::text)
        } else {
            null
        }
        // Antes de recoger, que con --keep-raw mueve los crudos: el motivo de un fallo tiene que salir aunque no se pueda guardar nada.
        val consoleText = saving { console.takeIf { it.exists() }?.let { redactor.text(EvidenceFiles.read(it)) } }.orEmpty()
        var bodySkipped = false
        try {
            // Antes de recoger: con --keep-raw, collect() mueve los crudos de donde se leen los pasos.
            val commands = saving { commandsJson(rawOutput) }
            stepsFile = saving { stepNetwork(name, networkOutcome, dir, commands, redactor) }
            bodySkipped = outcome.exitCode == 0 && commands != null && FlowBody.skipped(commands, flow.path)
            saving { collect(dir, work, redactor, consoleText, copyName = video?.wrapper?.nameWithoutExtension, flowName = flow.path.nameWithoutExtension) }
        } finally {
            deleteTree(work)
            Cleanup.unregister(work)
        }

        val report = dir.resolve("report.html")
        val hasReport = report.isRegularFile()
        val maestroReason = when {
            cut -> lastStep
            outcome.timedOut -> "superó el tiempo máximo de ${format(timeout)}: " + (lastStep?.let { "$it. " } ?: "") +
                "Maestro quedó colgado o el flow es más largo; si es lo segundo, sube --flow-timeout"
            bodySkipped -> "Maestro terminó bien, pero no ejecutó los comandos del flow (lo que va después de ---): solo los de onFlowStart y " +
                "onFlowComplete. No probó nada"
            outcome.exitCode == 0 && (hasReport || evidenceNote != null) -> null
            outcome.exitCode == 0 -> "Maestro terminó sin generar report.html"
            else -> maestroFailure(outcome.exitCode, consoleText, lastStep)
        }
        // Maestro falló y no se sabe por qué: con un crash o un ANR, la causa es esa.
        val unexplained = maestroReason != null && logOutcome?.crash == null && logOutcome?.anr == null
        val deviceNote = listOfNotNull(
            "el dispositivo se reinició antes de este flow".takeIf { restartedBefore },
            "el dispositivo se reinició o dejó de responder durante este flow".takeIf { restartedDuring },
            "adb perdió la conexión con el dispositivo durante este flow".takeIf { unexplained && !restartedDuring && logOutcome?.disconnected == true },
            "la pantalla estaba apagada al terminar este flow".takeIf { unexplained && screenOff },
        ).joinToString("; ").takeIf { it.isNotEmpty() }
        // Un crash o un ANR de la app es un fallo aunque Maestro haya terminado bien.
        val failure = listOfNotNull(
            logOutcome?.crash?.let { "crash de la app: $it" },
            logOutcome?.anr?.let { "la app dejó de responder (ANR): $it" },
            logOutcome?.exit?.takeIf { unexplained },
            maestroReason,
        )
        val reason = (listOfNotNull(deviceNote?.takeIf { failure.isNotEmpty() }?.let { "$it: no lo tomes como un defecto de la app" }) + failure)
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n")
        val scan = rules?.let { saving { LeakScanner.scan(dir, redactor) } }
        return FlowResult(
            name = name,
            flow = flow,
            dir = dir,
            status = if (reason == null && !cut) FlowStatus.PASSED else FlowStatus.FAILED,
            duration = duration,
            report = report.takeIf { hasReport },
            reason = reason,
            videos = videoOutcome?.files.orEmpty(),
            videoNote = noVideo ?: videoOutcome?.note,
            logsNote = logOutcome?.note,
            logcat = logOutcome?.logcat,
            crash = logOutcome?.crash,
            crashFile = logOutcome?.crashFile,
            anr = logOutcome?.anr,
            anrFile = logOutcome?.anrFile,
            network = networkOutcome?.copy(steps = stepsFile),
            leaks = scan?.leaks.orEmpty(),
            possibleLeaks = scan?.possible.orEmpty(),
            unscanned = scan?.unscanned.orEmpty(),
            attempt = attempt,
            timedOut = outcome.timedOut,
            screenshot = screenshotFile,
            deviceNote = deviceNote,
            evidenceNote = evidenceNote,
            unsaved = unsaved,
        ).also { if (cut) stopHere(it, ledger) }
    }

    /** testigo se está cerrando y ya tiene lo del flow: el que cierra sigue desde aquí, y este hilo no vuelve. */
    private fun stopHere(result: FlowResult, ledger: Ledger): Nothing {
        ledger.interrupted = result
        Cleanup.saving = false
        Cleanup.stopIfClosing()
        error("testigo se estaba cerrando")
    }

    /** La pantalla de un flow que se va a cortar. Nada de lo que falle aquí puede impedir que se cierre Maestro. */
    private fun capture(target: Path): Path? {
        val take = screenshot ?: return null
        if (runCatching { take(target) }.getOrDefault(false)) return target
        runCatching { target.deleteIfExists() }
        progress("  ! no se pudo tomar la captura de la pantalla")
        return null
    }

    /**
     * Pasa lo de Maestro a la carpeta del flow, sanitizado: `report.html` (además autocontenido) y, en
     * `<flow>/maestro/`, lo que escribió en `--test-output-dir` (que agrega una carpeta con fecha) y su consola.
     * Los binarios (capturas) se copian tal cual: no se pueden sanitizar. Sin `--redact`, todo: lo que no es UTF-8 se perdería.
     * Al grabar, Maestro corrió [copyName]: el reporte dice el nombre del flow de verdad, [flowName]. Sin extensión, que es como lo escribe Maestro.
     */
    private fun collect(dir: Path, work: Path, redactor: Redactor, console: String, copyName: String?, flowName: String) {
        val target = dir.resolve("maestro").createDirectories()
        val output = work.resolve(RAW_OUTPUT)
        val root = output.listDirectoryEntries().singleOrNull()?.takeIf { it.isDirectory() } ?: output
        // Maestro guarda el logcat de todo el dispositivo, con logs de otras apps. El de la app es logcat.txt.
        val files = walk(root).filter { it.fileName.toString() != MAESTRO_DEVICE_LOG }
        fun copy(file: Path, destination: Path) {
            destination.parent.createDirectories()
            if (redactor.active && EvidenceFiles.isText(file)) {
                destination.writeText(redactor.document(EvidenceFiles.read(file)))
            } else {
                Files.copy(file, destination, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        files.forEach { copy(it, target.resolve(root.relativize(it).toString())) }
        // El de la sesión repite el del flow, salvo que Maestro haya fallado antes de empezarlo: ahí es el único que lo explica.
        if (files.none { it.fileName.toString() == LastStep.LOG }) {
            walk(work.resolve(RAW_SESSION)).firstOrNull { it.fileName.toString() == LastStep.LOG }?.let { copy(it, target.resolve(LastStep.LOG)) }
        }

        target.resolve("console.txt").writeText(console)

        val report = work.resolve(RAW_REPORT)
        if (report.isRegularFile()) {
            // El reporte de Maestro carga Bootstrap desde un CDN: abrirlo saldría a internet.
            val html = SelfContainedReport.rewrite(EvidenceFiles.read(report)).let { if (copyName == null) it else it.replace(copyName, flowName) }
            dir.resolve("report.html").writeText(redactor.text(html))
        }

        if (keepRaw) {
            walk(work).forEach { file ->
                RawEvidence.keepOrDelete(file, dir, "maestro/" + work.relativize(file).toString(), keep = true)
            }
        }
    }

    /**
     * `network-steps.txt`: las llamadas de red agrupadas por el paso de Maestro que corría cuando salieron. Necesita los dos
     * lados (la red y `commands.json`); sin alguno, el flow queda sin esta vista y no es un error.
     */
    private fun stepNetwork(name: String, network: NetworkOutcome?, dir: Path, commands: String?, redactor: Redactor): Path? {
        if (network == null || network.calls.isEmpty() || commands == null) return null
        // Se enmascara lo que entra y no el texto ya armado: una variable `COD=404` no es el status de una llamada.
        val steps = StepTimeline.parse(redactor.document(commands))
        val text = StepNetwork.render(redactor.text(name), steps, network.calls, network.clock) ?: return null
        return dir.resolve("network-steps.txt").also { it.writeText(text) }
    }

    private fun walk(dir: Path): List<Path> =
        if (dir.exists()) Files.walk(dir).use { paths -> paths.filter { it.isRegularFile() }.toList() } else emptyList()

    private fun commandsJson(output: Path): String? = walk(output).firstOrNull { it.fileName.toString() == COMMANDS_FILE }?.let(EvidenceFiles::read)

    private fun createRunDir(root: Path, base: String): Path = try {
        val new = !root.exists()
        root.ensureDirectory()
        // La evidencia trae tokens y datos de la app: nunca debe terminar en un commit. El de la raíz, solo si la carpeta es de
        // testigo: con `--out .` haría que git ignore la suite entera.
        if (new) root.resolve(".gitignore").writeText(GITIGNORE)
        newRunDir(root, base).also { it.resolve(".gitignore").writeText(GITIGNORE) }
    } catch (e: IOException) {
        throw TestigoException("No se pudo crear la carpeta de la evidencia: ${e.detail(root)}. Elige otra con --out o evidence.dir.")
    }

    private fun newRunDir(root: Path, base: String): Path {
        var dir = root.resolve(base)
        var suffix = 2
        while (true) {
            try {
                return Files.createDirectory(dir)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // Otra corrida empezó en el mismo segundo.
                dir = root.resolve("$base-${suffix++}")
            }
        }
    }

    companion object {
        private const val MAESTRO_DEVICE_LOG = "device-logcat.txt"
        private const val COMMANDS_FILE = "commands.json"
        internal const val GITIGNORE = "# Generado por testigo: la evidencia no se sube al repo.\n*\n"

        /** Los archivos de testigo en la carpeta de la corrida, junto a las de los flows. */
        private val RUN_FILES = setOf("summary.md", "metadata.json", "junit.xml", ".gitignore")
        private const val RAW_OUTPUT = "output"
        private const val RAW_SESSION = "session"
        private const val RAW_CONSOLE = "console.txt"
        private const val RAW_REPORT = "report.html"
        private const val SCREENSHOT = "timeout.png"
        private val RUN_ID: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
        private val ANSI = Regex("\u001B\\[[0-9;?]*[A-Za-z]")

        /**
         * Nombre de la carpeta de cada flow: su `name` o el nombre del archivo, sin repetir. `Login` y `login` cuentan como
         * iguales: el disco de macOS no los distingue y la evidencia de uno pisaría la del otro.
         */
        internal fun uniqueNames(flows: List<FlowFile>): List<String> {
            val used = RUN_FILES.toMutableSet()
            return flows.map { flow ->
                val base = Normalizer.normalize(flow.header.name ?: flow.path.nameWithoutExtension, Normalizer.Form.NFD)
                    .replace(ACCENTS, "")
                    .replace(Regex("[^A-Za-z0-9._-]+"), "_")
                    .trim('_')
                    // Un nombre de carpeta admite 255 bytes, y adentro todavía van rutas largas.
                    .take(MAX_NAME)
                    .takeUnless { name -> name.all { it == '.' } } ?: "flow"
                val name = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { it.lowercase() !in used }
                used += name.lowercase()
                name
            }
        }

        /** La tilde de `ó` o la virgulilla de `ñ`, ya separadas de su letra: sin esto, `sesión` quedaba `sesi_n`. */
        private val ACCENTS = Regex("\\p{M}+")

        /** Cómo se muestra cada flow: su `name` tal cual o el nombre del archivo. Si dos se llaman igual, el de su carpeta ([names]). */
        internal fun titles(flows: List<FlowFile>, names: List<String>): List<String> {
            val titles = flows.map { (it.header.name ?: it.path.nameWithoutExtension).replace(Regex("\\s+"), " ").trim() }
            return titles.mapIndexed { index, title -> title.takeIf { it.isNotEmpty() && titles.count(it::equals) == 1 } ?: names[index] }
        }

        private const val MAX_NAME = 80

        /** CI mata a testigo poco después de pedirle que se cierre: mejor el resumen sin este flow que nada. */
        private val SAVE_LIMIT = 20.seconds

        /** El código de un proceso al que lo terminó una señal: 128 más su número. */
        private const val SIGNALED = 128
        private const val KILLED = SIGNALED + 9

        /** `Assert that "Error de red" is visible... COMPLETED`: nombra un error, y no lo es. */
        private val STEP_DONE = Regex("""\.\.\. ?(COMPLETED|RUNNING|SKIPPED|WARNED)$""")
        private val FAILURE_MARKERS = listOf("[Failed]", "❌", "Assertion is false", "Element not found", "Error", "Exception")

        /** Por qué falló Maestro. Si lo cerraron desde fuera, su consola no lo dice. */
        internal fun maestroFailure(exitCode: Int, console: String, lastStep: String?): String {
            if (exitCode >= SIGNALED) {
                val memory = if (exitCode == KILLED) ", quizá porque a esta máquina se le acabó la memoria" else ""
                return "algo cerró a Maestro antes de que terminara el flow (código $exitCode$memory)" + (lastStep?.let { "; $it" } ?: "")
            }
            val lines = lastLines(console) ?: return "Maestro terminó con código $exitCode, sin decir por qué"
            return if (lines.lines().any(::isFailure)) lines else "Maestro terminó con código $exitCode. Lo último que mostró:\n$lines"
        }

        private fun isFailure(line: String) = FAILURE_MARKERS.any { it in line } && !STEP_DONE.containsMatchIn(line)

        /** Lo que dice la consola de Maestro sobre el fallo: las líneas con error o, si no hay, las últimas. */
        internal fun lastLines(console: String, count: Int = 3): String? {
            val lines = console.lines()
                .map { it.replace(ANSI, "").trim().trimStart('║', '│', ' ') }
                .filter { it.isNotEmpty() && !it.startsWith("====") && !it.startsWith("/") && !Regex("^[A-Za-z]:\\\\").containsMatchIn(it) }
            val failures = lines.filter(::isFailure)
            return failures.ifEmpty { lines }.takeLast(count).takeIf { it.isNotEmpty() }?.joinToString("\n")
        }

        fun format(duration: Duration): String {
            val seconds = duration.inWholeMilliseconds / 1000.0
            return if (seconds < 60) {
                "%.1f s".format(java.util.Locale.ROOT, seconds)
            } else {
                "${duration.inWholeMinutes} min ${duration.inWholeSeconds % 60} s"
            }
        }

        /**
         * Tiene los crudos sin sanitizar: se insiste, porque algo que lanzó Maestro puede seguir escribiendo ahí. Si aun así no se
         * puede, no es motivo para perder la corrida.
         */
        private fun deleteTree(path: Path) {
            repeat(3) { attempt ->
                if (attempt > 0) Thread.sleep(100)
                if (runCatching { path.deleteTree() }.isSuccess) return
            }
        }
    }
}
