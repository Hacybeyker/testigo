package testigo.report

import testigo.process.CommandResult
import testigo.process.CommandRunner
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isSameFileAs
import kotlin.time.Duration.Companion.seconds

/** Branch y commit del código que se probó. [ticket] sale del branch con `evidence.ticket_pattern`. */
data class GitInfo(
    /** Nombre de la carpeta raíz del repo. */
    val repo: String,
    /** null: HEAD suelto (detached). */
    val branch: String?,
    /** Hash corto; null en un repo sin commits. */
    val commit: String?,
    /** Había cambios sin commit: el build puede no corresponder al commit. null si no se pudo saber. */
    val dirty: Boolean?,
    val ticket: String?,
) {
    /** `MiApp · feature/PROJ-123-login · a1b2c3d · con cambios sin commit` */
    val label: String
        get() {
            val changes = when (dirty) {
                true -> "con cambios sin commit"
                false -> null
                null -> "no se pudo saber si hay cambios sin commit"
            }
            return listOfNotNull(repo, branch ?: "HEAD suelto", commit ?: "sin commits", changes).joinToString(" · ")
        }
}

/**
 * Lee git localmente, sin red: `rev-parse`, `symbolic-ref` y `status`. Primero el repo del artefacto (el de la app, donde está el
 * branch del ticket) y, si no está en uno, el de la suite.
 */
object Git {
    /**
     * En un hook, git deja en el entorno el repo que lo llamó, y gana sobre `-C`: en un worktree, la corrida tomaría la rama y
     * el commit de ese repo y no los de la app.
     */
    val HOOK_ENV = setOf("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_PREFIX", "GIT_COMMON_DIR", "GIT_OBJECT_DIRECTORY")

    /**
     * [onProblem] recibe por qué no se pudo leer un repo que sí está ahí. [home]: si toda la carpeta personal es un repo (el de
     * los dotfiles), no es el de la app: un APK en Descargas diría esa rama.
     */
    fun read(
        dirs: List<Path>,
        ticketPattern: Regex?,
        runner: CommandRunner,
        home: Path = Path.of(System.getProperty("user.home")),
        onProblem: (String) -> Unit = {},
    ): GitInfo? = dirs.asSequence().mapNotNull { read(it, ticketPattern, runner, home, onProblem) }.firstOrNull()

    private fun read(dir: Path, ticketPattern: Regex?, runner: CommandRunner, home: Path, onProblem: (String) -> Unit): GitInfo? {
        val existing = generateSequence(dir.toAbsolutePath()) { it.parent }.firstOrNull { it.isDirectory() } ?: return null
        fun run(vararg args: String): Result<CommandResult> =
            runCatching { runner.run(listOf("git", "--no-optional-locks", "-C", existing.toString()) + args, 10.seconds) }
        fun git(vararg args: String): String? = run(*args).getOrNull()?.takeIf { it.ok }?.stdout?.trim()

        val top = run("rev-parse", "--show-toplevel")
        val root = top.getOrNull()?.takeIf { it.ok }?.stdout?.trim()?.takeIf { it.isNotEmpty() }
        if (root == null) {
            // Lo que dice git de una carpeta que no es un repo cambia con el idioma: se mira si hay uno.
            if (generateSequence(existing) { it.parent }.any { it.resolve(".git").exists() }) {
                onProblem(top.fold({ it.output.lines().first().removePrefix("fatal: ") }, { it.message ?: "git no se pudo ejecutar" }))
            }
            return null
        }
        if (sameFolder(Path.of(root), home)) return null
        // La referencia entera: el nombre corto cambia si hay un tag que se llama igual, y no existe en un repo sin commits.
        val branch = git("symbolic-ref", "-q", "HEAD")?.removePrefix("refs/heads/")?.takeIf { it.isNotEmpty() }
        val commit = git("rev-parse", "--short=7", "HEAD")?.takeIf { it.isNotEmpty() }
        val dirty = git("status", "--porcelain")?.isNotEmpty()
        return GitInfo(
            repo = Path.of(root).fileName?.toString() ?: root,
            branch = branch,
            commit = commit,
            dirty = dirty,
            ticket = branch?.let { ticketPattern?.find(it)?.value },
        )
    }

    private fun sameFolder(a: Path, b: Path): Boolean = runCatching { a.isSameFileAs(b) }.getOrDefault(a == b)

    /** Sufijo de la carpeta de la corrida: `_PROJ-123_a1b2c3d`, con lo que haya. */
    fun runSuffix(git: GitInfo?): String =
        listOfNotNull(git?.ticket, git?.commit)
            .map { it.replace(Regex("[^A-Za-z0-9._-]+"), "-") }
            .joinToString("") { "_$it" }
}
