package app.iptvcast

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.framework.CastButtonFactory
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private val model get() = (application as App).model

    private val smallWindow by lazy { SmallWindow(this, model) }

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed -> if (allowed) TvService.repeat() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        val updater = (application as App).updater
        val model = model // Made here, because state cannot be made while Compose is reading.
        setContent { AppTheme { AppScreen(model, updater) } }
        updater.inUse = { model.inUse }
        smallWindow.onCreate()
        if (savedInstanceState == null) openRemote(intent)
        // Asks at the moment that it makes sense: the player with the TV controls and the progress of downloads are notifications.
        lifecycleScope.launch {
            snapshotFlow { model.castDevice != null || model.downloads.items.any { it.state != Download.State.DONE } }.collect { needed ->
                if (needed && Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openRemote(intent)
    }

    /** After a tap on the player in the notifications. */
    private fun openRemote(intent: Intent) {
        if (intent.getBooleanExtra(OPEN_REMOTE, false) && model.tvActive) model.openRemote()
        if (intent.getBooleanExtra(OPEN_DOWNLOADS, false) && model.screen != Screen.Downloads) model.open(Screen.Downloads)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        smallWindow.onLeaving()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        smallWindow.onChanged(isInPictureInPictureMode)
    }

    override fun onDestroy() {
        smallWindow.onDestroy()
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        model.onHidden()
        (application as App).updater.onHidden()
    }

    override fun onStart() {
        super.onStart()
        model.onVisible()
        (application as App).updater.onVisible()
    }

    companion object {
        const val OPEN_REMOTE = "remote"
        const val OPEN_DOWNLOADS = "downloads"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppScreen(model: AppModel, updater: Updater? = null) {
    val screen = model.screen
    var castButton by remember { mutableStateOf<View?>(null) }
    val savedLists = rememberSaveableStateHolder()
    BackHandler(enabled = screen != Screen.LoginForm && (screen != Screen.Home || model.tab != Tab.HOME)) { model.back() }
    SystemBarIcons(dark = screen == Screen.Remote)
    CompositionLocalProvider(LocalCastDialog provides { castButton?.performClick() }) {
        Box(Modifier.fillMaxSize()) {
            // Google's button knows how to show the list of TVs. The buttons of the design press it.
            if (model.castAvailable) {
                AndroidView(
                    factory = { context ->
                        MediaRouteButton(context).also {
                            it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                            it.isFocusable = false
                            CastButtonFactory.setUpMediaRouteButton(context, it)
                            castButton = it
                        }
                    },
                    modifier = Modifier.size(1.dp).alpha(0f),
                )
            }
            if (screen is Screen.Watch && (model.inSmallWindow || isFullScreen(screen))) {
                FullScreenVideo(model, screen)
                return@Box
            }
            Column(Modifier.fillMaxSize().imePadding()) {
                Box(Modifier.weight(1f)) {
                    val place = when (screen) {
                        Screen.Home -> model.tab.name
                        is Screen.MovieDetails -> screen.movie.key
                        is Screen.ShowDetails -> screen.series.key
                        else -> screen.javaClass.name
                    }
                    // Keeps the place in a list while something else is open.
                    savedLists.SaveableStateProvider(place) {
                        when (screen) {
                            Screen.LoginForm -> LoginScreen(model)
                            Screen.Home -> TabScreen(model)
                            is Screen.Groups -> GroupsScreen(model, screen.section)
                            is Screen.MovieDetails -> MovieScreen(model, screen.movie)
                            is Screen.ShowDetails -> SeriesScreen(model, screen.series)
                            is Screen.Watch -> WatchScreen(model, screen)
                            Screen.Remote -> RemoteScreen(model)
                            Screen.Report -> ReportScreen(model)
                            is Screen.Feedback -> FeedbackScreen(model, screen.problem)
                            Screen.Downloads -> DownloadsScreen(model)
                            Screen.Languages -> LanguagesScreen(model)
                        }
                    }
                }
                if (WindowInsets.isImeVisible) return@Column
                val home = screen == Screen.Home
                if (screen != Screen.Remote) TvBar(model, if (home) Modifier else Modifier.navigationBarsPadding())
                if (home && updater != null) UpdateBar(updater)
                if (home) TabBar(model)
            }
        }
    }
}

@Composable
private fun TabScreen(model: AppModel) = Column(Modifier.fillMaxSize().statusBarsPadding()) {
    model.error?.let { Text(it, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = Ink.error, style = Type.label) }
    when (model.tab) {
        Tab.HOME -> HomeTab(model)
        Tab.LIVE -> LiveTab(model)
        Tab.MOVIES -> LibraryTab(model, Tab.MOVIES, Section.MOVIES)
        Tab.SERIES -> LibraryTab(model, Tab.SERIES, Section.SERIES)
        Tab.SEARCH -> SearchTab(model)
    }
}

@Composable
private fun SystemBarIcons(dark: Boolean) {
    val window = LocalActivity.current?.window ?: return
    SideEffect {
        WindowCompat.getInsetsController(window, window.decorView).run {
            isAppearanceLightStatusBars = dark
            isAppearanceLightNavigationBars = dark
        }
    }
}

private val Tab.icon
    get() = when (this) {
        Tab.HOME -> Icons.home
        Tab.LIVE -> Icons.live
        Tab.MOVIES -> Icons.movies
        Tab.SERIES -> Icons.series
        Tab.SEARCH -> Icons.search
    }

@Composable
private fun TabBar(model: AppModel) = Column(Modifier.background(Ink.ground).navigationBarsPadding()) {
    HorizontalDivider(color = Ink.raised)
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).selectableGroup()) {
        for (tab in Tab.entries) {
            val selected = model.tab == tab
            val color = if (selected) Ink.text else Ink.muted
            Column(
                Modifier.weight(1f).selectable(selected, role = Role.Tab) { model.openTab(tab) }.padding(top = 10.dp, bottom = 8.dp),
                Arrangement.spacedBy(4.dp),
                Alignment.CenterHorizontally,
            ) {
                Box(Modifier.size(56.dp, 32.dp).clip(CircleShape).background(if (selected) Ink.raised else Ink.ground), Alignment.Center) {
                    Icon(tab.icon, null, Modifier.size(22.dp), color)
                }
                Line(tab.title, Type.tiny, color = color)
            }
        }
    }
}

/** Shows what the TV is playing, on every screen. Opens the remote. */
@Composable
private fun TvBar(model: AppModel, modifier: Modifier) {
    val device = model.castDevice ?: return
    val starting = model.tvStarting
    val now = model.nowOnTv
    if (starting == null && now == null) return
    val video = starting ?: model.tvVideo
    val title = video?.heading ?: now?.title.orEmpty()
    val left = if (now != null && starting == null && now.durationMs > 0) ", ${timeLeft(now.positionMs, now.durationMs)}" else ""
    Surface(
        model::openRemote, modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
        shape = RoundedCornerShape(16.dp), color = Ink.amber, contentColor = Ink.onAmber,
    ) {
        Row(Modifier.padding(start = 8.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            when {
                video == null -> Icon(Icons.cast, null, Modifier.padding(8.dp))
                video.isLive -> Logo(video, 44.dp)
                else -> Poster("", video.image, Modifier.width(32.dp), 6.dp)
            }
            Column(Modifier.weight(1f)) {
                Line(title, Type.name)
                Line(if (starting != null) "Starting on ${device.name}" else "On ${device.name}$left", Type.small)
            }
            when {
                starting != null -> CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), color = Ink.onAmber, strokeWidth = 3.dp)
                now?.durationMs == 0L -> RoundButton(Icons.stop, "Stop the TV", model::stopTv)
                else -> RoundButton(if (now?.paused == true) Icons.play else Icons.pause, if (now?.paused == true) "Resume on the TV" else "Pause the TV", model::toggleTvPause)
            }
        }
    }
}
