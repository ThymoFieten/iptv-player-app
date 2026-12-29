package app.iptvcast

import android.net.Uri
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.iptvcast.convert.Choice
import app.iptvcast.convert.Languages
import app.iptvcast.convert.Offer
import app.iptvcast.convert.QualityCheck
import app.iptvcast.convert.StreamConverter
import app.iptvcast.convert.Way
import app.iptvcast.convert.toStereo
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ConvertTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val video = javaClass.getResource("/stereo.mkv")!!.readBytes()
    private val provider = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    @Before
    fun startProvider() {
        provider.createContext("/video.mkv") { exchange ->
            val start = exchange.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
            exchange.responseHeaders.add("Content-Range", "bytes $start-${video.size - 1}/${video.size}")
            exchange.sendResponseHeaders(if (start > 0) 206 else 200, (video.size - start).toLong())
            exchange.responseBody.use { it.write(video, start, video.size - start) }
        }
        provider.start()
    }

    @After
    fun stopProvider() = provider.stop(0)

    @Test
    fun servesAnMkvAsHls() {
        val converter = StreamConverter(
            Uri.parse("http://127.0.0.1:${provider.address.port}/video.mkv"), DefaultHttpDataSource.Factory(), folder.newFolder(),
        )
        converter.use {
            val address = URL(it.start(InetAddress.getLoopbackAddress()))
            val playlist = address.readText()
            val lengths = Regex("#EXTINF:([0-9.]+)").findAll(playlist).map { match -> match.groupValues[1].toDouble() }.toList()
            assertEquals(40.0, lengths.sum(), 0.2)
            assertTrue("$lengths", lengths.size >= 4)
            assertTrue("$lengths", lengths.dropLast(1).all { length -> length in 6.0..9.1 })
            assertTrue(playlist.endsWith("#EXT-X-ENDLIST\n"))

            // Jump to the end first and then back, as someone with the slider does.
            val order = listOf(lengths.lastIndex) + lengths.indices.toList()
            val segments = order.associateWith { index -> URL(address, "$index.ts").readBytes() }
            segments.values.forEach { data ->
                val packetsPerStream = (data.indices step 188).groupingBy { at -> (data[at + 1].toInt() and 0x1F shl 8) or (data[at + 2].toInt() and 0xFF) }.eachCount()
                assertEquals(4, packetsPerStream.size)
                assertTrue("$packetsPerStream", packetsPerStream.values.all { count -> count % 16 == 0 })
                assertTrue(data.size > 188 * 10 && data.size % 188 == 0)
                assertTrue((data.indices step 188).all { position -> data[position].toInt() == 0x47 })
            }
            System.getenv("SEGMENTS_OUT")?.let { out ->
                File(out, "index.m3u8").writeText(playlist)
                segments.forEach { (index, data) -> File(out, "$index.ts").writeBytes(data) }
            }

            assertTrue(it.complete)
            val wrong = URL("http://127.0.0.1:${address.port}/index.m3u8").openConnection() as HttpURLConnection
            assertEquals(404, wrong.responseCode)
        }
    }

    private fun subtitled(languages: Languages = Languages(), withSubtitles: Boolean = true) = converterFor("subtitled.mkv", languages, withSubtitles)

    private fun converterFor(clip: String, languages: Languages = Languages(), withSubtitles: Boolean = true): StreamConverter {
        val file = File(folder.newFolder(), "video.mkv").apply { writeBytes(this@ConvertTest.javaClass.getResource("/$clip")!!.readBytes()) }
        return StreamConverter(Uri.fromFile(file), DefaultDataSource.Factory(InstrumentationRegistry.getInstrumentation().targetContext), folder.newFolder(), languages, withSubtitles)
    }

    @Test
    fun servesSubtitlesNextToThePicture() = subtitled(Languages(subtitles = "nl")).use {
        val address = URL(it.start(InetAddress.getLoopbackAddress(), 20_000))
        assertEquals(Offer(listOf(Choice("en", "English"), Choice("nl", "Dutch")), 0, listOf(Choice("nl", "Dutch"), Choice("en", "English, Full")), 0, 0), it.offer)
        val main = address.readText()
        assertTrue(main, "NAME=\"1. Dutch\",LANGUAGE=\"nl\",DEFAULT=YES,URI=\"text0.m3u8\"" in main && "NAME=\"2. English, Full\",LANGUAGE=\"en\",DEFAULT=NO" in main)
        assertTrue(main, "CODECS=\"avc1.64000C,mp4a.40.2\",RESOLUTION=320x180,SUBTITLES=\"subs\"\nindex.m3u8\n" in main)
        val list = URL(address, "text0.m3u8").readText()
        val count = Regex("text0_\\d+\\.vtt").findAll(list).count()
        // From where it starts, then the end, and then the parts before it, which the converter has to go back for.
        val order = listOf(2, count - 1) + (0 until count)
        val texts = order.associateWith { part -> URL(address, "text0_$part.vtt").readText() }
        assertTrue(texts.values.all { text -> text.startsWith("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:90000,LOCAL:00:00:00.000\n\n") })
        assertTrue(texts[0], "00:00:01.000 --> 00:00:03.000\nRegel op 1 <i>één</i> &amp; meer\n\n" in texts[0]!!)
        for (second in 1..37 step 3) assertTrue("$second", texts.values.any { text -> "Regel op $second <i>" in text })
        assertTrue("Line at 1\nsecond\n" in URL(address, "text1_0.vtt").readText())
        System.getenv("SEGMENTS_OUT")?.let { out ->
            val names = listOf("index.m3u8") + (0..1).flatMap { t -> listOf("text$t.m3u8") + (0 until count).map { part -> "text${t}_$part.vtt" } } + (0 until count).map { part -> "$part.ts" }
            File(out, "main.m3u8").writeText(main)
            names.forEach { name -> File(out, name).writeBytes(URL(address, name).readBytes()) }
        }
        for (wrong in listOf("text2.m3u8", "text0_99.vtt", "text0.vtt", "text9_0.vtt")) assertEquals(wrong, 404, (URL(address, wrong).openConnection() as HttpURLConnection).responseCode)
    }

    @Test
    fun doesNotDenySubtitlesThatAreInThePicture() = converterFor("stereo.mkv").use {
        it.start(InetAddress.getLoopbackAddress())
        val none = noSubtitlesForTv(it.offer)
        assertTrue(none, "they are part of the picture" in none)
        val pictures = noSubtitlesForTv(it.offer.copy(pictures = 1))
        assertTrue(pictures, "They do work on your phone." in pictures)
    }

    private fun mp4(clip: String, way: Way) = File(folder.newFolder(), "video.mkv").apply { writeBytes(this@ConvertTest.javaClass.getResource("/$clip")!!.readBytes()) }.let {
        StreamConverter(Uri.fromFile(it), DefaultDataSource.Factory(InstrumentationRegistry.getInstrumentation().targetContext), folder.newFolder(), Languages(subtitles = "nl"), chooseWay = { way }, mp4Always = true)
    }

    /** Names and contents of the boxes in [data]. */
    private fun boxes(data: ByteArray) = buildList {
        var at = 0
        while (at < data.size) {
            val size = ByteBuffer.wrap(data, at, 4).int
            add(String(data, at + 4, 4) to data.copyOfRange(at + 8, at + size))
            at += size
        }
    }

    private fun framesIn(part: ByteArray): List<Int> {
        assertEquals(listOf("moof", "mdat"), boxes(part).map { it.first })
        return boxes(boxes(part)[0].second).filter { it.first == "traf" }.map { traf -> ByteBuffer.wrap(boxes(traf.second).first { it.first == "trun" }.second, 4, 4).int }
    }

    /** Fetches everything the playlist names, and keeps it if SEGMENTS_OUT says where. */
    private fun fetch(name: String, address: URL, more: List<String>): Map<String, ByteArray> {
        val files = (listOf(address.path.substringAfterLast('/')) + more).associateWith { URL(address, it).readBytes() }
        System.getenv("SEGMENTS_OUT")?.let { out ->
            val target = File(out, name).apply { mkdirs() }
            files.forEach { (file, data) -> File(target, file).writeBytes(data) }
        }
        return files
    }

    @Test
    fun servesHevcAsOneFile() {
        for (clip in listOf("hevc.mkv", "subtitled.mkv")) mp4(clip, Way.FILE).use {
            val address = URL(it.start(InetAddress.getLoopbackAddress(), 14_000))
            assertTrue(it.isFile && !it.isDash && !it.hasTexts)
            fun get(range: String?) = (address.openConnection() as HttpURLConnection).apply { if (range != null) setRequestProperty("Range", range) }
            val whole = get(null).run {
                assertEquals(200, responseCode)
                assertEquals("bytes", getHeaderField("Accept-Ranges"))
                inputStream.readBytes().also { data -> assertEquals(data.size, contentLength) }
            }
            val boxes = boxes(whole) // Every byte belongs to a box.
            assertEquals(listOf("ftyp", "moov", "free", "sidx", "sidx"), boxes.take(5).map { box -> box.first })
            val index = ByteBuffer.wrap(boxes[3].second)
            val count = index.getShort(22).toInt()
            assertEquals(List(count) { listOf("moof", "mdat", "free") }.flatten(), boxes.drop(5).map { box -> box.first })
            // The index leads to the parts, and to the end of the file.
            var at = boxes.take(5).sumOf { box -> box.second.size + 8 }
            for (part in 0 until count) {
                assertEquals("moof", String(whole, at + 4, 4))
                at += index.getInt(24 + part * 12)
            }
            assertEquals(whole.size, at)
            // Any place in the file, as after a jump, and across the borders of parts.
            for ((from, to) in listOf(0 to 99, 10 to 60_000, whole.size - 5 to whole.size - 1, whole.size / 2 to whole.size / 2 + 700_000)) get("bytes=$from-$to").run {
                assertEquals(206, responseCode)
                assertEquals("bytes $from-$to/${whole.size}", getHeaderField("Content-Range"))
                assertTrue("$from", whole.copyOfRange(from, to + 1).contentEquals(inputStream.readBytes()))
            }
            assertTrue(whole.copyOfRange(whole.size - 1000, whole.size).contentEquals(get("bytes=${whole.size - 1000}-").inputStream.readBytes()))
            assertEquals(416, get("bytes=${whole.size}-").responseCode)
            System.getenv("SEGMENTS_OUT")?.let { out -> File(out, "$clip.file.mp4").writeBytes(whole) }
        }
    }

    @Test
    fun describesFourKAsHd() {
        val sources = DefaultDataSource.Factory(InstrumentationRegistry.getInstrumentation().targetContext)
        fun first(way: Way) = StreamConverter(Uri.parse("asset:///check-hevc-4k-hdr.mkv"), sources, folder.newFolder(), chooseWay = { isUhd -> way.also { assertTrue(isUhd) } }).use {
            URL(it.start(InetAddress.getLoopbackAddress())).readText()
        }
        assertTrue(first(Way.DASH), "codecs=\"hvc1.2.4.L150.90\" width=\"3840\" height=\"2160\"" in first(Way.DASH) && "TransferCharacteristics" in first(Way.DASH))
        assertTrue(first(Way.DASH_MODEST), "codecs=\"hvc1.1.6.L120.90\" width=\"1920\" height=\"1080\"" in first(Way.DASH_MODEST) && "TransferCharacteristics" !in first(Way.DASH_MODEST))
        assertTrue(first(Way.HLS_MODEST), "CODECS=\"hvc1.1.6.L120.90,mp4a.40.2\",RESOLUTION=1920x1080,AUDIO" in first(Way.HLS_MODEST))
    }

    @Test
    fun servesSoundApart() {
        for (way in listOf(Way.HLS_MODEST, Way.DASH, Way.DASH_MODEST)) for (clip in listOf("hevc.mkv", "subtitled.mkv")) mp4(clip, way).use {
            val address = URL(it.start(InetAddress.getLoopbackAddress()))
            assertEquals(way != Way.HLS_MODEST, it.isDash)
            val count = Regex("#EXTINF").findAll(URL(address, "index.m3u8").readText()).count()
            val texts = it.offer.subtitles.indices.flatMap { t -> listOf("text$t.m3u8") + (0 until count).map { part -> "text${t}_$part.vtt" } }
            val files = fetch("${way.name}-$clip", address, listOf("index.m3u8", "sound.m3u8", "init.mp4", "sound.mp4") + (0 until count).flatMap { part -> listOf("$part.m4s", "a$part.m4s") } + texts)
            for (part in 0 until count) {
                assertEquals(1, framesIn(files.getValue("$part.m4s")).size)
                assertEquals(1, framesIn(files.getValue("a$part.m4s")).size)
            }
            assertTrue("mp4a" !in String(files.getValue("init.mp4"), Charsets.ISO_8859_1))
            assertTrue("mp4a" in String(files.getValue("sound.mp4"), Charsets.ISO_8859_1))
            val main = String(files.values.first())
            if (way == Way.HLS_MODEST) {
                assertTrue(main, "TYPE=AUDIO,GROUP-ID=\"sound\"" in main && "AUDIO=\"sound\"" in main && "URI=\"sound.mp4\"" in String(files.getValue("sound.m3u8")))
            } else {
                val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(main.byteInputStream())
                assertEquals(2 + it.offer.subtitles.size, document.getElementsByTagName("AdaptationSet").length)
                assertEquals(count * (2 + it.offer.subtitles.size), document.getElementsByTagName("S").length)
            }
        }
    }

    @Test
    fun hasClipsForTheTvCheck() {
        for (clip in listOf("check-avc-hd.mkv", "check-hevc-hd.mkv", "check-hevc-4k.mkv", "check-hevc-4k-hdr.mkv")) {
            val sources = DefaultDataSource.Factory(InstrumentationRegistry.getInstrumentation().targetContext)
            StreamConverter(Uri.parse("asset:///$clip"), sources, folder.newFolder(), chooseWay = { Way.DASH }, mp4Always = true).use {
                val files = fetch(clip, URL(it.start(InetAddress.getLoopbackAddress())), listOf("init.mp4", "sound.mp4", "0.m4s", "a0.m4s", "1.m4s", "a1.m4s"))
                assertTrue(files.getValue("1.m4s").isNotEmpty())
                assertEquals(clip, "4k" in clip, "3840x2160" in it.summary())
                assertEquals(clip, "hdr" in clip, "PQ" in it.summary())
            }
        }
    }

    @Test
    fun choosesTheSpokenLanguage() {
        fun sound(languages: Languages) = subtitled(languages, withSubtitles = false).use {
            val address = it.start(InetAddress.getLoopbackAddress())
            assertTrue(address, address.endsWith("/index.m3u8"))
            assertTrue(URL(address).readText().isNotEmpty())
            it.offer.sound to URL(URL(address), "1.ts").readBytes().size
        }
        val (english, large) = sound(Languages())
        val (dutch, small) = sound(Languages(sound = "nl"))
        assertEquals(0 to 1, english to dutch)
        assertTrue("$large $small", small < large) // The Dutch track has a lower quality.
        assertEquals(1, sound(Languages(sound = "en", soundNumber = 1)).first)
        assertEquals(0, sound(Languages(sound = "fr")).first)
    }

    @Test
    fun measuresTheRealQuality() {
        val address = "http://127.0.0.1:${provider.address.port}"
        fun serve(path: String, body: ByteArray) = provider.createContext(path) { exchange ->
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val interlaced = javaClass.getResource("/interlaced.ts")!!.readBytes()
        serve("/live/low.m3u8", "#EXTM3U\n#EXTINF:4,\nmissing.ts\n".toByteArray())
        serve("/live/high.m3u8", "#EXTM3U\n#EXTINF:4,\n/hls/a.ts\n".toByteArray())
        serve("/hls/a.ts", interlaced)
        serve("/live/all.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100\nlow.m3u8\n#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=1,BANDWIDTH=900\nhigh.m3u8\n".toByteArray())

        val check = QualityCheck(DefaultHttpDataSource.Factory())
        val mkv = check.file(Uri.parse("$address/video.mkv"))
        assertTrue(mkv, mkv.startsWith("H.264 320x180 24 fps, 0."))
        val ts = check.file(Uri.parse("$address/hls/a.ts"))
        assertTrue(ts, ts.startsWith("H.264 352x288 25 fps interlaced, "))
        val hls = check.hls(Uri.parse("$address/live/all.m3u8"))
        assertTrue(hls, hls.startsWith("H.264 352x288 25 fps interlaced, ") && hls.endsWith("best of 2 versions"))
        assertTrue(check.hls(Uri.parse("$address/live/high.m3u8")).endsWith("Mbps"))
    }

    @Test
    fun recognisesTheHomeNetwork() {
        fun same(a: String, b: String, prefix: Int) = sameNetwork(InetAddress.getByName(a), InetAddress.getByName(b), prefix)
        assertTrue(same("192.168.1.20", "192.168.1.200", 24))
        assertFalse(same("192.168.1.20", "192.168.2.20", 24))
        assertTrue(same("192.168.1.20", "192.168.2.20", 22))
        assertFalse(same("10.8.0.2", "192.168.1.20", 24))
        assertFalse(same("192.168.1.20", "fe80::1", 24))
    }

    @Test
    fun mixesSurroundSoundToStereo() {
        fun mix(vararg frame: Int): List<Int> {
            val pcm = ByteBuffer.allocate(frame.size * 2).order(ByteOrder.nativeOrder())
            frame.forEach { pcm.putShort(it.toShort()) }
            pcm.flip()
            val stereo = ByteBuffer.wrap(toStereo(pcm, frame.size)).order(ByteOrder.nativeOrder())
            return listOf(stereo.short.toInt(), stereo.short.toInt())
        }
        assertEquals(listOf(7, 7), mix(7))
        assertEquals(listOf(1000, -1000), mix(1000, -1000))
        // Left, right, centre, bass, back left, back right.
        assertEquals(listOf(500, 0), mix(1000, 0, 0, 0, 0, 0))
        assertEquals(listOf(353, 353), mix(0, 0, 1000, 0, 0, 0))
        assertEquals(listOf(0, 0), mix(0, 0, 0, 1000, 0, 0))
        assertEquals(listOf(0, 353), mix(0, 0, 0, 0, 0, 1000))
        assertEquals(listOf(32767, 32767), mix(32767, 32767, 32767, 0, 32767, 32767))
    }
}
