package testigo.artifact

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InstallFailuresTest {

    private fun explain(code: String, format: ArtifactFormat = ArtifactFormat.APK, detail: String = "detalle") =
        InstallFailures.explain("Failure [$code: $detail]", format, "com.empresa.app", "NJ4")

    @Test
    fun `deja el codigo de Android y agrega como seguir`() {
        val expected = mapOf(
            "INSTALL_FAILED_INSUFFICIENT_STORAGE" to "No queda espacio", "INSTALL_FAILED_NO_MATCHING_ABIS" to "otra arquitectura",
            "INSTALL_FAILED_OLDER_SDK" to "minSdk", "INSTALL_FAILED_DEPRECATED_SDK_VERSION" to "targetSdk",
            "INSTALL_FAILED_VERSION_DOWNGRADE" to "adb -s NJ4 uninstall com.empresa.app", "INSTALL_FAILED_MISSING_SPLIT" to "Usa el AAB",
            "INSTALL_FAILED_CONFLICTING_PROVIDER" to "otra variante", "INSTALL_FAILED_DUPLICATE_PERMISSION" to "otra variante",
            "INSTALL_FAILED_VERIFICATION_FAILURE" to "Play Protect", "INSTALL_PARSE_FAILED_NOT_APK" to "dañado",
            "INSTALL_FAILED_USER_RESTRICTED" to "«Instalar vía USB»",
        )
        for ((code, help) in expected) {
            val text = explain(code)
            assertTrue(text.startsWith("Failure [$code: detalle]\n  "), text)
            assertTrue(help in text, "$code: $text")
        }
        assertEquals("Failure [INSTALL_FAILED_INTERNAL_ERROR: detalle]", explain("INSTALL_FAILED_INTERNAL_ERROR"))
    }

    @Test
    fun `reconoce la falta de espacio aunque Android no de el codigo`() {
        // Los dos son de Android 15 con el disco lleno.
        val real = listOf(
            "android.os.ParcelableException: java.io.IOException: Requested internal only, but not enough space",
            "adb: failed to install app.apk: Error: failed to write; Failed to free 311418583 on storage device at /data",
        )
        for (reason in real) {
            assertTrue("No queda espacio" in InstallFailures.explain(reason, ArtifactFormat.APK, "com.empresa.app", "NJ4"), reason)
        }
    }

    @Test
    fun `mira el detalle antes que el codigo, y si la app es un AAB`() {
        val v1 = explain("INSTALL_PARSE_FAILED_NO_CERTIFICATES", detail = "No signature found in package of version 2 or newer for package com.empresa.app")
        assertTrue("solo con el esquema v1" in v1, v1)
        val native = explain("INSTALL_FAILED_INVALID_APK", detail = "Failed to extract native libraries, res=-2")
        assertTrue("librerías nativas" in native && "dañado" !in native, native)
        assertFalse("Usa el AAB" in explain("INSTALL_FAILED_MISSING_SPLIT", ArtifactFormat.AAB))
        assertTrue("android:exported" in explain("INSTALL_PARSE_FAILED_MANIFEST_MALFORMED"))
    }

    @Test
    fun `un APK sin firma no manda a configurar la firma del AAB`() {
        assertFalse("app.signing" in explain("INSTALL_PARSE_FAILED_NO_CERTIFICATES"))
        assertTrue("app.signing" in explain("INSTALL_PARSE_FAILED_NO_CERTIFICATES", ArtifactFormat.AAB))
    }
}
