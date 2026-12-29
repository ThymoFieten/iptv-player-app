package app.iptvcast

import android.net.Uri
import androidx.media3.datasource.FileDataSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.iptvcast.convert.SegmentMaker
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Needs a device or emulator, because the audio codecs are part of Android. */
@RunWith(AndroidJUnit4::class)
class SurroundTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun convertsSurroundSound() {
        val video = File(context.filesDir, "surround.mkv")
        InstrumentationRegistry.getInstrumentation().context.assets.open("surround.mkv").use { input -> video.outputStream().use(input::copyTo) }
        SegmentMaker(Uri.fromFile(video), FileDataSource.Factory()).use { maker ->
            maker.open()
            // Start halfway and then go back, as after a jump.
            for (index in listOf(3) + (0 until maker.segmentCount)) {
                val segment = maker.make(index) { false }!!
                assertTrue(segment.size > 188 * 50)
                File(context.filesDir, "$index.ts").writeBytes(segment)
            }
            val lengths = maker.boundariesUs.zipWithNext { a, b -> (b - a) / 1e6 }
            File(context.filesDir, "index.m3u8").writeText(
                "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n" + lengths.mapIndexed { i, s -> "#EXTINF:$s,\n$i.ts\n" }.joinToString("") + "#EXT-X-ENDLIST\n",
            )
        }
    }
}
