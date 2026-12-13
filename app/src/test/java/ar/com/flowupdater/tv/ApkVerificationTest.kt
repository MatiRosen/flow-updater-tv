package ar.com.flowupdater.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ApkVerificationTest {

    private val trusted = setOf(FLOW_CERT_SHA256)

    @Test
    fun aceptaFlowFirmadoPorTelecom() {
        ApkVerification.check(ApkIdentity(FLOW_PACKAGE, setOf(FLOW_CERT_SHA256)), FLOW_PACKAGE, trusted)
    }

    @Test
    fun aceptaUnaClaveNuevaSiElHistorialDeRotacionIncluyeLaDeTelecom() {
        val rotated = ApkIdentity(FLOW_PACKAGE, setOf("ab".repeat(32), FLOW_CERT_SHA256))
        ApkVerification.check(rotated, FLOW_PACKAGE, trusted)
    }

    @Test
    fun rechazaOtraApp() {
        val other = ApkIdentity("com.ejemplo.otra", setOf(FLOW_CERT_SHA256))
        val error = assertThrows(BundleVerificationException::class.java) {
            ApkVerification.check(other, FLOW_PACKAGE, trusted)
        }
        assertEquals("el archivo es de otra app (com.ejemplo.otra)", error.message)
    }

    @Test
    fun rechazaFlowFirmadoPorOtro() {
        val resigned = ApkIdentity(FLOW_PACKAGE, setOf("ab".repeat(32)))
        assertThrows(BundleVerificationException::class.java) {
            ApkVerification.check(resigned, FLOW_PACKAGE, trusted)
        }
    }

    @Test
    fun rechazaUnApkSinFirma() {
        assertThrows(BundleVerificationException::class.java) {
            ApkVerification.check(ApkIdentity(FLOW_PACKAGE, emptySet()), FLOW_PACKAGE, trusted)
        }
    }

    @Test
    fun sha256HexDaElDigestoEnMinusculas() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ApkVerification.sha256Hex("abc".toByteArray()),
        )
    }
}
