package com.fabi.movil

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.provider.MediaStore
import java.io.File
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.print.PrintAttributes
import android.print.PrintManager
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.util.UUID

/** Muestra la app web (assets/index.html) en un WebView y le conecta lo que la web no puede hacer sola:
 *  cámara (códigos de barras y QR), impresora Bluetooth, FacturaSend, guardar archivos e imprimir. */
class MainActivity : AppCompatActivity() {

    companion object {
        // Solo se permiten llamadas a estos servicios: FacturaSend, consulta de RUC (TuRuc), el respaldo en la nube y la IA.
        val DESTINOS_PERMITIDOS = listOf(
            "https://api.facturasend.com.py/",
            "https://turuc.com.py/api/contribuyente",
            "https://autoservicio-fabi-default-rtdb.firebaseio.com/facturacion_fabi_movil/",
            "https://api.anthropic.com/"
        )
        // Registro de licencia del sistema de la PC (solo ese dato de cada negocio, nada más).
        val PATRONES_PERMITIDOS = listOf(
            Regex("^https://autoservicio-fabi-default-rtdb\\.firebaseio\\.com/facturacion_fabi_clientes/[A-Za-z0-9]{4,40}/(licencia_meta|licencia_plan)\\.json$")
        )
    }

    private lateinit var web: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var textoPendiente: String? = null
    private var accionBluetooth: (() -> Unit)? = null

    private val elegirArchivo = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        filePathCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data))
        filePathCallback = null
    }

    // Foto con la cámara del celular (para productos, catálogo y facturas): la web la pide con capture="environment".
    private var fotoUri: Uri? = null
    private val tomarFoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { sacada ->
        val uri = fotoUri
        filePathCallback?.onReceiveValue(if (sacada && uri != null) arrayOf(uri) else null)
        filePathCallback = null
    }

    private fun sacarFoto() {
        val dir = File(cacheDir, "fotos").apply { mkdirs() }
        val archivo = File.createTempFile("foto_", ".jpg", dir)
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", archivo)
        fotoUri = uri
        tomarFoto.launch(uri)
    }

    private val guardarArchivo = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val texto = textoPendiente
        textoPendiente = null
        if (uri != null && texto != null) {
            contentResolver.openOutputStream(uri)?.use { it.write(texto.toByteArray(Charsets.UTF_8)) }
            Toast.makeText(this, "Archivo guardado", Toast.LENGTH_SHORT).show()
        }
    }

    private val pedirBluetooth = registerForActivityResult(ActivityResultContracts.RequestPermission()) { concedido ->
        val accion = accionBluetooth
        accionBluetooth = null
        if (concedido) accion?.invoke()
        else Toast.makeText(this, "Sin el permiso de Bluetooth no se puede imprimir", Toast.LENGTH_LONG).show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        web = WebView(this)
        val arriba = View(this).apply { setBackgroundColor(0xFF12307A.toInt()) }
        val abajo = View(this).apply { setBackgroundColor(0xFFFFFFFF.toInt()) }
        val columna = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(arriba, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0))
            addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(abajo, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0))
        }
        setContentView(columna)
        WindowCompat.getInsetsController(window, columna).isAppearanceLightStatusBars = false

        ViewCompat.setOnApplyWindowInsetsListener(columna) { _, insets ->
            val barras = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val teclado = insets.getInsets(WindowInsetsCompat.Type.ime())
            arriba.layoutParams = arriba.layoutParams.apply { height = barras.top }
            abajo.layoutParams = abajo.layoutParams.apply { height = maxOf(barras.bottom, teclado.bottom) }
            WindowInsetsCompat.CONSUMED
        }

        val cargador = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                cargador.shouldInterceptRequest(request.url)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                return try {
                    if (params.isCaptureEnabled && params.acceptTypes.any { it.startsWith("image") }) sacarFoto() else elegirArchivo.launch(params.createIntent())
                    true
                } catch (e: Exception) {
                    filePathCallback = null
                    false
                }
            }
        }
        web.addJavascriptInterface(Puente(), "AndroidBridge")
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")

        // Busca actualizaciones nuevas en GitHub (FABIPOS > Releases)
        Actualizador(this).buscar()
    }

    private fun responder(js: String) = runOnUiThread { web.evaluateJavascript(js, null) }

    private fun avisar(texto: String) = Toast.makeText(this, texto, Toast.LENGTH_LONG).show()

    /** Pide el permiso de Bluetooth (Android 12 o más) y después hace la acción. */
    private fun conBluetooth(accion: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            accionBluetooth = accion
            pedirBluetooth.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            accion()
        }
    }

    @SuppressLint("MissingPermission")
    private fun elegirImpresora(luego: (() -> Unit)? = null) {
        val adaptador = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adaptador == null || !adaptador.isEnabled) {
            avisar("Activá el Bluetooth y vinculá la impresora desde Ajustes de Android")
            return
        }
        val lista = adaptador.bondedDevices.toList()
        if (lista.isEmpty()) {
            avisar("No hay impresoras vinculadas. Vinculala primero en Ajustes > Bluetooth")
            return
        }
        val nombres = lista.map { it.name ?: it.address }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Elegí la impresora")
            .setItems(nombres) { _, i ->
                getSharedPreferences("fabi", MODE_PRIVATE).edit()
                    .putString("imp_mac", lista[i].address)
                    .putString("imp_nombre", nombres[i])
                    .apply()
                responder("window.__impresora(${JSONObject.quote(nombres[i])})")
                luego?.invoke()
            }
            .show()
    }

    /** Manda el ticket a la impresora térmica (ESC/POS por Bluetooth SPP). */
    @SuppressLint("MissingPermission")
    private fun imprimirBluetooth(texto: String) {
        val mac = getSharedPreferences("fabi", MODE_PRIVATE).getString("imp_mac", null)
        if (mac == null) {
            elegirImpresora { imprimirBluetooth(texto) }
            return
        }
        Thread {
            var error: String? = null
            try {
                val adaptador = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
                val dispositivo = adaptador.getRemoteDevice(mac)
                val socket = dispositivo.createRfcommSocketToServiceRecord(
                    UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
                )
                socket.use { s ->
                    s.connect()
                    // Sin tildes ni símbolos raros: así sale bien en cualquier impresora.
                    val limpio = Normalizer.normalize(texto, Normalizer.Form.NFD)
                        .replace(Regex("\\p{Mn}+"), "")
                        .replace("°", "o")
                        .replace("\r", "")
                        .replace(Regex("[^\\x0A\\x20-\\x7E]"), "?")
                    val salida = s.outputStream
                    salida.write(byteArrayOf(0x1B, 0x40))                              // iniciar impresora
                    salida.write((limpio + "\n\n\n\n").toByteArray(Charsets.US_ASCII))  // ticket + avance de papel
                    salida.write(byteArrayOf(0x1D, 0x56, 0x42, 0x00))                  // corte (si la impresora lo tiene)
                    salida.flush()
                    Thread.sleep(700)
                }
            } catch (e: Exception) {
                error = e.message ?: "error de conexión"
            }
            runOnUiThread {
                avisar(if (error == null) "Ticket enviado a la impresora" else "No se pudo imprimir: $error")
            }
        }.start()
    }

    /** Guarda el respaldo en Descargas/FabiPOS (queda aunque se desinstale la app). */
    private fun guardarRespaldo(nombre: String, texto: String) {
        val bytes = texto.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= 29) {
            val coleccion = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val carpeta = "Download/FabiPOS"
            var uri: Uri? = null
            contentResolver.query(
                coleccion, arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf(nombre, "$carpeta%"), null
            )?.use { if (it.moveToFirst()) uri = ContentUris.withAppendedId(coleccion, it.getLong(0)) }
            if (uri == null) {
                val valores = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, nombre)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, carpeta)
                }
                uri = contentResolver.insert(coleccion, valores)
            }
            val destino = uri ?: throw IllegalStateException("sin destino")
            (contentResolver.openOutputStream(destino, "wt") ?: throw IllegalStateException("sin salida")).use { it.write(bytes) }
        } else {
            val dir = File(getExternalFilesDir(null), "respaldos")
            dir.mkdirs()
            File(dir, nombre).writeBytes(bytes)
        }
    }

    /** Funciones de Android que la web llama como AndroidBridge.xxx(). */
    inner class Puente {

        @JavascriptInterface
        fun escanear(modo: String) {
            runOnUiThread {
                GmsBarcodeScanning.getClient(this@MainActivity).startScan()
                    .addOnSuccessListener { codigo ->
                        responder("window.__escaneo(${JSONObject.quote(modo)},${JSONObject.quote(codigo.rawValue ?: "")})")
                    }
                    .addOnFailureListener { e -> avisar("No se pudo abrir el escáner: ${e.message}") }
            }
        }

        @JavascriptInterface
        fun respaldoLocal(nombre: String, texto: String) {
            Thread {
                val ok = try { guardarRespaldo(nombre, texto); true } catch (e: Exception) { false }
                responder("window.__respLocal($ok)")
            }.start()
        }

        @JavascriptInterface
        fun imprimirTicket(texto: String, ancho: Int) {
            runOnUiThread { conBluetooth { imprimirBluetooth(texto) } }
        }

        @JavascriptInterface
        fun elegirImpresora() {
            runOnUiThread { conBluetooth { elegirImpresora() } }
        }

        /** Botón "Buscar actualización": busca en GitHub y siempre muestra el resultado. */
        @JavascriptInterface
        fun buscarActualizacion() {
            runOnUiThread { Actualizador(this@MainActivity).buscar(true) }
        }

        @JavascriptInterface
        fun versionApp(): String = Actualizador(this@MainActivity).versionActual()

        @JavascriptInterface
        fun impresoraActual(): String =
            getSharedPreferences("fabi", MODE_PRIVATE).getString("imp_nombre", "") ?: ""

        /** Llamada HTTPS a FacturaSend hecha desde Android (sin las restricciones CORS del navegador). */
        @JavascriptInterface
        fun http(id: Int, metodo: String, url: String, cabeceras: String, cuerpo: String) {
            Thread {
                var estado = 0
                var texto = ""
                try {
                    require(DESTINOS_PERMITIDOS.any { url.startsWith(it) } || PATRONES_PERMITIDOS.any { it.matches(url) }) { "destino no permitido" }
                    val c = URL(url).openConnection() as HttpURLConnection
                    c.requestMethod = metodo
                    c.connectTimeout = 20000
                    c.readTimeout = 60000
                    val h = JSONObject(cabeceras)
                    h.keys().forEach { c.setRequestProperty(it, h.getString(it)) }
                    if (cuerpo.isNotEmpty()) {
                        c.doOutput = true
                        c.outputStream.use { it.write(cuerpo.toByteArray(Charsets.UTF_8)) }
                    }
                    estado = c.responseCode
                    val flujo = if (estado in 200..299) c.inputStream else c.errorStream
                    texto = flujo?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                } catch (e: Exception) {
                    estado = 0
                    texto = ""
                }
                responder("window.__httpRes($id,$estado,${JSONObject.quote(texto)})")
            }.start()
        }

        @JavascriptInterface
        fun guardarArchivo(nombre: String, texto: String) {
            runOnUiThread {
                textoPendiente = texto
                guardarArchivo.launch(nombre)
            }
        }

        @JavascriptInterface
        fun imprimir() {
            runOnUiThread {
                val pm = getSystemService(PRINT_SERVICE) as PrintManager
                pm.print("FABIPOS", web.createPrintDocumentAdapter("FABIPOS"), PrintAttributes.Builder().build())
            }
        }
    }
}
