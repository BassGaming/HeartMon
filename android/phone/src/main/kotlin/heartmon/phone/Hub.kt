package heartmon.phone

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import androidx.wear.remote.interactions.RemoteActivityHelper
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Wearable
import heartmon.Batch
import heartmon.PATH_RATE
import heartmon.PATH_STOP
import heartmon.RATES
import heartmon.Sample
import heartmon.UNWATCHED
import heartmon.Updater
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit.SECONDS

/** The one place readings, markers and settings pass through; tells every connected screen about changes. */
class Hub private constructor(private val context: Context) {
    val store = Store(context)
    private val prefs = context.getSharedPreferences("heartmon", Context.MODE_PRIVATE)
    private val clients = mutableSetOf<(String) -> Unit>()
    private var recording = false
    val updater by lazy { Updater(context, "heartmon-phone.apk") }

    /** Pairing code: 8 characters without look-alikes. */
    val code: String = prefs.getString("code", null) ?: SecureRandom().let { r ->
        (1..8).map { "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"[r.nextInt(32)] }.joinToString("")
    }.also { prefs.edit().putString("code", it).apply() }

    fun allowed(key: String?) = key != null && MessageDigest.isEqual(key.uppercase().toByteArray(), code.toByteArray())

    fun ingest(batch: Batch) {
        val marks = batch.samples.filter { it.bpm == 0 && store.mark(it.t, "Watch") }
        // Storing under the lock keeps a client that joins right now from getting a reading twice.
        synchronized(clients) {
            val fresh = store.add(batch.samples)
            recording = batch.recording
            send(JSONObject().put("s", fresh.json()).put("rec", recording))
        }
        marks.forEach { tellMarker(it.t, "Watch") }
    }

    fun mark(t: Long, label: String) { if (store.mark(t, label)) tellMarker(t, label) }

    private fun tellMarker(t: Long, label: String) = send(JSONObject().put("m", JSONArray().put(t).put(label)))

    fun settings(): JSONObject = JSONObject().put("rest", prefs.getInt("rest", 60)).put("max", prefs.getInt("max", 190))
        .put("alert", prefs.getInt("alert", 0)).put("rate", rate)

    /** Update rate in seconds the user wants while looking at live data. */
    val rate get() = prefs.getInt("rate", 5)

    /** Rate the watch should use right now; it is told when a batch shows it uses another one. */
    val wanted get() = if (synchronized(clients) { clients.isEmpty() }) UNWATCHED else rate

    fun saveSettings(rest: Int, max: Int, alert: Int, rate: Int) {
        require(rest in 30..120 && max in 130..230 && (alert == 0 || alert in 60..230)) { "Resting 30-120, maximum 130-230, alert 60-230 or 0" }
        require(rate in RATES) { "Unknown update rate" }
        prefs.edit().putInt("rest", rest).putInt("max", max).putInt("alert", alert).putInt("rate", rate).apply()
        send(JSONObject().put("set", settings()))
    }

    /** Sends the last ten minutes, then every change. */
    fun join(client: (String) -> Unit) {
        synchronized(clients) {
            val now = System.currentTimeMillis()
            client(JSONObject().put("s", store.samples(now - 600_000, now + 60_000).json()).put("rec", recording).put("set", settings()).toString())
            clients += client
        }
        // The next batch may be minutes away, so do not wait for it to switch the watch to live.
        Wearable.getNodeClient(context).connectedNodes.addOnSuccessListener { nodes ->
            nodes.forEach { Wearable.getMessageClient(context).sendMessage(it.id, PATH_RATE, byteArrayOf(rate.toByte())) }
        }
    }

    private fun send(message: JSONObject) = synchronized(clients) {
        val text = message.toString()
        clients.removeAll { client -> runCatching { client(text) }.isFailure }
    }

    /** Blocking; returns an error for the user or null. */
    fun record(on: Boolean): String? = try {
        val nodes = Tasks.await(Wearable.getNodeClient(context).connectedNodes, 5, SECONDS)
        if (nodes.isEmpty()) "Watch not connected"
        else {
            // Starting opens the watch app: Wear OS blocks sensor recording that begins in the background.
            if (on) RemoteActivityHelper(context).startRemoteActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("heartmon://record")).addCategory(Intent.CATEGORY_BROWSABLE)).get(10, SECONDS)
            else nodes.forEach { Tasks.await(Wearable.getMessageClient(context).sendMessage(it.id, PATH_STOP, null), 5, SECONDS) }
            null
        }
    } catch (e: Exception) {
        Log.w("HeartMon", "Watch did not answer", e)
        "Could not reach the watch app. Use the button on the watch."
    }

    /** Blocking; returns a message for the user or null. */
    fun update(): String? =
        if (synchronized(clients) { recording }) "Stop the recording first" else updater.install { send(JSONObject().put("msg", it)) }

    fun addresses(): List<String> {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            .flatMap { cm.getLinkProperties(it)?.linkAddresses.orEmpty() }
            .mapNotNull { (it.address as? Inet4Address)?.hostAddress }
    }

    companion object {
        private var hub: Hub? = null
        @Synchronized fun get(context: Context) = hub ?: Hub(context.applicationContext).also { hub = it }
    }
}

fun List<Sample>.json() = JSONArray().also { a -> forEach { a.put(JSONArray().put(it.t).put(it.bpm)) } }
