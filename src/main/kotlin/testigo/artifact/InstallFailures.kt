package testigo.artifact

import testigo.util.shellQuote

/**
 * Qué hacer con cada rechazo de Android al instalar. El sistema solo da un código (`INSTALL_FAILED_…`) y un detalle en inglés;
 * aquí van los que dependen del build o del dispositivo, no los errores internos del sistema.
 */
internal object InstallFailures {

    /** [reason] con la explicación debajo, si el código se conoce. */
    fun explain(reason: String, format: ArtifactFormat, packageName: String, serial: String): String {
        val help = help(reason, format, packageName, serial) ?: return reason
        return "$reason\n  $help"
    }

    private fun help(reason: String, format: ArtifactFormat, packageName: String, serial: String): String? = when {
        "NO_CERTIFICATES" in reason && format == ArtifactFormat.AAB ->
            "Android no acepta la firma de los APKs que salieron del AAB: revisa la llave de app.signing en testigo.yaml o, sin ella, ~/.android/debug.keystore."
        "NO_CERTIFICATES" in reason && "signature found" in reason && "version 2" in reason ->
            "El APK está firmado solo con el esquema v1, y su targetSdk pide v2 o más: fírmalo con apksigner o activa enableV2Signing."
        "NO_CERTIFICATES" in reason ->
            "El APK no está firmado, y Android no instala uno así. Usa un build debug, o firma este con la llave de tu equipo."
        USER_RESTRICTED in reason ->
            "El teléfono pidió confirmar la instalación y nadie tocó Instalar. En un Xiaomi, activa «Instalar vía USB» " +
                "en las opciones de desarrollador; testigo doctor lo revisa."
        // Android 15 no siempre da el código: a veces solo el error interno.
        "INSUFFICIENT_STORAGE" in reason || "not enough space" in reason || "Failed to free" in reason ->
            "No queda espacio en el dispositivo: borra apps o archivos. En un emulador, sube su almacenamiento interno."
        "NO_MATCHING_ABIS" in reason ->
            "El build trae librerías nativas de otra arquitectura. Míralo con adb -s ${shellQuote(serial)} shell getprop ro.product.cpu.abilist, " +
                "y compila para una de esas (abiFilters o splits.abi) o usa otro dispositivo."
        "OLDER_SDK" in reason -> "El minSdk del build es mayor que el Android de este dispositivo: usa uno con un Android más nuevo."
        "DEPRECATED_SDK_VERSION" in reason ->
            "Este Android no instala apps con un targetSdk tan viejo: súbelo en el build o usa un dispositivo con un Android anterior."
        "VERSION_DOWNGRADE" in reason ->
            "Ya está instalada una versión más nueva y este build no permite bajar. Desinstálala (borra sus datos): " +
                "adb -s ${shellQuote(serial)} uninstall $packageName"
        "MISSING_SPLIT" in reason && format == ArtifactFormat.AAB ->
            "A los APKs que salieron del AAB les falta una parte para este dispositivo: revisa los módulos y los splits del bundle."
        "MISSING_SPLIT" in reason ->
            "El APK es solo una parte de la app. Usa el AAB, que testigo convierte para este dispositivo, o un APK universal."
        "CONFLICTING_PROVIDER" in reason || "DUPLICATE_PERMISSION" in reason ->
            "Otra app instalada, casi siempre otra variante de la misma, declara el mismo provider o permiso: desinstala la que nombra el mensaje, " +
                "o usa \${applicationId} en el manifest para que no choquen."
        "VERIFICATION_FAILURE" in reason ->
            "Play Protect o la política del teléfono la bloqueó: acepta el aviso en la pantalla, o revisa Play Store › Play Protect."
        "native libraries" in reason ->
            "Android no pudo leer las librerías nativas: con extractNativeLibs=false van sin comprimir y alineadas. Suele pasar si el APK se " +
                "modificó después de compilarlo; si no, usa android:extractNativeLibs=\"true\"."
        "MANIFEST_MALFORMED" in reason ->
            "Android no acepta el manifest; el detalle dice qué parte. Lo más común: desde Android 12, cada activity, service o receiver con " +
                "intent-filter lleva android:exported."
        "NOT_APK" in reason || "INVALID_APK" in reason || "UNEXPECTED_EXCEPTION" in reason ->
            "El archivo está dañado o incompleto: vuelve a compilarlo o a descargarlo."
        else -> null
    }

    private const val USER_RESTRICTED = "INSTALL_FAILED_USER_RESTRICTED"
}
