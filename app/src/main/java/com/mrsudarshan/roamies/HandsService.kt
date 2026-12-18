package com.mrsudarshan.roamies

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The phone's "hands": what the desktop's roamies-hands helper does. It answers the same commands (windows, front, locate,
 * ui, capture, act, pointer, wm, find-text ...) with the same JSON, through Android's accessibility service.
 * Every coordinate is in dp, the unit the overlay page draws in, so a point read off a screenshot goes straight back to the screen.
 * One "window" is one app's window; its id is the package name.
 */
class HandsService : AccessibilityService() {
    companion object {
        @Volatile var instance: HandsService? = null
        // Apps where Roamies never types or taps: the same idea as the desktop's HANDS_OFF list.
        val OFF = listOf("com.android.settings", "com.android.vending", "org.torproject", "com.termux", "com.google.android.apps.walletnfcrel",
            "com.android.packageinstaller", "com.google.android.packageinstaller", "com.android.permissioncontroller", "com.mrsudarshan.roamies")
        val RISKY = Regex("(delete|remove|erase|pay|purchase|buy|send money|transfer|sign out|log out|logout|uninstall|format|reset)", RegexOption.IGNORE_CASE)
    }

    private val worker = Executors.newSingleThreadExecutor()
    private var lastControls: List<Ctl> = emptyList()
    private val d get() = resources.displayMetrics.density

    override fun onServiceConnected() { super.onServiceConnected(); instance = this }
    override fun onUnbind(intent: Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** Runs one hands command off the main thread and calls [done] with the JSON answer. */
    fun run(cmd: String, args: List<String>, done: (JSONObject) -> Unit) {
        worker.execute {
            val r = try { dispatch(cmd, args) } catch (e: Fail) { fail(e.message ?: "failed") } catch (e: Exception) { fail("Android hands error: ${e.javaClass.simpleName} ${e.message ?: ""}") }
            done(r)
        }
    }

    private class Fail(m: String) : Exception(m)
    private fun fail(m: String) = JSONObject().put("ok", false).put("error", m)
    private fun err(m: String): Nothing = throw Fail(m)
    private fun ok() = JSONObject().put("ok", true)

    // ------------------------------------------------------------------ windows
    private class Win(val pkg: String, val label: String, val title: String, val boundsPx: Rect, val root: AccessibilityNodeInfo?, val front: Boolean)

    private fun label(pkg: String) = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (e: Exception) { pkg }
    private fun screenPx(): Rect { val m = resources.displayMetrics; return Rect(0, 0, m.widthPixels, m.heightPixels) }
    private fun dpBounds(r: Rect) = JSONArray(listOf((r.left / d).toInt(), (r.top / d).toInt(), (r.width() / d).toInt(), (r.height() / d).toInt()))
    private fun winJson(w: Win): JSONObject = JSONObject().put("id", w.pkg).put("app", w.label).put("exe", w.pkg).put("title", w.title)
        .put("bounds", dpBounds(w.boundsPx)).put("pid", 0).put("workspace", "1").put("fullscreen", 0).put("floating", false).apply { if (w.front) put("frontApp", true) }

    private fun appWindows(): List<Win> {
        val out = ArrayList<Win>()
        val active = rootInActiveWindow?.packageName?.toString()
        val ws = try { windows } catch (e: Exception) { emptyList<AccessibilityWindowInfo>() }
        for (w in ws) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = w.root ?: continue
            val pkg = root.packageName?.toString() ?: continue
            val r = Rect(); w.getBoundsInScreen(r)
            out.add(Win(pkg, label(pkg), (w.title ?: "").toString(), r, root, pkg == active))
        }
        if (out.isEmpty()) {
            val root = rootInActiveWindow
            val pkg = root?.packageName?.toString()
            if (root != null && pkg != null) out.add(Win(pkg, label(pkg), "", screenPx(), root, true))
        }
        return out.filter { it.pkg != packageName || out.size == 1 }
    }

    private fun resolve(target: String): Win? {
        val all = appWindows()
        val t = target.trim()
        if (t == "front" || t.isEmpty()) return all.firstOrNull { it.front } ?: all.firstOrNull()
        val key = t.removePrefix("window:").removePrefix("app:").lowercase()
        return all.firstOrNull { it.pkg.lowercase() == key } ?: all.firstOrNull { it.label.lowercase().contains(key) || it.pkg.lowercase().contains(key) }
    }
    private fun noWindow(t: String) = "No matching window is open ($t)."
    private fun blocked(w: Win): String? = if (OFF.any { w.pkg == it }) w.label else null

    // ------------------------------------------------------------------ the control tree
    private class Ctl(val json: JSONObject, val node: AccessibilityNodeInfo)

    private fun roleOf(n: AccessibilityNodeInfo): String? {
        val c = (n.className ?: "").toString()
        return when {
            n.isEditable || c.contains("EditText") -> "text field"
            c.contains("Button") && !c.contains("Radio") && !c.contains("Check") -> "button"
            c.contains("CheckBox") || n.isCheckable && !c.contains("Switch") && !c.contains("Radio") -> "checkbox"
            c.contains("Switch") || c.contains("ToggleButton") -> "switch"
            c.contains("RadioButton") -> "radio button"
            c.contains("TabWidget") || c.contains("Tab") && n.isClickable -> "tab"
            c.contains("ImageView") || c.contains("ImageButton") -> if (n.isClickable) "button" else null
            n.isClickable -> "button"
            c.contains("TextView") && !n.text.isNullOrBlank() -> "text"
            else -> null
        }
    }

    private fun collect(w: Win, controlsOnly: Boolean = false): Triple<List<Ctl>, List<String>, List<String>> {
        val ctls = ArrayList<Ctl>(); val texts = ArrayList<String>(); val elsewhere = ArrayList<String>()
        var seen = 0
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || seen++ > 1500 || ctls.size >= 260) return
            val shown = n.isVisibleToUser
            val txt = (n.text ?: n.contentDescription ?: "").toString().trim()
            val role = roleOf(n)
            if (role != null && (txt.isNotEmpty() || role != "text")) {
                val r = Rect(); n.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    val j = JSONObject().put("role", role).put("label", txt.take(80)).put("bounds", dpBounds(r))
                    if (role == "text field" && !n.text.isNullOrEmpty()) j.put("value", n.text.toString().take(80))
                    if (n.isFocused || n.isSelected) j.put("focused", true)
                    if (!shown) j.put("offscreen", true)
                    ctls.add(Ctl(j, n))
                }
            }
            if (txt.isNotEmpty()) { if (shown) { if (texts.sumOf { it.length } < 5000) texts.add(txt.take(200)) } else if (elsewhere.sumOf { it.length } < 4000) elsewhere.add(txt.take(200)) }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(w.root, 0)
        ctls.forEachIndexed { i, c -> c.json.put("id", i + 1) }
        lastControls = ctls
        return Triple(ctls, texts, elsewhere)
    }

    private fun findControl(w: Win, text: String?, id: Int?, field: Boolean = false): Ctl? {
        val (cs, _, _) = collect(w)
        if (id != null) return cs.getOrNull(id - 1)
        val q = (text ?: return null).trim().lowercase()
        val pool = if (field) cs.filter { it.json.optString("role") == "text field" } else cs
        return pool.firstOrNull { it.json.optString("label").lowercase() == q } ?: pool.firstOrNull { it.json.optString("label").lowercase().contains(q) }
    }

    // ------------------------------------------------------------------ input
    private fun gesture(path: Path, ms: Long): Boolean {
        val latch = CountDownLatch(1); var good = false
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms.coerceAtLeast(1))).build()
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(x: GestureDescription?) { good = true; latch.countDown() }
            override fun onCancelled(x: GestureDescription?) { latch.countDown() }
        }, null)
        if (!sent) return false
        latch.await(ms + 3000, TimeUnit.MILLISECONDS)
        return good
    }
    private fun tapDp(x: Double, y: Double): Boolean { val p = Path(); p.moveTo((x * d).toFloat(), (y * d).toFloat()); return gesture(p, 60) }
    private fun clickCtl(c: Ctl): Boolean {
        var n: AccessibilityNodeInfo? = c.node
        while (n != null) { if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true; n = n.parent }
        val b = c.json.getJSONArray("bounds")
        return tapDp(b.getDouble(0) + b.getDouble(2) / 2, b.getDouble(1) + b.getDouble(3) / 2)
    }
    private fun focusedField(): AccessibilityNodeInfo? = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    private fun setText(n: AccessibilityNodeInfo, s: String): Boolean {
        val b = Bundle(); b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s)
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)
    }
    private fun pause(ms: Long) { try { Thread.sleep(ms) } catch (e: InterruptedException) {} }

    private fun key(combo: String): Boolean = when (combo.lowercase().replace(" ", "")) {
        "back", "escape", "esc" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents", "appswitch" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "enter", "return" -> if (Build.VERSION.SDK_INT >= 30) (focusedField()?.performAction(android.R.id.accessibilityActionImeEnter) ?: false) else false
        "ctrl+a" -> focusedField()?.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply { putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0); putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 100000) }) ?: false
        "ctrl+c" -> focusedField()?.performAction(AccessibilityNodeInfo.ACTION_COPY) ?: false
        "ctrl+v" -> focusedField()?.performAction(AccessibilityNodeInfo.ACTION_PASTE) ?: false
        "ctrl+x" -> focusedField()?.performAction(AccessibilityNodeInfo.ACTION_CUT) ?: false
        else -> false
    }

    private fun launch(name: String): String {
        val pm = packageManager
        val q = name.trim().lowercase()
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val hit = apps.firstOrNull { it.activityInfo.packageName.lowercase() == q } ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase() == q }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(q) } ?: err("There's no app called \"$name\" on this phone.")
        val i = pm.getLaunchIntentForPackage(hit.activityInfo.packageName) ?: err("Can't open ${hit.loadLabel(pm)}.")
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(i)
        pause(900)
        return "Opened ${hit.loadLabel(pm)}"
    }

    // ------------------------------------------------------------------ commands
    private fun dispatch(cmd: String, a: List<String>): JSONObject {
        when (cmd) {
            "windows" -> return ok().put("activeWorkspace", "1").put("windows", JSONArray(appWindows().map { winJson(it) }))
            "front" -> {
                val w = resolve("front") ?: return ok()
                return ok().put("app", w.label).put("exe", w.pkg).apply { if (w.title.isNotEmpty()) put("title", w.title) }
            }
            "locate" -> {
                val t = a.getOrElse(0) { "front" }
                if (t == "screen") return ok().put("what", "screen").put("bounds", dpBounds(screenPx()))
                val w = resolve(t) ?: err(noWindow(t))
                return ok().put("window", winJson(w))
            }
            "ui" -> {
                val t = a.getOrElse(0) { "front" }
                val w = resolve(t) ?: err(noWindow(t))
                val (cs, tx, el) = collect(w)
                val o = ok().put("window", winJson(w)).put("controls", JSONArray(cs.map { it.json }))
                if (a.getOrNull(1) != "controls") {
                    o.put("texts", JSONArray(tx.take(400))).put("elsewhere", JSONArray(el.take(200)))
                    if (cs.isEmpty()) o.put("note", "This app shares no controls and no text was found; use a screenshot plus click at coordinates instead.")
                }
                return o
            }
            "capture" -> return capture(a)
            "locate-control" -> {
                val w = resolve(a.getOrElse(0) { "front" }) ?: err("No matching window is open.")
                val c = findControl(w, null, a.getOrNull(1)?.toIntOrNull()) ?: err("That control is gone.")
                return ok().put("window", winJson(w)).put("control", c.json)
            }
            "find-text", "ocr-find" -> {
                val t = a.getOrElse(0) { "front" }
                val q = a.getOrElse(1) { "" }.trim().lowercase()
                val ws = if (t == "screen") appWindows() else listOfNotNull(resolve(t))
                if (ws.isEmpty()) err("No matching window is open.")
                val out = ArrayList<JSONObject>()
                ws.forEachIndexed { rank, w ->
                    val (cs, _, _) = collect(w)
                    for (c in cs) {
                        val l = c.json.optString("label"); val ll = l.lowercase()
                        val kind = when { ll == q -> "whole"; ll.contains(q) -> "partial"; else -> null } ?: continue
                        out.add(JSONObject().put("text", l).put("match", kind).put("role", c.json.optString("role")).put("bounds", c.json.get("bounds")).put("window", winJson(w)).put("rank", rank))
                    }
                }
                out.sortBy { if (it.optString("match") == "whole") 0 else 1 }
                return ok().put("matches", JSONArray(out.take(8)))
            }
            "refine" -> { val n = try { JSONArray(a.getOrElse(0) { "[]" }).length() } catch (e: Exception) { 0 }; return ok().put("boxes", JSONArray(List(n) { JSONObject.NULL })) }
            "act" -> return act(JSONObject(a.getOrElse(0) { "{}" }))
            "pointer" -> {
                val p = JSONObject(a.getOrElse(0) { "{}" })
                val f = p.optJSONArray("from"); val t = p.optJSONArray("to")
                if (f == null || t == null || f.length() != 2 || t.length() != 2) err("from and to are required as [x, y] screen points")
                val path = Path(); path.moveTo((f.getDouble(0) * d).toFloat(), (f.getDouble(1) * d).toFloat()); path.lineTo((t.getDouble(0) * d).toFloat(), (t.getDouble(1) * d).toFloat())
                val ms = (p.optInt("steps", 24) * (p.optDouble("delay", 0.0) * 1000.0)).toLong().coerceIn(250, 4000)
                if (!gesture(path, ms)) err("The drag did not go through.")
                return ok().put("done", "Dragged from ${f.getInt(0)},${f.getInt(1)} to ${t.getInt(0)},${t.getInt(1)}")
            }
            "wm" -> {
                val p = JSONObject(a.getOrElse(0) { "{}" })
                val target = p.optString("window").ifEmpty { p.optString("app") }
                return when (val action = p.optString("action", "list")) {
                    "list", "windows" -> dispatch("windows", emptyList())
                    "open", "launch", "focus" -> {
                        val w = if (target.isNotEmpty()) resolve(target) else null
                        if (action == "focus" && w != null && w.front) ok().put("done", "Already in front: ${w.label}")
                        else ok().put("done", launch(target.removePrefix("app:").removePrefix("window:").ifEmpty { err("app is required") }))
                    }
                    "close" -> { performGlobalAction(GLOBAL_ACTION_BACK); ok().put("done", "Pressed Back") }
                    else -> err("\"$action\" is a desktop window action; on the phone use list, open, focus or close.")
                }
            }
        }
        err("unknown command $cmd")
    }

    private fun capture(a: List<String>): JSONObject {
        if (Build.VERSION.SDK_INT < 30) err("Screenshots from Roamies need Android 11 or newer.")
        val file = a.getOrElse(0) { "shot.png" }; val maxw = a.getOrNull(2)?.toIntOrNull(); val wantThumb = a.getOrNull(3).orEmpty().isNotEmpty()
        val thumbMax = a.getOrNull(4)?.toIntOrNull() ?: 900
        var bmp: Bitmap? = null; var why = "Screen capture failed."
        val latch = CountDownLatch(1)
        takeScreenshot(Display.DEFAULT_DISPLAY, Executors.newSingleThreadExecutor(), object : TakeScreenshotCallback {
            override fun onSuccess(r: ScreenshotResult) {
                try {
                    val hb = r.hardwareBuffer
                    val b = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                    bmp = b?.copy(Bitmap.Config.ARGB_8888, false); hb.close()
                } catch (e: Exception) { why = e.message ?: why }
                latch.countDown()
            }
            override fun onFailure(code: Int) { why = if (code == 3) "Android allows one screenshot a second; try again." else "Screen capture failed (code $code)."; latch.countDown() }
        })
        latch.await(5, TimeUnit.SECONDS)
        val full = bmp ?: err(why)
        fun enc(src: Bitmap, w: Int?, jpg: Boolean): Pair<String, IntArray> {
            val s = if (w != null && src.width > w) Bitmap.createScaledBitmap(src, w, (src.height * w.toFloat() / src.width).toInt(), true) else src
            val o = ByteArrayOutputStream()
            s.compress(if (jpg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, 85, o)
            return Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP) to intArrayOf(s.width, s.height)
        }
        val jpg = file.lowercase().endsWith(".jpg") || file.lowercase().endsWith(".jpeg")
        val (img, px) = enc(full, maxw, jpg)
        val o = ok().put("file", file).put("image", img).put("pixels", JSONArray(px.toList())).put("bounds", dpBounds(screenPx()))
        val t = a.getOrElse(1) { "screen" }
        if (t == "screen" || t.isEmpty()) o.put("what", "screen") else resolve(t)?.let { o.put("window", winJson(it)) } ?: o.put("what", "screen")
        if (wantThumb) o.put("thumb", enc(full, thumbMax, true).first)
        return o
    }

    private fun act(plan: JSONObject): JSONObject {
        val target = plan.optString("window").ifEmpty { plan.optString("app").let { if (it.isEmpty()) "front" else "app:$it" } }
        var w = resolve(target) ?: err(noWindow(plan.optString("app").ifEmpty { target }))
        blocked(w)?.let { err("Blocked for safety: $it holds settings, passwords or a terminal, and I never type or click in it. Show the user where to tap instead.") }
        val events = JSONArray().put(JSONObject().put("ev", "borrow"))
        val done = ArrayList<String>()
        var last: Ctl? = null
        val steps = plan.optJSONArray("steps") ?: JSONArray()
        for (n in 1..steps.length()) {
            val s = steps.getJSONObject(n - 1)
            val doo = s.optString("do")
            try {
                if (doo != "wait") resolve("front")?.let { f -> blocked(f)?.let { err("Step $n: Blocked for safety: $it came to the front, and I never type or tap in it.") } }
                fun step(b: JSONArray) = events.put(JSONObject().put("ev", "step").put("bounds", b).put("do", doo))
                when (doo) {
                    "click_at", "hover" -> {
                        val x = s.optDouble("x", Double.NaN); val y = s.optDouble("y", Double.NaN)
                        if (x.isNaN() || y.isNaN()) err("no point")
                        step(JSONArray(listOf(x - 4, y - 4, 8.0, 8.0)))
                        if (doo == "click_at") {
                            if (!tapDp(x, y)) err("the tap did not go through"); pause(350); done.add("tapped at ${x.toInt()},${y.toInt()}; read the text below to see what changed")
                        } else done.add("hovered")
                    }
                    "click", "click_text", "choose" -> {
                        val text = s.optString("text").ifEmpty { s.optString("option") }
                        val c = findControl(w, text.ifEmpty { null }, if (s.has("id")) s.optInt("id") else null) ?: err("couldn't find ${text.ifEmpty { s.opt("id") }}")
                        val l = c.json.optString("label")
                        if (RISKY.containsMatchIn(l) && !s.optBoolean("confirmed")) err("Stopped before tapping \"$l\": it could delete, pay, send or sign out, and the user hasn't said yes to that.")
                        step(c.json.getJSONArray("bounds"))
                        if (!clickCtl(c)) err("the tap did not go through")
                        last = c; pause(450); done.add("tapped ${l.take(40)}")
                    }
                    "fill", "type" -> {
                        val text = s.optString("text")
                        var field: AccessibilityNodeInfo? = null
                        if (doo == "fill") {
                            val fname = s.optString("field")
                            val c = if (fname.isNotEmpty()) findControl(w, fname, null, true) else last
                            if (c != null) { step(c.json.getJSONArray("bounds")); clickCtl(c); pause(250); field = c.node }
                        }
                        val f = focusedField() ?: field ?: err("no text field is focused; click the field first")
                        val newText = if (doo == "fill") text else (f.text?.toString().orEmpty() + text)
                        if (!setText(f, newText)) err("couldn't type")
                        pause(300); done.add((if (doo == "fill") "filled" else "typed") + " (the field now reads it)")
                    }
                    "key" -> { val k = s.optString("combo").ifEmpty { s.optString("key") }; if (!key(k)) err("unknown key \"$k\" (the phone has back, home, recents, enter, ctrl+a/c/v/x)"); pause(300); done.add("pressed $k") }
                    "scroll" -> {
                        val amount = s.optInt("dy", s.optInt("amount", 3)); val dir = s.optString("direction")
                        val down = dir == "down" || (dir != "up" && amount < 0)
                        val root = resolve("front")?.root
                        fun scrollable(nd: AccessibilityNodeInfo?): AccessibilityNodeInfo? { if (nd == null) return null; if (nd.isScrollable) return nd; for (i in 0 until nd.childCount) scrollable(nd.getChild(i))?.let { return it }; return null }
                        val sc = scrollable(root)
                        if (sc != null) repeat(minOf(Math.abs(amount), 8).coerceAtLeast(1)) { sc.performAction(if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD); pause(200) }
                        else { val m = resources.displayMetrics; val p = Path(); p.moveTo(m.widthPixels / 2f, m.heightPixels * (if (down) 0.7f else 0.3f)); p.lineTo(m.widthPixels / 2f, m.heightPixels * (if (down) 0.3f else 0.7f)); gesture(p, 300) }
                        done.add("scrolled ${if (down) "down" else "up"}")
                    }
                    "wait" -> { pause((s.optDouble("ms", s.optDouble("seconds", 0.3) * 1000).toLong()).coerceIn(50, 5000)); done.add("waited") }
                    "focus" -> { findControl(w, s.optString("text").ifEmpty { null }, if (s.has("id")) s.optInt("id") else null)?.let { clickCtl(it) }; done.add("focused") }
                    "open", "launch" -> { done.add(launch(s.optString("app").ifEmpty { s.optString("text") })); w = resolve("front") ?: w }
                    else -> err("unsupported step \"$doo\" on the phone")
                }
            } catch (e: Fail) { err(if (e.message!!.startsWith("Step ") || e.message!!.startsWith("Stopped") || e.message!!.startsWith("Blocked")) e.message!! else "Step $n: ${e.message}") }
        }
        val fresh = resolve("front") ?: w
        val (cs, tx, el) = collect(fresh)
        return ok().put("window", winJson(fresh)).put("done", JSONArray(done)).put("controls", JSONArray(cs.map { it.json })).put("texts", JSONArray(tx.take(400))).put("elsewhere", JSONArray(el.take(200))).put("events", events)
    }
}
