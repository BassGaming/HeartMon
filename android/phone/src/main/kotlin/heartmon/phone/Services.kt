package heartmon.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import heartmon.PATH_ACK
import heartmon.PATH_RATE
import heartmon.PATH_SAMPLES
import heartmon.decode
import java.io.IOException
import java.nio.ByteBuffer

/** Android wakes this for each batch, so storing data needs no wake lock and no running app. */
class WatchListener : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != PATH_SAMPLES) return
        val batch = decode(event.data) ?: return
        val hub = Hub.get(this)
        hub.ingest(batch)
        // Checked on every batch, so a lost message or a restarted watch app corrects itself.
        if (batch.recording && batch.rate != hub.wanted)
            Wearable.getMessageClient(this).sendMessage(event.sourceNodeId, PATH_RATE, byteArrayOf(hub.wanted.toByte()))
        if (batch.recording && !LiveService.running) LiveService.start(this)
        // Confirming rarely saves radio time; the watch resends what is not confirmed yet.
        if (batch.samples.size >= 60 || !batch.recording || batch.samples.any { it.bpm == 0 }) {
            val next = ByteBuffer.allocate(4).putInt(batch.first + batch.samples.size).array()
            Wearable.getMessageClient(this).sendMessage(event.sourceNodeId, PATH_ACK, next)
        }
    }
}

/** Keeps the server reachable for the PC while the screen is off. */
class LiveService : Service() {
    private var server: Server? = null

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        startForeground(1, notification())
        try {
            server = Server(Hub.get(this), { assets.open("index.html").use { it.readBytes() } })
            running = true
        } catch (e: IOException) {
            Log.e("HeartMon", "Port ${Server.PORT} is taken", e)
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != OFF) return START_STICKY
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        server?.stop()
        running = false
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("live", "Live connection", NotificationManager.IMPORTANCE_MIN))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val off = PendingIntent.getService(this, 1, Intent(this, LiveService::class.java).setAction(OFF), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "live").setSmallIcon(R.drawable.heart).setContentTitle("HeartMon is ready for the PC")
            .setContentIntent(open).addAction(Notification.Action.Builder(null, "Turn off", off).build()).setOngoing(true).build()
    }

    companion object {
        private const val OFF = "off"
        @Volatile var running = false
            private set

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, LiveService::class.java))
            } catch (e: IllegalStateException) {
                // Android 12 blocks this in the background without the battery exemption. Readings are still stored.
                Log.w("HeartMon", "Live connection needs the app to be opened", e)
            }
        }
    }
}
