package app.iptvcast

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ListStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val login = Login("http://a.example:80/", "demo", "secret")

    private fun catalog(count: Int): Catalog {
        val traits = Traits.Builder()
        val entries = (1..count).map {
            val name = "NL ┃ Amélie 🎬 $it" + "x".repeat(it % 50)
            traits.add(name, "Drama, Crime", "Someone $it", null, "7.$it", "2020")
            if (it % 3 == 0) Series("$it", name, "2", null, 1_700_000_000L + it)
            else Video(Kind.MOVIE, "$it", name, "${it % 2}", "http://img.example/$it.jpg", "mkv", 5_000_000_000L)
        }
        return Catalog(listOf(Category("1", "Drama"), Category("2", "Overig é")), entries, traits.build())
    }

    @Test
    fun keepsAListWithEverythingInIt() {
        val store = ListStore(File(folder.root, "lists"))
        val list = catalog(5_000) // More than fits in one read.
        assertFalse(store.has(Section.MOVIES))
        store.write(Section.MOVIES, login, list)
        val read = store.read(Section.MOVIES, login.copy(server = "a.example:80", password = "changed"))!!
        assertEquals(list.categories, read.categories)
        assertEquals(list.entries, read.entries)
        assertEquals(list.traits.summary(), read.traits.summary())
        for (index in list.entries.indices) {
            val places = list.traits.from(index) until list.traits.until(index)
            assertEquals(places, read.traits.from(index) until read.traits.until(index))
            assertTrue(places.all { list.traits.id(it) == read.traits.id(it) })
            assertEquals(list.traits.rating(index), read.traits.rating(index))
            assertEquals(list.traits.year(index), read.traits.year(index))
        }
        assertFalse("no password or address in the file", String(File(folder.root, "lists/movies").readBytes(), Charsets.ISO_8859_1).let { "secret" in it || "a.example" in it })
        store.clear()
        assertFalse(store.has(Section.MOVIES))
    }

    @Test
    fun refusesOtherLoginsAndDamagedFiles() {
        val store = ListStore(File(folder.root, "lists"))
        assertNull(store.read(Section.MOVIES, login))
        store.write(Section.MOVIES, login, catalog(200))
        assertNull(store.read(Section.MOVIES, login.copy(username = "other")))
        assertNull(store.read(Section.MOVIES, login.copy(server = "http://b.example")))
        val file = File(folder.root, "lists/movies")
        val good = file.readBytes()
        file.writeBytes(good.copyOf(good.size - 3))
        assertNull(store.read(Section.MOVIES, login))
        val random = Random(1)
        repeat(300) {
            // Whatever comes out, it must not close the app.
            file.writeBytes(good.copyOf().also { bytes -> bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() })
            store.read(Section.MOVIES, login)
        }
    }

    @Test
    fun findsTheSameAsLookingAtEveryName() {
        val random = Random(2)
        val letters = "aAbBéÉ İiıß1 -┃ΣσςK"
        fun text(most: Int) = String(CharArray(random.nextInt(most)) { letters[random.nextInt(letters.length)] })
        // Long enough to cross the borders between the steps.
        val entries = (1..40_000).map { Video(Kind.MOVIE, "$it", text(20), "", null) }
        val names = Names(entries)
        repeat(400) { round ->
            val words = List(1 + round % 3) { text(5).replace(" ", "") }.filter { it.isNotEmpty() }
            if (words.isEmpty()) return@repeat
            val most = if (round % 2 == 0) 40 else Int.MAX_VALUE
            val expected = entries.filter { entry -> words.all { entry.name.contains(it, ignoreCase = true) } }.take(most)
            assertEquals("$words", expected.map { it.id }, names.find(words, most).map { (it as Video).id })
        }
        assertEquals(emptyList<Entry>(), Names(emptyList()).find(listOf("a"), 40))
    }
}
