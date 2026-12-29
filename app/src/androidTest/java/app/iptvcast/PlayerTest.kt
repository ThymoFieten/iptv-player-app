package app.iptvcast

import android.app.NotificationManager
import android.content.Intent
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Shows the TV controls on a real Android. */
@RunWith(AndroidJUnit4::class)
class PlayerTest {
    private val tools = InstrumentationRegistry.getInstrumentation()
    private val app = tools.targetContext.applicationContext

    @Test
    fun showsThePlayer() {
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) // Not startActivitySync: a slow emulator misses its deadline.
        Thread.sleep(40_000)
        val controls = TvControls("Test Show", "Season 1, episode 1, on TV", null, false, false, 60_000, 1_200_000, false, true, 0.5, true)
        tools.runOnMainSync { TvService.show(app, controls) }
        Thread.sleep(20_000)
        var status = ""
        tools.runOnMainSync { status = TvService.status(app) }
        Log.i("PlayerTest", status)
        val shown = app.getSystemService(NotificationManager::class.java).activeNotifications.map { it.notification.category }
        Log.i("PlayerTest", "$shown")
        tools.runOnMainSync { TvService.show(app, controls.copy(paused = true, positionMs = 90_000)) }
        Thread.sleep(60_000) // Time to look at it with adb.
        tools.runOnMainSync { TvService.stop(app) }
        assertEquals(1, shown.size)
    }
}
