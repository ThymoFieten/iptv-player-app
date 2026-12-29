package app.iptvcast

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobScheduler
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class DownloadsTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val data = ByteArray(3_000_000) { (it * 31 / 7).toByte() }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { executor = Executors.newCachedThreadPool() }
    private val ranges = CopyOnWriteArrayList<String?>()
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var answer: (HttpExchange, Int) -> Unit = { exchange, from -> send(exchange, from, data.size) }
    private val movie = Video(Kind.MOVIE, "7", "Test Movie", "9", null, "mkv")

    private fun send(exchange: HttpExchange, from: Int, until: Int, slow: Boolean = false) {
        if (from > 0) exchange.responseHeaders.add("Content-Range", "bytes $from-${data.size - 1}/${data.size}")
        exchange.sendResponseHeaders(if (from > 0) 206 else 200, (data.size - from).toLong())
        var at = from
        while (at < until) {
            val count = minOf(50_000, until - at)
            exchange.responseBody.write(data, at, count)
            exchange.responseBody.flush()
            at += count
            if (slow) Thread.sleep(50)
        }
        exchange.close()
    }

    @Before
    fun start() {
        server.createContext("/7.mkv") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            ranges += range
            if (range == "bytes=0-0") {
                exchange.responseHeaders.add("Content-Range", "bytes 0-0/${data.size}")
                exchange.sendResponseHeaders(206, 1)
                exchange.responseBody.use { it.write(0) }
            } else {
                try {
                    answer(exchange, range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0)
                } catch (_: java.io.IOException) {
                    exchange.close()
                }
            }
        }
        server.start()
    }

    @After
    fun stop() {
        scope.cancel()
        server.stop(0)
    }

    private fun downloads() = Downloads(app, scope) { "http://127.0.0.1:${server.address.port}/${it.id}.${it.extension}" }

    private fun waitUntil(what: String, check: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!check()) {
            assertTrue("$what took too long", System.nanoTime() < end)
            Thread.sleep(10)
            ShadowLooper.idleMainLooper(200, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    private fun Downloads.state() = of(movie)?.state

    @Test
    fun goesOnWhereTheConnectionBroke() {
        var first = true
        answer = { exchange, from -> if (first) { first = false; send(exchange, from, 1_000_000) } else send(exchange, from, data.size) }
        val downloads = downloads()
        var size: Long? = null
        scope.launch { size = downloads.size(movie) }
        waitUntil("size") { size != null }
        assertEquals(data.size.toLong(), size)

        downloads.add(movie)
        val job = app.getSystemService(JobScheduler::class.java).allPendingJobs.single()
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, job.networkType)
        assertTrue(job.isUserInitiated)
        assertEquals("Waits for Wi-Fi", downloads.of(movie)!!.status(downloads))
        scope.launch { downloads.run() }
        waitUntil("download") { downloads.state() == Download.State.DONE }
        assertArrayEquals(data, downloads.file(movie)!!.readBytes())
        assertEquals(listOf("bytes=0-0", null), ranges.take(2))
        assertEquals("bytes=1000000-", ranges[2])

        // After a restart it is still there. Deleting frees the space.
        val restarted = downloads()
        assertEquals(data.size.toLong(), restarted.usedBytes)
        val file = restarted.file(movie)!!
        restarted.remove(movie)
        waitUntil("delete") { !file.exists() }
        assertTrue(downloads().items.isEmpty())
    }

    @Test
    fun givesTheStreamToWhatPlays() {
        answer = { exchange, from -> send(exchange, from, data.size, slow = true) }
        val downloads = downloads()
        downloads.add(movie)
        scope.launch { downloads.run() }
        waitUntil("start") { (downloads.of(movie)?.bytes ?: 0) > 200_000 }
        assertTrue(downloads.isLoading)
        downloads.hold(true)
        waitUntil("letting go") { !downloads.isLoading }
        waitUntil("waiting") { downloads.of(movie)!!.status(downloads) == "Waits until you stop watching" }
        val requests = ranges.size
        ShadowLooper.idleMainLooper(20, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(requests, ranges.size)
        downloads.hold(false)
        answer = { exchange, from -> send(exchange, from, data.size) }
        waitUntil("the rest") { downloads.state() == Download.State.DONE }
        assertTrue(ranges.last()!!.removePrefix("bytes=").removeSuffix("-").toInt() > 200_000)
        assertArrayEquals(data, downloads.file(movie)!!.readBytes())

        // Watched downloads go away if asked for, but not while they still play.
        downloads.markWatched(movie)
        downloads.tidy(emptySet())
        assertEquals(1, downloads.items.size)
        downloads.changeRemoveWatched(true)
        downloads.tidy(setOf(movie.key))
        assertEquals(1, downloads.items.size)
        downloads.tidy(emptySet())
        assertTrue(downloads.items.isEmpty())
    }

    @Test
    fun pausesAndCancels() {
        answer = { exchange, from -> send(exchange, from, data.size, slow = true) }
        val downloads = downloads()
        downloads.add(movie)
        scope.launch { downloads.run() }
        waitUntil("start") { (downloads.of(movie)?.bytes ?: 0) > 200_000 }
        downloads.pause(movie)
        waitUntil("pause") { !downloads.running }
        assertEquals(Download.State.PAUSED, downloads.state())
        assertTrue(downloads().of(movie)!!.bytes > 200_000)
        downloads.resume(movie)
        scope.launch { downloads.run() }
        waitUntil("start") { downloads.isLoading }
        downloads.remove(movie)
        waitUntil("cancel") { !downloads.running }
        val folder = java.io.File(app.getExternalFilesDir(null), "downloads")
        waitUntil("clean up") { folder.list()!!.isEmpty() }
    }

    @Test
    fun explainsWhatIsWrong() {
        val downloads = downloads()
        fun problem(): String? {
            if (downloads.of(movie) == null) downloads.add(movie) else downloads.resume(movie)
            scope.launch { downloads.run() }
            waitUntil("failure") { downloads.state() == Download.State.FAILED }
            return downloads.of(movie)!!.problem
        }
        answer = { exchange, _ ->
            exchange.responseHeaders.add("Content-Type", "text/html")
            exchange.sendResponseHeaders(200, 0)
            exchange.close()
        }
        assertEquals("The provider did not send a video file.", problem())
        answer = { exchange, _ -> exchange.sendResponseHeaders(404, -1); exchange.close() }
        assertEquals("The provider does not have this video any more.", problem())
        answer = { exchange, _ -> exchange.sendResponseHeaders(200, 900_000_000_000_000); exchange.close() }
        assertTrue(problem()!!.startsWith("Not enough space. This needs 900000.0 GB more"))
        answer = { exchange, _ -> exchange.sendResponseHeaders(403, -1); exchange.close() }
        assertEquals("The provider stopped sending. Try again later.", problem())
        assertFalse(downloads.fits(900_000_000_000_000))
    }

    @Test
    fun ordersTheEpisodesOfAShow() {
        val show = Series("5", "Test Show", "9", null)
        fun episode(id: String, season: String, number: String) = Video(Kind.EPISODE, id, "x", "", null, "mkv", episode = Episode(show, season, number, ""))
        val episodes = listOf(episode("1", "1", "10"), episode("2", "1", "2"), episode("3", "2", "1"))
        val downloads = downloads()
        server.removeContext("/7.mkv")
        server.createContext("/") { send(it, 0, data.size) }
        episodes.forEach(downloads::add)
        scope.launch { downloads.run() }
        waitUntil("downloads") { downloads.items.all { it.state == Download.State.DONE } }
        assertEquals(listOf("2", "1", "3"), downloads.around(episodes[0]).map { it.id })
        assertEquals("1.8 GB", fileSize(1_800_000_000))
        assertEquals("850 MB", fileSize(850_000_000))
        assertEquals("1.0 GB", fileSize(999_900_000))
    }
}
