package com.urbanica.sunhome

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var engine: SunHomeEngine
    private var pendingPermAction: (() -> Unit)? = null
    private var pendingPermKind: String = ""

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        val act = pendingPermAction
        val kind = pendingPermKind
        pendingPermAction = null
        pendingPermKind = ""
        if (allGranted) {
            act?.invoke()
        } else if (kind == "ble") {
            Toast.makeText(
                this,
                "Разрешите Bluetooth / Поиск устройств для прямого управления лампой",
                Toast.LENGTH_LONG,
            ).show()
            pushEventToJs("connection", JSONObject().apply {
                put("connected", false)
                put("connecting", false)
                put("msg", "Нет доступа к Bluetooth")
            }.toString())
        } else if (kind == "mic") {
            Toast.makeText(this, "Нужен доступ к микрофону для светомузыки", Toast.LENGTH_SHORT).show()
            pushEventToJs("liveStopped", JSONObject().put("kind", "music").put("err", "Нет доступа к микрофону").toString())
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.parseColor("#120F17")
        window.navigationBarColor = Color.parseColor("#120F17")
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#120F17"))
        }
        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#120F17"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
        }
        root.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            WindowInsetsCompat.CONSUMED
        }

        engine = SunHomeEngine(
            context = applicationContext,
            onUiEvent = { kind, payloadJson ->
                if (kind == "toast") {
                    val msg = try {
                        JSONObject(payloadJson).optString("msg", "")
                    } catch (_: Exception) {
                        ""
                    }
                    if (msg.isNotBlank()) {
                        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                    }
                } else {
                    pushEventToJs(kind, payloadJson)
                }
            },
            onNeedPermissions = { kind, action ->
                runOnUiThread { ensurePermissionsAndRun(kind, action) }
            },
        )

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() {
        super.onResume()
        if (::engine.isInitialized) engine.onAppResume()
    }

    override fun onPause() {
        super.onPause()
        if (::engine.isInitialized) engine.onAppPause()
    }

    override fun onStop() {
        super.onStop()
        if (::engine.isInitialized) engine.onAppStop()
    }

    override fun onDestroy() {
        if (::engine.isInitialized) engine.shutdown()
        super.onDestroy()
    }

    private fun pushEventToJs(kind: String, payloadJson: String) {
        val safeKind = JSONObject.quote(kind)
        val js = "window.onAndroidEvent && window.onAndroidEvent($safeKind, $payloadJson);"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    private fun ensurePermissionsAndRun(kind: String, action: () -> Unit) {
        val required = when (kind) {
            "ble" -> if (Build.VERSION.SDK_INT >= 31) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            "mic" -> arrayOf(Manifest.permission.RECORD_AUDIO)
            else -> emptyArray()
        }

        val missing = required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            action()
        } else {
            pendingPermKind = kind
            pendingPermAction = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun getInitJson(): String = engine.getInitJson()

        @JavascriptInterface
        fun onUiReady() {
            engine.onUiReady()
        }

        @JavascriptInterface
        fun dispatch(method: String, argsJson: String) {
            engine.dispatch(method, argsJson)
        }
    }
}
