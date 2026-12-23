package heartmon.phone

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE
import android.database.sqlite.SQLiteOpenHelper
import heartmon.Sample

/** Readings further apart than this belong to different sessions. */
const val GAP = 2 * 60_000L

/** Splits sorted times into runs without a gap. */
fun runs(times: List<Long>): List<LongRange> {
    val out = mutableListOf<LongRange>()
    for (t in times) {
        val last = out.lastOrNull()
        if (last != null && t - last.last <= GAP) out[out.lastIndex] = last.first..t else out += t..t
    }
    return out
}

class Store(context: Context) : SQLiteOpenHelper(context, "heartmon.db", null, 1) {
    override fun onConfigure(db: SQLiteDatabase) { db.enableWriteAheadLogging() }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE sample(t INTEGER PRIMARY KEY, bpm INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE session(start INTEGER PRIMARY KEY, stop INTEGER NOT NULL, name TEXT NOT NULL DEFAULT '')")
        db.execSQL("CREATE TABLE marker(t INTEGER PRIMARY KEY, label TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}

    /** Stores readings and returns only the ones not seen before. */
    fun add(samples: List<Sample>): List<Sample> = tx { db ->
        val fresh = samples.filter { it.bpm > 0 }.sortedBy { it.t }.filter {
            db.insertWithOnConflict("sample", null, values("t" to it.t, "bpm" to it.bpm), CONFLICT_IGNORE) != -1L
        }
        for (run in runs(fresh.map { it.t })) join(db, run)
        fresh
    }

    /** Grows the session a run touches, merging sessions it bridges when late readings fill a hole. */
    private fun join(db: SQLiteDatabase, run: LongRange) {
        val touching = db.rows("SELECT start, stop, name FROM session WHERE stop >= ? AND start <= ? ORDER BY start",
            run.first - GAP, run.last + GAP) { Triple(it.getLong(0), it.getLong(1), it.getString(2)) }
        touching.forEach { db.delete("session", "start = ?", arrayOf("${it.first}")) }
        db.insertOrThrow("session", null, values(
            "start" to minOf(run.first, touching.minOfOrNull { it.first } ?: run.first),
            "stop" to maxOf(run.last, touching.maxOfOrNull { it.second } ?: run.last),
            "name" to (touching.firstOrNull { it.third.isNotEmpty() }?.third ?: "")))
    }

    /** False if a marker already exists at that moment. */
    fun mark(t: Long, label: String) =
        writableDatabase.insertWithOnConflict("marker", null, values("t" to t, "label" to label), CONFLICT_IGNORE) != -1L

    fun relabel(t: Long, label: String) { writableDatabase.update("marker", values("label" to label), "t = ?", arrayOf("$t")) }
    fun unmark(t: Long) { writableDatabase.delete("marker", "t = ?", arrayOf("$t")) }
    fun rename(start: Long, name: String) { writableDatabase.update("session", values("name" to name), "start = ?", arrayOf("$start")) }

    fun deleteSession(start: Long) {
        tx { db ->
            db.rows("SELECT stop FROM session WHERE start = ?", start) { it.getLong(0) }.firstOrNull()?.let { stop ->
                val range = arrayOf("$start", "$stop")
                db.delete("sample", "t BETWEEN ? AND ?", range)
                db.delete("marker", "t BETWEEN ? AND ?", range)
                db.delete("session", "start = ?", arrayOf("$start"))
            }
        }
    }

    data class Session(val start: Long, val stop: Long, val name: String, val avg: Int, val max: Int)

    // shortcut: averages are recomputed per request, capped at 200 sessions; store them in the session row if the list gets slow.
    fun sessions(): List<Session> = readableDatabase.rows(
        "SELECT s.start, s.stop, s.name, avg(bpm), max(bpm) FROM (SELECT * FROM session ORDER BY start DESC LIMIT 200) s " +
            "JOIN sample ON t BETWEEN s.start AND s.stop GROUP BY s.start ORDER BY s.start DESC") {
        Session(it.getLong(0), it.getLong(1), it.getString(2), Math.round(it.getDouble(3)).toInt(), it.getInt(4))
    }

    fun samples(from: Long, to: Long): List<Sample> =
        readableDatabase.rows("SELECT t, bpm FROM sample WHERE t BETWEEN ? AND ? ORDER BY t", from, to) { Sample(it.getLong(0), it.getInt(1)) }

    fun markers(from: Long, to: Long): List<Pair<Long, String>> =
        readableDatabase.rows("SELECT t, label FROM marker WHERE t BETWEEN ? AND ? ORDER BY t", from, to) { it.getLong(0) to it.getString(1) }

    private fun <T> tx(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            return block(db).also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    // Numbers go into the text because rawQuery binds strings, which SQLite compares differently in some expressions.
    private fun <T> SQLiteDatabase.rows(sql: String, vararg args: Long, read: (Cursor) -> T): List<T> =
        rawQuery(args.fold(sql) { s, a -> s.replaceFirst("?", "$a") }, null).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    private fun values(vararg pairs: Pair<String, Any>) = ContentValues().apply {
        for ((k, v) in pairs) when (v) { is Long -> put(k, v); is Int -> put(k, v); else -> put(k, v.toString()) }
    }
}
