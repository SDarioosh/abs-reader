package com.absreader.trackers.goodreads

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Lets the user sign in on goodreads.com; the WebView keeps the session cookies for [GoodreadsTracker]. */
@AndroidEntryPoint
class GoodreadsLoginActivity : ComponentActivity() {
    @Inject lateinit var tracker: GoodreadsTracker
    private var checking = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Sign in to Goodreads"
        val web = WebView(this)
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            // Goodreads signs in through Amazon, which sets cookies across domains.
            setAcceptThirdPartyCookies(web, true)
        }
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                val onGoodreads = url.startsWith("https://www.goodreads.com") && !url.contains("sign_in") && !url.contains("sign_up")
                if (onGoodreads && !checking) check()
            }
        }
        setContentView(web)
        web.loadUrl(GoodreadsTracker.SIGN_IN)
    }

    private fun check() {
        checking = true
        lifecycleScope.launch {
            CookieManager.getInstance().flush()
            val ok = runCatching { tracker.verifySession() }.getOrDefault(false)
            checking = false
            if (ok) {
                Toast.makeText(this@GoodreadsLoginActivity, "Goodreads connected", Toast.LENGTH_SHORT).show()
                setResult(RESULT_OK)
                finish()
            }
        }
    }
}
