package app.iptvcast

import android.util.Log
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Keeps the lists of the provider on this phone, so that the app can start with them.
 * Fetching them again takes a large provider many seconds. Blocking, so call it off the main thread, except for [has].
 */
class ListStore(private val folder: File) {
    private fun file(section: Section) = File(folder, section.name.lowercase())

    /** Which login the lists belong to. Another provider has other titles behind the same numbers. */
    private fun owner(login: Login): String =
        MessageDigest.getInstance("SHA-256").digest("${Xtream.normalizeServer(login.server)}\n${login.username.trim()}".toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun has(section: Section) = file(section).exists()

    /** How long ago the list was fetched. */
    fun age(section: Section) = System.currentTimeMillis() - file(section).lastModified()

    /** The provider still had the same list. */
    fun touch(section: Section) {
        file(section).setLastModified(System.currentTimeMillis())
    }

    @Synchronized
    fun write(section: Section, login: Login, catalog: Catalog) {
        folder.mkdirs()
        val target = file(section)
        val part = File(folder, "${target.name}.part")
        try {
            DataOutputStream(BufferedOutputStream(part.outputStream(), BUFFER)).use { ListWriter(it).write(owner(login), catalog) }
            if (!part.renameTo(target)) throw IOException("cannot rename")
        } catch (e: IOException) { // A full phone only means a slower start.
            Log.w("ListStore", "Not kept: $e")
            part.delete()
        }
    }

    /** Null if there is no list for this [login], or if it cannot be read. */
    @Suppress("TooGenericExceptionCaught")
    fun read(section: Section, login: Login): Catalog? = try {
        file(section).inputStream().use { ListReader(it).read(owner(login)) }
    } catch (e: Exception) { // A damaged file can lead to anything, and the provider still has the list.
        Log.i("ListStore", "No kept list: $e")
        null
    }

    @Synchronized
    fun clear() {
        folder.listFiles()?.forEach { it.delete() }
    }
}

/** Raise this when the format changes, or what [Traits] makes of a title. */
private const val FORMAT = 1
private const val BUFFER = 1 shl 16
private const val LIVE: Byte = 0
private const val MOVIE: Byte = 1
private const val SHOW: Byte = 2

private class ListWriter(private val out: DataOutputStream) {
    fun write(owner: String, catalog: Catalog) {
        out.writeInt(FORMAT)
        text(owner)
        out.writeInt(catalog.categories.size)
        catalog.categories.forEach { text(it.id); text(it.name) }
        // Groups and file types come back in many titles, so those are kept once.
        val shared = LinkedHashMap<String, Int>()
        catalog.entries.forEach {
            if (it.categoryId !in shared) shared[it.categoryId] = shared.size
            if (it is Video && it.extension !in shared) shared[it.extension] = shared.size
        }
        out.writeInt(shared.size)
        shared.keys.forEach(::text)
        out.writeInt(catalog.entries.size)
        for (entry in catalog.entries) {
            out.writeByte(if (entry is Series) SHOW.toInt() else if ((entry as Video).isLive) LIVE.toInt() else MOVIE.toInt())
            text(if (entry is Series) entry.id else (entry as Video).id)
            text(entry.name)
            text(entry.image.orEmpty()) // An image is never empty.
            out.writeInt(shared.getValue(entry.categoryId))
            if (entry is Video) out.writeInt(shared.getValue(entry.extension))
            out.writeLong(entry.added)
        }
        catalog.traits.write(out)
        out.writeInt(FORMAT) // Shows that the file is complete.
    }

    private fun text(value: String) {
        val bytes = value.toByteArray()
        out.writeInt(bytes.size)
        out.write(bytes)
    }
}

/** Reads what [ListWriter] wrote. DataInputStream would do, but takes a lock for every number. */
class ListReader(private val input: InputStream) {
    private var buffer = ByteArray(BUFFER)
    private var at = 0
    private var end = 0

    fun read(owner: String): Catalog {
        if (int() != FORMAT) throw IOException("another format")
        if (text() != owner) throw IOException("another login")
        val categories = List(int()) { Category(text(), text()) }
        val shared = Array(int()) { text() }
        val count = int()
        val entries = ArrayList<Entry>(count)
        repeat(count) {
            val type = byte()
            val id = text()
            val name = text()
            val image = text().ifEmpty { null }
            val category = shared[int()]
            entries += when (type) {
                SHOW -> Series(id, name, category, image, long())
                LIVE -> Video(Kind.LIVE, id, name, category, image, shared[int()], long())
                MOVIE -> Video(Kind.MOVIE, id, name, category, image, shared[int()], long())
                else -> throw IOException("unknown type $type")
            }
        }
        val traits = Traits.read(this)
        if (int() != FORMAT) throw IOException("not complete")
        return Catalog(categories, entries, traits)
    }

    fun byte(): Byte {
        need(1)
        return buffer[at++]
    }

    fun int(): Int {
        need(4)
        val from = at
        at += 4
        return (buffer[from].toInt() shl 24) or (buffer[from + 1].toInt() and 255 shl 16) or (buffer[from + 2].toInt() and 255 shl 8) or (buffer[from + 3].toInt() and 255)
    }

    private fun long() = (int().toLong() shl 32) or (int().toLong() and 0xFFFFFFFFL)

    private fun text(): String {
        val size = int()
        need(size)
        at += size
        return String(buffer, at - size, size, Charsets.UTF_8)
    }

    /** Makes sure that the next [count] bytes are in the buffer. */
    private fun need(count: Int) {
        if (end - at >= count) return
        if (count !in 0..MOST) throw IOException("damaged")
        val old = buffer
        if (count > old.size) buffer = ByteArray(count)
        System.arraycopy(old, at, buffer, 0, end - at)
        end -= at
        at = 0
        while (end < count) {
            val read = input.read(buffer, end, buffer.size - end)
            if (read < 0) throw EOFException()
            end += read
        }
    }

    private companion object {
        /** Longer than any text in a list. Keeps a damaged file from asking for all memory. */
        const val MOST = 1 shl 22
    }
}
