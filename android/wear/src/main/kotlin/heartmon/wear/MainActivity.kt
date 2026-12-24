package heartmon.wear

import android.Manifest.permission.BODY_SENSORS
import android.Manifest.permission.POST_NOTIFICATIONS
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import heartmon.Updater
import java.io.IOException
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var bpm: TextView
    private lateinit var status: TextView
    private lateinit var toggle: Button
    private lateinit var marker: Button
    private lateinit var update: Button
    private val updater by lazy { Updater(applicationContext, "heartmon-watch.apk") }
    private var newer: String? = null

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        bpm = TextView(this).apply { textSize = 54f; gravity = Gravity.CENTER; setTextColor(Color.WHITE) }
        status = TextView(this).apply { textSize = 13f; gravity = Gravity.CENTER; setTextColor(0xFFB0B0B0.toInt()) }
        toggle = Button(this).apply { setOnClickListener { if (RecorderService.running == null) record() else RecorderService.running?.stop() } }
        marker = Button(this).apply {
            text = "Marker"
            setOnClickListener { RecorderService.running?.mark(); performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
        }
        update = Button(this).apply { setOnClickListener { install() } }
        val side = resources.displayMetrics.widthPixels / 7
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(side, 0, side, 0)
            listOf(bpm, status, toggle, marker, update).forEach { addView(it, LinearLayout.LayoutParams(-1, -2)) }
        })
        if (saved == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        if (intent.data?.host == "record" && RecorderService.running == null) record()
    }

    private fun record() {
        if (checkSelfPermission(BODY_SENSORS) == PERMISSION_GRANTED) startForegroundService(Intent(this, RecorderService::class.java))
        else requestPermissions(arrayOf(BODY_SENSORS, POST_NOTIFICATIONS), 1)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (checkSelfPermission(BODY_SENSORS) == PERMISSION_GRANTED) record()
        else status.text = "Allow the heart rate sensor in Settings"
    }

    override fun onStart() {
        super.onStart()
        RecorderService.onChange = ::render
        render()
        if (RecorderService.running == null) thread {
            val found = try { updater.newer()?.name } catch (e: IOException) { null } // offline: ask again next time
            runOnUiThread { newer = found; render() }
        }
    }

    override fun onResume() {
        super.onResume()
        RecorderService.running?.flush() // the number shown may be minutes old
    }

    private fun install() {
        update.isEnabled = false
        status.text = "Downloading…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread {
            val problem = updater.install { runOnUiThread { installEnded(it) } }
            runOnUiThread { if (problem != null) installEnded(problem) else status.text = "Installing…" }
        }
    }

    private fun installEnded(message: String) {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        update.isEnabled = true
        status.text = message
    }

    override fun onStop() {
        RecorderService.onChange = null
        super.onStop()
    }

    private fun render() {
        val on = RecorderService.running != null
        bpm.text = if (RecorderService.bpm > 0) "${RecorderService.bpm}" else "--"
        status.text = RecorderService.status
        toggle.text = if (on) "Stop" else "Start"
        marker.visibility = if (on) View.VISIBLE else View.GONE
        // Installing closes the app, so never offer it during a recording.
        update.visibility = if (!on && newer != null) View.VISIBLE else View.GONE
        update.text = "Update to $newer"
    }
}
