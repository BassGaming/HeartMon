package heartmon

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

private const val RELEASE = "https://github.com/BassGaming/HeartMon/releases/latest/download/"
private const val ACTION = "heartmon.INSTALL_RESULT"

data class Version(val code: Long, val name: String)

/** Reads "2 1.1"; null when it is anything else. */
fun parseVersion(text: String): Version? {
    val parts = text.trim().split(' ')
    return if (parts.size == 2) parts[0].toLongOrNull()?.let { Version(it, parts[1].take(20)) } else null
}

/**
 * Installs new versions from this project's GitHub releases.
 * Android rejects any file that is not signed with the key of the installed app, so no extra check is needed here.
 */
class Updater(private val context: Context, private val file: String) {
    val installed: Version = context.packageManager.getPackageInfo(context.packageName, 0).let { Version(it.longVersionCode, it.versionName.orEmpty()) }

    /** Blocking. The newer version, or null when this one is current. */
    fun newer(): Version? = open("version.txt").run {
        try { parseVersion(inputStream.use { String(it.readNBytesCompat(100)) }) } finally { disconnect() }
    }?.takeIf { it.code > installed.code }

    /** Blocking. Returns what the user has to do or what went wrong, or null once Android has taken over. */
    fun install(failed: (String) -> Unit): String? {
        if (!context.packageManager.canRequestPackageInstalls()) return try {
            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "Allow installs for HeartMon, then try again"
        } catch (e: ActivityNotFoundException) {
            "Installs are blocked. Allow them once with adb, see the README."
        }
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        var id = -1
        return try {
            id = installer.createSession(params)
            installer.openSession(id).use { session ->
                val from = open(file)
                try {
                    from.inputStream.use { input -> session.openWrite("app", 0, from.contentLengthLong).use { out -> input.copyTo(out); session.fsync(out) } }
                } finally {
                    from.disconnect()
                }
                session.commit(result(failed))
            }
            null
        } catch (e: IOException) {
            if (id != -1) installer.abandonSession(id)
            "Download failed. Check the connection and try again."
        }
    }

    /** On success Android closes the app, so only the question to the user and failures arrive here. */
    private fun result(failed: (String) -> Unit): android.content.IntentSender {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    return
                }
                context.unregisterReceiver(this)
                failed("Update failed: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown reason"}")
            }
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, IntentFilter(ACTION), Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(receiver, IntentFilter(ACTION))
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, 0, Intent(ACTION).setPackage(context.packageName), mutable or PendingIntent.FLAG_UPDATE_CURRENT).intentSender
    }

    private fun open(name: String) = (URL(RELEASE + name).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
        useCaches = false
        if (responseCode != 200) { disconnect(); throw IOException("HTTP $responseCode") }
    }

    // InputStream.readNBytes needs Android 13.
    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val buf = ByteArray(max)
        var n = 0
        while (n < max) { val r = read(buf, n, max - n); if (r < 0) break; n += r }
        return buf.copyOf(n)
    }
}
