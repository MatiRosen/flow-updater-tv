package ar.com.flowupdater.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Usa el propio APK de la app como "otra app" firmada con otra clave: no
 * hacen falta APKs de prueba en el repo.
 */
@RunWith(AndroidJUnit4::class)
class ApkInstallerTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val packageInstaller = context.packageManager.packageInstaller
    private val ownApk = File(context.applicationInfo.sourceDir)

    @After
    fun abandonSessions() {
        packageInstaller.mySessions.forEach { runCatching { packageInstaller.abandonSession(it.sessionId) } }
    }

    private fun bundleOf(vararg entries: Pair<String, File>): File {
        val bundle = File(context.cacheDir, "test_bundle.apkm")
        ZipOutputStream(bundle.outputStream()).use { zip ->
            for ((name, file) in entries) {
                zip.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return bundle
    }

    @Test
    fun readArchiveLeeElPaqueteYLaFirmaDeUnApkBase() {
        val apk = ApkVerification.readArchive(context.packageManager, ownApk)

        assertNotNull(apk)
        assertEquals(context.packageName, apk!!.packageName)
        assertEquals(ApkVerification.installedCerts(context.packageManager, context.packageName), apk.certSha256)
    }

    @Test
    fun readArchiveDevuelveNullSiNoEsUnApk() {
        val notApk = File(context.cacheDir, "nada.apk").apply { writeText("no soy un apk") }

        assertNull(ApkVerification.readArchive(context.packageManager, notApk))
    }

    @Test
    fun rechazaUnBundleDeOtraAppYAbandonaLaSesion() {
        val bundle = bundleOf("base.apk" to ownApk)

        val error = assertThrows(BundleVerificationException::class.java) {
            ApkInstaller.installBundle(context, bundle, FLOW_PACKAGE, setOf(FLOW_CERT_SHA256))
        }

        assertTrue(error.message!!.contains(context.packageName))
        assertTrue(packageInstaller.mySessions.isEmpty())
    }

    @Test
    fun rechazaUnBundleFirmadoPorOtro() {
        val bundle = bundleOf("base.apk" to ownApk)

        assertThrows(BundleVerificationException::class.java) {
            ApkInstaller.installBundle(context, bundle, context.packageName, setOf(FLOW_CERT_SHA256))
        }
        assertTrue(packageInstaller.mySessions.isEmpty())
    }

    @Test
    fun rechazaUnBundleSinApkBase() {
        val notApk = File(context.cacheDir, "nada.apk").apply { writeText("no soy un apk") }
        val bundle = bundleOf("config.armeabi_v7a.apk" to notApk)

        assertThrows(BundleVerificationException::class.java) {
            ApkInstaller.installBundle(context, bundle, FLOW_PACKAGE, setOf(FLOW_CERT_SHA256))
        }
        assertTrue(packageInstaller.mySessions.isEmpty())
    }

    @Test
    fun unBundleCorrectoLlegaAlDialogoDelSistemaPorElReceptorPrivado() {
        // Registrado igual que en MainActivity: privado también en Android < 13.
        val status = LinkedBlockingQueue<Int>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                status.offer(intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE))
            }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(ApkInstaller.ACTION_INSTALL_RESULT), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            val bundle = bundleOf("base.apk" to ownApk)
            val ownCerts = ApkVerification.installedCerts(context.packageManager, context.packageName)

            ApkInstaller.installBundle(context, bundle, context.packageName, ownCerts)

            // Confirmada la sesión, queda esperando el OK del usuario: no se instala nada solo.
            assertEquals(PackageInstaller.STATUS_PENDING_USER_ACTION, status.poll(30, TimeUnit.SECONDS))
            assertEquals(context.packageName, packageInstaller.mySessions.single().appPackageName)
        } finally {
            context.unregisterReceiver(receiver)
        }
    }
}
