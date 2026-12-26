// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.search

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import uk.jj.swarm.engine.WebGate
import uk.jj.swarm.engine.WebProxy
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Only used after an ordinary HTTPS search gives no readable results. Never use a signed-in profile. */
object WebFetcher {
    // One task per named profile. A slot only becomes free after its storage has been cleared.
    private val slots = ArrayBlockingQueue<Int>(3).apply { add(1); add(2); add(3) }

    fun html(ctx: Context, url: String, timeoutSec: Long = 25, ready: ((String) -> Boolean)? = null): String? {
        if (Looper.myLooper() == Looper.getMainLooper() || !WebPolicy.secureUrl(url)) return null
        val route = WebGate.epoch
        if (WebProxy.blockedReason() != null) return null
        val slot = slots.poll(timeoutSec, TimeUnit.SECONDS) ?: return null
        var started = false
        try {
            if (route != WebGate.epoch || WebProxy.blockedReason() != null || !WebProxy.applyAndWait()) return null
            if (!valid(route)) return null
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) ||
                !WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) return null
            started = true
            return load(ctx, url, timeoutSec, ready, slot, route)
        } finally { if (!started) slots.offer(slot) }
    }

    private fun valid(route: Long): Boolean =
        runCatching { WebGate.epoch == route && WebProxy.allowed() }.getOrDefault(false)

    @SuppressLint("SetJavaScriptEnabled")
    private fun load(ctx: Context, url: String, timeoutSec: Long, ready: ((String) -> Boolean)?, slot: Int, route: Long): String? {
        val main = Handler(Looper.getMainLooper())
        val latch = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        var result: String? = null
        var web: WebView? = null
        var storage: WebStorage? = null
        var tries = 0
        fun active() = !closed.get() && valid(route)
        fun finish() {
            if (!closed.compareAndSet(false, true)) return
            main.post {
                main.removeCallbacksAndMessages(null)
                web?.let { w ->
                    runCatching { w.settings.blockNetworkLoads = true }
                    runCatching { w.stopLoading() }
                    runCatching { w.destroy() }
                    web = null
                }
                val store = storage
                if (store == null) slots.offer(slot) else {
                    // The next load must also clear the slot before use, even after a process restart.
                    runCatching { WebStorageCompat.deleteBrowsingData(store) { slots.offer(slot) } }
                        .onFailure { slots.offer(slot) }
                }
            }
            latch.countDown()
        }
        val registration = WebGate.observe { if (!valid(route)) finish() }
        try {
            main.post {
                if (!active()) { finish(); return@post }
                try {
                    val w = WebView(ctx.applicationContext)
                    web = w
                    WebViewCompat.setProfile(w, "SwarmSearch$slot")
                    val profile = WebViewCompat.getProfile(w)
                    val store = profile.webStorage
                    storage = store
                    profile.cookieManager.setAcceptCookie(false)
                    profile.cookieManager.setAcceptThirdPartyCookies(w, false)
                    profile.serviceWorkerController.serviceWorkerWebSettings.blockNetworkLoads = true
                    with(w.settings) {
                        javaScriptEnabled = true
                        domStorageEnabled = false
                        blockNetworkImage = true
                        allowFileAccess = false
                        allowContentAccess = false
                        mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                    }
                    lateinit var grab: Runnable
                    grab = Runnable {
                        if (!active()) { finish(); return@Runnable }
                        try {
                            w.evaluateJavascript("document.documentElement.outerHTML") { v ->
                                if (!active()) { finish(); return@evaluateJavascript }
                                val html = try { JSONArray("[$v]").getString(0) } catch (e: Exception) { null }
                                if (html != null && !SiteReader.looksBlocked(200, html) &&
                                    (ready == null || tries >= 4 || runCatching { ready(html) }.getOrDefault(false))) {
                                    result = html; finish()
                                } else if (++tries < 8) main.postDelayed(grab, 2500)
                                else { result = html; finish() }
                            }
                        } catch (e: Exception) { finish() }
                    }
                    w.webViewClient = object : WebViewClient() {
                        // The page crashed. Left unanswered, Android closes the whole app with it, downloads and all.
                        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean { finish(); return true }
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                            !active() || !WebPolicy.secureUrl(request.url.toString())
                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                            if (active() && WebPolicy.secureUrl(request.url.toString())) null
                            else WebResourceResponse("text/plain", "UTF-8", null)
                        override fun onPageFinished(view: WebView?, u: String?) {
                            if (active() && u != null && WebPolicy.secureUrl(u)) {
                                main.removeCallbacks(grab); main.postDelayed(grab, 1500)
                            } else finish()
                        }
                    }
                    WebStorageCompat.deleteBrowsingData(store) {
                        if (active()) runCatching { w.loadUrl(url) }.onFailure { finish() } else finish()
                    }
                } catch (_: Throwable) { finish() }
            }
            return if (latch.await(timeoutSec, TimeUnit.SECONDS) && valid(route)) result else null
        } finally {
            registration.close()
            finish()
        }
    }
}
