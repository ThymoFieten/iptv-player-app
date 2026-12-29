package app.iptvcast.convert

import android.net.Uri
import androidx.annotation.OptIn
import androidx.annotation.WorkerThread
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.container.NalUnitUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import java.util.Locale

/** Reads a few seconds of a stream to find out what the provider really sends, whatever the channel is called. */
@OptIn(UnstableApi::class)
class QualityCheck(private val sources: DataSource.Factory) {
    /** A movie, an episode or a channel in its TS form. */
    @WorkerThread
    fun file(uri: Uri): String = Measurement().apply { add(uri, SAMPLE_US) }.toString()

    @WorkerThread
    fun hls(uri: Uri): String {
        var playlist = Playlist(uri)
        val variants = playlist.variants()
        if (variants.isNotEmpty()) playlist = Playlist(variants.maxBy { it.first }.second)
        val segments = playlist.uris()
        if (segments.isEmpty()) return "no video"
        val measurement = Measurement()
        for (segment in segments.takeLast(3)) measurement.add(segment, SAMPLE_US)
        return if (variants.size > 1) "$measurement, best of ${variants.size} versions" else "$measurement"
    }

    private inner class Playlist(uri: Uri) {
        private val lines: List<String>
        private val base: String

        init {
            val source = sources.createDataSource()
            val stream = DataSourceInputStream(source, DataSpec(uri))
            stream.use {
                lines = it.bufferedReader().readLines()
                base = (source.uri ?: uri).toString() // The address after redirects.
            }
        }

        private fun resolve(line: String) = UriUtil.resolve(base, line.trim()).toUri()

        fun uris() = lines.filter { it.isNotBlank() && !it.startsWith("#") }.map(::resolve)

        /** Bandwidth and address of each quality, when the playlist offers several. */
        fun variants(): List<Pair<Long, Uri>> = lines.mapIndexedNotNull { index, line ->
            if (!line.startsWith("#EXT-X-STREAM-INF")) return@mapIndexedNotNull null
            val bandwidth = Regex("[:,]BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLong() ?: 0
            lines.drop(index + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.let { bandwidth to resolve(it) }
        }
    }

    private inner class Measurement {
        private var format: Format? = null
        private var interlaced = false
        private var bytes = 0L
        private var frames = 0
        private var durationUs = 0L

        fun add(uri: Uri, limitUs: Long) = Demuxer(uri, sources).use { demuxer ->
            demuxer.open()
            val (track, video) = demuxer.formats.entries.firstOrNull { MimeTypes.isVideo(it.value.sampleMimeType) } ?: return@use
            format = video
            interlaced = isInterlaced(video)
            val times = mutableListOf<Long>()
            val deadline = System.nanoTime() + 25_000_000_000
            while (System.nanoTime() < deadline) {
                val sample = demuxer.next() ?: break
                if (sample.track != track) continue
                times += sample.timeUs
                bytes += sample.data.size
                if (sample.timeUs - times.first() > limitUs) break
            }
            if (times.size > 1) {
                // The last frame lasts about as long as the others.
                val span = times.max() - times.min()
                durationUs += span + span / (times.size - 1)
                frames += times.size
            }
        }

        override fun toString(): String {
            val video = format ?: return "no video"
            if (durationUs == 0L) return "too little video to measure"
            val codec = if (video.sampleMimeType == MimeTypes.VIDEO_H265) "HEVC" else if (video.sampleMimeType == MimeTypes.VIDEO_H264) "H.264" else "${video.sampleMimeType}"
            val seconds = durationUs / 1e6
            return "%s %dx%d %.0f fps%s, %.1f Mbps".format(
                Locale.ROOT, codec, video.width, video.height, frames / seconds, if (interlaced) " interlaced" else "", bytes * 8 / seconds / 1e6,
            )
        }
    }

    private fun isInterlaced(format: Format): Boolean {
        if (format.sampleMimeType != MimeTypes.VIDEO_H264) return false
        for (data in format.initializationData) {
            // The description starts with 0 0 1 or 0 0 0 1, depending on the kind of file. Type 7 is what we need.
            val start = data.indexOf(1) + 1
            if (start !in 3..4 || start >= data.size || data[start].toInt() and 0x1F != 7) continue
            return isInterlaced(data, start)
        }
        return false
    }

    private fun isInterlaced(sps: ByteArray, start: Int): Boolean {
        return try {
            !NalUnitUtil.parseSpsNalUnit(sps, start, sps.size).frameMbsOnlyFlag
        } catch (_: RuntimeException) {
            false
        }
    }

    private companion object {
        const val SAMPLE_US = 12 * C.MICROS_PER_SECOND
    }
}
