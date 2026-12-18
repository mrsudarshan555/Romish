package com.mrsudarshan.roamies

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Setup screen. Roamies itself lives over your other apps (RoamiesService); this page only gets the permissions it
 * needs, starts and stops it, and shows whether the brain (Termux) is reachable.
 */
class MainActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var rows: LinearLayout
    private lateinit var startBtn: Button
    private val tick = object : Runnable { override fun run() { refresh(); h.postDelayed(this, 1500) } }

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun hasOverlay() = Settings.canDrawOverlays(this)
    private fun hasHands() = HandsService.instance != null
    private fun running() = RoamiesService.instance != null
    @Volatile private var brainUp = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val d = resources.displayMetrics.density
        val root = LinearLayout(this); root.orientation = LinearLayout.VERTICAL; root.setBackgroundColor(Color.parseColor("#0B0E12"))
        val pad = (20 * d).toInt(); root.setPadding(pad, pad * 2, pad, pad)
        fun text(s: String, size: Float, color: String, bold: Boolean = false): TextView {
            val t = TextView(this); t.text = s; t.textSize = size; t.setTextColor(Color.parseColor(color)); if (bold) t.setTypeface(null, android.graphics.Typeface.BOLD); return t
        }
        root.addView(text("Roamies", 28f, "#78FFE2", true))
        root.addView(text("Lives over your other apps. It needs these, then Start.", 14f, "#AAB4BC"))
        rows = LinearLayout(this); rows.orientation = LinearLayout.VERTICAL
        root.addView(rows, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = pad })
        startBtn = Button(this)
        startBtn.setOnClickListener { if (running()) RoamiesService.stop(this) else startService() }
        root.addView(startBtn, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = pad })
        root.addView(text("The brain runs in Termux:  cd Romish/phone-bridge && ./start.sh", 13f, "#AAB4BC").also { it.gravity = Gravity.START }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = pad })
        val sc = ScrollView(this); sc.addView(root); setContentView(sc)
    }

    override fun onResume() { super.onResume(); h.post(tick) }
    override fun onPause() { h.removeCallbacks(tick); super.onPause() }

    private fun startService() {
        if (!hasOverlay() || !hasMic()) return
        RoamiesService.start(this)
    }

    private fun refresh() {
        thread { brainUp = try { (URL("${RoamiesService.BRIDGE}/health").openConnection() as HttpURLConnection).also { it.connectTimeout = 800; it.readTimeout = 800 }.responseCode == 200 } catch (e: Exception) { false } }
        rows.removeAllViews()
        row("Draw over other apps", hasOverlay(), "Allow") { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
        row("Microphone", hasMic(), "Allow") { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) }
        row("Accessibility (read, tap, type, screenshots in other apps)", hasHands(), "Open") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        if (Build.VERSION.SDK_INT >= 33) row("Notifications", checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED, "Allow") { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2) }
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        row("Keep running in the background", pm.isIgnoringBatteryOptimizations(packageName), "Allow") { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
        row("Brain (Termux)", brainUp, "") {}
        startBtn.text = if (running()) "Stop Roamies" else "Start Roamies"
        startBtn.isEnabled = running() || (hasOverlay() && hasMic())
    }

    private fun row(label: String, on: Boolean, action: String, tap: () -> Unit) {
        val d = resources.displayMetrics.density
        val r = LinearLayout(this); r.orientation = LinearLayout.HORIZONTAL; r.gravity = Gravity.CENTER_VERTICAL
        val t = TextView(this); t.text = (if (on) "✔  " else "○  ") + label; t.textSize = 15f; t.setTextColor(Color.parseColor(if (on) "#78FFE2" else "#E6EAEE"))
        r.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        if (!on && action.isNotEmpty()) { val b = Button(this); b.text = action; b.setOnClickListener { tap() }; r.addView(b) }
        rows.addView(r, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = (6 * d).toInt() })
    }
}
