package heartmon.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.health.services.client.ExerciseUpdateCallback
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.BatchingMode
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.ExerciseConfig
import androidx.health.services.client.data.ExerciseEndReason
import androidx.health.services.client.data.ExerciseLapSummary
import androidx.health.services.client.data.ExerciseTrackedStatus
import androidx.health.services.client.data.ExerciseType
import androidx.health.services.client.data.ExerciseUpdate
import androidx.wear.ongoing.OngoingActivity
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.common.util.concurrent.ListenableFuture
import heartmon.Outbox
import heartmon.PATH_ACK
import heartmon.PATH_RATE
import heartmon.PATH_SAMPLES
import heartmon.PATH_STOP
import heartmon.RATES
import heartmon.Sample
import heartmon.UNWATCHED
import heartmon.encode
import java.io.File
import java.nio.ByteBuffer
import java.time.Instant

/**
 * Records through Health Services instead of a raw sensor plus wake lock: the sensor hub measures
 * every second while the main CPU sleeps, and wakes it once per 5 s batch, or only every few minutes while nobody
 * looks at live data. Health Services cannot deliver faster than 5 s with the screen off, so only the 1 s rate uses
 * the raw sensor and a wake lock. Everything runs on the main thread.
 */
class RecorderService : Service(), ExerciseUpdateCallback, MessageClient.OnMessageReceivedListener {
    private val exercise by lazy { HealthServices.getClient(this).exerciseClient }
    private val messages by lazy { Wearable.getMessageClient(this) }
    private val main = Handler(Looper.getMainLooper())
    private val unsent by lazy { File(filesDir, "unsent.bin") }
    private val outbox = Outbox()
    // Fixed once per run, so a reading keeps the same timestamp however often it is resent.
    private val boot = Instant.ofEpochMilli(System.currentTimeMillis() - SystemClock.elapsedRealtime())
    private var lastReading = SystemClock.elapsedRealtime()
    private var lastSave = 0L
    private var stopping = false
    private val prefs by lazy { getSharedPreferences("rec", MODE_PRIVATE) }
    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val awake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HeartMon:live") }
    private var rate = 5
    private var lastPush = 0L
    private var canLive = true
    private var quiet = false
    // The raw sensor covers liveStart onwards and everything up to liveEnd; Health Services readings only fill the rest.
    private var liveStart = Long.MAX_VALUE
    private var liveEnd = 0L

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        running = this
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
        messages.addListener(this)
        rate = prefs.getInt("rate", 5)
        try {
            if (unsent.exists()) loadUnsent()
        } catch (e: java.io.IOException) {
            Log.w(TAG, "Could not read unsent readings", e)
        }
        main.postDelayed(idleCheck, 60_000)
        report("Starting…")
        begin()
    }

    // Not sticky: Health Services ends an exercise by itself when its listener is gone.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_NOT_STICKY

    private fun begin() {
        if (rate == 1) {
            stopLive()
            val sensor = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE, true) ?: sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE)
            if (sensor == null || !sensors.registerListener(live, sensor, SensorManager.SENSOR_DELAY_NORMAL)) return fail("Heart rate sensor unavailable")
            awake.acquire()
            return report("Measuring…")
        }
        exercise.setUpdateCallback(this)
        exercise.getCurrentExerciseInfoAsync().then { info ->
            when (info.exerciseTrackedStatus) {
                ExerciseTrackedStatus.OTHER_APP_IN_PROGRESS -> fail("Another workout is running. End it first.")
                ExerciseTrackedStatus.OWNED_EXERCISE_IN_PROGRESS -> { report("Measuring…"); applyBatching() }
                else -> exercise.getCapabilitiesAsync().then { caps ->
                    canLive = BatchingMode.HEART_RATE_5_SECONDS in caps.supportedBatchingModeOverrides
                    val modes = batching()
                    val config = ExerciseConfig.builder(ExerciseType.WORKOUT)
                        .setDataTypes(setOf(DataType.HEART_RATE_BPM))
                        .setIsGpsEnabled(false)
                        .setIsAutoPauseAndResumeEnabled(false)
                        .setBatchingModeOverrides(modes)
                        .build()
                    if (!stopping && rate != 1) exercise.startExerciseAsync(config).then {
                        if (rate == 1) exercise.endExerciseAsync() // switched while starting
                        else {
                            report(if (canLive) "Measuring…" else "Live view lags when the screen is off")
                            if (batching() != modes) applyBatching() // switched while starting
                        }
                    }
                }
            }
        }
    }

    private fun batching() = if (canLive && rate != UNWATCHED) setOf(BatchingMode.HEART_RATE_5_SECONDS) else emptySet()

    private fun applyBatching() {
        val result = exercise.overrideBatchingModesForActiveExerciseAsync(batching())
        result.addListener({
            try {
                result.get()
                if (rate != UNWATCHED) flush()
            } catch (e: Exception) {
                Log.w(TAG, "Could not change batching", e)
                // Going live must work: ending the exercise starts a new one with the right mode.
                if (rate != UNWATCHED && rate != 1 && !stopping) exercise.endExerciseAsync()
            }
        }, mainExecutor)
    }

    /** Asks for the readings the sensor hub still holds. */
    fun flush() { if (rate != 1) exercise.flushAsync() }

    override fun onExerciseUpdateReceived(update: ExerciseUpdate) {
        val fresh = update.latestMetrics.getData(DataType.HEART_RATE_BPM)
            .map { Sample(it.getTimeInstant(boot).toEpochMilli(), Math.round(it.value).toInt()) }
            .filter { it.bpm > 0 }
        // The raw sensor keeps running until Health Services has taken over, so a switch leaves no hole.
        if (rate != 1 && awake.isHeld && fresh.any { it.t > live.last }) stopLive()
        store(fresh.filter { it.t > liveEnd && it.t < liveStart })
        if (!update.exerciseStateInfo.state.isEnded) return
        // Switching rates ends the exercise on purpose; anything else means the recording is over.
        if (stopping || update.exerciseStateInfo.endReason != ExerciseEndReason.USER_END) { if (rate != 1) finish() }
        else if (rate != 1) begin()
    }

    private fun store(fresh: List<Sample>) {
        if (fresh.isEmpty()) return
        fresh.forEach(outbox::add)
        lastReading = SystemClock.elapsedRealtime()
        bpm = fresh.last().bpm
        report("Recording")
        // Slightly early is fine: batches do not arrive on the exact second.
        if (SystemClock.elapsedRealtime() - lastPush >= rate * 1000 - 1500) push()
    }

    private val live = object : SensorEventListener {
        var last = 0L
            private set
        override fun onSensorChanged(event: SensorEvent) {
            val t = boot.toEpochMilli() + event.timestamp / 1_000_000
            val value = Math.round(event.values[0])
            if (value <= 0 || event.accuracy == SensorManager.SENSOR_STATUS_NO_CONTACT || t - last < 900) return
            last = t
            if (liveStart == Long.MAX_VALUE) liveStart = t
            store(listOf(Sample(t, value)))
        }
        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
    }

    private fun stopLive() {
        sensors.unregisterListener(live)
        if (!awake.isHeld) return
        awake.release()
        liveEnd = live.last
        liveStart = Long.MAX_VALUE
    }

    private fun change(to: Int) {
        if (to !in RATES && to != UNWATCHED || to == rate || stopping) return
        val from = rate
        rate = to
        if (to != UNWATCHED) prefs.edit().putInt("rate", to).apply()
        if (from == 1) begin()
        else if (to == 1) { begin(); exercise.endExerciseAsync() }
        else if (from == UNWATCHED || to == UNWATCHED) applyBatching()
    }

    override fun onAvailabilityChanged(dataType: DataType<*, *>, availability: Availability) {}
    override fun onLapSummaryReceived(lapSummary: ExerciseLapSummary) {}
    override fun onRegistered() {}
    override fun onRegistrationFailed(throwable: Throwable) = fail("Sensor unavailable: ${throwable.message}")

    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            PATH_ACK -> if (event.data.size == 4) {
                outbox.ack(ByteBuffer.wrap(event.data).getInt())
                if (stopping && ended) finish()
            }
            PATH_STOP -> stop()
            PATH_RATE -> event.data.singleOrNull()?.let { change(it.toInt()) }
        }
    }

    fun mark() {
        outbox.add(Sample(System.currentTimeMillis(), 0))
        push()
    }

    private var ended = false

    fun stop() {
        if (stopping) return
        stopping = true
        report("Saving…")
        if (rate == 1) { stopLive(); return finish() }
        exercise.endExerciseAsync()
        main.postDelayed({ finish() }, 5_000) // in case the final ENDED update never comes
    }

    /** Hands over what is left; gives up after a few tries and keeps it for the next recording. */
    private fun finish() {
        stopping = true
        if (!ended) {
            ended = true
            retry(0)
        } else if (outbox.size == 0) stopSelf()
    }

    private fun retry(attempt: Int) {
        push()
        if (attempt < 4) main.postDelayed({ retry(attempt + 1) }, 3_000) else stopSelf()
    }

    private fun push() {
        val bytes = encode(outbox.next(if (ended) 0 else rate))
        lastPush = SystemClock.elapsedRealtime()
        Wearable.getNodeClient(this).connectedNodes.addOnSuccessListener { nodes ->
            nodes.forEach { messages.sendMessage(it.id, PATH_SAMPLES, bytes) }
        }
        // The phone confirms at least every 60 readings, so a long queue means it is out of reach.
        if (outbox.size > 120 && SystemClock.elapsedRealtime() - lastSave > 60_000) saveUnsent()
    }

    // shortcut: this timer pauses while the CPU sleeps, so the cut-off can come late; use AlarmManager if that matters.
    private val idleCheck = object : Runnable {
        override fun run() {
            val before = quiet
            quiet = SystemClock.elapsedRealtime() - lastReading > 10 * 60_000
            if (quiet && before) return stop()
            if (quiet) flush() // the sensor hub may still hold readings
            main.postDelayed(this, 60_000)
        }
    }

    private fun loadUnsent() {
        val buf = ByteBuffer.wrap(unsent.readBytes())
        while (buf.remaining() >= 9) outbox.add(Sample(buf.getLong(), buf.get().toInt() and 0xFF))
    }

    private fun saveUnsent() {
        lastSave = SystemClock.elapsedRealtime()
        try {
            val items = outbox.all()
            if (items.isEmpty()) { unsent.delete(); return }
            val buf = ByteBuffer.allocate(items.size * 9)
            items.forEach { buf.putLong(it.t).put(it.bpm.toByte()) }
            val tmp = File(filesDir, "unsent.tmp")
            tmp.writeBytes(buf.array())
            tmp.renameTo(unsent)
        } catch (e: java.io.IOException) {
            Log.w(TAG, "Could not save unsent readings", e)
        }
    }

    private fun fail(message: String) {
        if (awake.isHeld) { Log.w(TAG, "Staying on the raw sensor: $message"); return }
        report(message)
        stopSelf()
    }

    private fun <T> ListenableFuture<T>.then(ok: (T) -> Unit) = addListener({
        try {
            ok(get())
        } catch (e: Exception) {
            Log.w(TAG, "Health Services call failed", e)
            fail("Could not start: ${e.cause?.message ?: e.message}")
        }
    }, mainExecutor)

    override fun onDestroy() {
        saveUnsent()
        main.removeCallbacksAndMessages(null)
        stopLive()
        messages.removeListener(this)
        exercise.clearUpdateCallbackAsync(this)
        running = null
        bpm = 0
        if (status == "Recording" || status == "Saving…") status = "Ready"
        onChange?.invoke()
        super.onDestroy()
    }

    private fun report(text: String) {
        status = text
        onChange?.invoke()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("rec", "Recording", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(this, "rec")
            .setSmallIcon(R.drawable.heart)
            .setContentTitle("Recording heart rate")
            .setContentIntent(open)
            .setOngoing(true)
        OngoingActivity.Builder(this, 1, builder).setStaticIcon(R.drawable.heart).setTouchIntent(open).build().apply(this)
        return builder.build()
    }

    companion object {
        private const val TAG = "HeartMon"
        var running: RecorderService? = null
            private set
        var bpm = 0
            private set
        var status = "Ready"
            private set
        var onChange: (() -> Unit)? = null
    }
}
