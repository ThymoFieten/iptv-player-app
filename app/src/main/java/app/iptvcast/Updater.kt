package app.iptvcast

import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** A version that can be downloaded, as `latest.json` on the download page describes it. */
data class Release(val code: Int, val name: String, val apk: String, val sha256: String) {
    companion object {
        /** [source] is the address of the text, because `apk` may be relative to it. */
        fun read(text: String, source: String): Release = try {
            val json = JSONObject(text)
            Release(json.getInt("code"), json.getString("name"), URL(URL(source), json.getString("apk")).toString(), json.getString("sha256").lowercase())
        } catch (e: JSONException) {
            throw IOException("No version in the answer", e)
        }
    }
}

/**
 * Gets newer versions of this app from its download page and installs them over this one.
 * Android refuses a file that is not signed with the key of this version. The state is for the main thread.
 */
class Updater(private val context: Context, private val source: String = BuildConfig.UPDATE_SOURCE, private val current: Int = BuildConfig.VERSION_CODE) {
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val scope: CoroutineScope = MainScope()
    private val folder = File(context.cacheDir, "update")
    private val turn = Mutex()

    /** A version newer than this one. */
    var offer by mutableStateOf<Release?>(null)
        private set
    /** From 0 to 1 while the file comes in after a tap. */
    var progress by mutableStateOf<Float?>(null)
        private set
    /** What there is to tell, in words for the user. */
    var message by mutableStateOf<String?>(null)
        private set
    /** Whether someone looks at the app. */
    var visible = false
        private set
    /** Whether an update now would stop something, such as the TV. */
    var inUse: () -> Boolean = { false }

    /** The app under its first name only hands over what it remembers. */
    private val retired = context.packageName == Handover.FIRST_NAME

    fun onVisible() {
        visible = true
        if (retired) return check()
        schedule()
        if (System.currentTimeMillis() - prefs.getLong("checked", 0) > CHECK_EVERY_MS || prefs.getInt("offered", 0) > current) scope.launch { runCatchingIo { look() } }
    }

    fun onHidden() {
        visible = false
    }

    /** Lets Android look for updates once a day, also when nobody opens the app. */
    private fun schedule() {
        val jobs = context.getSystemService(JobScheduler::class.java)
        if (jobs.getPendingJob(UpdateService.JOB) != null) return
        jobs.schedule(
            JobInfo.Builder(UpdateService.JOB, ComponentName(context, UpdateService::class.java))
                .setPeriodic(24 * 3_600_000L).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setPersisted(true).build(),
        )
    }

    private suspend fun look(): Release? {
        val latest = withContext(Dispatchers.IO) { Release.read(connect(source).use { it.inputStream.bufferedReader().readText() }, source) }
        prefs.edit { putLong("checked", System.currentTimeMillis()).putInt("offered", latest.code) }
        offer = latest.takeIf { it.code > current }
        return offer
    }

    /** After a tap on "Check for updates". */
    fun check() {
        if (retired) {
            message = "This app is now called IPTV Player. Install that one, open it once, and then remove this app."
            return
        }
        message = "Looking for a new version…"
        scope.launch {
            message = if (!runCatchingIo { look() }) "Could not reach the download page. Try again later." else if (offer == null) "You have the newest version, ${BuildConfig.VERSION_NAME}." else null
        }
    }

    fun dismiss() {
        message = null
    }

    /** After a tap on "Update". Android first wants to know that this app may install apps, once. */
    fun update() {
        val release = offer ?: return
        if (progress != null) return
        if (inUse()) {
            message = "Stop what is playing or downloading first."
            return
        }
        if (!context.packageManager.canRequestPackageInstalls()) {
            message = "Allow ${context.getString(R.string.app_name)} to install apps, go back, and tap Update again."
            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        message = null
        progress = 0f
        scope.launch {
            val installing = runCatchingIo { turn.withLock { install(fetch(release)) } }
            progress = null
            message = if (installing) "Installing. The app closes for a moment." else "The update did not download. Try again later."
        }
    }

    /** Without anyone there. Returns whether it has to be tried again soon. */
    suspend fun updateQuietly(): Boolean {
        var again = false
        val worked = runCatchingIo {
            val release = look() ?: return@runCatchingIo
            // Older versions of Android always ask, and without the permission every version does.
            if (Build.VERSION.SDK_INT < 31 || !context.packageManager.canRequestPackageInstalls()) return@runCatchingIo
            turn.withLock {
                val file = fetch(release)
                if (visible || inUse()) again = true else install(file)
            }
        }
        return again || !worked
    }

    private suspend fun runCatchingIo(block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: IOException) {
        Log.w("Updater", "No update", e)
        false
    }

    private fun connect(address: String): HttpURLConnection = (URL(address).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 15_000
        useCaches = false
        if (responseCode != 200) {
            disconnect()
            throw IOException("HTTP $responseCode")
        }
    }

    private inline fun <T> HttpURLConnection.use(block: (HttpURLConnection) -> T): T = try {
        block(this)
    } finally {
        disconnect()
    }

    /** The complete and checked file of [release], downloaded if it is not here yet. */
    internal suspend fun fetch(release: Release): File = withContext(Dispatchers.IO) {
        val file = File(folder, "${release.sha256.filter(Char::isLetterOrDigit)}.apk")
        if (file.exists() && sha256(file) == release.sha256) return@withContext file
        folder.deleteRecursively()
        folder.mkdirs()
        val part = File(folder, "part")
        connect(release.apk).use { connection ->
            val total = connection.contentLengthLong
            var done = 0L
            connection.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        done += count
                        if (total > 0) withContext(Dispatchers.Main) { if (progress != null) progress = done.toFloat() / total }
                    }
                }
            }
        }
        if (sha256(part) != release.sha256) {
            part.delete()
            throw IOException("The file is damaged")
        }
        if (!part.renameTo(file)) throw IOException("No room for the file")
        file
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun install(file: File) = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(file.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        for (old in installer.mySessions) {
            val _ = runCatching { installer.abandonSession(old.sessionId) }
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("app", 0, file.length()).use { output ->
                file.inputStream().use { it.copyTo(output) }
                session.fsync(output)
            }
            // Android adds the result to this intent, so it has to be mutable.
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            session.commit(PendingIntent.getBroadcast(context, 2, Intent(context, UpdateReceiver::class.java), flags).intentSender)
        }
    }

    /** What Android says about the installation. A success is not among it, because that ends this app. */
    internal fun onResult(intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        Log.i("Updater", "Installing: $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                message = null
                val question = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                // Without anyone there, the offer waits until the app is opened.
                if (visible && question != null) context.startActivity(question.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> message = null
            PackageInstaller.STATUS_FAILURE_STORAGE -> message = "There is not enough room on this phone for the update."
            else -> message = "Android did not install the update (reason $status)."
        }
    }

    companion object {
        private const val CHECK_EVERY_MS = 6 * 3_600_000L
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = (context.applicationContext as App).updater.onResult(intent)
}

/** Android runs this once a day on Wi-Fi. */
class UpdateService : JobService() {
    private val scope = MainScope()
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = scope.launch {
            val again = (application as App).updater.updateQuietly()
            jobFinished(params, again)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }

    override fun onDestroy() = scope.cancel()

    companion object {
        const val JOB = 2
    }
}

/** Offers a new version above the tabs. */
@Composable
fun UpdateBar(updater: Updater) {
    val offer = updater.offer
    val progress = updater.progress
    val message = updater.message
    if (offer == null && message == null) return
    Surface(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp), RoundedCornerShape(16.dp), Ink.raised, Ink.text) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Column(Modifier.weight(1f), Arrangement.spacedBy(6.dp)) {
                Text(message ?: if (progress != null) "Downloading version ${offer?.name}" else "Version ${offer?.name} is ready", style = Type.name)
                if (progress != null) Progress(progress)
            }
            when {
                progress != null -> Unit
                offer != null -> TextButton(updater::update) { Text("Update", color = Ink.text, style = Type.label) }
                else -> TextButton(updater::dismiss) { Text("OK", color = Ink.text, style = Type.label) }
            }
        }
    }
}
