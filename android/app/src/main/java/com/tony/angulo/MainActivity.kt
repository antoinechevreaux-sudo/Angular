package com.tony.angulo

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.*
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewFeature

/* Envuelve la app web (carpeta assets/www) en una app de Android.
   Se sirve desde https://appassets.androidplatform.net para que Chrome permita los sensores. */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private var prueba: Beeper? = null
    private var geoOrigin: String? = null
    private var geoCallback: GeolocationPermissions.Callback? = null
    private var micRequest: PermissionRequest? = null
    private val FULL = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        val pre = "https://appassets.androidplatform.net/"
        fun intercept(req: WebResourceRequest): WebResourceResponse? {
            val u = req.url
            if (u.host != "appassets.androidplatform.net") return null
            // las rutas de la web van dentro de assets/www
            val path = u.path?.trimStart('/') ?: ""
            return loader.shouldInterceptRequest(android.net.Uri.parse(pre + "www/" + (if (path.isEmpty() || path.endsWith("/")) path + "index.html" else path)))
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE)) {
            ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(object : ServiceWorkerClientCompat() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? = intercept(request)
            })
        }
        web = WebView(this)
        setContentView(web)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setGeolocationEnabled(true)
            allowFileAccess = false
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        web.addJavascriptInterface(Puente(), "AndroidApp")
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = intercept(request)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                    callback.invoke(origin, true, true)
                } else {
                    geoOrigin = origin; geoCallback = callback
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 7)
                }
            }
            // micrófono para el silbido: pide el permiso de Android y luego se lo da a la web
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val wantsMic = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    if (!wantsMic || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(request.resources)
                    } else {
                        micRequest = request
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 8)
                    }
                }
            }
        }
        WebView.setWebContentsDebuggingEnabled(true)
        if (savedInstanceState == null) web.loadUrl(pre + "index.html") else web.restoreState(savedInstanceState)
        if (FULL) inmersivo()
        if (intent?.getBooleanExtra("activar", false) == true) activarDesdeBoton()
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); if (intent.getBooleanExtra("activar", false)) activarDesdeBoton() }
    private fun activarDesdeBoton() {
        if (AnguloService.running) { AnguloService.instance?.activate(); return }
        pedirPermisosYArrancar()
        val h = android.os.Handler(mainLooper)
        h.postDelayed(object : Runnable { var n = 0; override fun run() {
            if (AnguloService.running && AnguloService.instance != null) AnguloService.instance?.activate() else if (++n < 20) h.postDelayed(this, 300)
        } }, 300)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == 8) {
            val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            micRequest?.let { if (ok) it.grant(it.resources) else it.deny() }; micRequest = null
        }
        if (requestCode == 9) arrancarServicio()   // arranca aunque falte algún permiso: el botón sigue funcionando
        if (requestCode == 7) {
            val ok = grantResults.isNotEmpty() && grantResults.any { it == PackageManager.PERMISSION_GRANTED }
            geoCallback?.invoke(geoOrigin, ok, ok); geoCallback = null
        }
    }

    private fun inmersivo() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus && FULL) inmersivo() }
    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); web.saveState(outState) }
    override fun onPause() { super.onPause(); web.onPause() }
    override fun onResume() { super.onResume(); web.onResume() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (web.canGoBack()) web.goBack() else super.onBackPressed() }

    // Los botones del mando Bluetooth llegan a la web como Gamepad; no dejamos que «atrás» cierre la app por error
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_B) return web.dispatchKeyEvent(event)
        return super.dispatchKeyEvent(event)
    }

    // ---------- servicio en segundo plano ----------
    private fun arrancarServicio() {
        startForegroundService(Intent(this, AnguloService::class.java))
        // Xiaomi cierra las apps en segundo plano: pedimos quitar la optimización de batería (solo la primera vez)
        val pm = getSystemService(android.os.PowerManager::class.java)
        val prefs = getSharedPreferences("angulo", MODE_PRIVATE)
        if (!pm.isIgnoringBatteryOptimizations(packageName) && !prefs.getBoolean("bateriaPedida", false)) {
            prefs.edit().putBoolean("bateriaPedida", true).apply()
            try { startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:" + packageName))) } catch (_: Exception) {}
        }
    }
    private fun pedirPermisosYArrancar() {
        val faltan = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) faltan += Manifest.permission.RECORD_AUDIO
        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) faltan += Manifest.permission.POST_NOTIFICATIONS
        if (faltan.isEmpty()) arrancarServicio() else requestPermissions(faltan.toTypedArray(), 9)
    }

    inner class Puente {
        @JavascriptInterface fun iniciar() { runOnUiThread { pedirPermisosYArrancar() } }
        @JavascriptInterface fun estado(): String = AnguloService.estadoJson()
        @JavascriptInterface fun reset() {
            runOnUiThread {
                if (AnguloService.running) AnguloService.instance?.activate() else pedirPermisosYArrancar()
            }
        }
        @JavascriptInterface fun sonidos(): String = Beeper.NOMBRES.joinToString(",", "[", "]") { "\"" + it + "\"" }
        @JavascriptInterface fun sonidoActual(): Int = Beeper.elegido(this@MainActivity)
        @JavascriptInterface fun elegirSonido(i: Int) {
            if (i < 0 || i >= Beeper.NOMBRES.size) return
            Beeper.guardar(this@MainActivity, i)
            val b = AnguloService.instance?.beeper
            if (b != null) { b.usar(i); b.probar() }
            else { val t = prueba ?: Beeper(this@MainActivity).also { prueba = it }; t.usar(i); t.probar() }
        }
        @JavascriptInterface fun activaciones(): String = Activacion.json(this@MainActivity)
        @JavascriptInterface fun ponerActivacion(nombre: String, on: Boolean) { if (nombre in setOf("voz", "silbido", "carraspeo")) Activacion.poner(this@MainActivity, nombre, on) }
        @JavascriptInterface fun guardarAudio(): String = AnguloService.instance?.guardarAudio() ?: "La app no está escuchando"
        @JavascriptInterface fun detener() { runOnUiThread { stopService(Intent(this@MainActivity, AnguloService::class.java)) } }

        @JavascriptInterface
        fun compartir(texto: String) {
            runOnUiThread {
                val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, texto) }
                startActivity(Intent.createChooser(i, "Compartir"))
            }
        }
    }
}
