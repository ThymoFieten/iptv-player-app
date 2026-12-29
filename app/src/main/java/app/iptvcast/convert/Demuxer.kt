package app.iptvcast.convert

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import java.io.Closeable
import java.io.EOFException
import java.io.IOException

class Sample(val track: Int, val timeUs: Long, val isKey: Boolean, val data: ByteArray)

/** Reads the encoded frames of a video file over a single connection. Not thread safe. */
@OptIn(UnstableApi::class)
class Demuxer(private val uri: Uri, private val sources: DataSource.Factory) : Closeable {
    private var source: DataSource? = null
    private var input: DefaultExtractorInput? = null
    private var extractor: Extractor? = null
    private val tracks = LinkedHashMap<Int, Track>()
    private val samples = ArrayDeque<Sample>()
    private var tracksEnded = false
    private var seekMap: SeekMap? = null

    val formats: Map<Int, Format> get() = tracks.mapNotNull { (id, track) -> track.format?.let { id to it } }.toMap()
    val durationUs: Long get() = seekMap?.durationUs ?: C.TIME_UNSET

    /** Reads up to the point where all tracks and the index of the file are known. */
    fun open() {
        val candidates = DefaultExtractorsFactory().setSubtitleParserFactory(ForgivingSubtitles()).createExtractors()
        val start = openAt(0)
        val found = candidates.firstOrNull {
            try {
                it.sniff(start)
            } catch (_: EOFException) {
                false
            } finally {
                start.resetPeekPosition()
            }
        } ?: throw UnsupportedVideo("an unknown file type")
        extractor = found
        found.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) { Track(id) }
            override fun endTracks() {
                tracksEnded = true
            }
            override fun seekMap(seekMap: SeekMap) {
                this@Demuxer.seekMap = seekMap
            }
        })
        while (!tracksEnded || seekMap == null || tracks.values.any { it.format == null }) {
            if (!read()) break
        }
    }

    /** The size of the whole file, or [C.LENGTH_UNSET]. */
    var length = C.LENGTH_UNSET.toLong()
        private set

    /** The moments, in order, at which reading can start, and their places in the file. */
    fun seekPoints(): List<SeekPoint> {
        val map = seekMap?.takeIf { it.isSeekable && it.durationUs != C.TIME_UNSET } ?: return emptyList()
        val points = mutableListOf(map.getSeekPoints(0).first)
        while (true) {
            // At exactly a known point the map only returns that point, so this asks for just after it.
            val next = map.getSeekPoints(points.last().timeUs + 1).second
            if (next.timeUs <= points.last().timeUs) break
            points += next
        }
        return points
    }

    fun seekTo(timeUs: Long) {
        val point = seekMap!!.getSeekPoints(timeUs).let { if (it.second.timeUs <= timeUs) it.second else it.first }
        samples.clear()
        tracks.values.forEach { it.reset() }
        extractor!!.seek(point.position, point.timeUs)
        openAt(point.position)
    }

    /** The next frame in file order, or null at the end. */
    fun next(): Sample? {
        while (samples.isEmpty()) if (!read()) return null
        return samples.removeFirst()
    }

    private fun read(): Boolean {
        val holder = PositionHolder()
        return when (extractor!!.read(input!!, holder)) {
            Extractor.RESULT_SEEK -> {
                openAt(holder.position)
                true
            }
            Extractor.RESULT_CONTINUE -> true
            else -> false
        }
    }

    private fun openAt(position: Long): DefaultExtractorInput {
        source?.close()
        val opened = sources.createDataSource()
        source = opened
        val rest = opened.open(DataSpec.Builder().setUri(uri).setPosition(position).build())
        if (rest != C.LENGTH_UNSET.toLong()) length = position + rest
        return DefaultExtractorInput(opened, position, if (rest == C.LENGTH_UNSET.toLong()) rest else position + rest).also { input = it }
    }

    override fun close() {
        try {
            source?.close()
        } catch (_: IOException) {
        }
        extractor?.release()
    }

    private inner class Track(private val id: Int) : TrackOutput {
        var format: Format? = null
        private var bytes = ByteArray(64 * 1024)
        private var size = 0

        fun reset() {
            size = 0
        }

        override fun format(format: Format) {
            this.format = format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            reserve(length)
            val read = input.read(bytes, size, length)
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return read
                throw EOFException()
            }
            size += read
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            reserve(length)
            data.readBytes(bytes, size, length)
            size += length
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val end = this.size - offset
            samples += Sample(id, timeUs, flags and C.BUFFER_FLAG_KEY_FRAME != 0, bytes.copyOfRange(end - size, end))
            // [offset] bytes of the next sample can be here already.
            bytes.copyInto(bytes, 0, end, this.size)
            this.size = offset
        }

        private fun reserve(length: Int) {
            if (size + length > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + length))
        }
    }
}

/** The phone cannot make this playable, whatever it tries. [what] completes "This video uses …". */
class UnsupportedVideo(val what: String) : IOException("unsupported: $what")
