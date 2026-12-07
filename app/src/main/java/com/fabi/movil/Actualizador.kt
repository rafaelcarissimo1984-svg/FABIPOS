package com.fabi.movil

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Busca la última versión en GitHub Releases, descarga el APK y abre el instalador de Android.
 * Como la app se firma siempre con la misma llave y mantiene el mismo applicationId,
 * Android la instala ENCIMA de la anterior y se conservan los datos.
 */
class Actualizador(private val act: Activity) {

    companion object {
        // Cambiar por "usuario/repositorio" (el repositorio tiene que ser público).
        const val REPO = "rafaelcarissimo1984-svg/FABIPOS"
    }

    /** Versión instalada (la que figura en Ajustes → Aplicaciones). */
    fun versionActual(): String =
        act.packageManager.getPackageInfo(act.packageName, 0).versionName ?: "0"

    private fun avisar(texto: String) =
        act.runOnUiThread { Toast.makeText(act, texto, Toast.LENGTH_LONG).show() }

    /**
     * Llamar al abrir la app (manual = false: no molesta si no hay nada nuevo ni internet)
     * o desde el botón "Buscar actualización" (manual = true: siempre dice qué pasó).
     */
    fun buscar(manual: Boolean = false) {
        Thread {
            try {
                val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.connectTimeout = 15000
                c.readTimeout = 15000
                if (c.responseCode != 200) {
                    if (manual) avisar("No se pudo buscar: GitHub respondió código ${c.responseCode}")
                    return@Thread
                }

                val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                val nueva = json.getString("tag_name").trimStart('v')
                val actual = versionActual()
                if (!esMayor(nueva, actual)) {
                    if (manual) avisar("Ya tenés la última versión ($actual)")
                    return@Thread
                }

                var urlApk: String? = null
                val archivos = json.getJSONArray("assets")
                for (i in 0 until archivos.length()) {
                    val a = archivos.getJSONObject(i)
                    if (a.getString("name").endsWith(".apk")) {
                        urlApk = a.getString("browser_download_url")
                        break
                    }
                }
                if (urlApk == null) {
                    if (manual) avisar("La versión $nueva no tiene archivo APK")
                    return@Thread
                }
                act.runOnUiThread { preguntar(nueva, urlApk) }
            } catch (e: Exception) {
                if (manual) avisar("No se pudo buscar actualizaciones. Revisá tu internet. (${e.javaClass.simpleName})")
            }
        }.start()
    }

    private fun esMayor(a: String, b: String): Boolean {
        val x = a.split(".").map { it.toIntOrNull() ?: 0 }
        val y = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrElse(i) { 0 }
            val q = y.getOrElse(i) { 0 }
            if (p != q) return p > q
        }
        return false
    }

    private fun preguntar(version: String, url: String) {
        if (act.isFinishing) return
        AlertDialog.Builder(act)
            .setTitle("Actualización disponible")
            .setMessage("Hay una versión nueva ($version). Tus datos se conservan. ¿Actualizar ahora?")
            .setPositiveButton("Actualizar") { _, _ -> descargar(url) }
            .setNegativeButton("Más tarde", null)
            .show()
    }

    private fun descargar(url: String) {
        Toast.makeText(act, "Descargando actualización…", Toast.LENGTH_LONG).show()
        Thread {
            try {
                val dir = File(act.cacheDir, "apk").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                val destino = File(dir, "fabi-update.apk")

                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 20000
                c.readTimeout = 60000
                c.inputStream.use { entrada -> destino.outputStream().use { entrada.copyTo(it) } }

                act.runOnUiThread { instalar(destino) }
            } catch (e: Exception) {
                act.runOnUiThread {
                    Toast.makeText(act, "No se pudo descargar la actualización", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun instalar(apk: File) {
        // Android pide permiso una sola vez para que la app instale APK.
        if (Build.VERSION.SDK_INT >= 26 && !act.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(act, "Permití instalar desde esta app y volvé a abrirla", Toast.LENGTH_LONG).show()
            act.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}"))
            )
            return
        }
        val uri = FileProvider.getUriForFile(act, "${act.packageName}.fileprovider", apk)
        act.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
    }
}
