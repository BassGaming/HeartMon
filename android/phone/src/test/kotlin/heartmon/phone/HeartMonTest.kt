package heartmon.phone

import heartmon.Batch
import heartmon.Outbox
import heartmon.Sample
import heartmon.UNWATCHED
import heartmon.decode
import heartmon.encode
import heartmon.parseVersion
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class HeartMonTest {
    private val t0 = 1_800_000_000_000L
    private fun secs(from: Int, to: Int) = (from..to).map { Sample(t0 + it * 1000L, 80) }

    @Test fun batchSurvivesTheTrip() {
        val b = Batch(7, 30, listOf(Sample(t0, 72), Sample(t0 + 1000, 201), Sample(t0 - 500, 0)))
        assertEquals(b, decode(encode(b)))
        assertNull(decode(ByteArray(15)))
    }

    @Test fun versionFileIsChecked() {
        assertEquals(12L, parseVersion("12 1.9\r\n")?.code)
        assertNull(parseVersion("<html>not found</html>"))
    }

    @Test fun outboxKeepsUnconfirmedReadings() {
        val o = Outbox()
        secs(0, 9).forEach(o::add)
        val sent = o.next(5)
        o.add(Sample(t0 + 5500, 0)) // arrives after sending, older than the last one sent
        repeat(2) { o.ack(sent.first + sent.samples.size) } // a repeated confirmation drops nothing more
        assertEquals(1, o.size)
    }

    @Test fun lateReadingsMergeSessions() {
        val s = Store(RuntimeEnvironment.getApplication())
        assertEquals(11, s.add(secs(0, 10)).size)
        s.rename(t0, "Race")
        s.add(secs(300, 310))
        assertEquals(2, s.sessions().size)
        assertEquals(0, s.add(secs(0, 10)).size)
        s.add(secs(11, 299))
        val one = s.sessions().single()
        assertEquals(listOf(t0, t0 + 310_000, "Race"), listOf(one.start, one.stop, one.name))
        s.deleteSession(t0)
        assertTrue(s.sessions().isEmpty() && s.samples(0, Long.MAX_VALUE).isEmpty())
    }

    @Test fun serverNeedsTheCodeAndStreams() {
        val hub = Hub.get(RuntimeEnvironment.getApplication())
        val server = Server(hub, { "page".toByteArray() }, 0)
        fun open(path: String, method: String = "GET") =
            (URL("http://127.0.0.1:${server.port}$path").openConnection() as HttpURLConnection).apply { requestMethod = method; readTimeout = 5000 }
        try {
            assertEquals(403, open("/sessions").responseCode)
            assertEquals(403, open("/live?k=WRONG").responseCode)
            assertEquals(400, open("/data?k=${hub.code}").responseCode)
            assertEquals(400, open("/settings?k=${hub.code}&rest=60&max=9&alert=0&rate=5", "POST").responseCode)
            assertEquals(400, open("/settings?k=${hub.code}&rest=60&max=190&alert=0&rate=2", "POST").responseCode)
            assertEquals(200, open("/settings?k=${hub.code}&rest=60&max=190&alert=0&rate=30", "POST").responseCode)
            assertEquals(30, hub.rate)
            assertEquals(UNWATCHED, hub.wanted)
            val feed = open("/live?k=${hub.code}")
            val live = feed.inputStream.bufferedReader()
            assertTrue(live.readLine().contains("\"set\""))
            live.readLine()
            assertEquals(30, hub.wanted)
            hub.ingest(Batch(0, 5, secs(0, 2) + Sample(t0 + 1500, 0)))
            assertTrue(live.readLine().contains("[${t0 + 2000},80]"))
            live.readLine()
            assertTrue(live.readLine().contains("Watch"))
            assertEquals(1, JSONArray(open("/sessions?k=${hub.code}").inputStream.reader().readText()).length())
            // A viewer that left is noticed when sending fails; then the watch may save power again.
            feed.disconnect()
            for (i in 1..50) if (hub.wanted != UNWATCHED) { hub.ingest(Batch(0, 5, emptyList())); Thread.sleep(20) }
            assertEquals(UNWATCHED, hub.wanted)
        } finally {
            server.stop()
        }
    }

    /** Not a test: with -Ddemo=<minutes> it serves made-up data, to try the page and the overlay without a watch. */
    @Test fun demo() {
        val minutes = System.getProperty("demo")?.toLongOrNull() ?: return
        val hub = Hub.get(RuntimeEnvironment.getApplication())
        fun bpm(t: Long): Int {
            val lap = (t / 1000 % 95) / 95.0
            return (92 + 9 * sin(t / 240_000.0) + 16 * exp(-((lap - .6) * 9).pow(2)) + 3 * sin(t / 4000.0)).toInt()
        }
        val now = System.currentTimeMillis()
        for ((ago, len) in listOf(90_000_000L to 3600, 40 * 60_000L to 2400))
            hub.ingest(Batch(0, 5, (0 until len).filter { it !in 700..740 }.map { (now - ago + it * 1000L).let { t -> Sample(t, bpm(t)) } }))
        for (i in 1..24) hub.mark(now - 39 * 60_000L + i * 95_000L, "Lap $i")
        val server = Server(hub, { File("src/main/assets/index.html").readBytes() })
        File("build/demo-code.txt").writeText(hub.code)
        while (System.currentTimeMillis() < now + minutes * 60_000) {
            Thread.sleep(5000)
            val t = System.currentTimeMillis()
            hub.ingest(Batch(0, 5, (4 downTo 0).map { (t - it * 1000L).let { x -> Sample(x, bpm(x)) } }))
        }
        server.stop()
    }
}
