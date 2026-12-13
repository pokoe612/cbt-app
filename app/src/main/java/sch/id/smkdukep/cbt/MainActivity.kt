package sch.id.smkdukep.cbt

import android.app.ActivityManager
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Catatan: kode ini mengasumsikan minSdk 24 ke atas (multi-window API).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var devicePolicyManager: DevicePolicyManager
    private lateinit var adminComponent: ComponentName

    private val examUrl = "https://smkdukep.sch.id/cbt/login"
    private val logoutUrl = "https://smkdukep.sch.id/cbt/logout"
    private val allowedDomain = "smkdukep.sch.id"

    private val mainHandler = Handler(Looper.getMainLooper())

    private var showingOffline = false
    private var isLoggingOut = false
    private var lockDialogShowing = false
    private var exitDialog: AlertDialog? = null

    private val lockCheckRunnable = Runnable { checkLockTaskActive() }
    private val logoutTimeoutRunnable = Runnable { finishLogout() }

    /** Lapisan hitam yang menutup ujian saat split-screen / jendela mengambang terdeteksi. */
    private val blockOverlay: TextView by lazy {
        TextView(this).apply {
            text = "Mode split-screen / jendela mengambang terdeteksi.\n\n" +
                    "Kembali ke layar penuh untuk melanjutkan ujian."
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            gravity = Gravity.CENTER
            textSize = 18f
            setPadding(48, 48, 48, 48)
            isClickable = true
            visibility = View.GONE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        // Layar tidak mati sendiri selama ujian.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContentView(R.layout.activity_main)
        addContentView(
            blockOverlay,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        webView = findViewById(R.id.webView)

        devicePolicyManager =
            getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        adminComponent = ComponentName(this, AdminReceiver::class.java)

        setupWebView()
        setupBackHandler()

        val restored = savedInstanceState?.let { webView.restoreState(it) } != null
        if (!restored) loadInitial()

        hideSystemUI()
        startKioskMode()
        enforceNoMultiWindow()
    }

    // ---------------------------------------------------------------- Jaringan

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: Exception) {
            false
        }
    }

    private fun loadInitial() {
        if (isNetworkAvailable()) loadExam() else showNoInternetPage()
    }

    private fun loadExam() {
        showingOffline = false
        webView.loadUrl(examUrl)
    }

    private fun retryLoad() {
        if (isNetworkAvailable()) {
            loadExam()
        } else {
            Toast.makeText(this, "⚠️ Masih tidak ada koneksi internet", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showNoInternetPage() {
        if (showingOffline) return
        showingOffline = true

        val html = """
<html>
<head>
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<style>
* { margin:0; padding:0; box-sizing:border-box; }
body {
    font-family: 'Segoe UI', Tahoma, Geneva, Verdana, sans-serif;
    background:#ffffff;
    display:flex;
    justify-content:center;
    align-items:center;
    height:100vh;
}
.container {
    text-align:center;
    padding:40px;
    border-radius:20px;
    box-shadow:0 10px 30px rgba(0,0,0,0.1);
    width:350px;
}
.icon { font-size:70px; margin-bottom:20px; }
h1 { color:#333; margin-bottom:10px; font-size:22px; }
p { color:#666; margin-bottom:20px; }
button {
    background:#333;
    color:#fff;
    border:none;
    padding:12px 30px;
    border-radius:25px;
    margin:5px;
}
button.secondary { background:#999; }
</style>
</head>
<body>
<div class="container">
<div class="icon">🌐</div>
<h1>Tidak Ada Koneksi Internet</h1>
<p>Periksa kembali koneksi internet Anda.</p>
<button onclick="Android.retry()">Coba lagi</button>
<button class="secondary" onclick="Android.logout()">Lepas sematan</button>
</div>
</body>
</html>
""".trimIndent()

        webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
        Toast.makeText(this, "⚠️ Tidak ada koneksi internet", Toast.LENGTH_LONG).show()
    }

    // ----------------------------------------------------------------- WebView

    /** Hanya https dan domain sekolah (atau subdomainnya) yang diizinkan. */
    private fun isAllowedUrl(url: String?): Boolean {
        if (url.isNullOrBlank() || url.contains('\\')) return false
        val uri = try {
            Uri.parse(url)
        } catch (e: Exception) {
            return false
        }
        if (uri.scheme != "https" || uri.userInfo != null) return false
        val host = uri.host?.lowercase() ?: return false
        return host == allowedDomain || host.endsWith(".$allowedDomain")
    }

    /** Return true = navigasi diblokir/ditangani sendiri, false = biarkan WebView memuat. */
    private fun handleNavigation(url: String?): Boolean {
        if (!isAllowedUrl(url)) return true

        val path = Uri.parse(url).path.orEmpty()
        if (path.contains("logout", ignoreCase = true)) {
            performLogout()
            return true
        }
        return false
    }

    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }

        webView.isLongClickable = false
        webView.setOnLongClickListener { true }

        webView.addJavascriptInterface(Bridge(), "Android")

        webView.webViewClient = object : WebViewClient() {

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean = handleNavigation(request?.url?.toString())

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean =
                handleNavigation(url)

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Logout selesai: halaman dari server sudah termuat, baru tutup aplikasi.
                if (isLoggingOut && isAllowedUrl(url)) finishLogout()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame != true) return
                if (isLoggingOut) {
                    finishLogout()
                } else if (!showingOffline) {
                    showNoInternetPage()
                }
            }
        }
    }

    /** Jembatan JS. Semua aksi dipindah ke thread UI dan divalidasi. */
    private inner class Bridge {
        @JavascriptInterface
        fun logout() {
            runOnUiThread {
                if (showingOffline || isAllowedUrl(webView.url)) performLogout()
            }
        }

        @JavascriptInterface
        fun retry() {
            runOnUiThread { if (showingOffline) retryLoad() }
        }
    }

    // ------------------------------------------------------------------ Logout

    private fun performLogout() {
        if (isLoggingOut) return
        isLoggingOut = true

        if (showingOffline || !isNetworkAvailable()) {
            // Tidak ada koneksi: tidak mungkin menghubungi server, langsung keluar.
            finishLogout()
            return
        }

        webView.loadUrl(logoutUrl)
        // Cadangan bila server lambat / tidak merespons.
        mainHandler.postDelayed(logoutTimeoutRunnable, 5000)
    }

    private var logoutFinished = false

    private fun finishLogout() {
        if (logoutFinished) return
        logoutFinished = true
        mainHandler.removeCallbacks(logoutTimeoutRunnable)

        webView.clearHistory()
        webView.clearCache(true)
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()

        try {
            stopLockTask()
        } catch (e: Exception) {
            // Tidak sedang dalam lock task; abaikan.
        }

        // Beri waktu sistem melepas sematan lebih dulu. Menutup Activity tepat setelah
        // stopLockTask() bisa diabaikan di sebagian perangkat (app tetap terbuka).
        mainHandler.postDelayed({
            finishAndRemoveTask()
        }, 400)

        // Cadangan: jika Activity belum tertutup setelah itu, matikan prosesnya.
        // (Dibatalkan otomatis di onDestroy bila Activity sudah tertutup normal.)
        mainHandler.postDelayed({
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 1500)
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (exitDialog?.isShowing == true) return
                exitDialog = AlertDialog.Builder(this@MainActivity)
                    .setTitle("Konfirmasi Keluar")
                    .setMessage("Apakah Anda yakin ingin keluar dari ujian?")
                    .setPositiveButton("Ya") { _, _ -> performLogout() }
                    .setNegativeButton("Batal", null)
                    .setCancelable(false)
                    .show()
            }
        })
    }

    // -------------------------------------------------------- Kiosk / lock task

    private fun startKioskMode() {
        try {
            if (devicePolicyManager.isDeviceOwnerApp(packageName)) {
                devicePolicyManager.setLockTaskPackages(adminComponent, arrayOf(packageName))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    // Matikan home, overview (recents), notifikasi, dll. selama ujian.
                    devicePolicyManager.setLockTaskFeatures(
                        adminComponent,
                        DevicePolicyManager.LOCK_TASK_FEATURE_NONE
                    )
                }
            }
            startLockTask()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun scheduleLockCheck() {
        mainHandler.removeCallbacks(lockCheckRunnable)
        // Beri waktu agar dialog sematan sistem selesai sebelum diperiksa.
        mainHandler.postDelayed(lockCheckRunnable, 2000)
    }

    @Suppress("DEPRECATION")
    private fun checkLockTaskActive() {
        if (isLoggingOut || lockDialogShowing || isFinishing) return

        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        if (am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE) return

        lockDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle("Peringatan!")
            .setMessage("Aplikasi harus disematkan untuk memulai ujian.")
            .setCancelable(false)
            .setPositiveButton("Sematkan") { _, _ ->
                lockDialogShowing = false
                startKioskMode()
                scheduleLockCheck()
            }
            .setNegativeButton("Keluar") { _, _ ->
                lockDialogShowing = false
                finishAffinity()
            }
            .show()
    }

    // ------------------------------------------------------ Blokir split-screen

    private fun enforceNoMultiWindow() {
        val blocked = isInMultiWindowMode || isInPictureInPictureMode
        blockOverlay.visibility = if (blocked) View.VISIBLE else View.GONE
        webView.visibility = if (blocked) View.INVISIBLE else View.VISIBLE
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        enforceNoMultiWindow()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        enforceNoMultiWindow()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enforceNoMultiWindow()
    }

    // ---------------------------------------------------------------- Lifecycle

    private fun hideSystemUI() {
        // Sengaja tidak memakai setDecorFitsSystemWindows(false): di Android 11+ itu
        // membuat adjustResize tidak berfungsi sehingga keyboard menutupi kolom jawaban.
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUI()
    }

    override fun onResume() {
        super.onResume()
        hideSystemUI()
        enforceNoMultiWindow()
        scheduleLockCheck()

        if (showingOffline && !isLoggingOut && isNetworkAvailable()) {
            loadExam()
        }
    }

    override fun onPause() {
        mainHandler.removeCallbacks(lockCheckRunnable)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        exitDialog?.dismiss()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }
}
