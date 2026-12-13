package ar.com.flowupdater.tv

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.util.zip.ZipFile

/**
 * Instala APKs vía PackageInstaller, en una sola sesión — lo mismo que
 * hace `adb install` / `adb install-multiple`. Requiere que la firma del
 * archivo coincida con la de la app ya instalada; si no, el sistema
 * devuelve INSTALL_FAILED_UPDATE_INCOMPATIBLE en vez de instalar.
 */
object ApkInstaller {

    const val ACTION_INSTALL_RESULT = "ar.com.flowupdater.tv.INSTALL_RESULT"

    /**
     * Bundle de split-APKs (.apkm/.xapk de APKMirror, APKCombo o APKPure).
     *
     * Usa `ZipFile` (lectura por directorio central, con acceso aleatorio al
     * archivo ya descargado) en vez de `ZipInputStream` (lectura secuencial).
     * Con el bundle de APKMirror las dos formas andaban bien, pero el de
     * APKCombo — mismo contenido, comprimido distinto — hacía que
     * ZipInputStream copiara mal la entrada grande del base.apk y el
     * PackageInstaller la rechazaba con INSTALL_PARSE_FAILED_NOT_APK.
     * ZipFile lee el directorio central (autoritativo) en vez de ir
     * adivinando límites de cada entrada sobre la marcha, así que es la
     * forma robusta de abrir un zip real ya en disco.
     *
     * Antes de confirmar la sesión revisa el APK base: que sea de
     * [expectedPackage] y que esté firmado por alguno de [trustedCerts] (ver
     * [ApkVerification]); si no, tira [BundleVerificationException] y no
     * instala nada. Cada entrada se copia primero al cacheDir de la app, así
     * lo que se revisa es exactamente lo que se instala. Los splits no hace
     * falta revisarlos uno por uno: PackageInstaller rechaza la sesión entera
     * si algún APK no tiene el mismo paquete y la misma firma que el base.
     */
    fun installBundle(context: Context, bundleFile: File, expectedPackage: String, trustedCerts: Set<String>) {
        val packageManager = context.packageManager
        withSession(context, expectedPackage) { s ->
            var baseVerified = false
            ZipFile(bundleFile).use { zip ->
                var index = 0
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory || !entry.name.endsWith(".apk")) continue
                    val copy = File(context.cacheDir, "bundle_entry.apk")
                    try {
                        zip.getInputStream(entry).use { input -> copy.outputStream().use { input.copyTo(it) } }
                        ApkVerification.readArchive(packageManager, copy)?.let { apk ->
                            ApkVerification.check(apk, expectedPackage, trustedCerts)
                            baseVerified = true
                        }
                        val name = "split_${index++}_${entry.name.substringAfterLast('/')}"
                        s.openWrite(name, 0, copy.length()).use { out ->
                            copy.inputStream().use { it.copyTo(out) }
                            s.fsync(out)
                        }
                    } finally {
                        copy.delete()
                    }
                }
            }
            if (!baseVerified) {
                throw BundleVerificationException("el archivo no trae el APK principal de la app")
            }
        }
    }

    /** Un .apk suelto (se usa para la autoactualización de esta misma app). */
    fun installSingleApk(context: Context, apkFile: File) {
        withSession(context, context.packageName) { s ->
            s.openWrite("base.apk", 0, apkFile.length()).use { out ->
                apkFile.inputStream().use { it.copyTo(out) }
                s.fsync(out)
            }
        }
    }

    /**
     * Con setAppPackageName, PackageInstaller rechaza cualquier APK que no
     * sea de [expectedPackage]: un archivo de otra app no puede terminar
     * instalado como una app nueva, con el diálogo del sistema como única
     * barrera. Si preparar la sesión falla, se abandona en vez de dejarla
     * ocupando espacio.
     */
    private inline fun withSession(
        context: Context,
        expectedPackage: String,
        write: (PackageInstaller.Session) -> Unit,
    ) {
        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(expectedPackage)
        val sessionId = packageInstaller.createSession(params)
        val session = packageInstaller.openSession(sessionId)

        session.use { s ->
            try {
                write(s)
            } catch (e: Exception) {
                s.abandon()
                throw e
            }
            val intent = Intent(ACTION_INSTALL_RESULT).setPackage(context.packageName)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(context, sessionId, intent, flags)
            s.commit(pendingIntent.intentSender)
        }
    }
}
