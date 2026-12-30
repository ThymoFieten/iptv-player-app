package app.iptvcast

import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SmallWindowTest {
    @Test
    fun keepsToTheShapesThatAndroidAllows() {
        assertEquals(1.778f, SmallWindow.ratio(16f / 9).toFloat(), 0.001f)
        // Android refuses anything beyond these, with a crash.
        for (shape in listOf(0.1f, 0.5625f, 1.33f, 2.39f, 2.4f, 2.76f)) assertTrue("$shape", SmallWindow.ratio(shape).toFloat() in 1 / 2.39f..2.39f)
    }

    @Test
    fun findsThePictureBetweenTheBlackBars() {
        assertEquals(Rect(0, 100, 1600, 1000), SmallWindow.pictureIn(Rect(0, 0, 1600, 1100), 16f / 9))
        assertEquals(Rect(200, 0, 1400, 900), SmallWindow.pictureIn(Rect(0, 0, 1600, 900), 4f / 3))
    }

    @Test
    fun tellsAndroidWhatTheButtonDoesAndWhenToFloat() {
        fun params(wanted: Boolean, plays: Boolean) = SmallWindow.params(ApplicationProvider.getApplicationContext(), Floating(wanted, plays, 2.76f, null))
        assertTrue(params(wanted = true, plays = true).isAutoEnterEnabled)
        assertEquals("Pause", params(wanted = true, plays = true).actions.single().title)
        assertFalse(params(wanted = false, plays = false).isAutoEnterEnabled)
        assertEquals("Play", params(wanted = false, plays = false).actions.single().title)
    }
}
