package app.iptvcast.convert

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * Serves a video file to the Chromecast as HLS from this phone, made while the TV plays it.
 * One thread makes the segments, so the provider sees a single connection.
 */
@OptIn(UnstableApi::class)
class StreamConverter(
    uri: Uri, sources: DataSource.Factory, private val directory: File, languages: Languages = Languages(),
    /** Without this the TV gets the plainest possible stream: no subtitles, and no description of the picture up front. */
    private val withSubtitles: Boolean = true,
    chooseWay: (isUhd: Boolean) -> Way = { Way.DASH },
    /** Sends H.264 as MP4 too, for the TV check. */
    mp4Always: Boolean = false,
) : Closeable {
    private val maker = SegmentMaker(uri, sources, languages, chooseWay, mp4Always)
    private val server = ServerSocket(0)

    // Others in the house could reach this server, so its address cannot be guessed.
    private val token = UUID.randomUUID().toString()

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val ready = HashSet<Int>()
    /** By segment, the text of every language. Kept until the end, because it is small and the TV can ask for it late. */
    private val texts = HashMap<Int, List<String>>()
    /** The start of an MP4 stream. */
    private var header: ByteArray? = null
    private var soundHeader: ByteArray? = null

    /** What the TV asked for first, to see how far it got. */
    private val requests = LinkedHashSet<String>()
    private var wanted = 0
    private var failed = false
    @Volatile private var closed = false

    /** Set when the phone turned out to be unable to convert this video. */
    @Volatile var problem: UnsupportedVideo? = null
        private set

    /** Whether the video is converted to its end, so that the provider sees no connection any more. */
    val complete: Boolean get() = lock.withLock { maker.segmentCount - 1 in ready }

    /** The languages in the file. Known after [start]. */
    val offer: Offer get() = maker.offer!!
    val offerOrNull: Offer? get() = maker.offer

    /** Known after [start]. */
    val isHevc: Boolean get() = maker.isHevc

    /** The parts are MP4. Known after [start]. */
    val isMp4: Boolean get() = maker.picture != null
    val isDash: Boolean get() = isMp4 && (way == Way.DASH || way == Way.DASH_MODEST)
    val isFile: Boolean get() = isMp4 && way == Way.FILE
    val way: Way get() = maker.way
    val castType: String get() = if (isFile) MimeTypes.VIDEO_MP4 else if (isDash) MimeTypes.APPLICATION_MPD else MimeTypes.APPLICATION_M3U8
    val isUhd: Boolean get() = maker.isUhd

    /** For the report: what was sent, and what the TV did with it. */
    fun summary(): String {
        val picture = maker.picture ?: return "ts"
        val asked = synchronized(requests) { requests.take(12).joinToString(" ") }
        return "${way.label}, ${picture.codec} ${picture.width}x${picture.height} ${picture.range ?: "range unknown"}, TV asked for: ${asked.ifEmpty { "nothing" }}"
    }

    /** Reads the start of the file and returns the address for a Chromecast that reaches this phone at [host]. Starts with the part at [fromMs]. Blocks. */
    fun start(host: InetAddress, fromMs: Long = 0): String {
        directory.deleteRecursively()
        directory.mkdirs()
        try {
            maker.open()
        } catch (e: IOException) {
            maker.close()
            server.close()
            throw e
        }
        wanted = maker.boundariesUs.indexOfLast { it <= fromMs * 1_000 }.coerceIn(0, maker.segmentCount - 1)
        thread(name = "converter") { produce() }
        thread(name = "converter-server") { serve() }
        return "http://${host.hostAddress}:${server.localPort}/$token/$firstFile"
    }

    /** Whether the TV gets the subtitles. */
    val hasTexts get() = withSubtitles && !isFile && offer.subtitles.isNotEmpty()

    /** For HEVC the TV has to know in advance what is coming, for example to switch to HDR. */
    private val hasMain get() = hasTexts || isMp4
    private val firstFile get() = if (isFile) "film.mp4" else if (isDash) "film.mpd" else if (hasMain) "main.m3u8" else "index.m3u8"
    private val hasSoundApart get() = isMp4 && !isFile && maker.hasSound

    private val extension get() = if (isMp4) "m4s" else "ts"
    private val version get() = if (isMp4) 7 else 3

    private fun soundFile(index: Int) = File(directory, "a$index.m4s")

    private fun file(index: Int) = File(directory, "$index.$extension")

    private fun produce() {
        var failures = 0
        while (!closed) {
            val index = lock.withLock {
                val next = window().firstOrNull { it !in ready }
                if (next == null) changed.await()
                next
            } ?: continue
            try {
                if (!maker.make(index, file(index), soundFile(index)) { closed || lock.withLock { index !in window() } }) continue
                failures = 0
                val text = if (hasTexts) offer.subtitles.indices.map { maker.subtitles(it, index) } else emptyList()
                lock.withLock {
                    if (header == null) header = maker.header()
                    if (soundHeader == null) soundHeader = maker.soundHeader()
                    ready += index
                    texts[index] = text
                    val old = ready.filter { it < wanted - KEEP_BEHIND || it > wanted + AHEAD }
                    old.forEach {
                        file(it).delete()
                        soundFile(it).delete()
                    }
                    ready -= old.toSet()
                    changed.signalAll()
                }
            } catch (e: Exception) { // The network and the phone's codecs fail in many ways.
                if (closed) break
                problem = e as? UnsupportedVideo
                if (problem != null || ++failures >= MAX_FAILURES) {
                    lock.withLock {
                        failed = true
                        changed.signalAll()
                    }
                    break
                }
                Thread.sleep(2_000)
            }
        }
        maker.close()
        directory.deleteRecursively()
    }

    /** The segments to have ready: from what the TV asked for last to a bit ahead. */
    private fun window() = wanted..minOf(wanted + AHEAD, maker.segmentCount - 1)

    /** The start of the stream depends on what comes out of the converter first. */
    private fun waitForHeader(sound: Boolean): ByteArray? = lock.withLock {
        var waitNs = SEGMENT_TIMEOUT_NS
        while (header == null && !failed && !closed && waitNs > 0) waitNs = changed.awaitNanos(waitNs)
        if (sound) soundHeader else header
    }

    /** Opened here, because an open file stays readable after it is deleted. */
    private fun segment(index: Int, sound: Boolean): FileInputStream? = lock.withLock {
        wanted = index
        changed.signalAll()
        var waitNs = SEGMENT_TIMEOUT_NS
        while (index !in ready && !failed && !closed && waitNs > 0) waitNs = changed.awaitNanos(waitNs)
        if (index in ready) (if (sound) soundFile(index) else file(index)).inputStream() else null
    }

    /** Waits for the subtitles of a segment. They come out of the file together with the picture. */
    private fun text(subtitle: Int, index: Int): String? = lock.withLock {
        // After a jump the TV asks for the picture too. Only if it does not, the subtitles decide what to make.
        var waitNs = TEXT_PATIENCE_NS
        while (index !in texts && index !in window() && !failed && !closed && waitNs > 0) waitNs = changed.awaitNanos(waitNs)
        if (index !in texts && index !in window()) {
            wanted = index
            changed.signalAll()
        }
        waitNs = SEGMENT_TIMEOUT_NS
        while (index !in texts && !failed && !closed && waitNs > 0) waitNs = changed.awaitNanos(waitNs)
        texts[index]?.getOrNull(subtitle)
    }

    /** Ties the picture and the subtitles together. */
    private fun mainPlaylist() = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:$version\n")
        if (hasTexts) offer.subtitles.forEachIndexed { i, choice ->
            val language = if (choice.language.isEmpty()) "" else ",LANGUAGE=\"${choice.language}\""
            // The number makes every name different, as the format demands.
            val name = "${i + 1}. ${choice.name}".replace('"', '\'').replace('\n', ' ')
            append("#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"$name\"$language,DEFAULT=${if (i == offer.subtitle) "YES" else "NO"},URI=\"text$i.m3u8\"\n")
        }
        if (hasSoundApart) append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"sound\",NAME=\"Sound\",DEFAULT=YES,AUTOSELECT=YES,URI=\"sound.m3u8\"\n")
        append("#EXT-X-STREAM-INF:${maker.variant}${if (hasSoundApart) ",AUDIO=\"sound\"" else ""}${if (hasTexts) ",SUBTITLES=\"subs\"" else ""}\nindex.m3u8\n")
    }

    private fun playlist(header: String? = if (isMp4) "init.mp4" else null, segment: (Int) -> String = { "$it.$extension" }) = buildString {
        val lengths = maker.boundariesUs.zipWithNext { start, end -> (end - start) / 1_000_000.0 }
        append("#EXTM3U\n#EXT-X-VERSION:${if (header != null) 7 else 3}\n#EXT-X-PLAYLIST-TYPE:VOD\n")
        append("#EXT-X-TARGETDURATION:${lengths.max().toInt() + 1}\n#EXT-X-MEDIA-SEQUENCE:0\n")
        if (header != null) append("#EXT-X-MAP:URI=\"$header\"\n")
        lengths.forEachIndexed { index, length -> append("#EXTINF:%.6f,\n${segment(index)}\n".format(java.util.Locale.ROOT, length)) }
        append("#EXT-X-ENDLIST\n")
    }

    private fun dash() = buildString {
        fun escaped(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")
        val bounds = maker.boundariesUs.map { it / 1_000 }
        /** The times inside MP4 parts start [offset] later than the film. */
        fun template(files: String, offset: Long) = buildString {
            append("<SegmentTemplate timescale=\"1000\" presentationTimeOffset=\"$offset\" startNumber=\"0\" $files><SegmentTimeline>")
            for ((start, end) in bounds.zipWithNext()) append("<S t=\"${start + offset}\" d=\"${end - start}\"/>")
            append("</SegmentTimeline></SegmentTemplate>")
        }
        val length = "PT%.3fS".format(java.util.Locale.ROOT, bounds.last() / 1_000.0)
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" profiles=\"urn:mpeg:dash:profile:isoff-live:2011\" type=\"static\" ")
        append("mediaPresentationDuration=\"$length\" minBufferTime=\"PT4S\"><Period start=\"PT0S\" duration=\"$length\">\n")
        append("<AdaptationSet contentType=\"video\" mimeType=\"video/mp4\" segmentAlignment=\"true\" startWithSAP=\"1\">")
        val (codec, width, height) = maker.described
        val transfer = when (maker.describedRange) { "PQ" -> 16; "HLG" -> 18; else -> null }
        if (transfer != null) append("<SupplementalProperty schemeIdUri=\"urn:mpeg:mpegB:cicp:TransferCharacteristics\" value=\"$transfer\"/>")
        append(template("initialization=\"init.mp4\" media=\"\$Number$.m4s\"", maker.baseUs / 1_000))
        append("<Representation id=\"v\" bandwidth=\"${if (isHevc) 25_000_000 else 8_000_000}\" codecs=\"$codec\" width=\"$width\" height=\"$height\"/></AdaptationSet>\n")
        if (hasSoundApart) {
            val language = offer.sounds.getOrNull(offer.sound)?.language.orEmpty().ifEmpty { "und" }
            append("<AdaptationSet contentType=\"audio\" mimeType=\"audio/mp4\" lang=\"${escaped(language)}\" segmentAlignment=\"true\">")
            append(template("initialization=\"sound.mp4\" media=\"a\$Number$.m4s\"", maker.baseUs / 1_000))
            append("<Representation id=\"a\" bandwidth=\"192000\" codecs=\"mp4a.40.2\"/></AdaptationSet>\n")
        }
        if (hasTexts) offer.subtitles.forEachIndexed { i, choice ->
            append("<AdaptationSet contentType=\"text\" mimeType=\"text/vtt\" lang=\"${escaped(choice.language.ifEmpty { "und" })}\"><Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"subtitle\"/>")
            append("<Label>${i + 1}. ${escaped(choice.name)}</Label>${template("media=\"text${i}_\$Number$.vtt\"", 0)}<Representation id=\"t$i\" bandwidth=\"1000\"/></AdaptationSet>\n")
        }
        append("</Period></MPD>\n")
    }

    private fun serve() {
        while (!closed) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                break
            }
            thread(name = "converter-request") {
                try {
                    socket.use(::answer)
                } catch (_: Exception) {
                    // The TV hung up, for example to jump to another place.
                }
            }
        }
    }

    private fun answer(socket: Socket) {
        socket.soTimeout = 10_000
        val lines = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1).lineSequence().takeWhile { it.isNotEmpty() }.toList()
        val (method, path) = lines.firstOrNull()?.split(' ')?.takeIf { it.size >= 2 } ?: return
        val name = path.substringBefore('?').removePrefix("/$token/")
        val isSound = hasSoundApart && name.startsWith("a")
        val index = name.removePrefix(if (isSound) "a" else "").removeSuffix(".$extension").toIntOrNull()
        if (name != path && method == "GET") synchronized(requests) { if (requests.size < 12) requests += name }
        when {
            method == "OPTIONS" -> reply(socket, "204 No Content", null, ByteArray(0))
            name == path -> reply(socket, "404 Not Found", null, ByteArray(0))
            name == "film.mpd" && isDash -> reply(socket, "200 OK", "application/dash+xml", dash().toByteArray(), method)
            name == "film.mp4" && isFile -> sendFile(socket, method, lines.firstOrNull { it.startsWith("Range:", ignoreCase = true) })
            name == "sound.m3u8" && hasSoundApart -> reply(socket, "200 OK", "application/x-mpegURL", playlist("sound.mp4") { "a$it.m4s" }.toByteArray(), method)
            name == "index.m3u8" -> reply(socket, "200 OK", "application/x-mpegURL", playlist().toByteArray(), method)
            name == "main.m3u8" && hasMain -> reply(socket, "200 OK", "application/x-mpegURL", mainPlaylist().toByteArray(), method)
            name == "init.mp4" && isMp4 || name == "sound.mp4" && hasSoundApart ->
                waitForHeader(sound = name == "sound.mp4")?.let { reply(socket, "200 OK", "video/mp4", it, method) } ?: reply(socket, "503 Service Unavailable", null, ByteArray(0))
            hasTexts && TEXT_FILE.matches(name) -> {
                val (subtitle, part) = TEXT_FILE.matchEntire(name)!!.destructured
                val number = subtitle.toIntOrNull()?.takeIf { it in offer.subtitles.indices }
                val segment = part.removePrefix("_").toIntOrNull()
                when {
                    number == null -> reply(socket, "404 Not Found", null, ByteArray(0))
                    name.endsWith(".m3u8") -> reply(socket, "200 OK", "application/x-mpegURL", playlist(header = null) { "text${number}_$it.vtt" }.toByteArray(), method)
                    segment == null || segment !in 0 until maker.segmentCount -> reply(socket, "404 Not Found", null, ByteArray(0))
                    else -> text(number, segment)?.let { reply(socket, "200 OK", "text/vtt", it.toByteArray(), method) } ?: reply(socket, "503 Service Unavailable", null, ByteArray(0))
                }
            }
            index != null && index in 0 until maker.segmentCount -> {
                val data = segment(index, isSound)
                if (data == null) reply(socket, "503 Service Unavailable", null, ByteArray(0)) else data.use {
                    reply(socket, "200 OK", if (isSound) "audio/mp4" else if (isMp4) "video/mp4" else "video/mp2t", it, it.channel.size(), method)
                }
            }
            else -> reply(socket, "404 Not Found", null, ByteArray(0))
        }
    }

    /**
     * Pretends that the whole film is there. The size of every part is fixed beforehand, so the TV can ask for any place
     * in the file, and gets it once that part is made. What a part does not need is filled with a box that players skip.
     */
    private fun sendFile(socket: Socket, method: String, range: String?) {
        val slots = maker.slots
        val headerSize = FILE_HEADER + slots.size * 24
        val size = headerSize + slots.sumOf { it.toLong() }
        val (first, last) = range?.let { Regex("""bytes=(\d*)-(\d*)""").find(it) }?.destructured ?: Regex("(x?)(x?)").find("")!!.destructured
        val start = if (first.isEmpty() && last.isNotEmpty()) (size - last.toLong()).coerceAtLeast(0) else first.toLongOrNull() ?: 0
        val end = if (first.isNotEmpty()) last.toLongOrNull()?.plus(1)?.coerceAtMost(size) ?: size else size
        if (start >= end) return reply(socket, "416 Range Not Satisfiable", null, ByteArray(0))
        synchronized(requests) { if (requests.size < 12 && start > 0) requests += "from ${start * 100 / size}%" }
        socket.sendBufferSize = 256 * 1024
        val out = socket.getOutputStream()
        val headers = buildString {
            append(if (range == null) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-${end - 1}/$size\r\n")
            append("Content-Type: video/mp4\r\nContent-Length: ${end - start}\r\nAccept-Ranges: bytes\r\nConnection: close\r\nCache-Control: no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\nAccess-Control-Expose-Headers: *\r\nAccess-Control-Allow-Private-Network: true\r\n\r\n")
        }
        out.write(headers.toByteArray())
        if (method == "HEAD") return
        var at = start
        if (at < headerSize) {
            waitForHeader(sound = false) ?: return
            val head = maker.fileHeader(headerSize)
            val stop = minOf(end, headerSize.toLong())
            out.write(head, at.toInt(), (stop - at).toInt())
            at = stop
        }
        var slotStart = headerSize.toLong()
        for ((index, slot) in slots.withIndex()) {
            val slotEnd = slotStart + slot
            if (at in slotStart until minOf(slotEnd, end)) (segment(index, sound = false) ?: return).use { part ->
                val made = part.channel.size()
                val stop = minOf(end, slotEnd)
                if (at < slotStart + made) {
                    part.channel.position(at - slotStart)
                    val count = minOf(stop, slotStart + made) - at
                    part.copyExactly(out, count)
                    at += count
                }
                val filler = (slot - made).toInt()
                if (at < stop) {
                    out.write(padding(filler), (at - slotStart - made).toInt(), (stop - at).toInt())
                    at = stop
                }
            }
            slotStart = slotEnd
            if (at >= end) break
        }
        out.flush()
    }

    private fun InputStream.copyExactly(out: OutputStream, count: Long) {
        val buffer = ByteArray(64 * 1024)
        var left = count
        while (left > 0) {
            val read = read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (read < 0) throw EOFException()
            out.write(buffer, 0, read)
            left -= read
        }
    }

    private fun reply(socket: Socket, status: String, type: String?, body: ByteArray, method: String = "GET") = reply(socket, status, type, body.inputStream(), body.size.toLong(), method)

    private fun reply(socket: Socket, status: String, type: String?, body: InputStream, length: Long, method: String) {
        val headers = buildString {
            append("HTTP/1.1 $status\r\n")
            if (type != null) append("Content-Type: $type\r\n")
            append("Content-Length: $length\r\nConnection: close\r\nCache-Control: no-store\r\n")
            // The player on the Chromecast is a web page from another address.
            append("Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\nAccess-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
            append("Access-Control-Allow-Private-Network: true\r\n\r\n")
        }
        socket.getOutputStream().run {
            write(headers.toByteArray())
            if (method != "HEAD") body.copyTo(this)
            flush()
        }
    }

    override fun close() {
        closed = true
        server.close()
        lock.withLock { changed.signalAll() }
    }

    private companion object {
        const val AHEAD = 8
        const val KEEP_BEHIND = 3
        const val FILE_HEADER = 16_384
        const val MAX_FAILURES = 5
        val TEXT_FILE = Regex("""text(\d+)(_\d+)?\.(?:m3u8|vtt)""")
        const val TEXT_PATIENCE_NS = 3_000_000_000L
        const val SEGMENT_TIMEOUT_NS = 40_000_000_000L
    }
}
