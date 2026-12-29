package testigo.maestro

import testigo.TestigoException
import testigo.policy.YamlDocuments
import testigo.util.reason
import java.io.IOException
import java.nio.file.FileSystemLoopException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.nameWithoutExtension

/** Bloque de configuración de un flow de Maestro: lo que va antes de `---`. Solo lo que el runner usa. */
data class FlowHeader(
    val appId: String? = null,
    val name: String? = null,
    val tags: List<String> = emptyList(),
)

data class FlowFile(val path: Path, val header: FlowHeader) {
    /** El `name` del flow o, si no tiene, el de su archivo, como lo llama Maestro. */
    val displayName: String get() = header.name ?: path.nameWithoutExtension
}

fun interface FlowHeaderReader {
    fun read(path: Path): FlowHeader
}

data class FlowDiscoveryResult(
    val flows: List<FlowFile>,
    val missingRoots: List<Path>,
    /** Flows cuyo header no se pudo leer, con el motivo. */
    val unreadable: List<Pair<Path, String>>,
)

/**
 * Encuentra los flows a ejecutar dentro de las rutas indicadas.
 * Una ruta a un archivo se toma tal cual; una carpeta se recorre completa, excepto:
 * - carpetas `subflows/`: son piezas reutilizables, no casos de prueba;
 * - `config.yaml`: es la configuración de workspace de Maestro;
 * - archivos y carpetas ocultos.
 */
object FlowDiscovery {
    private val EXTENSIONS = setOf("yaml", "yml")
    private val IGNORED_FILES = setOf("config.yaml", "config.yml")
    private const val SUBFLOWS_DIR = "subflows"

    fun discover(roots: List<Path>, reader: FlowHeaderReader): FlowDiscoveryResult {
        val missing = mutableListOf<Path>()
        val files = linkedSetOf<Path>()
        for (root in roots) {
            when {
                root.isRegularFile() -> files.add(root.toAbsolutePath().normalize())
                root.isDirectory() -> files.addAll(walk(root))
                else -> missing.add(root)
            }
        }

        val unreadable = mutableListOf<Pair<Path, String>>()
        val flows = files.map { path ->
            val header = try {
                reader.read(path)
            } catch (e: Exception) {
                unreadable += path to (e.message ?: e::class.simpleName.orEmpty())
                FlowHeader()
            }
            FlowFile(path, header)
        }
        return FlowDiscoveryResult(flows, missing, unreadable)
    }

    /** Mismo criterio que Maestro con includeTags/excludeTags: basta con un tag en común. */
    fun filterByTags(flows: List<FlowFile>, include: List<String>, exclude: List<String>): List<FlowFile> =
        flows.filter { flow ->
            val tags = flow.header.tags
            (include.isEmpty() || tags.any { it in include }) && tags.none { it in exclude }
        }

    /** Los flows por tag, para mostrarlos: `perfil 2 · smoke 1`. */
    fun tagCounts(flows: List<FlowFile>): String =
        flows.flatMap { it.header.tags }.groupingBy { it }.eachCount().toSortedMap().entries.joinToString(" · ") { (tag, n) -> "$tag $n" }

    /** Los tags pedidos que ningún flow tiene, casi siempre un error de tipeo, con los que sí hay. null: están todos. */
    fun unknownTags(flows: List<FlowFile>, include: List<String>): String? {
        val known = flows.flatMapTo(mutableSetOf()) { it.header.tags }
        val unknown = include.filter { it !in known }
        if (unknown.isEmpty()) return null
        val names = if (unknown.size == 1) "el tag ${unknown.single()}" else "los tags ${unknown.joinToString(", ")}"
        return "Ningún flow tiene $names" + if (known.isEmpty()) ": ninguno de la suite tiene tags." else ". Tags de la suite: ${tagCounts(flows)}."
    }

    private fun ignoredFolder(relative: Path): Boolean =
        relative.any { part -> part.toString() == SUBFLOWS_DIR || part.toString().startsWith(".") }

    internal fun isFlowFile(relative: Path): Boolean {
        val name = relative.fileName?.toString() ?: return false
        if (name.substringAfterLast('.', "").lowercase() !in EXTENSIONS) return false
        if (name.lowercase() in IGNORED_FILES) return false
        return !ignoredFolder(relative)
    }

    /** [root] es un flow, o una carpeta con alguno de los que ejecuta `testigo run`. */
    fun hasFlows(root: Path): Boolean = if (root.isDirectory()) walk(root).isNotEmpty() else root.isRegularFile()

    /** Entra también a las carpetas enlazadas. Un flow que se alcanza por dos caminos cuenta una vez, por el que no es un enlace. */
    private fun walk(root: Path): List<Path> {
        val base = root.toAbsolutePath().normalize()
        val realBase = base.toRealPath()
        val found = mutableListOf<Path>()
        Files.walkFileTree(base, setOf(FileVisitOption.FOLLOW_LINKS), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
            /** Un enlace a `subflows/`, con el nombre que sea, sigue siendo `subflows/`. */
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (dir != base && dir.isSymbolicLink() && realBase.relativize(dir.toRealPath()).any { it.toString() == SUBFLOWS_DIR }) {
                    FileVisitResult.SKIP_SUBTREE
                } else {
                    FileVisitResult.CONTINUE
                }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile && isFlowFile(base.relativize(file))) found.add(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, e: IOException): FileVisitResult = when {
                // Un enlace a una carpeta que lo contiene: lo de adentro ya se recorrió.
                e is FileSystemLoopException -> FileVisitResult.CONTINUE
                // Lo que igual no se ejecuta (`.git`, `subflows`) no detiene la corrida.
                file != base && ignoredFolder(base.relativize(file)) -> FileVisitResult.CONTINUE
                else -> throw TestigoException("No pude leer $file: ${e.reason()}")
            }
        })
        return found.sortedBy { it.toRealPath() != realBase.resolve(base.relativize(it)) }.distinctBy { it.toRealPath() }.sorted()
    }
}

/** Separa el header del flow sin interpretar los comandos: el mismo primer documento que revisa la política. */
object FlowHeaderText {
    fun extract(text: String): String {
        if (text.lines().none(YamlDocuments::isSeparator)) return ""
        val first = YamlDocuments.split(text).firstOrNull()?.text.orEmpty()
        // Sin header: el archivo empieza directo con los comandos. Más abajo, un `- smoke` sin sangría es un tag.
        val start = first.lines().firstOrNull { it.isNotBlank() && !it.trimStart().startsWith("#") }
        return if (start?.startsWith("-") == true) "" else first
    }
}
