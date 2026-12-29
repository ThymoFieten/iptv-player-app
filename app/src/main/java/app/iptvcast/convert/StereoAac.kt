package app.iptvcast.convert

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Turns an audio track into AAC frames that every Chromecast plays. */
interface AudioConverter : Closeable {
    fun add(sample: Sample)
    fun finish()
}

fun audioConverter(format: Format, onFrame: (Frame) -> Unit): AudioConverter =
    if (format.sampleMimeType == MimeTypes.AUDIO_AAC && format.channelCount in 1..2) CopyAac(format, onFrame) else StereoAac(format, onFrame)

/** Mono and stereo AAC only needs its header back. */
@OptIn(UnstableApi::class)
private class CopyAac(format: Format, private val onFrame: (Frame) -> Unit) : AudioConverter {
    // The first bytes of the track description: 5 bits object type, 4 bits sample rate, 4 bits channels.
    private val config = format.initializationData.firstOrNull()?.takeIf { it.size >= 2 }
    private val rateIndex = config?.let { ((it[0].toInt() and 7) shl 1) or ((it[1].toInt() and 0x80) shr 7) }?.takeIf { it in RATES.indices }
        ?: rateIndex(format.sampleRate)
    private val channels = config?.let { (it[1].toInt() shr 3) and 0xF }?.takeIf { it in 1..2 } ?: format.channelCount

    override fun add(sample: Sample) = onFrame(Frame(sample.timeUs, sample.timeUs, false, adts(rateIndex, channels, sample.data.size) + sample.data))
    override fun finish() = Unit
    override fun close() = Unit
}

/** Decodes any audio this phone knows, mixes it down to stereo and encodes it as AAC. */
@OptIn(UnstableApi::class)
private class StereoAac(format: Format, private val onFrame: (Frame) -> Unit) : AudioConverter {
    private val decoder: MediaCodec
    private var encoder: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()
    private var rate = 0
    private var channels = 0

    init {
        val mime = format.sampleMimeType.orEmpty()
        val created = try {
            MediaCodec.createDecoderByType(mime)
        } catch (e: IOException) {
            throw UnsupportedVideo("${mime.substringAfter('/')} sound")
        } catch (e: IllegalArgumentException) {
            throw UnsupportedVideo("${mime.substringAfter('/')} sound")
        }
        decoder = created
        try {
            created.configure(MediaFormatUtil.createMediaFormatFromFormat(format), null, null, 0)
            created.start()
        } catch (e: RuntimeException) {
            created.release()
            throw UnsupportedVideo("${mime.substringAfter('/')} sound")
        }
    }

    override fun add(sample: Sample) {
        while (true) {
            val index = decoder.dequeueInputBuffer(WAIT_US)
            if (index >= 0) {
                decoder.getInputBuffer(index)!!.put(sample.data)
                decoder.queueInputBuffer(index, 0, sample.data.size, sample.timeUs, 0)
                drainDecoder(0)
                return
            }
            drainDecoder(WAIT_US)
        }
    }

    override fun finish() {
        var index = decoder.dequeueInputBuffer(WAIT_US)
        while (index < 0) {
            drainDecoder(WAIT_US)
            index = decoder.dequeueInputBuffer(WAIT_US)
        }
        decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        val deadline = System.nanoTime() + 5_000_000_000
        while (!drainDecoder(WAIT_US) && System.nanoTime() < deadline) { /* The condition does the work. */ }
    }

    /** Returns true once everything came out. */
    private fun drainDecoder(waitUs: Long): Boolean {
        while (true) {
            val index = decoder.dequeueOutputBuffer(info, waitUs)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                readOutputFormat()
            } else if (index >= 0) {
                val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0) {
                    if (rate == 0) readOutputFormat()
                    val buffer = decoder.getOutputBuffer(index)!!
                    buffer.position(info.offset).limit(info.offset + info.size)
                    encode(toStereo(buffer.slice().order(ByteOrder.nativeOrder()), channels), info.presentationTimeUs)
                }
                decoder.releaseOutputBuffer(index, false)
                if (ended) {
                    if (encoder != null) encode(ByteArray(0), 0, end = true)
                    return true
                }
            } else {
                return false
            }
        }
    }

    private fun readOutputFormat() {
        val output = decoder.outputFormat
        channels = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val newRate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        if (output.containsKey(MediaFormat.KEY_PCM_ENCODING) && output.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT) {
            throw UnsupportedVideo("an unusual sound format")
        }
        if (newRate == rate) return
        encoder?.release()
        rate = newRate
        val target = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 2)
        target.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        target.setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(target, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }

    private fun encode(pcm: ByteArray, timeUs: Long, end: Boolean = false) {
        val encoder = encoder!!
        var position = 0
        while (position < pcm.size || end) {
            val index = encoder.dequeueInputBuffer(WAIT_US)
            if (index >= 0) {
                val buffer = encoder.getInputBuffer(index)!!
                val count = minOf(buffer.capacity() / FRAME_BYTES * FRAME_BYTES, pcm.size - position)
                buffer.put(pcm, position, count)
                val time = timeUs + position / FRAME_BYTES * 1_000_000L / rate
                encoder.queueInputBuffer(index, 0, count, time, if (end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                position += count
                if (end) break
            }
            drainEncoder(0)
        }
        if (end) {
            val deadline = System.nanoTime() + 5_000_000_000
            while (!drainEncoder(WAIT_US) && System.nanoTime() < deadline) { /* The condition does the work. */ }
        } else {
            drainEncoder(0)
        }
    }

    private fun drainEncoder(waitUs: Long): Boolean {
        val encoder = encoder!!
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, waitUs)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (index < 0) return false
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val header = adts(rateIndex(rate), 2, info.size)
                val data = header.copyOf(header.size + info.size)
                encoder.getOutputBuffer(index)!!.apply { position(info.offset) }.get(data, header.size, info.size)
                onFrame(Frame(info.presentationTimeUs, info.presentationTimeUs, false, data))
            }
            encoder.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
        }
    }

    override fun close() {
        decoder.release()
        encoder?.release()
    }

    private companion object {
        const val WAIT_US = 10_000L
        const val FRAME_BYTES = 4
    }
}

/** Mixes 16 bit sound down to stereo. Android orders channels as left, right, centre, bass, back, side. */
fun toStereo(pcm: ByteBuffer, channels: Int): ByteArray {
    val input = pcm.asShortBuffer()
    val frames = input.remaining() / channels
    val result = ByteBuffer.allocate(frames * 4).order(ByteOrder.nativeOrder())
    val frame = ShortArray(channels)
    repeat(frames) {
        input.get(frame)
        var left = frame[0].toFloat()
        var right = (if (channels > 1) frame[1] else frame[0]).toFloat()
        if (channels > 2) {
            val hasCentre = channels != 4
            val centre = if (hasCentre) frame[2] * SIDE else 0f
            left += centre
            right += centre
            // Behind the front channels and bass come pairs of back and side speakers. Bass is left out, as usual.
            var pair = if (channels >= 6) 4 else if (hasCentre) 3 else 2
            while (pair + 1 < channels) {
                left += frame[pair] * SIDE
                right += frame[pair + 1] * SIDE
                pair += 2
            }
            left *= SURROUND_LEVEL
            right *= SURROUND_LEVEL
        }
        result.putShort(left.toInt().coerceIn(-32768, 32767).toShort())
        result.putShort(right.toInt().coerceIn(-32768, 32767).toShort())
    }
    return result.array()
}

private const val SIDE = 0.707f
private const val SURROUND_LEVEL = 0.5f
internal val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

private fun rateIndex(rate: Int) = RATES.indexOf(rate).also { if (it < 0) throw UnsupportedVideo("sound at $rate Hz") }

private fun adts(rateIndex: Int, channels: Int, size: Int): ByteArray {
    val length = size + 7
    return byteArrayOf(
        0xFF.toByte(), 0xF1.toByte(), ((1 shl 6) or (rateIndex shl 2)).toByte(),
        ((channels shl 6) or (length shr 11)).toByte(), (length shr 3).toByte(), (((length and 7) shl 5) or 0x1F).toByte(), 0xFC.toByte(),
    )
}
