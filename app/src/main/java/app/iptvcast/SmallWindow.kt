package app.iptvcast

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Rational
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.ContextCompat
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** What Android has to know about the video before someone leaves the app. */
data class Floating(
    /** Whether leaving the app now shrinks the video instead of stopping it. */
    val wanted: Boolean,
    val plays: Boolean,
    /** Width divided by height. */
    val shape: Float,
    /** Where the player is in the app, so that the video shrinks from there. */
    val place: Rect?,
)

/**
 * Keeps the video of this phone going in Android's floating window (picture-in-picture) after someone leaves the app.
 * Closing that window stops the activity, which stops the video like leaving the app always did. That also happens on phones without such a window.
 */
class SmallWindow(private val activity: AppCompatActivity, private val model: AppModel) {
    private val supported = activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private val button = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = model.togglePhone()
    }

    fun onCreate() {
        if (!supported) return
        model.inSmallWindow = activity.isInPictureInPictureMode
        ContextCompat.registerReceiver(activity, button, IntentFilter(TOGGLE), ContextCompat.RECEIVER_NOT_EXPORTED)
        activity.lifecycleScope.launch { snapshotFlow { model.floating }.collect { activity.setPictureInPictureParams(params(activity, it)) } }
        // The TV can take over while the window floats. The remote does not fit in there, so the window goes away.
        activity.lifecycleScope.launch {
            snapshotFlow { model.inSmallWindow && model.screen !is Screen.Watch }.collect { if (it) activity.moveTaskToBack(true) }
        }
    }

    fun onDestroy() {
        if (supported) activity.unregisterReceiver(button)
    }

    /** From Android 12 on, Android does this itself. */
    fun onLeaving() {
        val floating = model.floating
        if (supported && Build.VERSION.SDK_INT < 31 && floating.wanted) activity.enterPictureInPictureMode(params(activity, floating))
    }

    fun onChanged(open: Boolean) {
        model.inSmallWindow = open
        // Such as the list of TVs, which would cover the small picture.
        if (open) activity.supportFragmentManager.fragments.filterIsInstance<DialogFragment>().forEach { it.dismissAllowingStateLoss() }
    }

    companion object {
        internal const val TOGGLE = "app.iptvcast.TOGGLE_PHONE"

        /** Android refuses a window that is wider than 2.39 or narrower than 1 / 2.39, but there are such films. */
        internal fun ratio(shape: Float) = Rational((shape.coerceIn(0.42f, 2.38f) * 1000).roundToInt(), 1000)

        /** The part of [view] that the picture covers, without the black bars. */
        internal fun pictureIn(view: Rect, shape: Float): Rect {
            val width = minOf(view.width(), (view.height() * shape).roundToInt())
            val height = minOf(view.height(), (view.width() / shape).roundToInt())
            val left = view.left + (view.width() - width) / 2
            val top = view.top + (view.height() - height) / 2
            return Rect(left, top, left + width, top + height)
        }

        internal fun params(context: Context, floating: Floating): PictureInPictureParams {
            val label = if (floating.plays) "Pause" else "Play"
            val icon = Icon.createWithResource(context, if (floating.plays) R.drawable.ic_pause else R.drawable.ic_play)
            val tap = PendingIntent.getBroadcast(context, 0, Intent(TOGGLE).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE)
            return PictureInPictureParams.Builder()
                .setAspectRatio(ratio(floating.shape))
                .setSourceRectHint(floating.place?.let { pictureIn(it, floating.shape) })
                .setActions(listOf(RemoteAction(icon, label, label, tap)))
                .apply { if (Build.VERSION.SDK_INT >= 31) setAutoEnterEnabled(floating.wanted) }
                .build()
        }
    }
}
