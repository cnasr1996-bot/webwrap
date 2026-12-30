package com.nasr.webwrap

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * Full-screen WebView on one site, behind a fingerprint/face/PIN lock.
 * Links to other hosts open in the default browser.
 */
abstract class WebActivity : FragmentActivity() {
    abstract val urlRes: Int
    private lateinit var web: WebView
    private var unlocked = false
    private var leftAt = 0L
    private var prompting = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val home = Uri.parse(getString(urlRes))
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // A WebView has no window.print(): pages' print buttons open Android's own print screen (printer or PDF)
            addJavascriptInterface(object {
                @android.webkit.JavascriptInterface
                fun print() = runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val name = web.title?.takeIf { it.isNotBlank() } ?: "Console"
                    runCatching {
                        getSystemService(android.print.PrintManager::class.java)
                            .print(name, web.createPrintDocumentAdapter(name), android.print.PrintAttributes.Builder().build())
                    }.onFailure {
                        android.widget.Toast.makeText(this@WebActivity, "This phone can't print", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }, "AndroidPrint")
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    view.evaluateJavascript(PRINT_JS, null)
                }
                override fun onPageFinished(view: WebView, url: String?) {
                    view.evaluateJavascript(PRINT_JS, null)
                }
                override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                    // shortcut: same site = same last two host labels; fails for co.uk-style domains
                    if (req.url.host?.split(".")?.takeLast(2) == home.host?.split(".")?.takeLast(2)) return false
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, req.url)) }
                    return true
                }
                // Android may kill the page's process (memory). Without this the whole app crashes; reload instead.
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    runCatching { (view.parent as? android.view.ViewGroup)?.removeView(view); view.destroy() }
                    if (!isFinishing && !isDestroyed) recreate()
                    return true
                }
            }
        }
        // the last crash, so it can be sent for a fix
        java.io.File(filesDir, "crash.txt").takeIf { it.exists() }?.let { f ->
            val text = runCatching { f.readText() }.getOrDefault("")
            f.delete()
            android.app.AlertDialog.Builder(this).setTitle("The app crashed last time")
                .setMessage(text.take(1500))
                .setPositiveButton("Copy") { _, _ ->
                    getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("crash", text))
                }
                .setNegativeButton("Close", null).show()
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        setContentView(web)
        val path = intent.getStringExtra("path")
        if (path != null || savedInstanceState == null || web.restoreState(savedInstanceState) == null) {
            web.loadUrl(home.toString().trimEnd('/') + "/" + (path ?: ""))
        }
    }

    /** Widget buttons open a page in the already-running app (e.g. "#/c/42"). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra("path")?.let { web.loadUrl(getString(urlRes).trimEnd('/') + "/" + it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        runCatching { web.saveState(outState) }
    }

    override fun onResume() {
        super.onResume()
        // Re-lock after 60 s in the background; brief trips (update installer, browser link) don't count.
        if (unlocked && leftAt != 0L && SystemClock.elapsedRealtime() - leftAt > 60_000) unlocked = false
        if (!unlocked) lock()
        // check on every return to the app, not only on a fresh start (the app usually stays alive in the background)
        if (SystemClock.elapsedRealtime() - lastUpdateCheck > 30 * 60_000 || lastUpdateCheck == 0L) {
            lastUpdateCheck = SystemClock.elapsedRealtime(); Updater.check(this)
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) leftAt = SystemClock.elapsedRealtime()
    }

    private fun lock() {
        val auth = BIOMETRIC_WEAK or DEVICE_CREDENTIAL
        // No screen lock set on the phone: nothing to check against, so don't lock the user out.
        if (BiometricManager.from(this).canAuthenticate(auth) != BiometricManager.BIOMETRIC_SUCCESS) {
            unlocked = true; web.visibility = View.VISIBLE; return
        }
        web.visibility = View.INVISIBLE
        if (prompting) return
        prompting = true
        BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                prompting = false; unlocked = true; leftAt = 0L; web.visibility = View.VISIBLE
            }
            override fun onAuthenticationError(code: Int, msg: CharSequence) {
                prompting = false; finish() // cancelled or failed for good: close rather than show the site
            }
        }).authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock ${title}")
                .setAllowedAuthenticators(auth)
                .build()
        )
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush() // keep logins across restarts
        if (this is ConsoleActivity) ConsoleWidget.refreshAll(this) // pick up a fresh sign-in
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}

private const val PRINT_JS = "window.print = function () { AndroidPrint.print(); };"
private var lastUpdateCheck = 0L

class ConsoleActivity : WebActivity() { override val urlRes = R.string.console_url }
class PortfolioActivity : WebActivity() { override val urlRes = R.string.portfolio_url }
