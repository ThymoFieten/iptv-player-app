package app.iptvcast.convert

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import java.io.Closeable
import java.io.File
import java.util.Locale

/** Which language to use, as codes such as "nl". Without a [sound] the file decides. Without [subtitles] there are none. */
data class Languages(val sound: String? = null, val subtitles: String? = null, /** A place in [Offer.sounds], which goes first. */ val soundNumber: Int? = null)

/** A language to choose from. [language] can be empty. */
data class Choice(val language: String, val name: String)

/** What a file offers, and which of these are used: places in the lists, or -1. */
data class Offer(val sounds: List<Choice>, val sound: Int, val subtitles: List<Choice>, val subtitle: Int, /** Subtitles that are pictures, which cannot go to the TV. */ val pictures: Int)

/** How HEVC reaches the TV, best first. TVs differ in what they accept. H.264 goes in TS, for which this makes no difference. */
enum class Way(val label: String) {
    /** A playlist that Chromecasts play with another player than HLS. */
    DASH("dash"),

    /**
     * Some TVs refuse 4K in parts just by its description, although they can play it. This one is
     * the description of an ordinary HD film. The parts themselves still say what they really are.
     */
    DASH_MODEST("dash described as HD"),
    HLS_MODEST("hls described as HD"),

    /** One file, with room for parts that are still to be made. It has no subtitles. */
    FILE("file"),
    ;

    val isModest get() = this == DASH_MODEST || this == HLS_MODEST
}

/** Cuts a video file into HLS segments, TS for H.264 and MP4 for HEVC, without touching the picture. Used from one thread. */
@OptIn(UnstableApi::class)
class SegmentMaker(uri: Uri, sources: DataSource.Factory, private val languages: Languages = Languages(), private val chooseWay: (isUhd: Boolean) -> Way = { Way.DASH }, private val mp4Always: Boolean = false) : Closeable {
    private val demuxer = Demuxer(uri, sources)
    private var videoTrack = -1
    private var audioTrack: Int? = null
    private var parameterSets = ByteArray(0)
    private var mp4: Mp4Writer? = null
    /** Only when sound and picture go out apart. */
    private var mp4Sound: Mp4Writer? = null

    /** What goes out as MP4 instead of TS, and then [header] has to go first. Known after [open]. */
    var picture: PictureSetup? = null
        private set
    var isHevc = false
        private set
    var hasSound = false
        private set
    private var audioConverter: AudioConverter? = null
    private val video = ArrayList<Sample>()
    private val audio = ArrayDeque<Frame>()
    private var lastAudioUs = -1L
    private var nextSegment = -1
    private var ended = false
    private var textTracks = emptyList<Int>()
    private val cues = HashMap<Int, CueList>()

    /** Known after [open]. */
    var isUhd = false
        private set
    lateinit var way: Way
        private set

    /** The codec, width and height for playlists. */
    lateinit var described: Triple<String, Int, Int>
        private set
    val describedRange get() = picture?.range?.takeIf { !way.isModest }

    /** Times start here, because decoding starts before the first picture is shown. */
    val baseUs get() = if (way == Way.FILE) FILE_BASE_US else BASE_US

    /** Only for [Way.FILE]: the room for each part in bytes, which has to be known before the parts are made. */
    var slots = emptyList<Int>()
        private set

    /** Known after [open]. */
    var offer: Offer? = null
        private set

    /** For the playlist: size, codecs and bits per second. */
    lateinit var variant: String
        private set

    /** Only for MP4, once the first segment is made. */
    fun header(): ByteArray? = mp4?.header()

    fun soundHeader(): ByteArray? = mp4Sound?.header()

    /** Start of every segment, followed by the end of the video. */
    lateinit var boundariesUs: List<Long>
        private set
    val segmentCount get() = boundariesUs.size - 1

    fun open() {
        demuxer.open()
        val (track, format) = demuxer.formats.entries.firstOrNull { MimeTypes.isVideo(it.value.sampleMimeType) } ?: throw UnsupportedVideo("no picture")
        isHevc = isHevc(format)
        if (!isHevc && format.sampleMimeType != MimeTypes.VIDEO_H264) throw UnsupportedVideo(name(format))
        picture = if (isHevc) HevcSetup(format) else if (mp4Always) AvcSetup(format) else null
        isUhd = format.width > 1920 || format.height > 1088
        way = chooseWay(isUhd)
        videoTrack = track
        parameterSets = format.initializationData.fold(ByteArray(0)) { all, part -> all + part }
        val sounds = demuxer.formats.entries.filter { MimeTypes.isAudio(it.value.sampleMimeType) }
        val sound = languages.soundNumber?.let(sounds::getOrNull) ?: sounds.firstOrNull { languages.sound != null && code(it.value) == languages.sound }
            ?: sounds.firstOrNull { it.value.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0 } ?: sounds.firstOrNull()
        audioTrack = sound?.key
        hasSound = sound != null
        val split = way != Way.FILE && hasSound
        mp4 = picture?.let { Mp4Writer(it, hasSound && !split) }
        mp4Sound = if (picture != null && split) Mp4Writer(null, true) else null
        val texts = demuxer.formats.entries.filter { MimeTypes.isText(it.value.sampleMimeType) || it.value.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES }
        val (pictures, words) = texts.partition { it.value.codecs in PICTURE_SUBTITLES }
        val usable = words.filter { it.value.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES }
        textTracks = usable.map { it.key }
        textTracks.forEach { cues[it] = CueList() }
        offer = Offer(
            sounds.mapIndexed { i, entry -> choice(entry.value, "Sound ${i + 1}") }, sounds.indexOf(sound),
            usable.mapIndexed { i, entry -> choice(entry.value, "Subtitles ${i + 1}") }, preferred(usable.map { it.value }), pictures.size,
        )
        val shrink = if (way.isModest && isUhd) maxOf(format.width / 1920.0, format.height / 1080.0) else 1.0
        described = Triple(
            if (way.isModest) (if (isHevc) MODEST_HEVC else MODEST_AVC) else picture?.codec ?: format.codecs.orEmpty(),
            (format.width / shrink).toInt(), (format.height / shrink).toInt(),
        )
        val codecs = listOf(described.first).filter { it.isNotEmpty() }.plus( listOfNotNull("mp4a.40.2".takeIf { sound != null })).joinToString(",")
        variant = "BANDWIDTH=${if (isHevc) 25_000_000 else 8_000_000},CODECS=\"$codecs\"" +
            (if (format.width > 0) ",RESOLUTION=${described.second}x${described.third}" else "") + describedRange?.let { ",VIDEO-RANGE=$it" }.orEmpty()

        val points = demuxer.seekPoints()
        if (points.isEmpty()) throw UnsupportedVideo("a file without an index")
        val starts = mutableListOf(points.first())
        for (point in points) if (point.timeUs - starts.last().timeUs >= SEGMENT_US && demuxer.durationUs - point.timeUs >= 1_000_000) starts += point
        boundariesUs = starts.map { it.timeUs } + demuxer.durationUs
        if (picture != null && way == Way.FILE) slots = slots(starts.map { it.position })
    }

    /** The original part, with all its languages, is nearly always larger than what goes out. The rest is for sound that was smaller, and for administration. */
    private fun slots(positions: List<Long>): List<Int> {
        val seconds = boundariesUs.zipWithNext { start, end -> (end - start) / 1e6 }
        val known = positions.zipWithNext { start, end -> (end - start).coerceAtLeast(0) }
        val last = if (demuxer.length != C.LENGTH_UNSET.toLong()) demuxer.length - positions.last() else ((known.maxOrNull() ?: 100_000_000) * 2)
        return (known + last.coerceAtLeast(0)).mapIndexed { i, size -> (size * 1.02 + seconds[i] * 32_000 + 512_000).toLong().coerceAtMost(MAX_SLOT).toInt() }
    }

    /** The start of the file for [Way.FILE], [size] bytes long. Known once the first segment is made. */
    fun fileHeader(size: Int): ByteArray =
        mp4!!.fileHeader(size, boundariesUs[0] + baseUs, boundariesUs.zipWithNext { start, end -> end - start }, slots)

    /** Most Dolby Vision is ordinary HEVC with something extra. Profile 5 is not: without Dolby Vision its colours are wrong. */
    private fun isHevc(format: Format) = format.sampleMimeType == MimeTypes.VIDEO_H265 ||
        format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION && DOLBY_VISION_HEVC.matches(format.codecs.orEmpty())

    private fun name(format: Format) = if (format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION) "Dolby Vision" else "${format.sampleMimeType}"

    /** Forced subtitles only translate a few signs, so complete ones go first. */
    private fun preferred(formats: List<Format>): Int {
        val wanted = languages.subtitles ?: return -1
        val matching = formats.indices.filter { code(formats[it]) == wanted }
        return matching.firstOrNull { !isForced(formats[it]) } ?: matching.firstOrNull() ?: -1
    }

    private fun isForced(format: Format) = format.selectionFlags and C.SELECTION_FLAG_FORCED != 0 || format.label?.contains("forced", ignoreCase = true) == true

    private fun code(format: Format) = format.language?.takeIf { it != "und" }.orEmpty()

    private fun choice(format: Format, fallback: String): Choice {
        val language = code(format)
        val name = if (language.isEmpty()) "" else Locale.forLanguageTag(language).getDisplayLanguage(Locale.ENGLISH)
        val label = format.label?.takeIf { !it.equals(name, ignoreCase = true) } ?: "forced".takeIf { isForced(format) }
        return Choice(language, listOfNotNull(name.ifEmpty { null }, label).joinToString(", ").ifEmpty { fallback })
    }

    /** Subtitles number [subtitle] of the offer during segment [index]. That segment has to be made first. */
    fun subtitles(subtitle: Int, index: Int): String =
        cues.getValue(textTracks[subtitle]).webVtt(boundariesUs[index], if (index == segmentCount - 1) Long.MAX_VALUE else boundariesUs[index + 1], BASE_US)

    /** Writes segment [index] to [target], and its sound to [soundTarget] if that goes apart. Returns false when [cancelled] says that it is no longer needed. */
    fun make(index: Int, target: File, soundTarget: File, cancelled: () -> Boolean): Boolean {
        if (index != nextSegment) startAt(index)
        nextSegment = -1 // Until this one is finished, the state is no good for the next.
        val last = index == segmentCount - 1
        val endUs = if (last) Long.MAX_VALUE else boundariesUs[index + 1]
        // Times in the index are rounded, so a key frame may be a fraction early.
        fun endsHere(sample: Sample) = sample.isKey && sample.timeUs >= endUs - ROUNDING_US
        var end = video.indexOfFirst(::endsHere)
        while (!ended && (end < 0 || (audioTrack != null && lastAudioUs < endUs && video.last().timeUs - endUs < MAX_AUDIO_LAG_US))) {
            if (cancelled()) return false
            val sample = demuxer.next()
            if (sample == null) {
                ended = true
                audioConverter?.finish()
            } else if (sample.track == videoTrack) {
                video += picture?.let { Sample(sample.track, sample.timeUs, sample.isKey, it.frame(sample.data)) } ?: sample
                if (end < 0 && endsHere(sample)) end = video.lastIndex
            } else if (sample.track == audioTrack) {
                audioConverter!!.add(sample)
            } else {
                cues[sample.track]?.add(sample)
            }
        }
        val frames = video.subList(0, if (end < 0) video.size else end)
        val sounds = ArrayList<Frame>()
        while (audio.isNotEmpty() && (last || audio.first().ptsUs < endUs + baseUs)) sounds += audio.removeFirst()
        val mp4 = mp4
        if (mp4 != null) {
            val timed = timed(frames)
            if (slots.isNotEmpty()) {
                // A few pictures less at the end of a part, in the rare case that it does not fit, is better than no film.
                var size = timed.sumOf { it.data.size + 16L } + sounds.sumOf { it.data.size + 4L } + 1_000
                while (size > slots[index] && timed.isNotEmpty()) size -= timed.removeAt(timed.lastIndex).data.size + 16
            }
            target.outputStream().buffered().use { mp4.write(index + 1, timed, if (mp4Sound == null) sounds else emptyList(), it) }
            mp4Sound?.let { writer -> soundTarget.outputStream().buffered().use { writer.write(index + 1, emptyList(), sounds, it) } }
        } else {
            target.writeBytes(TsWriter(audioTrack != null).write(timed(frames), sounds))
        }
        frames.clear()
        nextSegment = index + 1
        return true
    }

    private fun startAt(index: Int) {
        val startUs = boundariesUs[index]
        audioConverter?.close()
        audioConverter = null
        video.clear()
        audio.clear()
        lastAudioUs = -1
        ended = false
        demuxer.seekTo(startUs)
        val format: Format? = audioTrack?.let { demuxer.formats[it] }
        if (format != null) {
            audioConverter = audioConverter(format) {
                lastAudioUs = it.ptsUs
                if (it.ptsUs >= startUs) audio += Frame(it.ptsUs + baseUs, it.ptsUs + baseUs, false, it.data)
            }
        }
    }

    /**
     * Files only store when a frame is shown, but TS also needs when it is decoded. Showing times in ascending order,
     * moved a bit earlier, are valid decoding times.
     */
    private fun timed(samples: List<Sample>): MutableList<Frame> {
        val firstKey = samples.indexOfFirst { it.isKey }
        if (firstKey < 0) return mutableListOf()
        val usable = samples.drop(firstKey)
        val sorted = usable.map { it.timeUs }.sorted()
        return usable.mapIndexed { i, sample ->
            val data = if (picture != null) sample.data else if (sample.isKey) DELIMITER + parameterSets + withoutDelimiter(sample.data) else DELIMITER + withoutDelimiter(sample.data)
            Frame(sample.timeUs + baseUs, minOf(sorted[i] - REORDER_US, sample.timeUs) + baseUs, sample.isKey, data)
        }.toMutableList()
    }

    private fun withoutDelimiter(data: ByteArray): ByteArray =
        if (data.size > 6 && data[0].toInt() == 0 && data[1].toInt() == 0 && data[2].toInt() == 0 && data[3].toInt() == 1 && data[4].toInt() and 0x1F == 9) {
            data.copyOfRange(6, data.size)
        } else {
            data
        }

    override fun close() {
        audioConverter?.close()
        demuxer.close()
    }

    companion object {
        private val PICTURE_SUBTITLES = setOf(MimeTypes.APPLICATION_PGS, MimeTypes.APPLICATION_VOBSUB, MimeTypes.APPLICATION_DVBSUBS)
        private const val SEGMENT_US = 6_000_000L
        private const val ROUNDING_US = 10_000L
        private const val MAX_AUDIO_LAG_US = 5_000_000L
        private const val REORDER_US = 250_000L
        const val BASE_US = 1_000_000L
        private const val FILE_BASE_US = REORDER_US // As little as possible, because the TV counts it as part of the film.
        private const val MAX_SLOT = 1_000_000_000L
        private const val MODEST_HEVC = "hvc1.1.6.L120.90"
        private const val MODEST_AVC = "avc1.4D4028"
        private val DOLBY_VISION_HEVC = Regex("""dv(he|h1)\.0[478]\..*""")
        private val DELIMITER = byteArrayOf(0, 0, 0, 1, 9, 0xF0.toByte())
    }
}
