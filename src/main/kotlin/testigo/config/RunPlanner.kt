package testigo.config

import testigo.TestigoException
import testigo.artifact.Artifact
import testigo.artifact.ArtifactFormat
import testigo.maestro.FlowDiscovery
import testigo.maestro.FlowHeaderReader
import testigo.maestro.SuiteWarnings
import testigo.util.displayFrom
import testigo.util.readTextOrFail
import testigo.util.resolvePath
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Combina flags, perfil y testigo.yaml en un [RunPlan].
 *
 * Precedencia: flag explícito > perfil > testigo.yaml > valor por defecto del runner.
 * El perfil sale de `--profile`, si no de `defaults.profile`, si no es `dev`.
 * Las rutas de los flags son relativas a la carpeta actual; las de testigo.yaml, a la carpeta de testigo.yaml.
 */
class RunPlanner(
    private val cwd: Path,
    private val headerReader: FlowHeaderReader,
    /** El entorno de la terminal: de aquí sale `ANDROID_SERIAL`. */
    private val environment: Map<String, String> = emptyMap(),
) {
    /** El plan se arma dos veces si el modo interactivo guarda, y un pipe de `--env-file` se lee una sola. */
    private val envTexts = mutableMapOf<Path, String>()

    fun plan(options: RunOptions, project: LoadedProject): RunPlan {
        val config = project.config
        val warnings = mutableListOf<String>()
        if (project.file == null) {
            warnings.add("No encontré ${ProjectLocator.FILE_NAME}: se usan los valores por defecto.")
        } else if (config.maestro.version == null) {
            warnings.add("No hay versión de Maestro fijada (maestro.version en ${ProjectLocator.FILE_NAME}).")
        }

        val profile = resolveProfile(options.profile, config.defaults.profile)
        val asked = if (options.chosen) Source.CHOSEN else Source.FLAG
        val record = options.record?.let { Resolved(it, asked) } ?: Resolved(profile.value.record, Source.PROFILE)
        val videoBitrate = resolveVideoBitrate(options.videoBitrate, config.video.bitrateMbps)
        val networkFormat = when {
            options.networkFormat != null -> Resolved(options.networkFormat, Source.FLAG)
            config.network.format != null -> Resolved(config.network.format, Source.PROJECT)
            else -> Resolved(NetworkFormat.DEFAULT, Source.DEFAULT)
        }
        val logs = options.logs?.let { Resolved(it, asked) } ?: Resolved(profile.value.logs, Source.PROFILE)
        val network = options.network?.let { Resolved(it, asked) }
            ?: networkFor(profile.value, config.network.capture)

        if (options.videoBitrate != null && !record.value) {
            warnings.add("--video-bitrate no tiene efecto en esta corrida, que no graba video: agrega --record.")
        }
        if (options.networkFormat != null && network.value == NetworkMode.NONE) {
            warnings.add("--network-format no tiene efecto en esta corrida, que no captura la red: agrega --network chucker o --network proxy.")
        }

        val artifact = resolveArtifact(options.app, asked, project)

        val flowRoots = resolveFlowRoots(options.flows, asked, config.flows, project)
        val discovery = FlowDiscovery.discover(flowRoots.value, headerReader)
        if (options.flows.isNotEmpty() && discovery.missingRoots.isNotEmpty()) {
            // Se pidió ejecutar algo que no está: seguir con el resto daría un verde que no lo corrió.
            throw TestigoException("No existe la ruta de --flows: ${discovery.missingRoots.joinToString { SuiteWarnings.missing(it, cwd) }}")
        }
        discovery.missingRoots.forEach { warnings.add("No existe la ruta de flows: ${SuiteWarnings.missing(it, cwd)}") }
        val selected = FlowDiscovery.filterByTags(discovery.flows, options.tags, options.excludeTags)
        if (discovery.flows.isEmpty() && discovery.missingRoots.isEmpty()) {
            warnings.add("No encontré flows (.yaml) en: ${flowRoots.value.joinToString { it.displayFrom(cwd) }}")
        } else if (discovery.flows.isNotEmpty()) {
            val unknown = FlowDiscovery.unknownTags(discovery.flows, options.tags)
            if (unknown != null) warnings.add(unknown) else if (selected.isEmpty()) warnings.add("Ningún flow coincide con los tags indicados.")
        }
        warnings += SuiteWarnings.of(flowRoots.value, selected, cwd).map { it.text(cwd) }

        val keepRaw = when {
            options.keepRaw != null -> Resolved(options.keepRaw, Source.FLAG)
            config.evidence.keepRaw -> Resolved(true, Source.PROJECT)
            else -> Resolved(false, Source.DEFAULT)
        }
        if (keepRaw.value) {
            warnings.add("Se conservarán los datos crudos sin sanitizar: úsalo solo para depurar.")
        }
        val redact = when {
            options.redact != null -> Resolved(options.redact, Source.FLAG)
            config.redact.enabled != null -> Resolved(config.redact.enabled, Source.PROJECT)
            else -> Resolved(RedactConfig.DEFAULT_ENABLED, Source.DEFAULT)
        }
        if (redact.value && RedactPreset.BASE !in config.redact.presets) {
            warnings.add(
                "redact.presets no incluye base: tokens y contraseñas no se enmascaran. " +
                    "Si aparece un JWT, un bearer o una clave privada, la corrida termina con código 4.",
            )
        }

        if (redact.value) {
            config.redact.jsonKeys.filter { '.' in it.trim('.') }.forEach { key ->
                warnings.add("redact.json_keys busca una clave que se llame «$key», no una ruta. Si es una ruta, deja solo el nombre: ${key.substringAfterLast('.')}.")
            }
        }

        val repeat = options.repeat ?: Repeat.MIN
        if (repeat !in Repeat.MIN..Repeat.MAX) {
            throw TestigoException("--repeat debe estar entre ${Repeat.MIN} y ${Repeat.MAX}: $repeat")
        }

        val flowTimeout = resolveFlowTimeout(options.flowTimeout, config.defaults.flowTimeoutS)

        return RunPlan(
            cwd = cwd,
            project = project,
            profile = profile,
            artifact = artifact,
            flowRoots = flowRoots,
            discoveredFlows = discovery.flows,
            flows = selected,
            tags = options.tags,
            excludeTags = options.excludeTags,
            record = record,
            videoBitrate = videoBitrate,
            network = network,
            networkFormat = networkFormat,
            logs = logs,
            device = resolveDevice(options.device),
            env = resolveEnv(options, project, warnings),
            out = resolveOut(options.out, config.evidence.dir, project),
            ci = options.ci,
            keepRaw = keepRaw,
            redact = redact,
            warnings = warnings,
            repeat = repeat,
            flowTimeout = flowTimeout,
        )
    }

    private fun resolveFlowTimeout(flag: Int?, fromProject: Int?): Resolved<Int> {
        if (flag != null && flag !in FlowTimeout.MIN_S..FlowTimeout.MAX_S) {
            throw TestigoException("--flow-timeout debe estar entre ${FlowTimeout.MIN_S} y ${FlowTimeout.MAX_S} (segundos): $flag")
        }
        return when {
            flag != null -> Resolved(flag, Source.FLAG)
            fromProject != null -> Resolved(fromProject, Source.PROJECT)
            else -> Resolved(FlowTimeout.DEFAULT_S, Source.DEFAULT)
        }
    }

    private fun resolveProfile(flag: Profile?, fromProject: Profile?): Resolved<Profile> = when {
        flag != null -> Resolved(flag, Source.FLAG)
        fromProject != null -> Resolved(fromProject, Source.PROJECT)
        else -> Resolved(Profile.DEFAULT, Source.DEFAULT)
    }

    private fun resolveVideoBitrate(flag: Int?, fromProject: Int?): Resolved<Int> {
        if (flag != null && flag !in VideoConfig.MIN_MBPS..VideoConfig.MAX_MBPS) {
            throw TestigoException("--video-bitrate debe estar entre ${VideoConfig.MIN_MBPS} y ${VideoConfig.MAX_MBPS} (Mbps): $flag")
        }
        return when {
            flag != null -> Resolved(flag, Source.FLAG)
            fromProject != null -> Resolved(fromProject, Source.PROJECT)
            else -> Resolved(VideoConfig.DEFAULT_MBPS, Source.DEFAULT)
        }
    }

    /** Con `--device` o `ANDROID_SERIAL`, ese; sin ninguno, el único conectado. adb también lee la variable. */
    private fun resolveDevice(flag: String?): Resolved<String?> {
        val fromEnvironment = environment[ANDROID_SERIAL]?.takeIf { it.isNotBlank() }
        return when {
            flag != null -> Resolved(flag, Source.FLAG)
            fromEnvironment != null -> Resolved(fromEnvironment, Source.ANDROID_SERIAL)
            else -> Resolved(null, Source.DEFAULT)
        }
    }

    private fun resolveArtifact(flag: Path?, asked: Source, project: LoadedProject): Resolved<Artifact> {
        val fromProject = project.config.app.artifact
        val path: Path
        val source: Source
        when {
            flag != null -> {
                path = cwd.resolvePath(flag)
                source = asked
            }
            fromProject != null -> {
                path = project.dir.resolvePath(fromProject)
                source = Source.PROJECT
            }
            project.file == null -> throw TestigoException("${ProjectLocator.NOT_FOUND} Sin suite, hacen falta --app y --flows.")
            else -> throw TestigoException(
                "Falta la app a probar: usa --app <ruta al .apk o .aab> o define app.artifact en ${ProjectLocator.FILE_NAME}.",
            )
        }
        val format = ArtifactFormat.of(path.fileName.toString())
            ?: throw TestigoException("La app debe ser un .apk o un .aab: ${path.displayFrom(cwd)}")
        return Resolved(Artifact(path, format), source)
    }

    private fun resolveFlowRoots(flags: List<Path>, asked: Source, fromProject: String?, project: LoadedProject): Resolved<List<Path>> =
        when {
            flags.isNotEmpty() -> Resolved(flags.map { cwd.resolvePath(it) }, asked)
            fromProject != null -> Resolved(listOf(project.dir.resolvePath(fromProject)), Source.PROJECT)
            else -> Resolved(listOf(project.dir.resolve(ProjectConfig.DEFAULT_FLOWS).normalize()), Source.DEFAULT)
        }

    private fun resolveOut(flag: Path?, fromProject: String?, project: LoadedProject): Resolved<Path> = when {
        flag != null -> Resolved(cwd.resolvePath(flag), Source.FLAG)
        fromProject != null -> Resolved(project.dir.resolvePath(fromProject), Source.PROJECT)
        else -> Resolved(project.dir.resolve(EvidenceConfig.DEFAULT_DIR).normalize(), Source.DEFAULT)
    }

    /** `--env-file` explícito debe existir; si no, se usa `.env.testigo` junto a testigo.yaml cuando existe. */
    private fun resolveEnv(options: RunOptions, project: LoadedProject, warnings: MutableList<String>): EnvVars {
        val file: Path?
        val source: Source?
        if (options.envFile != null) {
            file = cwd.resolvePath(options.envFile)
            source = Source.FLAG
            if (!file.exists()) throw TestigoException("No existe el archivo de variables: ${file.displayFrom(cwd)}")
            if (file.isDirectory()) throw TestigoException("--env-file espera un archivo, y ${file.displayFrom(cwd)} es una carpeta.")
        } else {
            val candidate = project.dir.resolve(DEFAULT_ENV_FILE)
            file = candidate.takeIf { it.isRegularFile() }
            source = if (file != null) Source.DEFAULT else null
        }

        val text = file?.let { envTexts.getOrPut(it) { it.readTextOrFail(it.displayFrom(cwd)) } }
        val fromFile = text?.let { EnvFile.parse(it, file.displayFrom(cwd)) }.orEmpty()
        text?.let { warnings += EnvFile.warnings(it, file.displayFrom(cwd)) }
        options.env.keys.firstOrNull { !EnvFile.isValidKey(it) }?.let {
            throw TestigoException("Nombre de variable inválido en --env: $it")
        }
        val values = fromFile + options.env
        warnings += EnvFile.evaluated(values)
        return EnvVars(
            values = values,
            file = file,
            fileSource = source,
            fileKeys = fromFile.keys.toList(),
            inlineKeys = options.env.keys.toList(),
            piped = file != null && !file.isRegularFile(),
        )
    }

    companion object {
        const val DEFAULT_ENV_FILE = ".env.testigo"
        const val ANDROID_SERIAL = "ANDROID_SERIAL"
    }
}
