package heartmon

import java.nio.ByteBuffer

/** One reading. bpm 0 is a marker set on the watch, so markers get the same delivery guarantee. */
data class Sample(val t: Long, val bpm: Int)

/** [rate] is the update rate in seconds the watch uses right now, or 0 when it is not recording. */
data class Batch(val first: Int, val rate: Int, val samples: List<Sample>) {
    val recording get() = rate > 0
}

/** 1 keeps the watch awake, 5 is what the sensor hub delivers by itself, 30 saves radio time. */
val RATES = listOf(1, 5, 30)

/** Rate while nobody looks at live data: readings are still taken every second, but the watch sleeps until its sensor hub is full. */
const val UNWATCHED = 120

const val PATH_SAMPLES = "/hr/samples"
const val PATH_ACK = "/hr/ack"
const val PATH_STOP = "/hr/stop"
const val PATH_RATE = "/hr/rate"

private const val HEADER = 13
private const val RECORD = 5

fun encode(b: Batch): ByteArray {
    val base = b.samples.firstOrNull()?.t ?: 0
    val buf = ByteBuffer.allocate(HEADER + b.samples.size * RECORD)
    buf.putInt(b.first).put(b.rate.toByte()).putLong(base)
    for (s in b.samples) buf.putInt((s.t - base).toInt()).put(s.bpm.coerceIn(0, 255).toByte())
    return buf.array()
}

/** Null when the bytes are not a batch. */
fun decode(bytes: ByteArray): Batch? {
    if (bytes.size < HEADER || (bytes.size - HEADER) % RECORD != 0) return null
    val buf = ByteBuffer.wrap(bytes)
    val first = buf.getInt()
    val rate = buf.get().toInt()
    val base = buf.getLong()
    return Batch(first, rate, List((bytes.size - HEADER) / RECORD) {
        Sample(base + buf.getInt(), buf.get().toInt() and 0xFF)
    })
}

/** Keeps every reading until the phone confirms it is stored, so a lost connection loses nothing. */
class Outbox {
    private val items = ArrayDeque<Sample>()
    private var first = 0
    val size get() = items.size

    fun add(s: Sample) { items.addLast(s) }

    // 4000 records stay well below the Data Layer's 100 KB message limit. The span limit keeps
    // the 32-bit time offsets valid when old unsent readings are still queued.
    fun next(rate: Int): Batch {
        val base = items.firstOrNull()?.t ?: 0
        return Batch(first, rate, items.asSequence().take(4000).takeWhile { it.t - base in -MAX_SPAN..MAX_SPAN }.toList())
    }

    fun ack(next: Int) {
        while (first < next && items.isNotEmpty()) { items.removeFirst(); first++ }
    }

    fun all(): List<Sample> = items.toList()

    private companion object { const val MAX_SPAN = 7 * 24 * 3600_000L }
}
