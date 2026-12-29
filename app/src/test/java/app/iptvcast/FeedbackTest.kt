package app.iptvcast

import android.app.Application
import android.content.ClipboardManager
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp")
class FeedbackTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    @Test
    fun hidesTheSubscription() {
        val login = Login("http://tv.example.com:8080", "thymo1", "p@ss word")
        val dirty = "IOException http://tv.example.com:8080/movie/thymo1/p@ss word/7.mkv; Failed to connect to TV.example.com/10.1.2.3:8080 as thymo1 p@ss word"
        val clean = Feedback.clean(dirty, login)
        for (secret in listOf("example", "thymo1", "p@ss", "10.1.2.3")) assertFalse(clean, secret in clean.lowercase())
        assertTrue(clean, clean.startsWith("IOException [address]"))
        assertEquals("Nothing saved", Feedback.clean("Nothing saved", Login("", "", "")))
    }

    @Test
    fun fitsInOneDiscordMessage() {
        val text = Feedback.text(true, "x".repeat(5_000), "y".repeat(5_000))
        assertTrue("${text.length}", text.length <= 2_000)
        assertTrue(Feedback.MARK in text)
    }

    @Test
    fun sendsFromTheLoginScreen() {
        compose.onNodeWithText("Report a problem or idea").performScrollTo().performClick()
        compose.onNodeWithText("Copy and open Discord").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Idea").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("What would you like the app to do?")).performTextReplacement("A sleep timer")
        compose.onNodeWithText("Only copy the text").performScrollTo().performClick()
        val copied = app.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
        assertTrue(copied, copied.startsWith("Idea: A sleep timer\n\n${Feedback.MARK}\nApp ${BuildConfig.VERSION_NAME}, "))
        app.getSystemService(ClipboardManager::class.java).clearPrimaryClip()
        for ((kind, channel) in listOf("Idea" to "1587509584040427631", "Problem" to "1587506395786518549")) {
            compose.onNodeWithText(kind).performScrollTo().performClick()
            compose.onNodeWithText("Copy and open Discord").performScrollTo().performClick()
            val opened = shadowOf(compose.activity).nextStartedActivity
            assertEquals("com.discord", opened.`package`)
            assertEquals("https://discord.com/channels/1587506321937408102/$channel", opened.dataString)
            assertTrue(app.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.startsWith("$kind: A sleep timer"))
        }
    }
}
