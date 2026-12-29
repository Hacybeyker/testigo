package testigo.util

import java.nio.file.Path

/**
 * Ruta para mostrar al usuario: relativa a [cwd] si está dentro de ella; si no, absoluta.
 * Así la salida es corta y el comando equivalente se puede copiar tal cual. Una carpeta que se llama `~` va con `./`: no es la
 * del usuario.
 */
fun Path.displayFrom(cwd: Path): String {
    val path = toAbsolutePath().normalize()
    val base = cwd.toAbsolutePath().normalize()
    return when {
        path == base -> "."
        path.startsWith(base) -> base.relativize(path).toString().let { if (it.startsWith("~")) "./$it" else it }
        else -> path.toString()
    }
}
