package com.mrsudarshan.roamies

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * The line to the Roamies brain (the Node sidecar, run by phone-bridge in Termux).
 * Brain -> app: a Server-Sent Events stream on /events, one JSON object per message.
 * App -> brain: POST /send with one JSON object (the same lines the desktop shell writes to the sidecar's stdin).
 */
class SidecarLink(private val base: String, private val onMessage: (JSONObject) -> Unit, private val onState: (Boolean) -> Unit) {
    @Volatile private var running = false
    @Volatile private var connected = false
    private val out = Executors.newSingleThreadExecutor()
    private var reader: Thread? = null

    fun start() {
        if (running) return
        running = true
        reader = Thread({ loop() }, "roamies-sidecar-link").also { it.isDaemon = true; it.start() }
    }

    fun stop() { running = false; reader?.interrupt() }

    fun send(msg: String) {
        out.execute {
            try {
                val c = URL("$base/send").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 3000; c.readTimeout = 5000
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(msg.toByteArray(Charsets.UTF_8)) }
                c.responseCode; c.disconnect()
            } catch (e: Exception) { /* the brain is not up; the stream below reports it */ }
        }
    }

    /** A plain POST to another bridge path (the hands answers). */
    fun post(path: String, body: String) {
        out.execute {
            try {
                val c = URL("$base$path").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 3000; c.readTimeout = 5000
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                c.responseCode; c.disconnect()
            } catch (e: Exception) { }
        }
    }

    private fun setState(on: Boolean) { if (on != connected) { connected = on; onState(on) } }

    private fun loop() {
        while (running) {
            try {
                val c = URL("$base/events").openConnection() as HttpURLConnection
                c.connectTimeout = 3000; c.readTimeout = 0
                val r = BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8))
                setState(true)
                while (running) {
                    val line = r.readLine() ?: break
                    if (line.startsWith("data:")) {
                        val j = try { JSONObject(line.substring(5).trim()) } catch (e: Exception) { null }
                        if (j != null) onMessage(j)
                    }
                }
            } catch (e: Exception) { /* retry below */ }
            setState(false)
            try { Thread.sleep(2000) } catch (e: InterruptedException) { return }
        }
    }
}
