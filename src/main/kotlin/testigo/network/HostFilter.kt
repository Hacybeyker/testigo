package testigo.network

/** Los dominios de `network.hosts`, con sus subdominios. Vacío, todos. */
internal class HostFilter(private val hosts: List<String>) {
    fun accepts(host: String?): Boolean =
        hosts.isEmpty() || hosts.any { host.equals(it, ignoreCase = true) || host?.endsWith(".$it", ignoreCase = true) == true }
}
