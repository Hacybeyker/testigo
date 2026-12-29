package testigo.util

import testigo.TestigoException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.FileSystemLoopException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.exists
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.readText

/** SHA-256 de un archivo, en hexadecimal y minúsculas. */
fun Path.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(this).use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Borra la carpeta y todo lo que tiene. No sigue enlaces simbólicos: borra el enlace, no lo que apunta. */
fun Path.deleteTree() {
    if (!exists() && !isSymbolicLink()) return
    if (isSymbolicLink() || !Files.isDirectory(this)) {
        Files.deleteIfExists(this)
        return
    }
    Files.walk(this).use { paths -> paths.sorted(Comparator.reverseOrder()).toList() }.forEach { Files.deleteIfExists(it) }
}

/** `~/Library/Android/sdk` si [this] está dentro de [home]; si no, la ruta absoluta. */
fun Path.tilde(home: Path): String {
    val absolute = toAbsolutePath().normalize()
    val base = home.toAbsolutePath().normalize()
    return when {
        absolute == base -> "~"
        absolute.startsWith(base) -> "~/" + base.relativize(absolute).toString().replace('\\', '/')
        else -> absolute.toString()
    }
}

/** Crea la carpeta si falta. Con un enlace a una carpeta, algunas versiones de Java fallan en `createDirectories`. */
fun Path.ensureDirectory(): Path = if (Files.isDirectory(this)) this else Files.createDirectories(this)

/** El motivo de un error de archivos, en español: el `message` de Java suele ser solo la ruta. */
fun IOException.reason(): String = when {
    // Según qué estaba escribiendo, llega en una clase u otra.
    NO_SPACE in message.orEmpty() -> "no queda espacio en el disco"
    else -> reasonByType()
}

private const val NO_SPACE = "No space left on device"

private fun IOException.reasonByType(): String = when (this) {
    is AccessDeniedException -> "no tienes permiso (revisa los permisos o si es de solo lectura)"
    is NoSuchFileException -> "no existe"
    is FileAlreadyExistsException -> "ya existe y no es una carpeta"
    is FileSystemLoopException -> "hay un enlace que apunta a una carpeta que lo contiene"
    is FileSystemException -> reason ?: message ?: javaClass.simpleName
    else -> message ?: javaClass.simpleName
}

/** El motivo y el archivo, desde [root] si está ahí: `no queda espacio en el disco (login/logcat.txt)`. */
fun IOException.detail(root: Path): String {
    val file = (this as? FileSystemException)?.let { it.otherFile ?: it.file }?.let(Path::of) ?: return reason()
    return "${reason()} (${if (file.startsWith(root)) root.relativize(file) else file})"
}

/** El texto del archivo; si no se puede leer, un error con el nombre [shown] y el motivo, sin stacktrace. */
fun Path.readTextOrFail(shown: String = toString()): String = try {
    readText()
} catch (e: IOException) {
    throw TestigoException("No pude leer $shown: ${e.reason()}")
}
