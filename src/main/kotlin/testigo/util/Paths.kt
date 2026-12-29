package testigo.util

import java.nio.file.Path

private val HOME_PREFIX = Regex("^~(?=/|$)")

/** En Windows, la `\` separa carpetas: solo se quita delante de un espacio. */
private val ESCAPED = Regex(if (java.io.File.separatorChar == '\\') """\\( )""" else """\\(.)""")

/**
 * `~/builds/app.apk` con la carpeta del usuario en lugar del `~`. La terminal solo lo hace cuando el `~` va suelto: no en
 * `--app=~/x`, ni en un valor de `testigo.yaml`, ni en una respuesta escrita.
 */
fun String.expandHome(home: String = System.getProperty("user.home")): String =
    HOME_PREFIX.replace(this) { home }

/** [path] relativa a esta carpeta, con el `~` inicial expandido y sin `..`. */
fun Path.resolvePath(path: String): Path = resolve(path.expandHome()).normalize()

fun Path.resolvePath(path: Path): Path = resolvePath(path.toString())

/** Una ruta escrita o arrastrada a la terminal: sin las comillas que la rodean ni las `\` que pone delante de espacios y paréntesis. */
fun Path.resolveTyped(text: String): Path {
    val trimmed = text.trim()
    val quoted = trimmed.length >= 2 && trimmed.first() == trimmed.last() && trimmed.first() in "'\""
    return resolvePath(if (quoted) trimmed.substring(1, trimmed.length - 1) else trimmed.replace(ESCAPED, "$1"))
}
