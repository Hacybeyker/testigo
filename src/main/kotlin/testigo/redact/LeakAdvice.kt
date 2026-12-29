package testigo.redact

import testigo.config.RedactPreset

/**
 * Qué hacer con lo que encontró el leak scan. Un jwt, un bearer o una clave privada se buscan siempre, así que aparecen si
 * `redact.presets` no trae el preset que los enmascara: [presets] es esa lista completa. Lo de [covered] ya lo cubre `redact`
 * y no lo reconoció ahí: cambiar `testigo.yaml` no lo arregla.
 */
data class LeakAdvice(val missing: List<String>, val presets: List<RedactPreset>, val covered: List<String>) {

    /** `presets: [base, pii]`, para `redact` en `testigo.yaml`. null si no falta ningún preset. */
    val line: String? get() = if (missing.isEmpty()) null else "presets: [${presets.joinToString { it.cliName }}]"

    companion object {
        fun of(leaks: List<Leak>, active: Set<RedactPreset>): LeakAdvice {
            val rules = leaks.map { it.rule }.distinct()
            val needed = rules.mapNotNull { rule -> presetOf(rule)?.takeIf { it !in active }?.let { rule to it } }.toMap()
            return LeakAdvice(
                missing = needed.keys.toList(),
                presets = RedactPreset.entries.filter { it in active || it in needed.values },
                covered = rules - needed.keys,
            )
        }

        private fun presetOf(rule: String): RedactPreset? =
            RedactPreset.entries.firstOrNull { preset -> RedactPresets.of(preset).patterns.any { it.label == rule } }
    }
}
