package ar.com.flowupdater.tv

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Build
import java.io.File
import java.security.MessageDigest

/**
 * SHA-256 del certificado con el que Telecom firma Flow Android TV
 * (`OU=Flow Factory, O=Telecom, L=Capital Federa, ST=Buenos Aires, C=AR`),
 * verificado con `apksigner verify --print-certs` sobre los bundles de
 * APKMirror y APKPure. Es el ancla cuando Flow todavía no está instalado y no
 * hay contra qué comparar.
 */
const val FLOW_CERT_SHA256 = "ec2fb939c4c01e8e610d09be360e091d2af724274848272a9710f7c15bf3b3b6"

/** Paquete y certificados de firma (SHA-256 en hex) de un APK. */
data class ApkIdentity(val packageName: String, val certSha256: Set<String>)

/** Lo que bajó no es la app que se esperaba: no se instala. */
class BundleVerificationException(message: String) : Exception(message)

/**
 * Revisa qué es un APK antes de dárselo a PackageInstaller. Android ya exige
 * que una actualización tenga la misma firma que la app instalada, pero no
 * cubre dos casos: un archivo de otra app (que se instalaría como una app
 * nueva, con el diálogo del sistema como única barrera) y la primera
 * instalación de Flow (no hay nada instalado contra qué comparar).
 */
object ApkVerification {

    /**
     * Tira [BundleVerificationException] si [apk] no es de [expectedPackage] o
     * si ninguno de sus certificados está en [trustedCerts].
     */
    fun check(apk: ApkIdentity, expectedPackage: String, trustedCerts: Set<String>) {
        if (apk.packageName != expectedPackage) {
            throw BundleVerificationException("el archivo es de otra app (${apk.packageName})")
        }
        if (apk.certSha256.none { it in trustedCerts }) {
            throw BundleVerificationException("el archivo no está firmado por quien firma $expectedPackage")
        }
    }

    /**
     * Paquete y firma del APK que está en [apk], o null si ese archivo no es
     * un APK base: getPackageArchiveInfo no lee los splits (`config.*.apk`)
     * sueltos.
     */
    @Suppress("DEPRECATION")
    fun readArchive(packageManager: PackageManager, apk: File): ApkIdentity? {
        // Android 9 solo junta los certificados de un archivo si se pide
        // GET_SIGNATURES, aunque se pida GET_SIGNING_CERTIFICATES: van los dos.
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val info = packageManager.getPackageArchiveInfo(apk.path, flags) ?: return null
        return ApkIdentity(info.packageName, certDigests(info))
    }

    /** Certificados de la app [packageName] instalada, o vacío si no está. */
    @Suppress("DEPRECATION")
    fun installedCerts(packageManager: PackageManager, packageName: String): Set<String> {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        return try {
            certDigests(packageManager.getPackageInfo(packageName, flags))
        } catch (e: PackageManager.NameNotFoundException) {
            emptySet()
        }
    }

    /** En qué firmas confiar para Flow: la de Telecom y la del Flow ya instalado, si hay. */
    fun trustedFlowCerts(packageManager: PackageManager): Set<String> =
        installedCerts(packageManager, FLOW_PACKAGE) + FLOW_CERT_SHA256

    /**
     * Con rotación de clave (APK Signature Scheme v3), signingCertificateHistory
     * trae también los certificados anteriores, así que una versión firmada
     * con una clave nueva sigue coincidiendo con el certificado anclado.
     */
    @Suppress("DEPRECATION")
    private fun certDigests(info: PackageInfo): Set<String> {
        val signingInfo: SigningInfo? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.signingInfo else null
        val signatures: Array<Signature>? = when {
            signingInfo == null -> info.signatures
            signingInfo.hasMultipleSigners() -> signingInfo.apkContentsSigners
            else -> signingInfo.signingCertificateHistory
        }
        return signatures.orEmpty().map { sha256Hex(it.toByteArray()) }.toSet()
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
