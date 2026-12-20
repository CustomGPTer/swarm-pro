// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.search

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Loads a page in an off-screen browser view and returns its HTML. Used only when a site refuses a plain
 * request (anti-bot checks). Must be called from a background thread.
 */
object WebFetcher {
    /** At most three off-screen browser views at once, so checking or searching many sites can't swamp the phone. */
    private val views = Semaphore(3)

    fun html(ctx: Context, url: String, timeoutSec: Long = 25, ready: ((String) -> Boolean)? = null): String? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        // 1.7: follows the VPN guard, and the SOCKS5 proxy (stays off with a proxy it can't use).
        if (uk.jj.swarm.engine.WebGate.reason() != null || !uk.jj.swarm.engine.WebProxy.usable()) return null
        uk.jj.swarm.engine.WebProxy.applyAndWait()
        if (!views.tryAcquire(timeoutSec, TimeUnit.SECONDS)) return null
        try { return load(ctx, url, timeoutSec, ready) } finally { views.release() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun load(ctx: Context, url: String, timeoutSec: Long, ready: ((String) -> Boolean)?): String? {
        val main = Handler(Looper.getMainLooper())
        val latch = CountDownLatch(1)
        var result: String? = null
        var web: WebView? = null
        var tries = 0
        main.post {
            try {
                val w = WebView(ctx.applicationContext)
                web = w
                w.settings.javaScriptEnabled = true
                w.settings.domStorageEnabled = true
                w.settings.blockNetworkImage = true
                w.settings.allowFileAccess = false; w.settings.allowContentAccess = false   // 1.3: pages can't read files on the phone
                // Swarm Pro 1.2.2: nothing from these pages (search words are in their addresses) is kept on the phone.
                w.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                lateinit var grab: Runnable
                grab = Runnable {
                    try {
                        w.evaluateJavascript("document.documentElement.outerHTML") { v ->
                            val html = try { JSONArray("[$v]").getString(0) } catch (e: Exception) { null }
                            if (html != null && !SiteReader.looksBlocked(200, html) && (ready == null || tries >= 4 || try { ready(html) } catch (e: Exception) { true })) { result = html; latch.countDown() }
                            else if (++tries < 8) main.postDelayed(grab, 2500)
                            else { result = html; latch.countDown() }
                        }
                    } catch (e: Exception) { latch.countDown() }
                }
                w.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, u: String?) { main.removeCallbacks(grab); main.postDelayed(grab, 1500) }
                }
                w.loadUrl(url)
            } catch (e: Exception) { latch.countDown() }
        }
        try { latch.await(timeoutSec, TimeUnit.SECONDS) }
        finally { main.post { try { main.removeCallbacksAndMessages(null); web?.stopLoading(); web?.clearCache(true); web?.clearHistory(); web?.destroy() } catch (e: Exception) { } } }
        return result
    }
}
