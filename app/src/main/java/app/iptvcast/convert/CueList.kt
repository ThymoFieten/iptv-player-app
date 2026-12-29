package app.iptvcast.convert

import android.graphics.Typeface
import android.text.Spanned
import android.text.style.StyleSpan
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CueDecoder
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import java.util.Locale
import java.util.TreeMap

/** Leaves out a subtitle that is broken, instead of giving up on the whole video. */
@OptIn(UnstableApi::class)
class ForgivingSubtitles : SubtitleParser.Factory {
    private val real = DefaultSubtitleParserFactory()

    override fun supportsFormat(format: Format) = real.supportsFormat(format)
    override fun getCueReplacementBehavior(format: Format) = real.getCueReplacementBehavior(format)

    override fun create(format: Format): SubtitleParser {
        val parser = real.create(format)
        return object : SubtitleParser by parser {
            override fun parse(data: ByteArray, offset: Int, length: Int, outputOptions: SubtitleParser.OutputOptions, output: Consumer<CuesWithTiming>) = try {
                parser.parse(data, offset, length, outputOptions, output)
            } catch (_: RuntimeException) {
            }
        }
    }
}

/** The subtitles of one language, as far as the file was read. Media3 brings all kinds of text subtitles into one form. */
@OptIn(UnstableApi::class)
class CueList {
    private class Line(val endUs: Long, val text: String)

    private val decoder = CueDecoder()
    private val lines = TreeMap<Long, Line>()

    fun add(sample: Sample) {
        val decoded = decoder.decode(sample.timeUs, sample.data, 0, sample.data.size)
        val start = if (decoded.startTimeUs == C.TIME_UNSET) sample.timeUs else decoded.startTimeUs
        val text = decoded.cues.mapNotNull { it.text }.map(::plain).filter { it.isNotBlank() }.joinToString("\n")
        // Without an end it stays until the next one, which can be an empty one.
        lines[start] = Line(if (decoded.durationUs == C.TIME_UNSET) C.TIME_UNSET else start + decoded.durationUs, text)
    }

    /** The lines between two moments as a WebVTT file. [baseUs] is what the video adds to its times. */
    fun webVtt(fromUs: Long, toUs: Long, baseUs: Long) = buildString {
        append("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:${baseUs * 9 / 100},LOCAL:00:00:00.000\n\n")
        for ((start, line) in lines.headMap(toUs)) {
            val end = if (line.endUs != C.TIME_UNSET) line.endUs else lines.higherKey(start) ?: (start + LONGEST_US)
            if (end <= fromUs || end <= start || line.text.isEmpty()) continue
            append("${time(start)} --> ${time(end)}\n${line.text}\n\n")
        }
    }

    private fun time(us: Long): String {
        val ms = us / 1_000
        return "%02d:%02d:%02d.%03d".format(Locale.ROOT, ms / 3_600_000, ms / 60_000 % 60, ms / 1_000 % 60, ms % 1_000)
    }

    /** Keeps italics, which often mark a voice from elsewhere. An empty line would end the subtitle early. */
    private fun plain(text: CharSequence): String {
        val italics = (text as? Spanned)?.getSpans(0, text.length, StyleSpan::class.java).orEmpty().filter { it.style and Typeface.ITALIC != 0 }
        val marked = StringBuilder()
        text.forEachIndexed { i, char ->
            if (italics.any { text.getSpanStartOf(it) == i }) marked.append("<i>")
            marked.append(when (char) { '&' -> "&amp;"; '<' -> "&lt;"; '>' -> "&gt;"; else -> char.toString() })
            if (italics.any { text.getSpanEndOf(it) == i + 1 }) marked.append("</i>")
        }
        return marked.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun CharSequence.getSpanStartOf(span: StyleSpan) = (this as Spanned).getSpanStart(span)
    private fun CharSequence.getSpanEndOf(span: StyleSpan) = (this as Spanned).getSpanEnd(span)

    private companion object {
        const val LONGEST_US = 6_000_000L
    }
}
