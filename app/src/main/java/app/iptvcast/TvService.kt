package app.iptvcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** What the player in the notifications and on the lock screen shows. */
data class TvControls(
    val title: String,
    val subtitle: String,
    val image: String?,
    val starting: Boolean,
    val paused: Boolean,
    val positionMs: Long,
    /** 0 for live channels, which cannot pause or skip. */
    val durationMs: Long,
    val hasPrevious: Boolean,
    val hasNext: Boolean,
    /** From 0 to 1. */
    val volume: Double,
    /** Whether this phone has work to do until the end, such as converting the video and starting the next episode. */
    val keepAwake: Boolean,
) {
    val canSeek get() = durationMs > 0 && !starting
}

/** Shows the controls for the TV outside the app, and keeps the app running while the TV plays. Main thread only. */
class TvService : Service() {
    private val scope: CoroutineScope = MainScope()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var session: MediaSession? = null
    private var volume: TvVolume? = null
    private var shown: TvControls? = null
    private var shownAt = 0L
    private var picture: Bitmap? = null
    private var pictureUrl: String? = null
    private var loading: Job? = null
    private val model get() = (application as App).model

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controls = latest
        if (controls == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_TOGGLE -> model.toggleTvPause()
            ACTION_NEXT -> model.skipTv(1)
            ACTION_PREVIOUS -> model.skipTv(-1)
            ACTION_STOP -> model.stopTv()
            else -> {
                running = this
                show(controls)
            }
        }
        return START_NOT_STICKY
    }

    private fun show(controls: TvControls) {
        val session = session ?: MediaSession(this, "tv").also {
            it.setCallback(callback)
            it.isActive = true
            session = it
        }
        val before = shown
        // The bar moves by itself, so it only needs a new position after a jump.
        val moved = before == null || before.durationMs != controls.durationMs || abs(controls.positionMs - expectedPosition(before)) > 2_000
        val changed = before?.copy(positionMs = 0, durationMs = 0, volume = 0.0) != controls.copy(positionMs = 0, durationMs = 0, volume = 0.0)
        val volume = volume ?: TvVolume(controls.volume).also {
            session.setPlaybackToRemote(it)
            volume = it
        }
        volume.report(controls.volume)
        if (!moved && !changed) return
        shown = controls
        shownAt = SystemClock.elapsedRealtime()
        loadPicture(controls.image)
        session.setPlaybackState(state(controls))
        if (changed || before.durationMs != controls.durationMs) describe(controls)
        if (changed) keepAwake(controls.keepAwake)
    }

    private fun expectedPosition(before: TvControls) =
        before.positionMs + if (before.paused || before.starting) 0 else SystemClock.elapsedRealtime() - shownAt

    internal fun state(controls: TvControls): PlaybackState {
        var actions = PlaybackState.ACTION_STOP
        if (controls.canSeek) actions = actions or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO
        if (controls.hasPrevious) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (controls.hasNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        val state = when {
            controls.starting -> PlaybackState.STATE_BUFFERING
            controls.paused -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_PLAYING
        }
        return PlaybackState.Builder().setActions(actions)
            .setState(state, controls.positionMs, if (state == PlaybackState.STATE_PLAYING) 1f else 0f)
            .apply {
                if (controls.canSeek) {
                    addCustomAction(ACTION_BACK, "Back 30 seconds", R.drawable.ic_back_30)
                    addCustomAction(ACTION_FORWARD, "Forward 30 seconds", R.drawable.ic_forward_30)
                }
                addCustomAction(ACTION_STOP, "Stop TV", R.drawable.ic_stop)
            }
            .build()
    }

    /** The words, the picture and the buttons. Android 13 and later take the buttons from the session, older versions from the notification. */
    private fun describe(controls: TvControls) {
        val session = session ?: return
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, controls.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, controls.subtitle)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, if (controls.durationMs > 0) controls.durationMs else -1)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, picture)
                .build(),
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "TV controls", NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null) })
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).putExtra(MainActivity.OPEN_REMOTE, true), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session.setSessionActivity(open)
        val buttons = buildList {
            if (controls.hasPrevious) add(button(R.drawable.ic_skip_previous, "Previous", ACTION_PREVIOUS))
            if (controls.canSeek) add(if (controls.paused) button(R.drawable.ic_play, "Resume", ACTION_TOGGLE) else button(R.drawable.ic_pause, "Pause", ACTION_TOGGLE))
            if (controls.hasNext) add(button(R.drawable.ic_skip_next, "Next", ACTION_NEXT))
            add(button(R.drawable.ic_stop, "Stop TV", ACTION_STOP))
        }
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_live)
            .setContentTitle(controls.title)
            .setContentText(controls.subtitle)
            .setLargeIcon(picture)
            .setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .apply { buttons.forEach(::addAction) }
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(*buttons.indices.take(3).toIntArray()))
            .build()
        try {
            ServiceCompat.startForeground(this, CARD, notification, if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
            problem = null
        } catch (e: IllegalStateException) {
            // The app went to the background just before this. The TV plays on, and this phone goes along for as long as Android allows.
            problem = e.javaClass.simpleName
        }
    }

    private fun button(icon: Int, label: String, action: String): Notification.Action {
        val intent = PendingIntent.getService(this, 0, Intent(this, TvService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(Icon.createWithResource(this, icon), label, intent).build()
    }

    private fun loadPicture(url: String?) {
        if (url == pictureUrl) return
        pictureUrl = url
        picture = null
        loading?.cancel()
        if (url == null) return
        loading = scope.launch {
            val request = ImageRequest.Builder(this@TvService).data(url).size(512).allowHardware(false).build()
            picture = SingletonImageLoader.get(this@TvService).execute(request).image?.toBitmap() ?: return@launch
            shown?.let(::describe)
        }
    }

    private fun keepAwake(on: Boolean) {
        if (!on) return letSleep()
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iptvcast:tv").apply { setReferenceCounted(false) }
            @Suppress("DEPRECATION") // The replacement only works while the screen is on.
            wifiLock = applicationContext.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "iptvcast:tv").apply { setReferenceCounted(false) }
        }
        wakeLock?.acquire(6 * 60 * 60_000L) // Starts counting again with every episode.
        wifiLock?.acquire()
    }

    private fun letSleep() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
    }

    private val callback = object : MediaSession.Callback() {
        override fun onPlay() {
            if (shown?.paused == true) model.toggleTvPause()
        }

        override fun onPause() {
            if (shown?.paused == false) model.toggleTvPause()
        }

        override fun onStop() = model.stopTv()
        override fun onSkipToNext() = model.skipTv(1)
        override fun onSkipToPrevious() = model.skipTv(-1)
        override fun onSeekTo(pos: Long) = model.seekTv(pos)

        override fun onCustomAction(action: String, extras: Bundle?) {
            when (action) {
                ACTION_BACK -> model.skipTvSeconds(-30)
                ACTION_FORWARD -> model.skipTvSeconds(30)
                ACTION_STOP -> model.stopTv()
            }
        }
    }

    /** Lets the volume buttons of this phone work the TV. */
    private inner class TvVolume(start: Double) : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, VOLUME_STEPS, steps(start)) {
        fun report(volume: Double) {
            if (currentVolume != steps(volume)) currentVolume = steps(volume)
        }

        override fun onSetVolumeTo(volume: Int) = change(volume)
        override fun onAdjustVolume(direction: Int) = change(currentVolume + direction)

        private fun change(wanted: Int) {
            val volume = wanted.coerceIn(0, VOLUME_STEPS)
            if (volume == currentVolume) return
            currentVolume = volume
            model.setTvVolume(volume.toDouble() / VOLUME_STEPS)
        }
    }

    override fun onDestroy() {
        if (running == this) running = null
        scope.cancel()
        letSleep()
        session?.release()
        session = null
    }

    companion object {
        private const val CHANNEL = "controls"
        private const val CARD = 1
        private const val VOLUME_STEPS = 20
        private const val ACTION_TOGGLE = "app.iptvcast.TOGGLE"
        private const val ACTION_NEXT = "app.iptvcast.NEXT"
        private const val ACTION_PREVIOUS = "app.iptvcast.PREVIOUS"
        private const val ACTION_STOP = "app.iptvcast.STOP"
        private const val ACTION_BACK = "app.iptvcast.BACK_30"
        private const val ACTION_FORWARD = "app.iptvcast.FORWARD_30"

        internal var latest: TvControls? = null
            private set
        private var running: TvService? = null
        private var problem: String? = null

        private fun steps(volume: Double) = (volume * VOLUME_STEPS).roundToInt().coerceIn(0, VOLUME_STEPS)

        fun show(context: Context, controls: TvControls) {
            latest = controls
            running?.let { return it.show(controls) }
            try {
                // Not startForegroundService: that crashes the app when the service stops again before it got to run.
                context.startService(Intent(context, TvService::class.java))
            } catch (e: IllegalStateException) {
                // Not allowed from the background. The TV plays on without it.
                problem = e.javaClass.simpleName
            }
        }

        /** Shows the notification again, after the user allowed notifications. */
        fun repeat() {
            running?.let { service -> service.shown?.let(service::describe) }
        }

        /** For the playback report. */
        fun status(context: Context): String {
            val manager = context.getSystemService(NotificationManager::class.java)
            val allowed = if (manager.areNotificationsEnabled()) "allowed" else "not allowed"
            val shown = manager.activeNotifications.any { it.id == CARD }
            return "notifications $allowed, player ${if (shown) "shown" else "not shown"}" + problem?.let { ", $it" }.orEmpty()
        }

        fun stop(context: Context) {
            latest = null
            running = null
            context.stopService(Intent(context, TvService::class.java))
        }
    }
}
