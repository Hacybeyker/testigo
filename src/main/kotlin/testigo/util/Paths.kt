package testigo.util

import java.nio.file.Path

private val HOME_PREFIX = Regex("^~(?=/|$)")

/**
 * La carpeta de la persona: `$HOME`, la misma que usan `install.sh`, `bin/testigo` y la terminal. Java la saca del sistema
 * (`user.home`): en un contenedor de CI es otra, y con un usuario sin nombre es `?`. En Windows, `HOME` no es lo habitual.
 */
fun userHome(env: Map<String, String> = System.getenv()): Path {
    val shell = env["HOME"]?.takeIf { java.io.File.separatorChar == '/' && it.startsWith("/") }
    return Path.of(shell ?: System.getProperty("user.home"))
}

/** En Windows, la `\` separa carpetas: solo se quita delante de un espacio. */
private val ESCAPED = Regex(if (java.io.File.separatorChar == '\\') """\\( )""" else """\\(.)""")

/**
 * `~/builds/app.apk` con la carpeta del usuario en lugar del `~`. La terminal solo lo hace cuando el `~` va suelto: no en
 * `--app=~/x`, ni en un valor de `testigo.yaml`, ni en una respuesta escrita.
 */
fun String.expandHome(home: String = userHome().toString()): String =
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
