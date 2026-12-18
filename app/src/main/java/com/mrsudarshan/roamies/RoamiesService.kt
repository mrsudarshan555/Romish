package com.mrsudarshan.roamies

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject

/**
 * Roamies over every app. A foreground service that owns:
 *  - the brain link (SidecarLink) and the routing of its messages to the right window,
 *  - the overlay: the desktop page (phone.html) in a see-through WebView drawn over other apps,
 *  - the microphone (Android's speech recognizer), and a small floating control (talk, type, show, stop, panel),
 *  - the hands: brain requests for screenshots and taps go to HandsService (the accessibility service).
 *
 * The overlay window is only as big as what Roamies is drawing right now (the page reports its click areas, like the
 * Linux shell does), so everything else on the screen stays usable underneath.
 */
class RoamiesService : Service() {
    companion object {
        @Volatile var instance: RoamiesService? = null
        const val ORIGIN = "https://appassets.androidplatform.net/assets/www/"
        const val BRIDGE = "http://127.0.0.1:8787"
        fun start(c: Context) { val i = Intent(c, RoamiesService::class.java); if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i) }
        fun stop(c: Context) { c.stopService(Intent(c, RoamiesService::class.java)) }
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var loader: WebViewAssetLoader
    lateinit var link: SidecarLink
    private var screenW = 0
    private var screenH = 0
    private var density = 1f

    // overlay
    private var box: FrameLayout? = null
    private var web: WebView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var typing = false
    private var rx = 0; private var ry = 0; private var rw = 0; private var rh = 0

    // the panel and the setup guide live in PanelActivity; it registers its WebView here
    @Volatile var panelWeb: WebView? = null
    @Volatile var onboardWeb: WebView? = null

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var greeted = false
    private var control: LinearLayout? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        density = resources.displayMetrics.density
        screenW = resources.displayMetrics.widthPixels
        screenH = resources.displayMetrics.heightPixels
        loader = WebViewAssetLoader.Builder().addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
        startForeground(1, notification())
        buildOverlay()
        buildControl()
        link = SidecarLink(BRIDGE, { m -> ui.post { fromBrain(m) } }, { up -> ui.post { brainState(up) } })
        link.start()
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int = START_STICKY

    override fun onDestroy() {
        instance = null
        link.stop()
        recognizer?.destroy()
        try { box?.let { wm.removeView(it) } } catch (e: Exception) {}
        try { control?.let { wm.removeView(it) } } catch (e: Exception) {}
        web?.destroy()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("roamies", "Roamies", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "roamies").setContentTitle("Roamies is on").setContentText("Tap to open").setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentIntent(open).build()
    }

    // ------------------------------------------------------------------ the overlay
    @SuppressLint("SetJavaScriptEnabled")
    private fun newWeb(who: String): WebView {
        val w = WebView(this)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.addJavascriptInterface(Host(who), "AndroidBridge")
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? = loader.shouldInterceptRequest(r.url)
        }
        return w
    }

    private fun buildOverlay() {
        val w = newWeb("overlay")
        w.setBackgroundColor(Color.TRANSPARENT)
        web = w
        val b = FrameLayout(this)
        b.clipChildren = true
        b.addView(w, FrameLayout.LayoutParams(screenW, screenH))
        box = b
        val p = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        p.gravity = Gravity.TOP or Gravity.START
        p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        lp = p
        wm.addView(b, p)
        w.loadUrl(ORIGIN + "phone.html")
    }

    /** The page says where it takes touches: [x, y, w, h, ...] in dp. The window shrinks to their bounding box. */
    private fun setHitRects(r: org.json.JSONArray) {
        val p = lp ?: return
        var x0 = Int.MAX_VALUE; var y0 = Int.MAX_VALUE; var x1 = 0; var y1 = 0
        var i = 0
        while (i + 3 < r.length()) {
            val x = (r.getDouble(i) * density).toInt(); val y = (r.getDouble(i + 1) * density).toInt()
            x0 = minOf(x0, x); y0 = minOf(y0, y); x1 = maxOf(x1, x + (r.getDouble(i + 2) * density).toInt()); y1 = maxOf(y1, y + (r.getDouble(i + 3) * density).toInt())
            i += 4
        }
        if (x0 == Int.MAX_VALUE) { x0 = 0; y0 = 0; x1 = 1; y1 = 1 }
        x0 = x0.coerceIn(0, screenW - 1); y0 = y0.coerceIn(0, screenH - 1); x1 = x1.coerceIn(x0 + 1, screenW); y1 = y1.coerceIn(y0 + 1, screenH)
        val empty = r.length() < 4
        if (x0 == rx && y0 == ry && x1 - x0 == rw && y1 - y0 == rh && (p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0) == empty) return
        rx = x0; ry = y0; rw = x1 - x0; rh = y1 - y0
        p.x = x0; p.y = y0; p.width = rw; p.height = rh
        p.flags = if (empty) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        web?.translationX = -x0.toFloat(); web?.translationY = -y0.toFloat()
        try { wm.updateViewLayout(box, p) } catch (e: Exception) {}
    }

    private fun setTyping(on: Boolean) {
        val p = lp ?: return
        if (on == typing) return
        typing = on
        p.flags = if (on) p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv() else p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        try { wm.updateViewLayout(box, p) } catch (e: Exception) {}
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (on) { web?.requestFocus(); ui.postDelayed({ imm.showSoftInput(web, InputMethodManager.SHOW_IMPLICIT) }, 150) }
        else imm.hideSoftInputFromWindow(web?.windowToken, 0)
    }

    private fun js(v: WebView?, code: String) { v?.evaluateJavascript(code, null) }
    private fun lit(o: String) = o.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    fun toOverlay(o: JSONObject) = js(web, "window.__roamieHost&&__roamieHost(${lit(o.toString())})")

    // ------------------------------------------------------------------ brain -> phone
    private fun fromBrain(m: JSONObject) {
        val msg = m.optJSONObject("msg")
        when (m.optString("to")) {
            "overlay" -> if (msg != null) toOverlay(msg)
            "panel" -> if (msg != null) js(panelWeb, "window.__panel&&__panel(${lit(msg.toString())})")
            "onboard" -> if (msg != null) js(onboardWeb, "window.__onboard&&__onboard(${lit(msg.toString())})")
            "native" -> when (m.optString("cmd")) {
                "panel_show" -> openActivity("panel", null)
                "onboarding" -> openActivity("onboard", m.optString("mode").ifEmpty { null })
                "listen" -> startListening()
                "quit" -> { stopSelf() }
            }
            "hands" -> hands(m)
        }
    }

    private fun hands(m: JSONObject) {
        val id = m.optInt("id")
        val args = m.optJSONArray("args")
        val list = (0 until (args?.length() ?: 0)).map { args!!.optString(it) }
        val reply = { r: JSONObject -> link.post("/hands_result", JSONObject().put("id", id).put("result", r).toString()) }
        val h = HandsService.instance
        if (h == null) { reply(JSONObject().put("ok", false).put("error", "Roamies' accessibility service is off. Ask the user to switch on Roamies under Settings > Accessibility.")); return }
        h.run(m.optString("cmd"), list, reply)
    }

    private fun openActivity(what: String, mode: String?) {
        startActivity(Intent(this, PanelActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("what", what).putExtra("mode", mode))
    }

    private fun brainState(up: Boolean) {
        if (up) { if (!greeted) { greeted = true; toOverlay(JSONObject().put("kind", "summon").put("show", true)) } }
        else Toast.makeText(this, "Roamies brain is not running. Start it in Termux: ./start.sh", Toast.LENGTH_LONG).show()
    }

    // ------------------------------------------------------------------ the page's invoke() calls
    inner class Host(private val who: String) {
        @JavascriptInterface
        fun invoke(cmd: String, argsJson: String): String {
            val a = try { JSONObject(argsJson) } catch (e: Exception) { JSONObject() }
            when (cmd) {
                "sidecar_send" -> { a.optJSONObject("msg")?.let { link.send(it.toString()) }; return "null" }
                "set_hit_rects" -> { val r = a.optJSONArray("rects"); ui.post { setHitRects(r ?: org.json.JSONArray()) }; return "null" }
                "set_typing" -> { val on = a.optBoolean("on"); ui.post { setTyping(on) }; return "null" }
                "panel_hide" -> { ui.post { PanelActivity.current?.finish() }; return "null" }
                "guide_close" -> { ui.post { PanelActivity.current?.finish() }; return "null" }
                "onboarding_finish" -> {
                    val text = a.optString("text")
                    ui.post { PanelActivity.current?.finish(); toOverlay(JSONObject().put("kind", "intro").put("x", screenW / density / 2.0).put("text", text)) }
                    return "null"
                }
                "relaunch" -> return "null"
                "perm_status", "perm_request", "screen_check" -> return "{\"unsupported\":true}"
                "buddy" -> return "false"
            }
            return "null"
        }
    }

    // ------------------------------------------------------------------ voice
    private fun voiceState(state: String) {
        toOverlay(JSONObject().put("kind", "voice").put("type", "state").put("state", state))
        link.send(JSONObject().put("type", "voice_state").put("state", state).toString())
    }

    fun startListening() {
        if (listening) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { Toast.makeText(this, "Allow the microphone in the Roamies app first.", Toast.LENGTH_LONG).show(); return }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { Toast.makeText(this, "This phone has no speech recognizer. Use the keyboard button.", Toast.LENGTH_LONG).show(); return }
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also { recognizer = it }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(t: Int, p: Bundle?) {}
            override fun onError(e: Int) { listening = false; voiceState("idle") }
            override fun onResults(res: Bundle?) {
                listening = false
                val text = res?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (text.isEmpty()) { voiceState("idle"); return }
                toOverlay(JSONObject().put("kind", "voice").put("type", "final").put("text", text))
                link.send(JSONObject().put("type", "voice").put("text", text).toString())
            }
        })
        listening = true
        voiceState("listening")
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM).putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false))
    }

    private fun stopListening() {
        if (!listening) return
        listening = false
        recognizer?.cancel()
        voiceState("idle")
        link.send("{\"type\":\"listen_cancel\"}")
    }

    // ------------------------------------------------------------------ the floating control (stands in for the desktop's hotkeys and tray menu)
    @SuppressLint("ClickableViewAccessibility")
    private fun buildControl() {
        val d = density
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        fun circle(label: String, desc: String, onTap: () -> Unit): TextView {
            val t = TextView(this)
            t.text = label; t.textSize = 18f; t.gravity = Gravity.CENTER; t.setTextColor(Color.WHITE); t.contentDescription = desc
            val bg = GradientDrawable(); bg.shape = GradientDrawable.OVAL; bg.setColor(Color.parseColor("#D91B232C")); bg.setStroke((1 * d).toInt(), Color.parseColor("#66FFFFFF"))
            t.background = bg
            t.setOnClickListener { onTap() }
            return t
        }
        val actions = ArrayList<View>()
        fun add(v: View) { val l = LinearLayout.LayoutParams((42 * d).toInt(), (42 * d).toInt()); l.topMargin = (8 * d).toInt(); col.addView(v, l); actions.add(v); v.visibility = View.GONE }
        val toggle = circle("✦", "Roamies controls") { val show = actions.firstOrNull()?.visibility != View.VISIBLE; actions.forEach { it.visibility = if (show) View.VISIBLE else View.GONE } }
        col.addView(toggle, LinearLayout.LayoutParams((42 * d).toInt(), (42 * d).toInt()))
        add(circle("🎤", "Talk") { if (listening) stopListening() else startListening() })
        add(circle("⌨", "Type") { link.send("{\"type\":\"write_tap\"}") })
        add(circle("👁", "Show Roamies") { link.send("{\"type\":\"menu\",\"id\":\"show\"}") })
        add(circle("■", "Stop") { link.send("{\"type\":\"menu\",\"id\":\"stop\",\"via\":\"esc\"}"); toOverlay(JSONObject().put("kind", "esc")) })
        add(circle("⚙", "Panel") { link.send("{\"type\":\"menu\",\"id\":\"panel\"}") })
        val p = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
        p.gravity = Gravity.TOP or Gravity.START
        p.x = screenW - (52 * d).toInt(); p.y = (screenH * 0.4f).toInt()
        // drag the ✦ to move the whole control
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
        toggle.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = p.x; oy = p.y; moved = false }
                MotionEvent.ACTION_MOVE -> { val dx = e.rawX - sx; val dy = e.rawY - sy; if (Math.abs(dx) + Math.abs(dy) > 12 * d) moved = true; if (moved) { p.x = ox + dx.toInt(); p.y = oy + dy.toInt(); try { wm.updateViewLayout(col, p) } catch (x: Exception) {} } }
                MotionEvent.ACTION_UP -> if (!moved) v.performClick()
            }
            true
        }
        control = col
        wm.addView(col, p)
    }
}
