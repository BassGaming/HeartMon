package heartmon.phone

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Small HTTP server behind the phone screen, the browser view and the PC overlay.
 * It only blocks on accept(), so it costs no CPU while nobody asks for anything.
 */
class Server(private val hub: Hub, private val page: () -> ByteArray, port: Int = PORT) {
    private val listener = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) }
    private val pool = ThreadPoolExecutor(0, 16, 10, TimeUnit.SECONDS, SynchronousQueue())
    val port get() = listener.localPort

    init { Thread({ accept() }, "server").start() }

    fun stop() { listener.close(); pool.shutdown() }

    private fun accept() {
        while (!listener.isClosed) {
            val socket = try { listener.accept() } catch (e: IOException) { continue }
            try {
                pool.execute { serve(socket) }
            } catch (e: RejectedExecutionException) {
                socket.close()
            }
        }
    }

    private fun serve(socket: Socket) {
        var keep = false
        try {
            socket.soTimeout = 5_000
            val head = readHead(socket.getInputStream()).split(' ', limit = 3)
            if (head.size < 3) return
            val url = head[1].split('?', limit = 2)
            val (status, type, body) = try {
                val query = url.getOrElse(1) { "" }.split('&').filter { '=' in it }
                    .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
                if (url[0] == "/live" && hub.allowed(query["k"])) {
                    stream(socket)
                    keep = true
                    return
                }
                answer(head[0], url[0], query)
            } catch (e: IllegalArgumentException) {
                Reply("400 Bad Request", TEXT, (e.message ?: "Bad request").toByteArray())
            }
            socket.getOutputStream().apply {
                write(("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                    "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n").toByteArray())
                write(body)
                flush()
            }
        } catch (e: IOException) {
            Log.d("HeartMon", "Client went away: $e")
        } catch (e: RuntimeException) {
            Log.w("HeartMon", "Request failed", e)
        } finally {
            if (!keep) socket.close()
        }
    }

    /** Reads up to the blank line and returns the request line. */
    private fun readHead(input: InputStream): String {
        val text = StringBuilder()
        while (!text.endsWith("\r\n\r\n")) {
            val c = input.read()
            if (c < 0 || text.length > 8192) throw IOException("Bad request")
            text.append(c.toChar())
        }
        return text.substring(0, text.indexOf("\r\n"))
    }

    private fun stream(socket: Socket) {
        val out = socket.getOutputStream()
        out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-store\r\n\r\n".toByteArray())
        socket.tcpNoDelay = true
        hub.join { json ->
            try {
                out.write("data: $json\n\n".toByteArray())
            } catch (e: IOException) {
                socket.close()
                throw e
            }
        }
    }

    private data class Reply(val status: String, val type: String, val body: ByteArray)

    private fun json(o: Any) = Reply("200 OK", "application/json", o.toString().toByteArray())

    private fun answer(method: String, path: String, q: Map<String, String>): Reply {
        fun long(name: String) = requireNotNull(q[name]?.toLongOrNull()) { "Missing $name" }
        fun text(name: String) = q[name].orEmpty().trim().take(60)
        val done = Reply("200 OK", TEXT, ByteArray(0))
        if (method == "GET" && path == "/") return Reply("200 OK", "text/html; charset=utf-8", page())
        if (method == "GET" && path == "/ping") return Reply("200 OK", TEXT, "heartmon".toByteArray())
        if (!hub.allowed(q["k"])) return Reply("403 Forbidden", TEXT, "Wrong pairing code".toByteArray())
        val store = hub.store
        return when ("$method $path") {
            "GET /sessions" -> json(JSONArray().also { a ->
                store.sessions().forEach {
                    a.put(JSONObject().put("start", it.start).put("stop", it.stop).put("name", it.name).put("avg", it.avg).put("max", it.max))
                }
            })
            "GET /data" -> json(JSONObject().put("s", store.samples(long("from"), long("to")).json())
                .put("m", JSONArray().also { a -> store.markers(long("from"), long("to")).forEach { a.put(JSONArray().put(it.first).put(it.second)) } }))
            "GET /info" -> json(JSONObject().put("ips", JSONArray(hub.addresses())).put("port", port))
            "GET /update" -> json(JSONObject().put("now", hub.updater.installed.name)
                .put("new", try { hub.updater.newer()?.name } catch (e: IOException) { null }))
            "POST /update" -> hub.update()?.let { Reply("409 Conflict", TEXT, it.toByteArray()) } ?: done
            "POST /mark" -> { hub.mark(q["t"]?.toLongOrNull() ?: System.currentTimeMillis(), text("label")); done }
            "POST /relabel" -> { store.relabel(long("t"), text("label")); done }
            "POST /unmark" -> { store.unmark(long("t")); done }
            "POST /rename" -> { store.rename(long("start"), text("name")); done }
            "POST /delete" -> { store.deleteSession(long("start")); done }
            "POST /settings" -> { hub.saveSettings(long("rest").toInt(), long("max").toInt(), long("alert").toInt(), long("rate").toInt()); done }
            "POST /record" -> hub.record(q["on"] == "1")?.let { Reply("503 Service Unavailable", TEXT, it.toByteArray()) } ?: done
            else -> Reply("404 Not Found", TEXT, "Not found".toByteArray())
        }
    }

    companion object {
        const val PORT = 47800
        private const val TEXT = "text/plain; charset=utf-8"
    }
}
