package testigo.artifact

import testigo.TestigoException
import testigo.android.Adb
import testigo.android.DeviceInfo
import testigo.process.Cleanup
import testigo.process.CommandResult
import testigo.util.shellQuote
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

enum class InstallOutcome(val label: String) {
    UNCHANGED("sin cambios: ya estaba instalada"),
    INSTALLED("instalada"),
    UPDATED("actualizada"),
    REINSTALLED("reinstalada: la anterior tenía otra firma y se desinstaló"),
}

/** Firma para los APKs que se generan desde un AAB. Sin esto, bundletool usa la debug key (~/.android/debug.keystore). */
class AabSigning(val keystore: Path, val alias: String, private val password: String) {
    /** Identifica la firma sin incluir la clave. Por el contenido: el mismo archivo puede pasar a tener otra llave. */
    internal val id: String get() = "${ArtifactInspector.sha256(keystore)}#$alias"

    /** La clave va en un archivo temporal privado, nunca en la línea de comandos. */
    internal fun writePasswordFile(): Path {
        val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()
        val prefix = "$PASSWORD_PREFIX${ProcessHandle.current().pid()}-"
        val file = if (posix) {
            Files.createTempFile(prefix, ".txt", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } else {
            Files.createTempFile(prefix, ".txt")
        }
        file.writeText(password)
        return file
    }

    override fun toString(): String = "AabSigning(keystore=$keystore, alias=$alias)"
}

private const val PASSWORD_PREFIX = "testigo-ks-"

/** El pid de la corrida que creó un archivo temporal: `testigo-ks-<pid>-….txt`, `<set>.<pid>.tmp.apks`. */
private val CREATOR = Regex("""(?:^$PASSWORD_PREFIX|\.)(\d+)[-.]""")

/** Con el mismo dispositivo, `get-device-spec` a veces lo informa y a veces no: no puede decidir si se reinstala. */
private val SDK_RUNTIME = Regex(""""sdkRuntime"\s*:\s*\{[^}]*}""")

/** Lo máximo que tarda `build-apks`: un archivo más nuevo puede ser de una corrida viva. */
private val BUILD_LIMIT = 10.minutes

/**
 * Lo que dejó en [dir] una corrida que murió sin limpiar (`kill -9`): la que lo creó ya no existe. No basta con el pid: en
 * otro contenedor que comparte la carpeta no se ven los mismos. Si ahora es de otro proceso, se espera una hora.
 */
private fun deleteAbandoned(dir: Path, glob: String) {
    val now = System.currentTimeMillis()
    val _ = runCatching {
        dir.listDirectoryEntries(glob).filter { file ->
            val creator = CREATOR.find(file.name)?.groupValues?.get(1)?.toLongOrNull()
            val gone = creator != null && ProcessHandle.of(creator).isEmpty
            now - file.getLastModifiedTime().toMillis() > (if (gone) BUILD_LIMIT else 1.hours).inWholeMilliseconds
        }.forEach { file -> runCatching { file.deleteIfExists() } }
    }
}

/**
 * Instala la app solo si hace falta. Un APK se instala con `adb install`; un AAB pasa por `bundletool build-apks`
 * (una vez por AAB, dispositivo y firma: el set de APKs queda en caché) y `bundletool install-apks`.
 */
class Installer(
    private val adb: Adb,
    private val bundletool: Bundletool,
    private val aapt2: () -> Path,
    private val cacheDir: Path,
    private val state: InstallState,
    private val signing: AabSigning?,
    private val confirm: (String) -> Boolean,
    private val progress: (String) -> Unit = {},
    /** Sin [signing], la debug key con la que bundletool firma (ver [DebugKeystore]). */
    private val debugKeystore: () -> Path? = { DebugKeystore.locate() },
    private val cache: ApkCache = ApkCache(cacheDir.resolve("apks")),
) {
    fun ensureInstalled(device: DeviceInfo, app: ArtifactInfo): InstallOutcome {
        val serial = device.serial
        val packageName = app.packageName
        val before = adb.installedPackage(serial, packageName, device.user)
        val record = state.get(serial, packageName)
        // De un mismo AAB salen APKs distintos si cambia la firma, el idioma o la pantalla del dispositivo.
        val split = if (app.artifact.format == ArtifactFormat.AAB) splits(device, app) else null
        val build = split?.key ?: app.sha256
        if (before != null && record != null && record.sha256 == build && record.lastUpdateTime == before.lastUpdateTime.orEmpty()) {
            return InstallOutcome.UNCHANGED
        }

        var outcome = if (before == null) InstallOutcome.INSTALLED else InstallOutcome.UPDATED
        var result = install(device, app, split)
        if (!succeeded(result) && SIGNATURE_MISMATCH in result.output) {
            val question = "La app instalada en $serial tiene otra firma. Para instalar esta hay que desinstalarla, " +
                "y eso borra sus datos. ¿Desinstalar $packageName?"
            if (!confirm(question)) {
                throw TestigoException(
                    "La app instalada en $serial tiene otra firma. Desinstálala (borra sus datos) y vuelve a ejecutar:\n" +
                        "  adb -s ${shellQuote(serial)} uninstall $packageName",
                )
            }
            progress("desinstalando $packageName…")
            val uninstall = adb.uninstall(serial, packageName)
            if (!uninstall.ok) throw TestigoException("No se pudo desinstalar $packageName: ${uninstall.output}")
            result = install(device, app, split)
            outcome = InstallOutcome.REINSTALLED
        }
        if (!succeeded(result)) {
            val reason = InstallFailures.explain(reason(result), app.artifact.format, packageName, serial)
            throw TestigoException("No se pudo instalar ${app.artifact.path.fileName} en $serial: $reason")
        }

        val after = adb.installedPackage(serial, packageName, device.user)
            ?: throw TestigoException("La instalación terminó, pero $packageName no aparece en ${device.label}.")
        state.put(serial, packageName, InstallState.Record(build, after.lastUpdateTime.orEmpty()))
        return outcome
    }

    /** [splits]: solo para un AAB. */
    private fun install(device: DeviceInfo, app: ArtifactInfo, splits: Splits?): CommandResult {
        if (splits == null) {
            progress("instalando ${app.artifact.path.fileName}…")
            return adb.install(device.serial, app.artifact.path)
        }
        val apks = apkSet(splits, app)
        progress("instalando los APKs generados desde ${app.artifact.path.fileName}…")
        // Los mismos permisos que `adb install -t -d`: builds de prueba y bajar de versión.
        return bundletool.run(
            listOf(
                "install-apks", "--apks=$apks", "--device-id=${device.serial}", "--adb=${adb.path}",
                "--allow-downgrade", "--allow-test-only",
            ),
            5.minutes,
        )
    }

    /** Los APKs que salen de un AAB: [key] cambia con el AAB, las características del dispositivo ([spec]) y la firma. */
    private class Splits(val key: String, val spec: Path)

    private fun splits(device: DeviceInfo, app: ArtifactInfo): Splits {
        // Aquí y no al generar el set: con uno en caché, la clave de una corrida muerta quedaría en el temporal para siempre.
        deleteAbandoned(Path.of(System.getProperty("java.io.tmpdir")), "$PASSWORD_PREFIX*.txt")
        // Sin firma, bundletool genera APKs que Android no instala: se avisa antes y no queda nada en caché.
        val debugKey = if (signing == null) debugKeystore() ?: throw TestigoException(NO_SIGNING_KEY) else null
        val spec = cacheDir.resolve("device-specs").createDirectories().resolve("${safeName(device.serial)}.json")
        val specResult = bundletool.run(
            listOf("get-device-spec", "--device-id=${device.serial}", "--adb=${adb.path}", "--output=$spec", "--overwrite"),
            2.minutes,
        )
        if (!specResult.ok) {
            throw TestigoException("bundletool no pudo leer las características de ${device.serial}: ${specResult.reason}")
        }

        // La firma entra en la clave: si cambia la debug key, se vuelven a generar los APKs.
        val signingId = signing?.id ?: "debug-key:${ArtifactInspector.sha256(debugKey!!)}"
        return Splits(sha256("${app.sha256}\n${spec.readText().replace(SDK_RUNTIME, "")}\n$signingId").take(32), spec)
    }

    /** Un set que quedó a medias no sirve: se genera de nuevo. */
    private fun isWhole(apks: Path): Boolean = apks.exists() && runCatching { ZipFile(apks.toFile()).use { it.size() > 0 } }.getOrDefault(false)

    /** El set de APKs de [splits]. Se genera una sola vez y queda en caché. */
    private fun apkSet(splits: Splits, app: ArtifactInfo): Path {
        val key = splits.key
        val apks = cache.dir.createDirectories().resolve("$key.apks")
        if (isWhole(apks)) return apks.also(cache::used)

        progress("generando los APKs desde ${app.artifact.path.fileName} (solo la primera vez para este dispositivo)…")
        deleteAbandoned(apks.parent, "*${ApkCache.PARTIAL}")
        // Uno por corrida: dos a la vez, en dos dispositivos iguales, piden el mismo set.
        val tmp = apks.resolveSibling("$key.${ProcessHandle.current().pid()}${ApkCache.PARTIAL}")
        Cleanup.register(tmp) { tmp.deleteIfExists() }
        val passwordFile = signing?.writePasswordFile()
        // El archivo con la clave no debe quedar en /tmp si la corrida se corta.
        passwordFile?.let { file -> Cleanup.register(file) { file.deleteIfExists() } }
        try {
            val signingArgs = if (signing != null && passwordFile != null) {
                listOf(
                    "--ks=${signing.keystore}",
                    "--ks-key-alias=${signing.alias}",
                    "--ks-pass=file:$passwordFile",
                    "--key-pass=file:$passwordFile",
                )
            } else {
                emptyList()
            }
            val result = bundletool.run(
                listOf(
                    "build-apks",
                    "--bundle=${app.artifact.path}",
                    "--output=$tmp",
                    "--device-spec=${splits.spec}",
                    "--aapt2=${aapt2()}",
                    "--overwrite",
                ) + signingArgs,
                BUILD_LIMIT,
            )
            if (!result.ok) throw TestigoException("bundletool no pudo generar los APKs: ${result.reason}")
            if (DebugKeystore.UNSIGNED_WARNING in result.output) throw TestigoException(NO_SIGNING_KEY)
            Files.move(tmp, apks, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            passwordFile?.deleteIfExists()
            passwordFile?.let { Cleanup.unregister(it) }
            tmp.deleteIfExists()
            Cleanup.unregister(tmp)
        }
        cache.trim()
        return apks
    }

    companion object {
        private const val SIGNATURE_MISMATCH = "INSTALL_FAILED_UPDATE_INCOMPATIBLE"

        internal val NO_SIGNING_KEY =
            "No hay con qué firmar los APKs que bundletool genera desde el AAB: testigo.yaml no tiene app.signing y no existe " +
                "~/.android/debug.keystore (Android Studio la crea al compilar por primera vez). Define app.signing o crea la debug key:\n" +
                "  ${DebugKeystore.CREATE_COMMAND}"

        /**
         * adb antiguos devuelven 0 aunque fallen: también se mira lo último que dijo Android. No basta con que haya un
         * `Failure [`: con un `.idsig` al lado del APK, adb prueba la instalación incremental y, si falla, sigue con la normal.
         */
        private fun succeeded(result: CommandResult) =
            result.ok && result.output.lines().lastOrNull { it.trim() == "Success" || "Failure [" in it }?.contains("Failure [") != true

        /** Por el mismo doble intento, el motivo es el de la línea con la que adb se rindió, no el del primero. */
        private fun reason(result: CommandResult): String =
            result.output.lines().lastOrNull { "adb: failed to install" in it && "Failure [" in it }?.trim() ?: result.reason

        private fun safeName(serial: String) = serial.replace(Regex("[^A-Za-z0-9._-]"), "_")

        private fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
