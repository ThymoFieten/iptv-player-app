package app.iptvcast.convert

import androidx.annotation.OptIn
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.NalUnitUtil
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/** What a player has to know about the picture before the first frame. */
interface PictureSetup {
    val width: Int
    val height: Int

    /** For the playlist. */
    val codec: String

    /** For the playlist, so that the TV switches to HDR. Null when the file does not say. */
    val range: String? get() = null

    fun sampleEntry(): ByteArray

    /** Turns a frame with start codes into one with lengths, without what is in the description already. */
    fun frame(data: ByteArray): ByteArray
}

private fun withLengths(units: List<ByteArray>): ByteArray {
    val result = Bytes(units.sumOf { it.size + 4 })
    units.forEach { result.u32(it.size).raw(it) }
    return result.done()
}

private fun pictureEntry(width: Int, height: Int) =
    Bytes().zeros(6).u16(1).zeros(16).u16(width).u16(height).u32(0x480000).u32(0x480000).u32(0).u16(1).zeros(32).u16(24).u16(0xFFFF)

/** H.264 normally goes out as TS. In MP4 it shows whether a TV that refuses HEVC refuses MP4 parts or HEVC itself. */
@OptIn(UnstableApi::class)
class AvcSetup(format: Format) : PictureSetup {
    private val sets = format.initializationData.flatMap(::nalUnits)
    private val sps = sets.first { it[0].toInt() and 0x1F == 7 }
    private val pps = sets.filter { it[0].toInt() and 0x1F == 8 }
    override val width = format.width
    override val height = format.height
    override val codec = "avc1." + (1..3).joinToString("") { "%02X".format(sps[it]) }

    override fun sampleEntry(): ByteArray {
        val config = Bytes().u8(1).u8(sps[1].toInt()).u8(sps[2].toInt()).u8(sps[3].toInt()).u8(0xFF).u8(0xE1).u16(sps.size).raw(sps).u8(pps.size)
        pps.forEach { config.u16(it.size).raw(it) }
        return box("avc1", pictureEntry(width, height).raw(box("avcC", config)))
    }

    override fun frame(data: ByteArray) = withLengths(nalUnits(data).filter { it[0].toInt() and 0x1F !in 7..9 })
}

@OptIn(UnstableApi::class)
class HevcSetup(format: Format) : PictureSetup {
    /** The parameter sets, without start codes. */
    private val sets = format.initializationData.flatMap(::nalUnits)
    private val sps = sets.firstOrNull { nalType(it) == SPS } ?: throw UnsupportedVideo("HEVC without a description")
    private val parsed = try {
        NalUnitUtil.parseH265SpsNalUnit(sps, 0, sps.size, null)
    } catch (_: RuntimeException) {
        throw UnsupportedVideo("HEVC with an unreadable description")
    }
    private val color: ColorInfo? = format.colorInfo

    /** Profile, tier, compatibility, constraints and level: 12 bytes. */
    private val profile = unescaped(sps).copyOfRange(3, 15)
    override val width = if (format.width > 0) format.width else parsed.width
    override val height = if (format.height > 0) format.height else parsed.height

    /** Such as hvc1.2.4.L153.B0. */
    override val codec: String = buildString {
        val first = profile[0].toInt() and 0xFF
        append("hvc1.").append(listOf("", "A", "B", "C")[first shr 6]).append(first and 0x1F)
        val compatibility = (1..4).fold(0) { all, i -> (all shl 8) or (profile[i].toInt() and 0xFF) }
        append('.').append(Integer.toHexString(Integer.reverse(compatibility)).uppercase())
        append(if (first and 0x20 != 0) ".H" else ".L").append(profile[11].toInt() and 0xFF)
        profile.copyOfRange(5, 11).dropLastWhile { it.toInt() == 0 }.forEach { append('.').append(Integer.toHexString(it.toInt() and 0xFF).uppercase()) }
    }

    override val range: String? = when (transfer()) {
        16 -> "PQ"
        18 -> "HLG"
        1, 6, 14, 15 -> "SDR"
        else -> null
    }

    private fun transfer() = color?.let { ColorInfo.colorTransferToIsoTransferCharacteristics(it.colorTransfer) } ?: -1

    override fun sampleEntry(): ByteArray {
        val config = Bytes()
        config.u8(1).raw(profile)
        config.u16(0xF000).u8(0xFC).u8(0xFC or parsed.chromaFormatIdc)
        config.u8(0xF8 or parsed.bitDepthLumaMinus8).u8(0xF8 or parsed.bitDepthChromaMinus8)
        // No fixed frame rate, one layer, and frames that start with a length of 4 bytes.
        config.u16(0).u8(0x0F)
        val kinds = listOf(VPS, SPS, PPS).associateWith { type -> sets.filter { nalType(it) == type } }.filterValues { it.isNotEmpty() }
        config.u8(kinds.size)
        kinds.forEach { (type, units) ->
            config.u8(0x80 or type).u16(units.size)
            units.forEach { config.u16(it.size).raw(it) }
        }
        val entry = pictureEntry(width, height)
        entry.raw(box("hvcC", config))
        val primaries = color?.let { ColorInfo.colorSpaceToIsoColorPrimaries(it.colorSpace) } ?: -1
        val matrix = color?.let { ColorInfo.colorSpaceToIsoMatrixCoefficients(it.colorSpace) } ?: -1
        if (primaries >= 0 && matrix >= 0 && transfer() >= 0) {
            val full = if (color?.colorRange == androidx.media3.common.C.COLOR_RANGE_FULL) 0x80 else 0
            entry.raw(box("colr", Bytes().text("nclx").u16(primaries).u16(transfer()).u16(matrix).u8(full)))
        }
        return box("hvc1", entry)
    }

    /**
     * Also leaves out the extra layer of Dolby Vision, which a Chromecast without it cannot use.
     */
    override fun frame(data: ByteArray) =
        withLengths(nalUnits(data).filter { unit -> nalType(unit) !in DOLBY_VISION && (nalType(unit) !in VPS..PPS || sets.none(unit::contentEquals)) })

    private companion object {
        const val VPS = 32
        const val SPS = 33
        const val PPS = 34
        val DOLBY_VISION = 62..63
    }
}

private fun nalType(unit: ByteArray) = unit[0].toInt() shr 1 and 0x3F

/** The parts between the start codes (0 0 1, often with another 0 in front). */
fun nalUnits(data: ByteArray): List<ByteArray> {
    val units = ArrayList<ByteArray>()
    var start = -1
    var i = 0
    fun finish(end: Int) {
        if (start < 0) return
        var stop = end
        // A unit never ends in 0, so these belong to the next start code.
        while (stop > start && data[stop - 1].toInt() == 0) stop--
        if (stop - start >= 2) units += data.copyOfRange(start, stop)
    }
    while (i + 2 < data.size) {
        val third = data[i + 2].toInt()
        if (third != 0 && third != 1) {
            i += 3
        } else if (third == 1 && data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
            finish(i)
            i += 3
            start = i
        } else {
            i++
        }
    }
    finish(data.size)
    return units
}

/** Removes the 3 that keeps 0 0 3 from looking like a start code. */
private fun unescaped(unit: ByteArray): ByteArray {
    val result = Bytes(unit.size)
    var zeros = 0
    for (byte in unit) {
        if (zeros >= 2 && byte.toInt() == 3) {
            zeros = 0
            continue
        }
        zeros = if (byte.toInt() == 0) zeros + 1 else 0
        result.u8(byte.toInt())
    }
    return result.done()
}

/**
 * Builds fragmented MP4 segments from encoded pictures and AAC (ADTS) frames, because Chromecasts take no HEVC in TS.
 * Unlike TS this needs a separate start, [header], which the playlist names once.
 */
class Mp4Writer(private val picture: PictureSetup?, private val hasAudio: Boolean) {
    /** Known once a segment with sound was made, because the converter chooses the rate. */
    private var sound: Sound? = null

    /** Everything about the video except its frames. Call after [write]. */
    fun header(): ByteArray {
        val sound = sound
        val movie = Bytes().raw(movieHeader())
        if (picture != null) movie.raw(track(VIDEO, VIDEO_SCALE, "vide", box("vmhd", Bytes().u32(1).zeros(8)), picture.sampleEntry(), picture.width, picture.height))
        if (sound != null) movie.raw(track(AUDIO, sound.rate, "soun", box("smhd", Bytes().zeros(8)), sound.sampleEntry(), 0, 0))
        val extends = Bytes()
        for (id in listOfNotNull(VIDEO.takeIf { picture != null }, AUDIO.takeIf { sound != null })) extends.raw(box("trex", Bytes().u32(0).u32(id).u32(1).zeros(12)))
        movie.raw(box("mvex", extends))
        val type = box("ftyp", Bytes().text("iso6").u32(0).text("iso6").text("isom").text("mp41"))
        return type + box("moov", movie)
    }

    /** The [video] has to come from [PictureSetup.frame]. A part made again has to be the same, so its [sequence] number is too. Writes straight to [out], because a part of a 4K film is large. */
    fun write(sequence: Int, video: List<Frame>, audio: List<Frame>, out: OutputStream) {
        if (hasAudio && sound == null) sound = audio.firstOrNull()?.let { Sound(it.data) }
        val sound = sound
        val sounds = if (sound == null) emptyList() else audio
        val mdatSize = video.sumOf { it.data.size } + sounds.sumOf { it.data.size - ADTS }
        // The parts say how far their frames are from the start, which depends on the size of the parts themselves.
        val headSize = moof(sequence, video, sounds, 0).size
        out.write(moof(sequence, video, sounds, headSize + 8))
        out.write(Bytes().u32(mdatSize + 8).text("mdat").done())
        video.forEach { out.write(it.data) }
        sounds.forEach { out.write(it.data, ADTS, it.data.size - ADTS) }
    }

    /**
     * The start of a file of which the parts do not exist yet, [size] bytes long. Its index says where every part is going
     * to be: part i lasts [lengthsUs] and gets [slots] bytes. Players use it to jump, and to know the length of the film.
     */
    fun fileHeader(size: Int, startUs: Long, lengthsUs: List<Long>, slots: List<Int>): ByteArray {
        /** The same for picture and sound, except for its distance to the first part. Chrome ignores them unless there is one for each, that counts time like its track. */
        fun index(track: Int, scale: Int, distance: Int): ByteArray {
            val index = Bytes().u32(0).u32(track).u32(scale).u32((startUs * scale / 1_000_000).toInt()).u32(distance).u16(0).u16(slots.size)
            // Every part starts with a picture that needs no other.
            slots.forEachIndexed { i, slot -> index.u32(slot).u32((lengthsUs[i] * scale / 1_000_000).toInt()).u32(0x90000000.toInt()) }
            return box("sidx", index)
        }
        val start = header()
        val last = sound?.let { index(AUDIO, it.rate, 0) } ?: ByteArray(0)
        val indexes = index(VIDEO, VIDEO_SCALE, last.size) + last
        return start + padding(size - start.size - indexes.size) + indexes
    }

    private fun moof(sequence: Int, video: List<Frame>, sounds: List<Frame>, dataOffset: Int): ByteArray {
        val content = Bytes().raw(box("mfhd", Bytes().u32(0).u32(sequence)))
        if (video.isNotEmpty()) {
            val times = video.map { it.dtsUs * VIDEO_SCALE / 1_000_000 }
            val average = if (times.size > 1) ((times.last() - times.first()) / (times.size - 1)).toInt() else VIDEO_SCALE / 25
            // Version 1 allows a frame to be shown before its decoding time.
            val run = Bytes().u32(0x01000F01).u32(video.size).u32(dataOffset)
            video.forEachIndexed { i, frame ->
                run.u32(if (i < times.lastIndex) (times[i + 1] - times[i]).toInt().coerceAtLeast(0) else average)
                run.u32(frame.data.size)
                run.u32(if (frame.isKey) 0x02000000 else 0x01010000)
                run.u32((frame.ptsUs * VIDEO_SCALE / 1_000_000 - times[i]).toInt())
            }
            content.raw(box("traf", Bytes().raw(box("tfhd", Bytes().u32(0x020000).u32(VIDEO))).raw(decodeTime(times.first())).raw(box("trun", run))))
        }
        val sound = sound
        if (sound != null && sounds.isNotEmpty()) {
            val run = Bytes().u32(0x000201).u32(sounds.size).u32(dataOffset + video.sumOf { it.data.size })
            sounds.forEach { run.u32(it.data.size - ADTS) }
            val header = box("tfhd", Bytes().u32(0x020028).u32(AUDIO).u32(AAC_FRAME).u32(0x02000000))
            content.raw(box("traf", Bytes().raw(header).raw(decodeTime(sounds.first().ptsUs * sound.rate / 1_000_000)).raw(box("trun", run))))
        }
        return box("moof", content)
    }

    private fun decodeTime(time: Long) = box("tfdt", Bytes().u32(0x01000000).u32((time ushr 32).toInt()).u32(time.toInt()))

    private fun movieHeader() = box(
        "mvhd",
        Bytes().u32(0).zeros(8).u32(1000).u32(0).u32(0x10000).u16(0x100).zeros(10).raw(MATRIX).zeros(24).u32(3),
    )

    private fun track(id: Int, scale: Int, kind: String, mediaHeader: ByteArray, entry: ByteArray, width: Int, height: Int): ByteArray {
        val header = Bytes().u32(3).zeros(8).u32(id).u32(0).u32(0).zeros(8).u16(0).u16(0).u16(if (kind == "soun") 0x100 else 0).u16(0).raw(MATRIX).u32(width shl 16).u32(height shl 16)
        val data = box("dinf", Bytes().raw(box("dref", Bytes().u32(0).u32(1).raw(box("url ", Bytes().u32(1))))))
        val table = Bytes().raw(box("stsd", Bytes().u32(0).u32(1).raw(entry)))
        table.raw(box("stts", Bytes().zeros(8))).raw(box("stsc", Bytes().zeros(8))).raw(box("stsz", Bytes().zeros(12))).raw(box("stco", Bytes().zeros(8)))
        val media = Bytes().raw(box("mdhd", Bytes().u32(0).zeros(8).u32(scale).u32(0).u16(0x55C4).u16(0)))
        media.raw(box("hdlr", Bytes().zeros(8).text(kind).zeros(13)))
        media.raw(box("minf", Bytes().raw(mediaHeader).raw(data).raw(box("stbl", table))))
        return box("trak", Bytes().raw(box("tkhd", header)).raw(box("mdia", media)))
    }

    /** Reads what the ADTS header of a frame says. */
    private class Sound(frame: ByteArray) {
        private val rateIndex = frame[2].toInt() shr 2 and 0xF
        private val channels = (frame[2].toInt() and 1 shl 2) or (frame[3].toInt() shr 6 and 3)
        private val objectType = (frame[2].toInt() shr 6 and 3) + 1
        val rate = RATES[rateIndex]

        fun sampleEntry(): ByteArray {
            val config = Bytes().u16((objectType shl 11) or (rateIndex shl 7) or (channels shl 3)).done()
            val decoder = Bytes().u8(0x40).u8(0x15).zeros(11).raw(descriptor(5, config)).done()
            val stream = descriptor(3, Bytes().u16(0).u8(0).raw(descriptor(4, decoder)).raw(descriptor(6, byteArrayOf(2))).done())
            val entry = Bytes().zeros(6).u16(1).zeros(8).u16(channels).u16(16).u32(0).u32(if (rate < 0x10000) rate shl 16 else 0)
            return box("mp4a", entry.raw(box("esds", Bytes().u32(0).raw(stream))))
        }

        private fun descriptor(tag: Int, content: ByteArray) = byteArrayOf(tag.toByte(), content.size.toByte()) + content
    }

    private companion object {
        const val VIDEO = 1
        const val AUDIO = 2
        const val VIDEO_SCALE = 90_000
        const val AAC_FRAME = 1024
        const val ADTS = 7
        val MATRIX = Bytes().u32(0x10000).zeros(12).u32(0x10000).zeros(12).u32(0x40000000).done()
    }
}

/** A box that players skip. */
fun padding(size: Int): ByteArray = Bytes(size).u32(size).text("free").zeros(size - 8).done()

private fun box(type: String, content: Bytes): ByteArray {
    val data = content.done()
    return Bytes(data.size + 8).u32(data.size + 8).text(type).raw(data).done()
}

/** Writes numbers with the highest byte first. */
private class Bytes(size: Int = 64) {
    private val out = ByteArrayOutputStream(size)

    fun u8(value: Int) = apply { out.write(value) }
    fun u16(value: Int) = u8(value shr 8).u8(value)
    fun u32(value: Int) = u16(value shr 16).u16(value)
    fun zeros(count: Int) = raw(ByteArray(count))
    fun text(value: String) = raw(value.toByteArray(Charsets.ISO_8859_1))
    fun raw(value: ByteArray) = apply { out.write(value, 0, value.size) }
    fun done(): ByteArray = out.toByteArray()
}
