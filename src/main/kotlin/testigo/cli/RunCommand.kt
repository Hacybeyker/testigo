package testigo.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.nullableFlag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.split
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.github.ajalt.mordant.terminal.Terminal
import testigo.TestigoException
import testigo.ExitCode
import testigo.android.Adb
import testigo.android.AdbDeviceGuard
import testigo.android.AndroidSdk
import testigo.android.Screenshot
import testigo.config.ConfigEditor
import testigo.config.ConfigLoader
import testigo.config.LoadedProject
import testigo.config.NetworkFormat
import testigo.config.NetworkMode
import testigo.config.Profile
import testigo.config.ProjectConfig
import testigo.config.ProjectLocator
import testigo.config.RunOptions
import testigo.config.RunPlan
import testigo.config.RunPlanner
import testigo.logs.LogCapture
import testigo.maestro.FlowExecutor
import testigo.maestro.MaestroCli
import testigo.maestro.MaestroNotStarting
import testigo.maestro.RunResult
import testigo.maestro.StaleMaestro
import testigo.maestro.YamlFlowHeaderReader
import testigo.network.ChuckerCapture
import testigo.network.NetworkCollector
import testigo.network.proxy.ProxyCapture
import testigo.network.proxy.ProxySession
import testigo.policy.FlowLinter
import testigo.policy.FlowVariable
import testigo.policy.MaestroEnvironment
import testigo.policy.PolicyReport
import testigo.preflight.EvidencePlace
import testigo.preflight.TestigoHome
import testigo.preflight.Preflight
import testigo.process.Cleanup
import testigo.process.ProcessCommandRunner
import testigo.redact.RedactRules
import testigo.redact.Redactor
import testigo.report.Git
import testigo.report.RunContext
import testigo.report.RunReport
import testigo.util.detail
import testigo.video.Recorder
import testigo.video.ScreenRecorder
import java.io.IOException
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import kotlin.io.path.exists
import kotlin.io.path.name

/** [asker]: quién hace las preguntas del modo interactivo, o null si la terminal no puede; los tests pasan uno que responde solo. */
class RunCommand(private val asker: (Terminal) -> Asker? = MordantAsker::open) : CliktCommand(name = "run") {

    override fun help(context: Context): String =
        "Ejecuta flows de Maestro y genera la evidencia de cada uno. Sin --profile, --flows, --tags, --exclude-tags ni --app, " +
            "pregunta qué ejecutar. Usa --dry-run para ver el plan sin ejecutar nada."

    private val config by option("--config", help = "Ruta a testigo.yaml. Por defecto se busca desde la carpeta actual hacia arriba.")
        .path()
    private val profile by option("--profile", help = "Atajo de --record, --network y --logs: smoke, dev o evidencia. Por defecto, defaults.profile o dev.")
        .enum<Profile> { it.cliName }
    private val app by option("--app", help = "APK o AAB a probar. Por defecto, app.artifact de testigo.yaml.")
        .path()
    private val flows by option("--flows", help = "Flow o carpeta de flows; se puede repetir. Por defecto, flows de testigo.yaml o flows/.")
        .path()
        .multiple()
    private val tags by option("--tags", help = "Solo flows con alguno de estos tags, separados por coma; se puede repetir.")
        .split(",")
        .multiple()
    private val excludeTags by option("--exclude-tags", help = "Excluye flows con alguno de estos tags, separados por coma; se puede repetir.")
        .split(",")
        .multiple()
    private val record by option("--record", help = "Graba un video por flow. Por defecto, según el perfil.")
        .nullableFlag("--no-record")
    private val videoBitrate by option("--video-bitrate", help = "Calidad del video en Mbps, de 4 a 8. Por defecto, video.bitrate_mbps o 4.")
        .int()
    private val network by option("--network", help = "Captura de red: chucker (la base de Chucker de la app), proxy (la lee testigo, sin librería en la app) o none. " +
        "Por defecto, según el perfil y network.capture.")
        .enum<NetworkMode> { it.cliName }
    private val networkFormat by option("--network-format", help = "Formato de la red: txt, har o ambos. Por defecto, network.format o txt.")
        .enum<NetworkFormat> { it.cliName }
    private val logs by option("--logs", help = "Captura logcat, crashes y ANR. Por defecto, según el perfil.")
        .nullableFlag("--no-logs")
    private val device by option("--device", help = "Serial de adb del dispositivo. Por defecto, ANDROID_SERIAL o el único conectado.")
    private val env by option("--env", help = "Variable para los flows, KEY=VALOR; se puede repetir y gana sobre .env.testigo.")
        .convert { entry ->
            // Sin el valor en el mensaje: puede ser una credencial.
            if ('=' !in entry) fail("espera KEY=VALOR (para un valor vacío, KEY=)")
            entry.substringBefore('=') to entry.substringAfter('=')
        }
        .multiple()
    private val envFile by option("--env-file", help = "Archivo de variables. Por defecto, .env.testigo junto a testigo.yaml.")
        .path()
    private val out by option("--out", help = "Carpeta de evidencia. Por defecto, evidence.dir de testigo.yaml o evidence/.")
        .path()
    private val ci by option("--ci", help = "Sin preguntas; genera junit.xml.")
        .flag()
    private val dryRun by option("--dry-run", help = "Muestra el plan y revisa la política, sin tocar el dispositivo ni ejecutar nada.")
        .flag()
    private val keepRaw by option("--keep-raw", help = "Deja en raw/ los datos sin procesar. Solo para depurar. Por defecto, evidence.keep_raw.")
        .nullableFlag("--no-keep-raw")
    private val redact by option(
        "--redact",
        help = "Enmascara tokens, claves y datos personales y corre el leak scan. Por defecto, redact.enabled o no.",
    ).nullableFlag("--no-redact")
    private val repeat by option(
        "--repeat",
        help = "Corre los flows N veces seguidas, en rondas, y dice cuáles fallan solo a veces. De 1 a 20. Por defecto, 1.",
    ).int()
    private val flowTimeout by option(
        "--flow-timeout",
        help = "Segundos máximos de cada flow: pasado ese tiempo se corta Maestro y el flow falla. De 30 a 3600. " +
            "Por defecto, defaults.flow_timeout_s o 600.",
    ).int()
    private val save by option(
        "--save",
        help = "Guarda en testigo.yaml lo que pasaste con --app, --profile, --flows (uno solo), --video-bitrate, --network-format, " +
            "--redact u --out, para no repetirlo. En el modo interactivo, guarda lo elegido sin preguntar.",
    ).flag()

    override fun run() {
        val cwd = Path.of("").toAbsolutePath().normalize()
        if (tags.isNotEmpty() && tags.cleanedTags().isEmpty()) echo(EMPTY_TAGS)
        val given = RunOptions(
            config = config,
            profile = profile,
            app = app,
            flows = flows,
            tags = tags.cleanedTags(),
            excludeTags = excludeTags.cleanedTags(),
            record = record,
            videoBitrate = videoBitrate,
            network = network,
            networkFormat = networkFormat,
            logs = logs,
            device = device,
            env = env.toMap(),
            envFile = envFile,
            out = out,
            ci = ci,
            dryRun = dryRun,
            keepRaw = keepRaw,
            redact = redact,
            repeat = repeat,
            flowTimeout = flowTimeout,
        )

        val (plan, policy) = try {
            val project = ConfigLoader.load(given.config, cwd)
            val interactive = interactive()
            val answers = when {
                interactive -> ask(given, project, cwd)
                save -> Answers(given, SaveRequest.fromFlags(given, project, cwd))
                else -> Answers(given, save = null)
            }
            val planner = RunPlanner(cwd, YamlFlowHeaderReader(), System.getenv())
            val plan = planner.plan(answers.options, project)
            // La política y la forma de los flows se revisan siempre, también en --dry-run, y antes de tocar el dispositivo o Maestro.
            val policy = PolicyReport(
                lint = FlowLinter().lint(
                    plan.flows.map { it.path },
                    plan.project.config.app.packageName.takeIf { it != "auto" },
                    plan.env.variables(cwd) + MaestroEnvironment.passedToFlows(System.getenv())
                        .map { (name, value) -> FlowVariable(name, value, cwd.resolve("variable de la terminal")) },
                    skipped = (plan.discoveredFlows - plan.flows.toSet()).map { it.path },
                ),
                removedEnv = MaestroEnvironment.removedFrom(System.getenv()),
            )
            val saved = when {
                answers.save == null -> false
                dryRun -> false.also { echo("(--dry-run: no guardé nada en testigo.yaml)") }
                plan.flows.isEmpty() || !policy.lint.passed || policy.lint.problems.isNotEmpty() ->
                    false.also { echo("(no guardé nada en testigo.yaml: antes hay que corregir lo que detiene esta corrida)") }
                else -> persist(answers.save, project)
            }
            // Lo respondido ya quedó en testigo.yaml: el plan lo muestra como parte de testigo.yaml.
            val current = if (saved && interactive) planner.plan(answers.options, ConfigLoader.load(given.config, cwd)) else plan
            current to policy
        } catch (e: TestigoException) {
            echo("Error: ${e.message}", err = true)
            throw ProgramResult(e.exitCode.code)
        }

        echo(RunPlanRenderer.render(plan, dryRun, policy))

        if (!policy.lint.passed) {
            val count = policy.lint.violations.size
            echo(
                "\nError: la política local-only bloqueó la corrida ($count ${if (count == 1) "violación" else "violaciones"}). " +
                    "Maestro no se ejecutó.",
                err = true,
            )
            throw ProgramResult(ExitCode.POLICY.code)
        }

        val problems = policy.lint.problems
        if (problems.isNotEmpty()) {
            val count = if (problems.size == 1) "un archivo de flows: corrígelo" else "${problems.size} archivos de flows: corrígelos"
            echo("\nError: Maestro no aceptaría $count como dice arriba. Maestro no se ejecutó.", err = true)
            throw ProgramResult(ExitCode.ENVIRONMENT.code)
        }

        val preflightStep = Preflight(
            runner = ProcessCommandRunner(),
            sdk = { AndroidSdk.locate() },
            home = TestigoHome.dir(),
            confirm = ::confirm,
            progress = { echo("  $it") },
        )
        val noFlows = "No hay flows que ejecutar: revisa --flows, --tags y --exclude-tags.".takeIf { plan.flows.isEmpty() }
        val noEvidence = EvidenceFolder.problem(plan.out.value, cwd)
        if (dryRun) {
            val noApp = try {
                preflightStep.checkArtifact(plan).let { null }
            } catch (e: TestigoException) {
                e.message
            }
            val reasons = listOfNotNull(noApp, noFlows, noEvidence)
            if (reasons.isNotEmpty()) echo(reasons.joinToString("\n", prefix = "\nAsí no correría\n") { "  ✖ $it" })
            return
        }
        listOfNotNull(noFlows, noEvidence).firstOrNull()?.let {
            echo("\nError: $it", err = true)
            throw ProgramResult(ExitCode.ENVIRONMENT.code)
        }

        Cleanup.watch()
        echo("\nPreflight")
        val place = EvidencePlace(plan.out.value)
        val version: Result<String>
        val (maestro, preflight) = try {
            preflightStep.checkArtifact(plan)
            place.check()
            val maestro = MaestroCli.locate()
            // Antes de instalar la app: si Maestro no arranca, no hay nada que correr.
            version = runCatching { maestro.checkedVersion() }
            version.exceptionOrNull()?.let {
                if (it is MaestroNotStarting) throw TestigoException("Maestro no arranca: ${it.message}. Revísalo con testigo doctor.")
            }
            maestro to preflightStep.run(plan)
        } catch (e: TestigoException) {
            Cleanup.settle()
            echo("Error: ${e.message}", err = true)
            throw ProgramResult(e.exitCode.code)
        }
        val installed = version.getOrNull()
        echo("  Maestro        ${installed ?: "versión desconocida: ${version.exceptionOrNull()?.message}"}")
        val pinned = plan.project.config.maestro.version
        val proxy = if (plan.network.value == NetworkMode.PROXY) {
            try {
                ProxySession.prepare(
                    Adb(preflight.adb, ProcessCommandRunner()), preflight.device.serial, preflight.device.sdk, preflight.app,
                    plan.project.config.network.hosts, TestigoHome.dir(),
                )
            } catch (e: TestigoException) {
                Cleanup.settle()
                echo("Error: ${e.message}", err = true)
                throw ProgramResult(e.exitCode.code)
            }
        } else {
            null
        }
        val warnings = place.warnings() + preflight.warnings + proxy?.warnings.orEmpty() +
            listOfNotNull(pinned?.takeIf { installed != null && it != installed }?.let { "Maestro $installed instalado, pero testigo.yaml fija $it." })
        val config = plan.project.config
        // El repo del artefacto (la app, con el branch del ticket) y, si no, el de la suite. Solo lectura local.
        var gitProblem: String? = null
        val git = Git.read(
            listOf(preflight.app.artifact.path.parent, plan.project.dir),
            Regex(config.evidence.ticketPattern),
            ProcessCommandRunner(withoutEnv = Git.HOOK_ENV),
            onProblem = { gitProblem = gitProblem ?: it },
        )
        echo("  Git            ${git?.label ?: gitProblem?.let { "no se pudo leer: $it" } ?: "no es un repo de git"}")
        warnings.forEach { echo("  ! $it") }

        echo("\nFlows")
        val stale = StaleMaestro.of(
            TestigoHome.dir().resolve("run"),
            preflight.device.serial,
            deleteVideo = { ScreenRecorder.deleteLeftover(preflight.adb, preflight.device.serial, ProcessCommandRunner(), it) },
            restorePointer = { ScreenRecorder.restorePointer(preflight.adb, preflight.device.serial, ProcessCommandRunner(), it) },
        )
        val recorder: ((String) -> Recorder)? = if (plan.record.value) {
            { serial -> ScreenRecorder(preflight.adb, serial, plan.videoBitrate.value, ProcessCommandRunner(), rememberPointer = stale::pointer) }
        } else {
            null
        }
        val logCapture = { serial: String ->
            LogCapture(
                adb = preflight.adb,
                serial = serial,
                packageName = preflight.app.packageName,
                uid = preflight.appUid,
                sdk = preflight.device.sdk,
                runner = ProcessCommandRunner(),
                keepRaw = plan.keepRaw.value,
                stateDir = TestigoHome.dir().resolve("run"),
            )
        }
        val networkCapture: ((String) -> NetworkCollector)? = when (plan.network.value) {
            NetworkMode.CHUCKER -> { serial ->
                ChuckerCapture(
                    adb = preflight.adb,
                    serial = serial,
                    packageName = preflight.app.packageName,
                    database = config.network.chuckerDb,
                    hosts = config.network.hosts,
                    slowMs = config.alerts.slowMs,
                    keepRaw = plan.keepRaw.value,
                    format = plan.networkFormat.value,
                    runner = ProcessCommandRunner(),
                )
            }
            NetworkMode.PROXY -> { serial ->
                ProxyCapture(
                    adb = preflight.adb,
                    serial = serial,
                    hosts = config.network.hosts,
                    slowMs = config.alerts.slowMs,
                    format = plan.networkFormat.value,
                    session = requireNotNull(proxy),
                    runner = ProcessCommandRunner(),
                    keepRaw = plan.keepRaw.value,
                )
            }
            NetworkMode.NONE -> null
        }
        val rules = if (plan.redact.value) RedactRules.of(config.redact) else null
        val terminalEnv = MaestroEnvironment.toMask(System.getenv())
        var written = true
        fun report(result: RunResult) {
            val report = try {
                RunReport.write(
                    result,
                    RunContext(
                        profile = plan.profile.value.cliName,
                        device = preflight.device,
                        app = preflight.app,
                        maestroVersion = installed,
                        git = git,
                        options = options(plan),
                        ci = plan.ci,
                    ),
                    cwd,
                    rules?.let { Redactor(it, terminalEnv + plan.env.values) } ?: Redactor.NONE,
                )
            } catch (e: IOException) {
                written = false
                echo("! No se pudo escribir el resumen de la corrida: ${e.detail(result.dir)}", err = true)
                null
            }
            echo(RunResultRenderer.render(result, cwd, report?.summary))
        }
        val result = FlowExecutor(
            maestro,
            recorder = recorder,
            logs = logCapture.takeIf { plan.logs.value },
            network = networkCapture,
            rules = rules,
            terminalEnv = terminalEnv,
            keepRaw = plan.keepRaw.value,
            timeout = plan.flowTimeout.value.seconds,
            stale = stale,
            space = place::problem,
            staleLogs = { logCapture(preflight.device.serial).closeStale() },
            guard = AdbDeviceGuard(
                Adb(preflight.adb, ProcessCommandRunner()), preflight.device.serial, preflight.app.packageName, preflight.device.sdk, preflight.device.user,
                onWait = { echo("    … espero al dispositivo (hasta 3 minutos): $it") },
            ),
            screenshot = Screenshot(preflight.adb, preflight.device.serial)::take,
            progress = { echo("  $it") },
        ).run(
            plan.flows,
            preflight.device.serial,
            plan.env.values,
            plan.out.value,
            appId = preflight.app.packageName,
            runSuffix = Git.runSuffix(git),
            repeat = plan.repeat,
            report = ::report,
        )
        if (result.exitCode != ExitCode.OK) throw ProgramResult(result.exitCode.code)
        if (!written) throw ProgramResult(ExitCode.ENVIRONMENT.code)
    }

    /** Sin flags de selección, con `--ci` apagado y en una terminal: se pregunta qué ejecutar. */
    private fun interactive(): Boolean {
        if (ci || profile != null || flows.isNotEmpty() || tags.isNotEmpty() || excludeTags.isNotEmpty() || app != null) return false
        val info = terminal.terminalInfo
        return info.inputInteractive && info.outputInteractive
    }

    /**
     * Las preguntas del modo interactivo. Si la terminal no permite listas, sigue con lo de `testigo.yaml`. Al final ofrece
     * guardar en `testigo.yaml` lo que tiene lugar ahí (la app y el perfil), sin tocar el resto del archivo.
     */
    private fun ask(given: RunOptions, project: LoadedProject, cwd: Path): Answers {
        val flags = if (save) SaveRequest.fromFlags(given, project, cwd) else null
        val asker = asker(terminal)
        if (asker == null) {
            echo("! Esta terminal no deja mostrar las listas: sigo con lo de testigo.yaml. Para elegir, usa --profile, --flows y --app.", err = true)
            return Answers(given, flags)
        }
        // Sin suite no hay qué elegir: mejor decirlo antes de la primera pregunta.
        if (project.file == null && !project.dir.resolve(ProjectConfig.DEFAULT_FLOWS).exists()) throw TestigoException(ProjectLocator.NOT_FOUND)
        val questions = InteractiveRun(asker, YamlFlowHeaderReader(), cwd)
        val answers = questions.ask(given, project) ?: cancelled()
        val edits = questions.saveable(answers, project)
        val file = project.file
        val save = when {
            flags != null -> SaveRequest(edits, questions.unsaveable(answers, project)) + flags
            // Con --dry-run no se guarda nada: tampoco se pregunta.
            dryRun || edits.isEmpty() || file == null -> null
            questions.askSave(edits, file.name) ?: cancelled() -> SaveRequest(edits)
            else -> null
        }
        echo()
        return Answers(answers, save)
    }

    /** Con qué se corre y qué se guarda en `testigo.yaml` si la corrida puede empezar; null: no se pidió guardar. */
    private class Answers(val options: RunOptions, val save: SaveRequest?)

    private fun cancelled(): Nothing {
        echo("Cancelado: no se ejecutó nada.")
        throw ProgramResult(ExitCode.CANCELLED.code)
    }

    /** true si escribió testigo.yaml. Un problema al guardar no detiene la corrida. */
    private fun persist(request: SaveRequest, project: LoadedProject): Boolean {
        val file = project.file
        if (file == null) {
            echo("! --save: no hay testigo.yaml donde guardar; créalo con testigo init.", err = true)
            return false
        }
        if (!request.requested) {
            echo(
                "! --save: no hay nada que guardar. Se guarda lo de --app, --profile, --flows, --video-bitrate, --network-format, " +
                    "--redact y --out; para la captura, usa --profile.",
                err = true,
            )
            return false
        }
        request.skipped.forEach { echo("! --save no guardó $it", err = true) }
        if (request.edits.isEmpty()) {
            if (request.skipped.isEmpty()) echo("${file.name} ya tiene esos valores: no cambié nada.")
            return false
        }
        return try {
            ConfigEditor.save(file, request.edits)
            echo("✔ Guardado en ${file.name}: " + request.edits.joinToString(", ") { it.key })
            true
        } catch (e: TestigoException) {
            echo("! No pude guardar en ${file.name}: ${e.message}", err = true)
            false
        }
    }

    /** Opciones resueltas para `metadata.json`: de las variables, solo los nombres. */
    private fun options(plan: RunPlan): Map<String, Any?> = linkedMapOf(
        "profile" to plan.profile.value.cliName,
        "record" to plan.record.value,
        "video_bitrate_mbps" to plan.videoBitrate.value.takeIf { plan.record.value },
        "network" to plan.network.value.cliName,
        "network_format" to plan.networkFormat.value.cliName.takeIf { plan.network.value != NetworkMode.NONE },
        "logs" to plan.logs.value,
        "redact" to plan.redact.value,
        "keep_raw" to plan.keepRaw.value,
        "repeat" to plan.repeat,
        "flow_timeout_s" to plan.flowTimeout.value,
        "ci" to plan.ci,
        "tags" to plan.tags,
        "exclude_tags" to plan.excludeTags,
        "env_keys" to plan.env.values.keys.sorted(),
        "command" to EquivalentCommand.build(plan),
    )

    /** Pregunta antes de algo que borra datos. Sin terminal o con --ci, la respuesta es no. */
    private fun confirm(question: String): Boolean {
        // No System.console(): en Java 22 a 24 existe también sin terminal, y un `s` que llega por un pipe borraría datos.
        if (ci || !terminal.terminalInfo.inputInteractive) return false
        echo("  $question [s/N] ", trailingNewline = false)
        return readlnOrNull()?.trim()?.lowercase() in setOf("s", "si", "sí", "y", "yes")
    }
}

/** Sin tags no filtra: con `--tags "$TAGS"` y la variable vacía, va toda la suite. */
internal const val EMPTY_TAGS = "! --tags está vacío: no filtra, van todos los flows."

/** Los tags de una opción que se puede repetir: `--tags a,b --tags c` son los tres. */
internal fun List<List<String>>.cleanedTags(): List<String> = flatten().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
