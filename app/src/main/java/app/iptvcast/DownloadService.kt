package app.iptvcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Lets [Downloads] go on while the app is not on screen. Android starts and stops it with the network. */
class DownloadService : JobService() {
    private val scope = MainScope()
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val downloads = (application as App).model.downloads
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        // Android wants to see this within seconds.
        if (Build.VERSION.SDK_INT >= 34) setNotification(params, NOTIFICATION, notification(null, false), JOB_END_NOTIFICATION_POLICY_REMOVE)
        var shown = ""
        work = scope.launch {
            downloads.run { item ->
                val notification = notification(item, downloads.isHeld)
                val text = "${item.key} ${notification.extras.getCharSequence(Notification.EXTRA_TEXT)}"
                if (text != shown) manager.notify(NOTIFICATION, notification)
                shown = text
            }
            manager.cancel(NOTIFICATION)
            jobFinished(params, false)
        }
        return true
    }

    /** True means that Android starts it again once it can. */
    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        (application as App).model.downloads.interrupt()
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        return true
    }

    override fun onDestroy() = scope.cancel()

    private fun notification(item: Download?, held: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java).putExtra(MainActivity.OPEN_DOWNLOADS, true), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(item?.let { it.video.heading } ?: "Downloading")
            .setContentText(if (held) "Waits until you stop watching" else item?.progress ?: "Starting")
            .setProgress(1000, ((item?.fraction ?: 0f) * 1000).toInt(), item == null || item.total == 0L)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    companion object {
        const val JOB = 1
        private const val NOTIFICATION = 3
        private const val CHANNEL = "downloads"
    }
}

/** Such as "1.2 GB of 3.4 GB". */
val Download.progress get() = if (total > 0) "${fileSize(bytes)} of ${fileSize(total)}" else fileSize(bytes)
