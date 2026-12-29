package app.iptvcast

import android.content.Context
import android.graphics.Color
import androidx.core.net.toUri
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.HlsVideoSegmentFormat
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.TextTrackStyle
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.images.WebImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors

data class CastDevice(val name: String, val model: String)

/** [durationMs] is 0 for live channels. */
data class NowOnTv(
    val title: String, val paused: Boolean, val positionMs: Long, val durationMs: Long,
    /** The [Video.key], if this app started it. */
    val key: String? = null,
) {
    fun shows(video: Video) = if (key != null) key == video.key else title == video.name
}

/** Sends channels to the connected Chromecast and finds out whether they really play. Main thread only. */
class Caster(
    context: Context,
    private val onDeviceChanged: (CastDevice?) -> Unit,
    /** Called with what the TV shows, or null when it shows nothing. Then also tells whether the video played to its end. */
    private val onNowPlaying: (NowOnTv?, Boolean) -> Unit,
    private val onUnavailable: () -> Unit,
) {
    private var castContext: CastContext? = null
    private val session: CastSession? get() = castContext?.sessionManager?.currentCastSession?.takeIf { it.isConnected }

    private val statusCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = reportNowPlaying()
        override fun onMetadataUpdated() = reportNowPlaying()
    }
    private val progressListener = RemoteMediaClient.ProgressListener { _, _ -> reportNowPlaying() }

    private val listener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) = update(session)
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = update(session)
        override fun onSessionEnded(session: CastSession, error: Int) = ended()
        override fun onSessionSuspended(session: CastSession, reason: Int) = Unit // Wi-Fi hiccups are followed by a resume or an end.
        override fun onSessionStartFailed(session: CastSession, error: Int) = ended()
        override fun onSessionResumeFailed(session: CastSession, error: Int) = ended()
        override fun onSessionStarting(session: CastSession) = Unit
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionEnding(session: CastSession) = Unit
    }

    init {
        CastContext.getSharedInstance(context, Executors.newSingleThreadExecutor())
            .addOnSuccessListener {
                castContext = it
                it.sessionManager.addSessionManagerListener(listener, CastSession::class.java)
                session?.let(::update)
            }
            .addOnFailureListener { onUnavailable() }
    }

    private fun update(session: CastSession) {
        val device = session.castDevice
        onDeviceChanged(CastDevice(device?.friendlyName ?: "Chromecast", device?.modelName.orEmpty()))
        session.remoteMediaClient?.let {
            it.unregisterCallback(statusCallback)
            it.registerCallback(statusCallback)
            it.removeProgressListener(progressListener)
            it.addProgressListener(progressListener, 1_000)
        }
        reportNowPlaying()
    }

    private fun ended() {
        onDeviceChanged(null)
        onNowPlaying(null, false)
    }

    private fun reportNowPlaying() {
        val remote = (session ?: return).remoteMediaClient // Without a session this is a Wi-Fi hiccup; the TV plays on.
        val client = remote?.takeIf { it.hasMediaSession() && it.playerState != MediaStatus.PLAYER_STATE_IDLE }
        val media = client?.mediaInfo
        val title = media?.metadata?.getString(MediaMetadata.KEY_TITLE)
        if (media == null || title == null) return onNowPlaying(null, remote?.idleReason == MediaStatus.IDLE_REASON_FINISHED)
        val live = media.streamType == MediaInfo.STREAM_TYPE_LIVE
        onNowPlaying(NowOnTv(title, client.isPaused, client.approximateStreamPosition, if (live) 0 else client.streamDuration.coerceAtLeast(0), media.metadata?.getString(KEY_VIDEO)), false)
    }

    fun stop() {
        session?.remoteMediaClient?.takeIf { it.hasMediaSession() }?.stop()
    }

    fun disconnect() {
        castContext?.sessionManager?.endCurrentSession(true)
    }

    /** The address of this phone that the Chromecast can reach. */
    suspend fun phoneAddress(): InetAddress? {
        val device = session?.castDevice?.inetAddress ?: return null
        return withContext(Dispatchers.IO) { localAddressTowards(device) }
    }

    /**
     * Turns on subtitles number [index] of the [count] in the stream, or none for -1. Returns null once the TV confirms, otherwise the reason.
     * The TV reads the list out of the stream itself, which can take a moment.
     */
    suspend fun showSubtitles(index: Int, count: Int): String? {
        repeat(SUBTITLE_SECONDS) {
            val client = session?.remoteMediaClient ?: return "no Chromecast connected"
            val tracks = client.mediaInfo?.mediaTracks.orEmpty().filter { it.type == MediaTrack.TYPE_TEXT }
            val track = tracks.firstOrNull { it.name?.startsWith("${index + 1}. ") == true } ?: tracks.getOrNull(index).takeIf { tracks.size == count }
            if (index < 0 || track != null) {
                val texts = tracks.map { it.id }
                val others = client.mediaStatus?.activeTrackIds?.filter { it !in texts }.orEmpty()
                val done = CompletableDeferred<Int>()
                client.setActiveMediaTracks((others + listOfNotNull(track?.id)).toLongArray()).setResultCallback { done.complete(it.status.statusCode) }
                val code = withTimeoutOrNull(10_000) { done.await() } ?: return "the TV did not answer"
                return if (code == CommonStatusCodes.SUCCESS || code == CommonStatusCodes.SUCCESS_CACHE) null else "the TV refused them (code $code)"
            }
            delay(1_000)
        }
        val seen = session?.remoteMediaClient?.mediaInfo?.mediaTracks.orEmpty().joinToString { "${it.type} ${it.name} ${it.language}" }
        return "the TV does not list them (${seen.ifEmpty { "no tracks" }})"
    }

    /** The picture size that the Chromecast says it shows. Not every Chromecast tells. */
    fun pictureSize(): String? = session?.remoteMediaClient?.mediaStatus?.videoInfo?.takeIf { it.width > 0 }?.let { "${it.width}x${it.height}" }

    /** From 0 to 1. */
    val volume: Double get() = session?.volume ?: 0.0

    fun changeVolume(volume: Double) {
        try {
            session?.volume = volume
        } catch (_: IOException) {
            // The TV is just disconnecting.
        } catch (_: IllegalStateException) {
        }
    }

    fun togglePause() {
        session?.remoteMediaClient?.togglePlayback()
    }

    fun seekTo(positionMs: Long) {
        session?.remoteMediaClient?.seek(MediaSeekOptions.Builder().setPosition(positionMs).build())
    }

    /** With [mp4Segments] an HLS stream consists of MP4 parts. Returns null when the channel played for [STABLE_SECONDS] in a row, otherwise the reason it did not. */
    suspend fun play(url: String, video: Video, mimeType: String, startMs: Long, mp4Segments: Boolean = false): String? {
        val client = session?.remoteMediaClient ?: return "no Chromecast connected"
        var mediaError: MediaError? = null
        val callback = object : RemoteMediaClient.Callback() {
            override fun onMediaError(error: MediaError) {
                mediaError = error
            }
        }
        client.registerCallback(callback)
        try {
            val media = MediaInfo.Builder(url)
                .setStreamType(if (video.isLive) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
                .setContentType(mimeType)
                // Without this the TV expects TS.
                .apply { if (mp4Segments) setHlsSegmentFormat(HlsSegmentFormat.FMP4).setHlsVideoSegmentFormat(HlsVideoSegmentFormat.FMP4) }
                .setTextTrackStyle(
                    TextTrackStyle().apply {
                        foregroundColor = Color.WHITE
                        backgroundColor = Color.TRANSPARENT
                        edgeType = TextTrackStyle.EDGE_TYPE_OUTLINE
                        edgeColor = Color.BLACK
                    },
                )
                .setMetadata(
                    MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                        putString(MediaMetadata.KEY_TITLE, video.name)
                        putString(KEY_VIDEO, video.key)
                        video.image?.let { addImage(WebImage(it.toUri())) }
                    },
                )
                .build()
            val loaded = CompletableDeferred<Int>()
            var loadError: MediaError? = null
            val request = MediaLoadRequestData.Builder().setMediaInfo(media).setAutoplay(true)
            if (!video.isLive) request.setCurrentTime(startMs)
            client.load(request.build())
                .setResultCallback {
                    loadError = it.mediaError
                    loaded.complete(it.status.statusCode)
                }
            val code = withTimeoutOrNull(LOAD_TIMEOUT_MS) { loaded.await() } ?: return "the TV did not respond in time"
            if (code != CommonStatusCodes.SUCCESS && code != CommonStatusCodes.SUCCESS_CACHE) {
                if (loadError == null && mediaError == null) delay(1_500) // The detailed error can arrive just after the load result.
                return describe(mediaError ?: loadError) ?: "could not load (code $code)"
            }
            var playingSeconds = 0
            repeat(WATCH_SECONDS) {
                delay(1_000)
                if (session == null) return "the Chromecast disconnected"
                if (client.playerState == MediaStatus.PLAYER_STATE_IDLE) {
                    if (mediaError == null) delay(1_000)
                    return describe(mediaError) ?: "stopped by itself (reason ${client.idleReason})"
                }
                playingSeconds = if (client.playerState == MediaStatus.PLAYER_STATE_PLAYING) playingSeconds + 1 else 0
                if (playingSeconds >= STABLE_SECONDS) return null
            }
            return "kept loading without playing steadily"
        } finally {
            client.unregisterCallback(callback)
        }
    }

    private fun describe(error: MediaError?): String? =
        error?.let { "error ${it.detailedErrorCode ?: "?"} ${it.reason ?: it.type ?: ""} ${it.customData ?: ""}".trim() }

    fun release() {
        castContext?.sessionManager?.removeSessionManagerListener(listener, CastSession::class.java)
    }

    private companion object {
        const val KEY_VIDEO = "app.iptvcast.VIDEO"
        const val LOAD_TIMEOUT_MS = 40_000L
        const val WATCH_SECONDS = 40
        const val STABLE_SECONDS = 6
        const val SUBTITLE_SECONDS = 15
    }
}

/** The address of this phone on the network of [device], such as the home Wi-Fi and not a VPN. */
fun localAddressTowards(device: InetAddress): InetAddress? {
    val networks = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
    val own = networks.flatMap { network -> network.interfaceAddresses.filter { it.address is Inet4Address }.map { network to it } }
    val match = own.firstOrNull { (_, address) -> sameNetwork(address.address, device, address.networkPrefixLength.toInt()) }
        ?: own.firstOrNull { (network, _) -> network.name.startsWith("wlan") }
    return match?.second?.address
}

fun sameNetwork(a: InetAddress, b: InetAddress, prefixLength: Int): Boolean {
    if (a.address.size != b.address.size) return false
    return (0 until prefixLength).all { bit ->
        val mask = 0x80 shr (bit % 8)
        a.address[bit / 8].toInt() and mask == b.address[bit / 8].toInt() and mask
    }
}
