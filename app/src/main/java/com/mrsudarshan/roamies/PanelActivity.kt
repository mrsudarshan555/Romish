package com.mrsudarshan.roamies

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject

/** The Roamies panel (settings, models, memory) or the setup guide, full screen. Both are the desktop pages, unchanged. */
class PanelActivity : Activity() {
    companion object { @Volatile var current: PanelActivity? = null }
    private lateinit var web: WebView
    private var what = "panel"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        current = this
        what = intent.getStringExtra("what") ?: "panel"
        val mode = intent.getStringExtra("mode")
        val loader = WebViewAssetLoader.Builder().addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0B0E12"))
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun invoke(cmd: String, argsJson: String): String {
                val svc = RoamiesService.instance
                val a = try { JSONObject(argsJson) } catch (e: Exception) { JSONObject() }
                when (cmd) {
                    "sidecar_send" -> { a.optJSONObject("msg")?.let { svc?.link?.send(it.toString()) }; return "null" }
                    "panel_hide", "guide_close" -> { runOnUiThread { finish() }; return "null" }
                    "onboarding_finish" -> { svc?.let { s -> runOnUiThread { finish(); s.toOverlay(JSONObject().put("kind", "intro").put("x", resources.displayMetrics.widthPixels / resources.displayMetrics.density / 2.0).put("text", a.optString("text"))) } }; return "null" }
                    "perm_status", "perm_request", "screen_check" -> return "{\"unsupported\":true}"
                    "buddy" -> return "false"
                }
                return "null"
            }
        }, "AndroidBridge")
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? = loader.shouldInterceptRequest(r.url)
        }
        setContentView(web)
        if (what == "onboard") {
            RoamiesService.instance?.onboardWeb = web
            web.loadUrl(RoamiesService.ORIGIN + "onboarding/index.html" + if (mode == "chat") "?mode=chat" else "")
        } else {
            RoamiesService.instance?.panelWeb = web
            web.loadUrl(RoamiesService.ORIGIN + "panel/index.html")
            web.postDelayed({ web.evaluateJavascript("window.__panelOpen&&__panelOpen(false)", null) }, 700)
            RoamiesService.instance?.link?.send("{\"type\":\"panel_open\"}")
        }
    }

    override fun onDestroy() {
        if (current === this) current = null
        val s = RoamiesService.instance
        if (s != null) {
            if (what == "onboard") { if (s.onboardWeb === web) s.onboardWeb = null }
            else { if (s.panelWeb === web) s.panelWeb = null; s.link.send("{\"type\":\"panel_closed\",\"why\":\"back\"}") }
        }
        web.destroy()
        super.onDestroy()
    }
}
