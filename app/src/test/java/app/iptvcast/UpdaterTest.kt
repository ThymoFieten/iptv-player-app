package app.iptvcast

import android.app.Application
import android.app.job.JobScheduler
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class UpdaterTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val apk = ByteArray(300_000) { (it * 7).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
    private var latest = ""
    private var downloads = 0
    private val source get() = "http://127.0.0.1:${server.address.port}/main/latest.json"

    @Before
    fun start() {
        server.createContext("/main/latest.json") { it.sendResponseHeaders(if (latest.isEmpty()) 404 else 200, 0); it.responseBody.write(latest.toByteArray()); it.close() }
        server.createContext("/main/app.apk") { downloads++; it.sendResponseHeaders(200, apk.size.toLong()); it.responseBody.write(apk); it.close() }
        server.start()
    }

    @After
    fun stop() = server.stop(0)

    private fun release(code: Int, sha256: String = sha) = """{"code":$code,"name":"0.$code","apk":"app.apk","sha256":"$sha256"}"""

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> await(block: suspend () -> T): T {
        val work = CoroutineScope(Dispatchers.Main).async { runCatching { block() } }
        val until = System.currentTimeMillis() + 10_000
        while (!work.isCompleted && System.currentTimeMillis() < until) { ShadowLooper.idleMainLooper(); Thread.sleep(5) }
        return work.getCompleted().getOrThrow()
    }

    private fun waitFor(what: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!what() && System.currentTimeMillis() < until) { ShadowLooper.idleMainLooper(); Thread.sleep(5) }
        assertTrue(what())
    }

    private fun sessions() = app.packageManager.packageInstaller.mySessions.size

    @Test
    fun offersOnlyNewerVersions() {
        latest = release(20)
        val same = Updater(app, source, 20)
        same.check()
        waitFor { same.message.orEmpty().startsWith("You have the newest") }
        assertNull(same.offer)
        val older = Updater(app, source, 19)
        older.check()
        waitFor { older.offer != null }
        assertEquals(source.replace("latest.json", "app.apk"), older.offer!!.apk)
        assertNull(older.message)
    }

    @Test
    fun looksEveryTimeTheAppIsOpened() {
        latest = release(19)
        val updater = Updater(app, source, 19)
        updater.check()
        waitFor { updater.message.orEmpty().startsWith("You have the newest") }
        latest = release(20)
        updater.onVisible()
        waitFor { updater.offer?.code == 20 }
        assertNull("Still says that this is the newest", updater.message)
    }

    @Test
    fun saysWhenThePageCannotBeReached() {
        for (text in listOf("", "<html>")) {
            latest = text
            val updater = Updater(app, source, 19)
            updater.check()
            waitFor { updater.message.orEmpty().startsWith("Could not reach") }
        }
    }

    @Test
    fun checksTheFileAndKeepsIt() {
        val updater = Updater(app, source, 19)
        val good = Release.read(release(20), source)
        assertArrayEquals(apk, await { updater.fetch(good) }.readBytes())
        await { updater.fetch(good) }
        assertEquals(1, downloads)
        assertTrue(runCatching { await { updater.fetch(good.copy(sha256 = "00")) } }.exceptionOrNull() is IOException)
    }

    @Test
    fun installsQuietlyOnlyWhenNobodyIsBusy() {
        latest = release(20)
        val updater = Updater(app, source, 19)
        assertFalse(await { updater.updateQuietly() })
        assertEquals("Not allowed to install", 0, sessions())
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        updater.inUse = { true }
        assertTrue(await { updater.updateQuietly() })
        assertEquals("Something plays", 0, sessions())
        updater.inUse = { false }
        updater.onVisible()
        assertTrue(await { updater.updateQuietly() })
        assertEquals("Someone looks at the app", 0, sessions())
        assertNotNull(app.getSystemService(JobScheduler::class.java).getPendingJob(UpdateService.JOB))
        updater.onHidden()
        assertFalse(await { updater.updateQuietly() })
        assertEquals(1, sessions())
    }

    @Test
    fun asksOnlyWhenTheAppIsOpen() {
        val updater = Updater(app, source, 19)
        val answer = Intent().putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION).putExtra(Intent.EXTRA_INTENT, Intent("question"))
        updater.onResult(answer)
        assertNull(shadowOf(app).nextStartedActivity)
        updater.onVisible()
        updater.onResult(answer)
        assertEquals("question", shadowOf(app).nextStartedActivity.action)
        updater.onResult(Intent().putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_CONFLICT))
        assertTrue(updater.message!!.contains("did not install"))
    }
}
