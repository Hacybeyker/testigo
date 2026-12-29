package testigo.util

/** Sin `=` al inicio: zsh cambia `=login` por la ruta de ese programa. */
private val SAFE = Regex("[A-Za-z0-9_./:,@%+-][A-Za-z0-9_./:=,@%+-]*")

/**
 * [arg] como se escribe en la terminal, entre comillas solo si hace falta. Va en todo comando que se muestra para copiar: el
 * serial de la depuración inalámbrica puede llevar espacios y paréntesis (`adb-1A2B3C (2)._adb-tls-connect._tcp`).
 */
fun shellQuote(arg: String): String =
    if (arg.isNotEmpty() && SAFE.matches(arg)) arg else "'" + arg.replace("'", "'\\''") + "'"
