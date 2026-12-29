package testigo.maestro

import testigo.logs.Identity
import testigo.logs.Owner
import testigo.video.VideoSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.writeText

/** Lo que limpió [StaleMaestro.close]: una nota por cada cosa, y si algún Maestro murió sin soltar su sesión del dispositivo. */
internal data class ClosedMaestro(val notes: List<String>, val forced: Boolean)

/**
 * El Maestro de una corrida que murió sin poder limpiar (`kill -9`) sigue tocando el dispositivo, y sus flows se mezclarían
 * con los de la siguiente. Cada corrida anota el suyo en [dir] mientras corre; la siguiente cierra los que quedaron sin dueño,
 * borra su carpeta temporal, que tiene lo de Maestro sin sanitizar, su flow del video y su video del dispositivo ([deleteVideo]). Con el dueño vivo
 * es otra corrida en marcha: no se toca.
 *
 * Un pid solo no identifica un proceso, porque el sistema lo reusa: se compara también cuándo arrancó. Ver [Identity].
 */
class StaleMaestro(
    private val dir: Path,
    /** Maestro todavía da por viva una sesión en este dispositivo. Ver [MaestroCli.SESSION_TTL]. */
    private val heldSession: () -> Boolean = { false },
    /** Deja la barra «Ubicación del puntero» en ese valor. false: adb no contestó. */
    private val restorePointer: (String) -> Boolean = { true },
    /** false: no había ninguno. null: adb no contestó, y puede seguir ahí. */
    private val deleteVideo: (String) -> Boolean? = { false },
) {
    private val self = ProcessHandle.current()
    private val file = dir.resolve("${self.pid()}.maestro")
    private val pointerFile = dir.resolve("${self.pid()}.pointer")

    /** [process] es null mientras Maestro no arranca: lo demás ya existe. */
    internal fun record(process: ProcessHandle?, work: Path, video: String? = null, wrapper: Path? = null) {
        // Sin la anotación solo se pierde esta red de seguridad: no es motivo para no correr el flow.
        val _ = runCatching {
            Files.createDirectories(dir)
            val values = listOf(
                OWNER to self.pid(), OWNER_START to Identity.startOf(self),
                PID to process?.pid(), START to process?.let(Identity::startOf), WORK to work, VIDEO to video, WRAPPER to wrapper,
            )
            file.writeText(values.filter { it.second != null }.joinToString("\n") { (key, value) -> "$key=$value" })
        }
    }

    internal fun clear() {
        val _ = runCatching { file.deleteIfExists() }
    }

    /**
     * La barra «Ubicación del puntero», mientras se la prende y apaga al final de un video. [original] es cómo estaba; null
     * cuando ya quedó así. En otro archivo: lo escribe otro hilo.
     */
    fun pointer(original: String?) {
        val _ = runCatching {
            if (original == null) {
                pointerFile.deleteIfExists()
            } else {
                Files.createDirectories(dir)
                pointerFile.writeText("$OWNER=${self.pid()}\n$OWNER_START=${Identity.startOf(self) ?: ""}\n$POINTER=$original")
            }
        }
    }

    private fun closePointers(notes: MutableList<String>) =
        runCatching { dir.listDirectoryEntries("*.pointer") }.getOrDefault(emptyList()).forEach { entry ->
            val values = valuesOf(entry)
            if (ownerAlive(values)) return@forEach
            if (values[POINTER]?.let(restorePointer) != false) {
                val _ = runCatching { entry.deleteIfExists() }
            } else {
                notes += "no pude apagar en el dispositivo la barra «Ubicación del puntero» que dejó una corrida anterior (adb no contestó): lo intenta la siguiente"
            }
        }

    private fun valuesOf(entry: Path): Map<String, String> = runCatching { entry.readLines() }.getOrDefault(emptyList())
        .mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()

    private fun ownerAlive(values: Map<String, String>): Boolean =
        values[OWNER]?.toLongOrNull()?.let { Owner.alive(it, values[OWNER_START]?.toLongOrNull()) } == true

    internal fun close(): ClosedMaestro {
        if (!dir.isDirectory()) return ClosedMaestro(emptyList(), forced = false)
        val notes = mutableListOf<String>()
        closePointers(notes)
        var forced = false
        runCatching { dir.listDirectoryEntries("*.maestro") }.getOrDefault(emptyList()).forEach { entry ->
            val values = valuesOf(entry)
            if (ownerAlive(values)) return@forEach
            val handle = orphan(values)
            if (handle != null) {
                if (!MaestroCli.close(handle, MaestroCli.CLOSE_GRACE)) forced = true
                notes += "cerré el Maestro de una corrida anterior que seguía usando el dispositivo (pid ${handle.pid()})"
            } else if (heldSession()) {
                // Murió junto con su corrida (`kill -9` al grupo, o la terminal cerrada de golpe).
                forced = true
            }
            deleteWork(values[WORK])
            deleteWrapper(values[WRAPPER])
            val video = values[VIDEO]
            val deleted = if (video == null) false else deleteVideo(video)
            if (deleted == true) notes += "borré del dispositivo el video que dejó una corrida anterior"
            if (deleted == null) {
                notes += "no pude borrar del dispositivo el video que dejó una corrida anterior (adb no contestó): lo intenta la siguiente"
                return@forEach
            }
            val _ = runCatching { entry.deleteIfExists() }
        }
        return ClosedMaestro(notes, forced)
    }

    /** Sin saber cuándo arrancó no se cierra: mejor dejarlo que matar un proceso ajeno con el mismo pid. */
    private fun orphan(values: Map<String, String>): ProcessHandle? {
        val pid = values[PID]?.toLongOrNull() ?: return null
        val recorded = values[START]?.toLongOrNull() ?: return null
        val handle = ProcessHandle.of(pid).orElse(null)?.takeIf { it.isAlive } ?: return null
        return handle.takeIf { Identity.startOf(it)?.let { actual -> Identity.sameStart(recorded, actual) } == true }
    }

    /** Solo una carpeta con el nombre que crea testigo: la anotación es un archivo editable. */
    private fun deleteWork(recorded: String?) {
        val work = recorded?.let { runCatching { Path.of(it) }.getOrNull() } ?: return
        if (work.fileName?.toString()?.startsWith(WORK_PREFIX) != true || !work.exists()) return
        val _ = runCatching {
            Files.walk(work).use { stream -> stream.sorted(Comparator.reverseOrder()).forEach { it.deleteIfExists() } }
        }
    }

    /** El flow temporal del video, que va junto al flow de verdad. */
    private fun deleteWrapper(recorded: String?) {
        val wrapper = recorded?.let { runCatching { Path.of(it) }.getOrNull() } ?: return
        if (wrapper.fileName?.toString()?.startsWith(VideoSession.PREFIX) == true) {
            val _ = runCatching { wrapper.deleteIfExists() }
        }
    }

    companion object {
        internal const val WORK_PREFIX = "testigo-maestro-"
        private const val OWNER = "owner"
        private const val OWNER_START = "ownerStart"
        private const val PID = "maestro"
        private const val START = "maestroStart"
        private const val WORK = "work"
        private const val VIDEO = "video"
        private const val WRAPPER = "wrapper"
        private const val POINTER = "pointer"

        /** El de [serial] dentro de [stateDir] (`~/.testigo/run`). */
        fun of(
            stateDir: Path,
            serial: String,
            // La de Java y no $HOME: es la que usa Maestro para anotar sus sesiones.
            home: Path = Path.of(System.getProperty("user.home")),
            restorePointer: (String) -> Boolean = { true },
            deleteVideo: (String) -> Boolean? = { false },
        ) = StaleMaestro(
            stateDir.resolve("maestro-" + serial.replace(Regex("[^A-Za-z0-9._-]"), "_")),
            { heldSession(home.resolve(".maestro/sessions"), serial) },
            restorePointer,
            deleteVideo,
        )

        /** Maestro anota en [sessions] una línea por sesión, `ANDROID_<serial>_<id>=<último aviso, en ms>`. Solo se lee. */
        private fun heldSession(sessions: Path, serial: String): Boolean {
            val since = System.currentTimeMillis() - MaestroCli.SESSION_TTL.inWholeMilliseconds
            return runCatching { sessions.readLines() }.getOrDefault(emptyList())
                .any { it.startsWith("ANDROID_${serial}_") && (it.substringAfterLast('=').toLongOrNull() ?: 0) > since }
        }
    }
}
