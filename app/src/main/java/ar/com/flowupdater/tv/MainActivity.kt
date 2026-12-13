package ar.com.flowupdater.tv

import android.app.Activity
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import java.io.File

const val FLOW_PACKAGE = "ar.com.flow.androidtv"
private const val DOWNLOAD_FILE_NAME = "flow_update.apkm"
private const val SELF_UPDATE_FILE_NAME = "flowupdater_self_update.apk"

class MainActivity : Activity() {

    private lateinit var webViewContainer: FrameLayout
    private lateinit var statusText: TextView
    private lateinit var updateButton: Button
    private lateinit var defaultButtonTextColor: android.content.res.ColorStateList
    private lateinit var selfUpdateText: TextView
    private lateinit var selfUpdateButton: Button

    // Orden de prioridad: si una fuente falla (al buscar la versión o al
    // descargar), se prueba automáticamente con la siguiente.
    private lateinit var sources: List<ApkSourceClient>
    private var activeSourceIndex = 0

    private var pendingSelfUpdateUrl: String? = null
    /** Lo que se quería hacer cuando faltaba el permiso: se retoma solo al volver de Ajustes. */
    private var afterPermission: (() -> Unit)? = null
    private var permissionDialog: android.app.AlertDialog? = null
    private var downloadId: Long = -1
    private var downloadIsSelfUpdate = false
    private var installingSelfUpdate = false

    private val progressHandler = Handler(Looper.getMainLooper())
    private val progressPoller = object : Runnable {
        override fun run() {
            if (pollDownloadProgress()) {
                progressHandler.postDelayed(this, 500)
            }
        }
    }

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_SUCCESS -> {
                    if (installingSelfUpdate) {
                        setStatus("Actualizador de Flow actualizado. Reiniciando...")
                    } else {
                        setStatus("Flow se actualizó correctamente.")
                        showOpenFlowButton()
                    }
                }
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirmIntent = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    confirmIntent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    confirmIntent?.let { startActivity(it) }
                }
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    val target = if (installingSelfUpdate) "el Actualizador" else "Flow"
                    setStatus("Error al instalar $target (código $status): $msg")
                }
            }
        }
    }

    // El broadcast ACTION_DOWNLOAD_COMPLETE es solo un empujón para revisar antes:
    // en algunos builds de Fire OS el propio DownloadProvider del sistema tira una
    // excepción al indexar el archivo en el MediaProvider y el broadcast nunca llega,
    // aunque la descarga haya terminado bien. El sondeo de progreso es quien de verdad
    // decide cuándo terminó, mirando el estado real en vez de esperar ese aviso.
    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
            if (id == downloadId) {
                checkDownloadStatus()
            }
        }
    }

    /** Devuelve true si hay que seguir sondeando (la descarga sigue en curso). */
    private fun pollDownloadProgress(): Boolean {
        if (downloadId == -1L) return false
        val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        val cursor = dm.query(DownloadManager.Query().setFilterById(downloadId))
        cursor.use {
            if (!it.moveToFirst()) return false
            val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            if (status != DownloadManager.STATUS_RUNNING && status != DownloadManager.STATUS_PENDING) {
                checkDownloadStatus()
                return false
            }
            val downloaded = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            val label = if (downloadIsSelfUpdate) "el Actualizador" else "Flow"
            if (total > 0) {
                val percent = (downloaded * 100 / total).toInt()
                setStatus("Descargando $label... $percent%")
            } else {
                setStatus("Descargando $label...")
            }
            return true
        }
    }

    /** Revisa el estado final de la descarga actual. Segura de llamar más de una vez. */
    private fun checkDownloadStatus() {
        val id = downloadId
        if (id == -1L) return
        progressHandler.removeCallbacks(progressPoller)
        val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        val cursor = dm.query(DownloadManager.Query().setFilterById(id))
        cursor.use {
            if (!it.moveToFirst()) return
            val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    downloadId = -1
                    if (downloadIsSelfUpdate) {
                        setStatus("Descarga completa, instalando el Actualizador...")
                        installSelfUpdateFile()
                    } else {
                        setStatus("Descarga completa, instalando...")
                        installDownloadedFile()
                    }
                }
                DownloadManager.STATUS_FAILED -> {
                    downloadId = -1
                    val reason = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    if (downloadIsSelfUpdate) {
                        File(getExternalFilesDir(null), SELF_UPDATE_FILE_NAME).delete()
                        setStatus("Error al bajar la actualización del Actualizador (${downloadErrorText(reason)})")
                    } else {
                        File(getExternalFilesDir(null), DOWNLOAD_FILE_NAME).delete()
                        downloadFrom(activeSourceIndex + 1, isRetryAfterFailure = true)
                    }
                }
                else -> {
                    // sigue en curso (running/pending): dejamos que el sondeo de progreso siga solo
                }
            }
        }
    }

    private fun downloadErrorText(reason: Int): String = when (reason) {
        DownloadManager.ERROR_CANNOT_RESUME -> "se cortó la conexión"
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "no encuentra el almacenamiento"
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "no hay espacio suficiente"
        DownloadManager.ERROR_HTTP_DATA_ERROR -> "error de red"
        DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "demasiadas redirecciones"
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "el servidor respondió con un error"
        DownloadManager.ERROR_FILE_ERROR -> "error al guardar el archivo"
        else -> "código $reason"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#1A1A2E"))

        webViewContainer = FrameLayout(this)
        root.addView(webViewContainer, FrameLayout.LayoutParams(0, 0))

        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setPadding(60, 60, 60, 60)
        panel.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        )

        val title = TextView(this)
        title.text = "Actualizador de Flow"
        title.textSize = 28f
        title.setTextColor(Color.WHITE)
        panel.addView(title)

        statusText = TextView(this)
        statusText.textSize = 18f
        statusText.setTextColor(Color.LTGRAY)
        statusText.setPadding(0, 40, 0, 40)
        panel.addView(statusText)

        updateButton = Button(this)
        updateButton.text = "Buscar actualización"
        defaultButtonTextColor = updateButton.textColors
        updateButton.isFocusable = true
        updateButton.isFocusableInTouchMode = true
        updateButton.setOnClickListener { onCheckClicked() }
        panel.addView(updateButton)

        selfUpdateText = TextView(this)
        selfUpdateText.textSize = 14f
        selfUpdateText.setTextColor(Color.parseColor("#8AA0FF"))
        selfUpdateText.setPadding(0, 50, 0, 16)
        selfUpdateText.visibility = View.GONE
        panel.addView(selfUpdateText)

        selfUpdateButton = Button(this)
        selfUpdateButton.text = "Actualizar el Actualizador"
        selfUpdateButton.isFocusable = true
        selfUpdateButton.isFocusableInTouchMode = true
        selfUpdateButton.visibility = View.GONE
        panel.addView(selfUpdateButton)

        root.addView(panel)
        setContentView(root)
        updateButton.requestFocus()

        sources = listOf(
            ApkMirrorClient(this, webViewContainer),
            ApkComboClient(this, webViewContainer),
            ApkPureClient(this, webViewContainer),
        )

        showInstalledVersion()
        checkSelfUpdate()
        // Sin el permiso no se puede instalar nada: se explica de entrada, antes
        // de que la persona busque la actualización y recién ahí se tope con él.
        if (!packageManager.canRequestPackageInstalls()) showPermissionHelp()
    }

    override fun onResume() {
        super.onResume()
        // De vuelta de Ajustes: si ya activó el permiso, se sigue con lo que quería hacer.
        if (packageManager.canRequestPackageInstalls()) {
            permissionDialog?.dismiss()
            permissionDialog = null
            afterPermission?.let { action ->
                afterPermission = null
                setStatus("Permiso activado. Seguimos...")
                action()
            }
        }
    }

    /**
     * Corre `action` si la app ya puede instalar; si no, explica cómo activar
     * el permiso y la deja pendiente para cuando vuelva de Ajustes (onResume).
     */
    private fun withInstallPermission(action: () -> Unit) {
        if (packageManager.canRequestPackageInstalls()) {
            action()
        } else {
            afterPermission = action
            showPermissionHelp()
        }
    }

    /**
     * El permiso es "Instalar apps desconocidas" para esta app (descargar no
     * necesita permiso). En un Fire TV el atajo de Ajustes no abre el interruptor
     * de la app sino "Mi Fire TV", así que se dice el camino entero; las Opciones
     * para desarrolladores vienen escondidas en los Fire TV nuevos. En Android TV
     * / Google TV el atajo suele abrir directo el interruptor.
     */
    private fun showPermissionHelp() {
        if (permissionDialog?.isShowing == true || isFinishing) return
        val fireTv = Build.MANUFACTURER.equals("Amazon", ignoreCase = true)
        val steps = if (fireTv) {
            "Para poder instalar Flow, esta app necesita un permiso que se activa una sola vez:\n\n" +
                "1. Apretá «Ir a Ajustes».\n" +
                "2. Entrá a «Opciones para desarrolladores» → «Instalar apps desconocidas».\n" +
                "3. Elegí «Actualizador de Flow» y dejalo en «Activado».\n" +
                "4. Volvé con el botón Atrás: la app sigue sola.\n\n" +
                "¿No aparece «Opciones para desarrolladores»? En «Mi Fire TV» entrá a " +
                "«Acerca de» y apretá OK 7 veces sobre el nombre del aparato (por ejemplo " +
                "«Fire TV Stick»). Después volvé atrás y ya va a estar."
        } else {
            "Para poder instalar Flow, esta app necesita un permiso que se activa una sola vez:\n\n" +
                "1. Apretá «Ir a Ajustes».\n" +
                "2. Activá «Permitir desde esta fuente» para «Actualizador de Flow».\n" +
                "3. Volvé con el botón Atrás: la app sigue sola.\n\n" +
                "Si no se abre ese interruptor, buscalo en Ajustes → Apps → Seguridad y " +
                "restricciones → Fuentes desconocidas."
        }
        val dialog = android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Falta un permiso")
            .setMessage(steps)
            .setPositiveButton("Ir a Ajustes") { _, _ -> openInstallPermissionSettings() }
            .setNegativeButton("Ahora no") { _, _ ->
                setStatus("Sin el permiso «Instalar apps desconocidas» no se puede instalar Flow.")
            }
            .create()
        dialog.setOnShowListener { dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.requestFocus() }
        permissionDialog = dialog
        dialog.show()
    }

    private fun openInstallPermissionSettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            // Algún TV box no tiene esa pantalla: al menos los Ajustes generales.
            try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {}
        }
    }

    override fun onStart() {
        super.onStart()
        // installReceiver abre con startActivity la Intent que trae el resultado:
        // tiene que ser privado también en Android < 13 (todos los Fire OS), si no
        // cualquier app del aparato podría mandarle un resultado falso con la
        // Intent que quisiera. ContextCompat lo cierra con un permiso de firma.
        ContextCompat.registerReceiver(
            this, installReceiver, IntentFilter(ApkInstaller.ACTION_INSTALL_RESULT), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        // El fin de descarga lo avisa DownloadManager (otro proceso): tiene que
        // poder entrar. Un aviso falso no hace daño: solo dispara una consulta
        // del estado real de la descarga.
        ContextCompat.registerReceiver(
            this, downloadReceiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), ContextCompat.RECEIVER_EXPORTED
        )
    }

    override fun onStop() {
        super.onStop()
        progressHandler.removeCallbacks(progressPoller)
        unregisterReceiver(installReceiver)
        unregisterReceiver(downloadReceiver)
    }

    override fun onDestroy() {
        super.onDestroy()
        webViewContainer.removeAllViews()
    }

    private fun showInstalledVersion() {
        val installed = installedFlowVersion()
        statusText.text = if (installed != null) "Instalada: $installed" else "Flow no está instalado"
    }

    private fun installedFlowVersion(): String? = try {
        packageManager.getPackageInfo(FLOW_PACKAGE, 0).versionName
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun setStatus(text: String) {
        runOnUiThread { statusText.text = text }
    }

    private fun showOpenFlowButton() {
        runOnUiThread {
            updateButton.text = "Abrir aplicación"
            updateButton.setOnClickListener { launchFlow() }
        }
    }

    private fun launchFlow() {
        // Flow es una app de Android TV: declara LEANBACK_LAUNCHER, no LAUNCHER,
        // así que getLaunchIntentForPackage (que busca LAUNCHER) no la encuentra.
        val launchIntent = packageManager.getLeanbackLaunchIntentForPackage(FLOW_PACKAGE)
            ?: packageManager.getLaunchIntentForPackage(FLOW_PACKAGE)
        if (launchIntent != null) {
            startActivity(launchIntent)
        } else {
            setStatus("No se pudo abrir Flow")
        }
    }

    private var searching = false

    /**
     * Mayor de la versión del WebView si es anterior a la 80, o null. Con un
     * WebView viejo (66 de fábrica en muchos TV box con Android 9) las fuentes
     * no andan: la verificación de Cloudflare de APKMirror y la página de
     * APKCombo tiran "Unexpected token ." y, en el emulador, el WebView 66 se
     * cerró solo (SIGSEGV en su hilo de GPU) llevándose la app (10/12/2026).
     */
    private fun webViewViejo(): Int? {
        val version = androidx.webkit.WebViewCompat.getCurrentWebViewPackage(this)?.versionName ?: return null
        val mayor = version.substringBefore('.').toIntOrNull() ?: return null
        return if (mayor < 80) mayor else null
    }

    private fun onCheckClicked() {
        if (searching) return
        webViewViejo()?.let { mayor ->
            setStatus("Este aparato tiene un WebView viejo ($mayor) y no puede abrir las páginas de descarga. " +
                "Entrá a tinyurl.com/topoapk, actualizá el WebView y volvé a probar.")
            return
        }
        showSearching(true)
        checkVersionFrom(0)
    }

    /**
     * Mientras busca, el botón dice "Buscando…" y se pone ámbar: probar las
     * fuentes puede tardar y, sin eso, parecía que el OK no había hecho nada.
     * Otro OK mientras tanto no arranca otra búsqueda.
     */
    private fun showSearching(on: Boolean) {
        runOnUiThread {
            searching = on
            if (on) {
                updateButton.text = "Buscando…"
                updateButton.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#FFB300"))
                updateButton.setTextColor(Color.BLACK)
            } else {
                updateButton.backgroundTintList = null
                updateButton.setTextColor(defaultButtonTextColor)
            }
        }
    }

    /** Busca la versión probando las fuentes en orden; si una falla, sigue con la próxima. */
    private fun checkVersionFrom(index: Int) {
        if (index >= sources.size) {
            showSearching(false)
            runOnUiThread { updateButton.text = "Buscar actualización" }
            setStatus("No se pudo conectar con ninguna fuente (${sources.joinToString(", ") { it.name }}). Probá de nuevo más tarde.")
            return
        }
        val source = sources[index]
        setStatus("Buscando última versión en ${source.name}...")
        source.checkLatestVersion(object : ApkSourceClient.VersionCallback {
            override fun onVersion(versionName: String) {
                activeSourceIndex = index
                val installed = installedFlowVersion()
                showSearching(false)
                runOnUiThread {
                    // Por número y no por texto: si la fuente está atrasada respecto
                    // de lo instalado, no se ofrece "actualizar" a una versión más vieja.
                    if (installed != null && !isNewerVersion(versionName, installed)) {
                        setStatus("Ya tenés la última versión ($installed)")
                        showOpenFlowButton()
                    } else {
                        setStatus("Versión $versionName disponible (instalada: ${installed ?: "ninguna"})")
                        updateButton.text = "Descargar e instalar"
                        updateButton.setOnClickListener { onDownloadClicked() }
                    }
                }
            }

            override fun onError(message: String) {
                checkVersionFrom(index + 1)
            }
        })
    }

    private fun onDownloadClicked() {
        withInstallPermission { downloadFrom(activeSourceIndex, isRetryAfterFailure = false) }
    }

    /**
     * Descarga desde la fuente `index`. Si esa fuente no es la que ya tenía la
     * versión resuelta (por ej. porque venimos de un fallback), primero hay
     * que volver a navegarla con checkLatestVersion — cada cliente guarda su
     * propio estado de navegación (a qué página descargar), y ese estado no
     * se comparte entre fuentes distintas.
     */
    private fun downloadFrom(index: Int, isRetryAfterFailure: Boolean) {
        if (index >= sources.size) {
            setStatus("No se pudo descargar desde ninguna fuente (${sources.joinToString(", ") { it.name }}). Probá de nuevo más tarde.")
            return
        }
        val source = sources[index]

        val downloadCallback = object : ApkSourceClient.DownloadCallback {
            override fun onFileUrl(url: String, mimeType: String?) {
                activeSourceIndex = index
                setStatus("Descargando Flow...")
                enqueueDownload(url)
            }

            override fun onChallenge(message: String) {
                downloadFrom(index + 1, isRetryAfterFailure = true)
            }

            override fun onError(message: String) {
                downloadFrom(index + 1, isRetryAfterFailure = true)
            }
        }

        if (!isRetryAfterFailure && index == activeSourceIndex) {
            setStatus("Buscando el link de descarga en ${source.name}...")
            source.downloadLatest(downloadCallback)
        } else {
            setStatus("Probando con ${source.name}...")
            source.checkLatestVersion(object : ApkSourceClient.VersionCallback {
                override fun onVersion(versionName: String) {
                    val installed = installedFlowVersion()
                    if (installed != null && !isNewerVersion(versionName, installed)) {
                        // Esta fuente no tiene nada más nuevo que lo instalado.
                        downloadFrom(index + 1, isRetryAfterFailure = true)
                        return
                    }
                    setStatus("Buscando el link de descarga en ${source.name}...")
                    source.downloadLatest(downloadCallback)
                }

                override fun onError(message: String) {
                    downloadFrom(index + 1, isRetryAfterFailure = true)
                }
            })
        }
    }

    private fun enqueueDownload(url: String) {
        downloadIsSelfUpdate = false
        val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        val request = DownloadManager.Request(Uri.parse(url))
        request.setDestinationInExternalFilesDir(this, null, DOWNLOAD_FILE_NAME)
        request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        val file = File(getExternalFilesDir(null), DOWNLOAD_FILE_NAME)
        if (file.exists()) file.delete()
        downloadId = dm.enqueue(request)
        progressHandler.post(progressPoller)
    }

    private fun installDownloadedFile() {
        val file = File(getExternalFilesDir(null), DOWNLOAD_FILE_NAME)
        installingSelfUpdate = false
        val sourceIndex = activeSourceIndex
        val trustedCerts = ApkVerification.trustedFlowCerts(packageManager)
        // Copiar y revisar ~50 MB tarda unos segundos en un Fire TV: se hace
        // fuera del hilo principal para que la pantalla no se congele.
        Thread {
            try {
                ApkInstaller.installBundle(this, file, FLOW_PACKAGE, trustedCerts)
            } catch (e: BundleVerificationException) {
                // La fuente sirvió algo que no es Flow firmado por Telecom: no se
                // instala, y se prueba con la siguiente como con una descarga fallida.
                file.delete()
                runOnUiThread {
                    setStatus("Lo que bajó de ${sources[sourceIndex].name} no pasó el control de seguridad (${e.message}).")
                    downloadFrom(sourceIndex + 1, isRetryAfterFailure = true)
                }
                return@Thread
            } catch (e: Exception) {
                setStatus("Error al preparar la instalación: ${e.message}")
            }
            // Para acá, el contenido ya se copió a la sesión de PackageInstaller
            // (o falló al hacerlo): el archivo descargado no hace más falta.
            file.delete()
        }.start()
    }

    // --- Autoactualización de esta misma app ---

    private fun checkSelfUpdate() {
        SelfUpdateChecker.checkLatest(SelfUpdateChecker.Callback { result ->
            if (result == null) return@Callback
            val current = try {
                packageManager.getPackageInfo(packageName, 0).versionName
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
            if (isNewerVersion(result.versionName, current ?: "0")) {
                pendingSelfUpdateUrl = result.downloadUrl
                selfUpdateText.text = "Hay una versión nueva del Actualizador (v${result.versionName})"
                selfUpdateText.visibility = View.VISIBLE
                selfUpdateButton.visibility = View.VISIBLE
                selfUpdateButton.setOnClickListener { onSelfUpdateClicked() }
            }
        })
    }

    private fun onSelfUpdateClicked() {
        withInstallPermission { startSelfUpdateDownload() }
    }

    private fun startSelfUpdateDownload() {
        val url = pendingSelfUpdateUrl ?: return
        downloadIsSelfUpdate = true
        selfUpdateText.text = "Descargando actualización del Actualizador..."
        val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        val request = DownloadManager.Request(Uri.parse(url))
        request.setDestinationInExternalFilesDir(this, null, SELF_UPDATE_FILE_NAME)
        request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        val file = File(getExternalFilesDir(null), SELF_UPDATE_FILE_NAME)
        if (file.exists()) file.delete()
        downloadId = dm.enqueue(request)
        progressHandler.post(progressPoller)
    }

    private fun installSelfUpdateFile() {
        val file = File(getExternalFilesDir(null), SELF_UPDATE_FILE_NAME)
        try {
            installingSelfUpdate = true
            ApkInstaller.installSingleApk(this, file)
        } catch (e: Exception) {
            setStatus("Error al preparar la actualización del Actualizador: ${e.message}")
        } finally {
            file.delete()
        }
    }
}
