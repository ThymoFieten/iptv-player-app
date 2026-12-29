package app.iptvcast

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** A movie or episode on this phone, or on its way there. */
data class Download(
    val video: Video,
    val state: State = State.WAITING,
    /** 0 while unknown. */
    val total: Long = 0,
    val bytes: Long = 0,
    /** Why it failed, in words for the user. */
    val problem: String? = null,
    /** Watched to the end since it was downloaded. */
    val watched: Boolean = false,
) {
    enum class State { WAITING, LOADING, PAUSED, FAILED, DONE }

    val key get() = video.key
    val fraction get() = if (total > 0) bytes.toFloat() / total else 0f
}

/** What stops a download for good, in words for the user. */
class DownloadProblem(message: String) : IOException(message)

/**
 * Keeps movies and episodes on this phone, one at a time and with the file as the provider has it.
 * The state is for the main thread. [address] gives the address of a video, or null while there is no login.
 */
class Downloads(private val context: Context, private val scope: CoroutineScope, private val address: (Video) -> String?) {
    private val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    /** Android removes this folder together with the app. */
    private val folder = File(context.getExternalFilesDir(null) ?: context.filesDir, "downloads").apply { mkdirs() }

    private val list = mutableStateListOf<Download>()
    val items: List<Download> get() = list

    var wifiOnly by mutableStateOf(prefs.getBoolean("wifi", true))
        private set
    var removeWatched by mutableStateOf(prefs.getBoolean("remove", false))
        private set
    /** Whether Android lets the queue run, which needs the right network. */
    var running by mutableStateOf(false)
        private set
    /** Whether something else uses the only stream of the account. */
    private val held = MutableStateFlow(false)
    var isHeld by mutableStateOf(false)
        private set
    @Volatile private var connection: HttpURLConnection? = null
    @Volatile private var current: String? = null
    @Volatile private var received = 0L
    @Volatile private var stop = false
    private val turn = Mutex()

    init {
        list += read(prefs.getString("list", "").orEmpty()).map {
            when {
                it.state != Download.State.DONE -> it.copy(state = if (it.state == Download.State.LOADING) Download.State.WAITING else it.state, bytes = part(it.video).length())
                target(it.video).exists() -> it
                else -> it.copy(state = Download.State.FAILED, bytes = 0, problem = "The file is gone. Download it again.")
            }
        }
    }

    private fun name(video: Video) = video.key.replace(':', '-')
    private fun target(video: Video) = File(folder, "${name(video)}.${video.extension}")
    private fun part(video: Video) = File(folder, "${name(video)}.part")
    private fun cover(video: Video) = File(folder, "${name(video)}.cover")

    fun of(video: Video): Download? = list.firstOrNull { it.key == video.key }

    /** The downloaded file, if it is complete. */
    fun file(video: Video): File? = of(video)?.takeIf { it.state == Download.State.DONE }?.let { target(it.video) }?.takeIf { it.exists() }

    /** The picture of a video, also without internet. */
    fun picture(video: Video): String? = cover(video).takeIf { it.exists() }?.path ?: video.image

    val usedBytes get() = list.sumOf { if (it.state == Download.State.DONE) it.total else it.bytes }
    val freeBytes get() = folder.usableSpace

    /** Whether there is room for this many bytes, with some left for the rest of the phone. */
    fun fits(bytes: Long) = bytes <= freeBytes - RESERVE_BYTES

    val isLoading get() = connection != null

    /** The other episodes of the same show that are here, in order. */
    fun around(video: Video): List<Video> {
        val show = video.episode?.show?.key ?: return listOf(video)
        return list.filter { it.state == Download.State.DONE }.map { it.video }.filter { it.episode?.show?.key == show }
            .sortedWith(compareBy({ it.episode!!.season.toIntOrNull() ?: 0 }, { it.episode!!.number.toIntOrNull() ?: 0 }))
    }

    fun add(video: Video) {
        if (of(video) != null) return resume(video)
        list += Download(video)
        save()
        schedule()
        scope.launch(Dispatchers.IO) { saveCover(video) }
    }

    fun resume(video: Video) {
        change(video.key) { if (it.state == Download.State.PAUSED || it.state == Download.State.FAILED) it.copy(state = Download.State.WAITING, problem = null) else it }
        schedule()
    }

    fun pause(video: Video) {
        change(video.key) { if (it.state == Download.State.DONE) it else it.copy(state = Download.State.PAUSED) }
        hangUp(video.key)
    }

    fun remove(video: Video) {
        val known = of(video)?.video ?: return
        list.removeAll { it.key == video.key }
        save()
        hangUp(video.key)
        // The one that is loading cleans up after itself, once it let go of the file.
        if (current != video.key) scope.launch(Dispatchers.IO) { delete(known) }
    }

    private fun delete(video: Video) = listOf(target(video), part(video), cover(video)).forEach { it.delete() }

    fun changeWifiOnly(on: Boolean) {
        wifiOnly = on
        prefs.edit { putBoolean("wifi", on) }
        if (queued() != null) schedule(again = true)
    }

    fun changeRemoveWatched(on: Boolean) {
        removeWatched = on
        prefs.edit { putBoolean("remove", on) }
    }

    fun markWatched(video: Video) = change(video.key) { if (it.state == Download.State.DONE) it.copy(watched = true) else it }

    /** Frees the space of what was watched, except for what is still [playing]. */
    fun tidy(playing: Set<String>) {
        if (removeWatched) list.filter { it.watched && it.key !in playing }.forEach { remove(it.video) }
    }

    /** Lets go of the provider's stream while something plays, and goes on afterwards. */
    fun hold(on: Boolean) {
        if (held.value == on) return
        held.value = on
        isHeld = on
        if (on) hangUp(current)
    }

    private fun hangUp(key: String?) {
        if (key == null || key != current) return
        stop = true
        val open = connection ?: return
        scope.launch(Dispatchers.IO) { open.disconnect() }
    }

    /** Android takes the network away. */
    fun interrupt() = hangUp(current)

    private fun queued() = list.firstOrNull { it.state == Download.State.WAITING || it.state == Download.State.LOADING }

    /** Asks Android to run the queue, now or once the right network is there. The app has to be on screen. */
    fun schedule(again: Boolean = false) {
        if (queued() == null || (running && !again)) return
        val job = JobInfo.Builder(DownloadService.JOB, ComponentName(context, DownloadService::class.java))
            .setRequiredNetworkType(if (wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
        // Older versions of Android stop the job after some minutes and start it again later. The file then goes on where it was.
        if (Build.VERSION.SDK_INT >= 34) job.setUserInitiated(true)
        try {
            context.getSystemService(JobScheduler::class.java).schedule(job.build())
        } catch (e: IllegalStateException) {
            Log.w("Downloads", "not scheduled", e)
        }
    }

    /** Works through the queue. Cancelling it keeps what is there. */
    suspend fun run(onProgress: (Download) -> Unit = {}) = turn.withLock {
        running = true
        try {
            while (true) {
                val item = queued() ?: break
                if (held.value) {
                    onProgress(item)
                    held.first { !it }
                    delay(PAUSE_MS) // Gives the provider time to notice that the other stream stopped.
                    continue
                }
                load(item, onProgress)
            }
        } finally {
            running = false
        }
    }

    private suspend fun load(item: Download, onProgress: (Download) -> Unit) = coroutineScope {
        val video = item.video
        fun wanted() = !held.value && of(video)?.state == Download.State.LOADING
        change(video.key) { it.copy(state = Download.State.LOADING) }
        current = video.key
        received = part(video).length()
        val ticker = launch {
            while (true) {
                change(video.key, keep = false) { it.copy(bytes = received) }
                of(video)?.let(onProgress)
                delay(500)
            }
        }
        var failures = 0
        try {
            while (wanted()) {
                val before = received
                stop = false
                val url = address(video)
                try {
                    if (url == null) throw IOException("no login yet")
                    withContext(Dispatchers.IO) { fetch(url, video) }
                    change(video.key) { it.copy(state = Download.State.DONE, bytes = received, total = received) }
                    break
                } catch (e: DownloadProblem) {
                    if (wanted()) change(video.key) { it.copy(state = Download.State.FAILED, problem = e.message) }
                    break
                } catch (_: IOException) {
                    if (!wanted()) break
                    failures = if (received > before) 1 else failures + 1
                    if (failures > MAX_FAILURES) {
                        change(video.key) { it.copy(state = Download.State.FAILED, problem = "The provider stopped sending. Try again later.") }
                        break
                    }
                    delay(PAUSE_MS shl failures)
                }
            }
        } finally {
            ticker.cancel()
            current = null
            if (of(video) == null) {
                withContext(NonCancellable + Dispatchers.IO) { delete(video) }
            } else {
                change(video.key) { if (it.state == Download.State.LOADING) it.copy(state = Download.State.WAITING, bytes = received) else it }
            }
        }
    }

    /** Loads the rest of a file. Blocks, and stops with an [IOException] once the connection is closed from elsewhere. */
    private suspend fun fetch(url: String, video: Video) {
        val part = part(video)
        val context = currentCoroutineContext()
        val known = withContext(Dispatchers.Main) { of(video)?.total ?: 0 }
        var from = part.length()
        // Everything was there already, but the app ended before it could say so.
        if (known > 0 && from == known) return finish(video)
        val opened = open(url, from)
        connection = opened
        try {
            val code = opened.responseCode
            when {
                code == 416 -> {
                    part.delete()
                    received = 0
                    throw IOException("the rest does not exist")
                }
                code == 404 || code == 410 -> throw DownloadProblem("The provider does not have this video any more.")
                code != 200 && code != 206 -> throw IOException("HTTP $code")
            }
            if (opened.contentType.orEmpty().let { it.startsWith("text/") || "json" in it || "mpegurl" in it.lowercase() }) throw DownloadProblem("The provider did not send a video file.")
            if (code == 200) from = 0 // It cannot continue halfway, so it starts again.
            val total = opened.contentLengthLong.let { if (it >= 0) from + it else 0 }
            if (from > 0 && known > 0 && total != known) {
                part.delete()
                received = 0
                throw IOException("the file changed")
            }
            if (!fits(total - from)) throw DownloadProblem("Not enough space. This needs ${fileSize(total - from)} more, and ${fileSize(freeBytes)} is free.")
            withContext(Dispatchers.Main) { change(video.key) { it.copy(total = total) } }
            received = from
            opened.inputStream.use { input ->
                FileOutputStream(part, from > 0).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var checked = received
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (stop || !context.isActive) throw IOException("stopped")
                        output.write(buffer, 0, count)
                        received += count
                        if (received - checked > CHECK_BYTES) {
                            checked = received
                            if (!fits(0)) throw DownloadProblem("The phone is almost full. ${fileSize(freeBytes)} is free.")
                        }
                    }
                }
            }
            if (total > 0 && received < total || received == 0L) throw IOException("ended early")
        } finally {
            connection = null
            opened.disconnect()
        }
        finish(video)
    }

    private fun finish(video: Video) {
        if (!part(video).renameTo(target(video))) throw IOException("could not rename")
    }

    /** The size of a video in bytes, or null if the provider does not tell. This uses the stream of the account for a moment. */
    suspend fun size(video: Video): Long? {
        val url = address(video) ?: return null
        if (held.value || isLoading) return null
        return withContext(Dispatchers.IO) {
            try {
                val opened = open(url, 0, "bytes=0-0")
                try {
                    when (opened.responseCode) {
                        206 -> opened.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull()
                        200 -> opened.contentLengthLong.takeIf { it > 0 }
                        else -> null
                    }
                } finally {
                    opened.disconnect()
                }
            } catch (_: IOException) {
                null
            }
        }
    }

    /** HttpURLConnection does not follow redirects between http and https by itself. */
    private fun open(address: String, from: Long, range: String? = if (from > 0) "bytes=$from-" else null): HttpURLConnection {
        var url = URL(address)
        repeat(6) {
            val opened = url.openConnection() as HttpURLConnection
            opened.connectTimeout = 15_000
            opened.readTimeout = 30_000
            opened.instanceFollowRedirects = false
            // Otherwise the size would be that of a zipped answer, or missing.
            opened.setRequestProperty("Accept-Encoding", "identity")
            if (range != null) opened.setRequestProperty("Range", range)
            if (opened.responseCode !in 300..399) return opened
            val next = opened.getHeaderField("Location")
            opened.disconnect()
            url = URL(url, next ?: throw IOException("broken redirect"))
        }
        throw IOException("too many redirects")
    }

    private fun saveCover(video: Video) {
        val image = video.image?.takeIf { it.startsWith("http") } ?: return
        try {
            val opened = open(image, 0)
            try {
                val data = if (opened.responseCode == 200) opened.inputStream.use { it.readBytes() } else return
                cover(video).writeBytes(data)
            } finally {
                opened.disconnect()
            }
        } catch (_: IOException) {
            // Only a picture.
        }
    }

    private fun change(key: String, keep: Boolean = true, change: (Download) -> Download) {
        val index = list.indexOfFirst { it.key == key }
        if (index < 0) return
        val before = list[index]
        val after = change(before)
        if (after == before) return
        list[index] = after
        if (keep) save()
    }

    private fun save() = prefs.edit {
        putString("list", JSONArray(list.map {
            JSONObject().put("video", it.video.toJson()).put("state", it.state.name).put("total", it.total).put("bytes", it.bytes)
                .put("problem", it.problem).put("watched", it.watched)
        }).toString())
    }

    private fun read(text: String): List<Download> = try {
        val json = JSONArray(text)
        (0 until json.length()).map(json::getJSONObject).map {
            Download(
                videoFromJson(it.getJSONObject("video")), Download.State.valueOf(it.getString("state")), it.getLong("total"), it.getLong("bytes"),
                it.optString("problem").ifEmpty { null }, it.getBoolean("watched"),
            )
        }
    } catch (_: JSONException) {
        emptyList()
    }

    private companion object {
        const val RESERVE_BYTES = 1_000_000_000L
        const val CHECK_BYTES = 50_000_000L
        const val PAUSE_MS = 2_500L
        const val MAX_FAILURES = 5
    }
}

/** Whether using the internet now may cost money, or there is none. */
fun isMetered(context: Context) = context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered

fun fileSize(bytes: Long): String = when {
    bytes >= 999_500_000 -> "%.1f GB".format(Locale.ROOT, bytes / 1e9)
    bytes >= 999_500 -> "%.0f MB".format(Locale.ROOT, bytes / 1e6)
    else -> "less than 1 MB"
}
