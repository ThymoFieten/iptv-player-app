package app.iptvcast

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.text.DateFormat
import java.util.Date

class App : Application() {
    /** Belongs to the app and not to its window, so that the TV controls still work after the window is swiped away. */
    val model by lazy { AppModel(this) }
    val updater by lazy { Updater(this) }

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        Handover.takeOver(this)
    }
}

/** Remembers why the app closed, for the playback report. */
object CrashLog {
    private fun file(context: Context) = File(context.filesDir, "last-crash.txt")

    fun install(context: Context) {
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                file(context).writeText(describe(thread, error))
            } finally {
                next?.uncaughtException(thread, error)
            }
        }
    }

    /** Leaves out the error messages, because those can hold an address with the password in it. */
    fun describe(thread: Thread, error: Throwable): String = buildString {
        appendLine("${DateFormat.getDateTimeInstance().format(Date())}, version ${BuildConfig.VERSION_NAME}, thread ${thread.name}")
        generateSequence(error) { it.cause }.take(4).forEach { cause ->
            appendLine(cause.javaClass.name)
            cause.stackTrace.take(12).forEach { appendLine("  $it") }
        }
    }

    /** The start of the last crash, if it was in the past week. */
    fun recent(context: Context): String? =
        file(context).takeIf { it.exists() && System.currentTimeMillis() - it.lastModified() < 7 * 86_400_000L }?.useLines { lines -> lines.take(8).joinToString("\n") }

    fun read(context: Context): String = buildString {
        file(context).takeIf { it.exists() }?.let { append(it.readText()) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val exits = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 5)
            val installed = context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime
            for (exit in exits) {
                if (exit.timestamp < installed) continue // Android can still list an earlier app that had the same number.
                val reason = when (exit.reason) {
                    ApplicationExitInfo.REASON_CRASH -> "crash"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash in a system library"
                    ApplicationExitInfo.REASON_ANR -> "froze"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "ended by Android, because the phone ran low on memory"
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "used too much power or memory"
                    ApplicationExitInfo.REASON_SIGNALED -> "ended by Android (signal ${exit.status})"
                    else -> continue // Closed by the user, updated and so on.
                }
                appendLine("${DateFormat.getDateTimeInstance().format(Date(exit.timestamp))}: $reason")
            }
        }
    }
}
