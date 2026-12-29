package app.iptvcast

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class HandoverTest {
    @Test
    fun keepsEveryKindOfValue() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val login = app.getSharedPreferences("login", Context.MODE_PRIVATE)
        val credits = app.getSharedPreferences("credits", Context.MODE_PRIVATE)
        login.edit(commit = true) { putString("a", "é\"\n"); putBoolean("b", true); putInt("c", 7); putStringSet("d", setOf("x", "y,z")); putFloat("e", 1.5f) }
        credits.edit(commit = true) { putLong("f", 1L shl 50) }
        val before = login.all to credits.all
        val text = Handover.write(app)
        login.edit(commit = true) { clear() }
        credits.edit(commit = true) { clear() }
        assertTrue(login.all.isEmpty())
        Handover.read(app, text)
        assertEquals(before, login.all to credits.all)
    }
}
