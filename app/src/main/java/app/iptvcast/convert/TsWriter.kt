package app.iptvcast.convert

import java.io.ByteArrayOutputStream

class Frame(val ptsUs: Long, val dtsUs: Long, val isKey: Boolean, val data: ByteArray)

/**
 * Builds one MPEG-TS segment from H.264 (Annex B) and AAC (ADTS) frames.
 *
 * Players can reject a stream when its packet counters jump, and segments can be made in any order. So every segment
 * uses a multiple of 16 packets for each stream, which makes all counters start and end at 0.
 */
class TsWriter(private val hasAudio: Boolean) {
    private val out = ByteArrayOutputStream()
    private val counters = HashMap<Int, Int>()

    fun write(video: List<Frame>, audio: List<Frame>): ByteArray {
        repeat(COUNTER_CYCLE) {
            section(PID_PAT, byteArrayOf(0x00, 0xB0.toByte(), 13, 0, 1, 0xC1.toByte(), 0, 0, 0, 1, (0xE0 or (PID_PMT shr 8)).toByte(), PID_PMT.toByte()))
            section(PID_PMT, pmt())
        }
        val videoPackets = packets(video.map { Pes(0xE0, it, withClock = true) })
        val audioPackets = packets(audio.map { Pes(0xC0, it, withClock = false) })
        var nextAudio = 0
        for (pes in videoPackets) {
            while (nextAudio < audio.size && audio[nextAudio].dtsUs <= pes.frame.dtsUs) write(PID_AUDIO, audioPackets[nextAudio++])
            write(PID_VIDEO, pes)
        }
        while (nextAudio < audio.size) write(PID_AUDIO, audioPackets[nextAudio++])
        return out.toByteArray()
    }

    private fun pmt(): ByteArray {
        val streams = stream(0x1B, PID_VIDEO) + if (hasAudio) stream(0x0F, PID_AUDIO) else byteArrayOf()
        val length = 9 + streams.size + 4
        return byteArrayOf(
            0x02, 0xB0.toByte(), length.toByte(), 0, 1, 0xC1.toByte(), 0, 0,
            (0xE0 or (PID_VIDEO shr 8)).toByte(), PID_VIDEO.toByte(), 0xF0.toByte(), 0,
        ) + streams
    }

    private fun stream(type: Int, pid: Int) = byteArrayOf(type.toByte(), (0xE0 or (pid shr 8)).toByte(), pid.toByte(), 0xF0.toByte(), 0)

    private fun section(pid: Int, content: ByteArray) {
        val crc = crc32(content)
        val payload = byteArrayOf(0) + content + ByteArray(4) { (crc ushr (24 - 8 * it)).toByte() }
        header(pid, start = true, adaptation = false)
        out.write(payload)
        repeat(PACKET - 4 - payload.size) { out.write(0xFF) }
    }

    private fun header(pid: Int, start: Boolean, adaptation: Boolean) {
        val counter = counters[pid] ?: 0
        counters[pid] = (counter + 1) and 0xF
        out.write(0x47)
        out.write((if (start) 0x40 else 0) or (pid shr 8))
        out.write(pid and 0xFF)
        out.write((if (adaptation) 0x30 else 0x10) or counter)
    }

    /** Spreads the last frames over more packets than needed, up to a full counter cycle. */
    private fun packets(list: List<Pes>): List<Pes> {
        var extra = Math.floorMod(-list.sumOf { it.packets }, COUNTER_CYCLE)
        for (pes in list.asReversed()) {
            // The first packet keeps the whole header, and the others need at least a byte each.
            val possible = minOf(extra, pes.data.size - FIRST_PACKET_BYTES - pes.packets).coerceAtLeast(0)
            pes.packets += possible
            extra -= possible
        }
        return list
    }

    private inner class Pes(streamId: Int, val frame: Frame, withClock: Boolean) {
        val data: ByteArray
        /** Contents of the adaptation field of the first packet, or null for no field. */
        val firstField: ByteArray?
        var packets: Int

        init {
            val pts = frame.ptsUs * 9 / 100
            val dts = frame.dtsUs * 9 / 100
            val times = if (pts == dts) timestamp(2, pts) else timestamp(3, pts) + timestamp(1, dts)
            val length = 3 + times.size + frame.data.size
            val sized = if (length > 0xFFFF || streamId == 0xE0) 0 else length
            data = byteArrayOf(
                0, 0, 1, streamId.toByte(), (sized shr 8).toByte(), sized.toByte(),
                0x80.toByte(), (if (pts == dts) 0x80 else 0xC0).toByte(), times.size.toByte(),
            ) + times + frame.data
            firstField = if (withClock) clock(dts - CLOCK_LEAD, frame.isKey) else null
            val firstRoom = PAYLOAD - (firstField?.let { it.size + 1 } ?: 0)
            packets = 1 + (maxOf(0, data.size - firstRoom) + PAYLOAD - 1) / PAYLOAD
        }
    }

    private fun write(pid: Int, pes: Pes) {
        var position = 0
        for (packet in 0 until pes.packets) {
            var field = if (packet == 0) pes.firstField else null
            val room = PAYLOAD - (field?.let { it.size + 1 } ?: 0)
            val packetsAfter = pes.packets - packet - 1
            val count = minOf(room, pes.data.size - position - packetsAfter)
            val missing = room - count
            if (missing > 0) {
                field = when {
                    field != null -> field + ByteArray(missing) { -1 }
                    missing == 1 -> byteArrayOf()
                    else -> byteArrayOf(0) + ByteArray(missing - 2) { -1 }
                }
            }
            header(pid, packet == 0, field != null)
            if (field != null) {
                out.write(field.size)
                out.write(field)
            }
            out.write(pes.data, position, count)
            position += count
        }
    }

    private fun clock(time: Long, isKey: Boolean): ByteArray {
        val base = time.coerceAtLeast(0) and 0x1FFFFFFFF
        return byteArrayOf(
            (if (isKey) 0x50 else 0x10).toByte(),
            (base shr 25).toByte(), (base shr 17).toByte(), (base shr 9).toByte(), (base shr 1).toByte(),
            (((base and 1) shl 7) or 0x7E).toByte(), 0,
        )
    }

    private fun timestamp(marker: Int, value: Long) = byteArrayOf(
        ((marker shl 4) or ((value shr 29).toInt() and 0x0E) or 1).toByte(),
        (value shr 22).toByte(), (((value shr 14).toInt() and 0xFE) or 1).toByte(),
        (value shr 7).toByte(), (((value shl 1).toInt() and 0xFE) or 1).toByte(),
    )

    private fun crc32(data: ByteArray): Int {
        var crc = -1
        for (byte in data) {
            crc = crc xor (byte.toInt() shl 24)
            repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
        }
        return crc
    }

    private companion object {
        const val PACKET = 188
        const val PAYLOAD = PACKET - 4
        const val COUNTER_CYCLE = 16
        const val FIRST_PACKET_BYTES = 24
        const val PID_PAT = 0
        const val PID_PMT = 0x1000
        const val PID_VIDEO = 0x100
        const val PID_AUDIO = 0x101
        const val CLOCK_LEAD = 9_000L
    }
}
