package app.iptvcast

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** What a download is doing, in a few words. */
fun Download.status(downloads: Downloads): String = when (state) {
    Download.State.DONE -> fileSize(total)
    Download.State.PAUSED -> "Paused, $progress"
    Download.State.FAILED -> problem ?: "Failed"
    Download.State.LOADING -> progress
    Download.State.WAITING -> when {
        downloads.isHeld -> "Waits until you stop watching"
        !downloads.running -> if (downloads.wifiOnly) "Waits for Wi-Fi" else "Waits for internet"
        else -> "Waits for its turn"
    }
}

/** Under the play buttons of a movie. */
@Composable
fun DownloadButton(model: AppModel, video: Video) {
    var open by remember { mutableStateOf(false) }
    val download = model.downloads.of(video)
    val text = when (download?.state) {
        null -> "Download"
        Download.State.DONE -> "Downloaded, ${fileSize(download.total)}"
        Download.State.LOADING -> "Downloading, ${download.progress}"
        Download.State.FAILED -> "Download failed"
        else -> download.status(model.downloads)
    }
    BigButton(text, if (download?.state == Download.State.DONE) Icons.done else Icons.download, { open = true })
    if (open) DownloadDialog(model, video) { open = false }
}

/** At the end of an episode. */
@Composable
fun DownloadIcon(model: AppModel, video: Video) {
    var open by remember { mutableStateOf(false) }
    val download = model.downloads.of(video)
    val name = video.episode?.label ?: video.name
    Box(contentAlignment = Alignment.Center) {
        if (download?.state == Download.State.LOADING) {
            CircularProgressIndicator({ download.fraction }, Modifier.size(38.dp), color = Ink.text, strokeWidth = 2.dp, trackColor = Ink.line)
        }
        val (icon, label) = when (download?.state) {
            null -> Icons.download to "Download $name"
            Download.State.DONE -> Icons.done to "$name is downloaded"
            Download.State.FAILED -> Icons.close to "Download of $name failed"
            else -> Icons.download to "Download of $name: ${download.status(model.downloads)}"
        }
        RoundButton(icon, label, { open = true }, tint = if (download == null || download.state == Download.State.DONE) Ink.text else Ink.muted, iconSize = 20.dp)
    }
    if (open) DownloadDialog(model, video) { open = false }
}

private sealed interface Size {
    data object Asking : Size
    data class Known(val bytes: Long?) : Size
}

/** Shows how large a video is before it starts, and afterwards what can be done with it. */
@Composable
private fun DownloadDialog(model: AppModel, video: Video, onClose: () -> Unit) {
    val downloads = model.downloads
    val download = downloads.of(video)
    val title = video.episode?.let { "${it.show.name}, ${it.label.replaceFirstChar(Char::lowercase)}" } ?: video.name
    if (download == null) {
        val size by produceState<Size>(Size.Asking, video.key) { value = Size.Known(downloads.size(video)) }
        val bytes = (size as? Size.Known)?.bytes
        val fits = bytes == null || downloads.fits(bytes)
        AlertDialog(
            onDismissRequest = onClose,
            title = { Text(title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when {
                        size == Size.Asking -> Text("Checking the size…")
                        bytes == null -> Text("The size is not known yet. It shows up once the download starts.")
                        else -> Text(fileSize(bytes), style = Type.title)
                    }
                    Text(
                        when {
                            !fits -> "This does not fit. ${fileSize(downloads.freeBytes)} is free, and 1 GB stays free for the rest of your phone."
                            bytes != null -> "${fileSize(downloads.freeBytes)} is free now, ${fileSize(downloads.freeBytes - bytes)} afterwards."
                            else -> "${fileSize(downloads.freeBytes)} is free on this phone."
                        },
                        color = if (fits) Ink.muted else Ink.error,
                    )
                    if (fits) {
                        WifiSwitch(model)
                        if (downloads.isHeld) Text("It starts when you stop watching, because your account allows one stream.", color = Ink.muted, style = Type.small)
                    }
                }
            },
            confirmButton = { TextButton({ downloads.add(video); onClose() }, enabled = fits && size != Size.Asking) { Text("Download") } },
            dismissButton = { TextButton(onClose) { Text("Cancel") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = { Text(if (download.state == Download.State.DONE) "On this phone, ${fileSize(download.total)}." else download.status(downloads)) },
        confirmButton = {
            when (download.state) {
                Download.State.DONE -> TextButton(onClose) { Text("Close") }
                Download.State.PAUSED -> TextButton({ downloads.resume(video); onClose() }) { Text("Resume") }
                Download.State.FAILED -> TextButton({ downloads.resume(video); onClose() }) { Text("Try again") }
                else -> TextButton({ downloads.pause(video); onClose() }) { Text("Pause") }
            }
        },
        dismissButton = { TextButton({ downloads.remove(video); onClose() }) { Text(if (download.state == Download.State.DONE) "Delete from phone" else "Cancel download", color = Ink.error) } },
    )
}

@Composable
private fun SettingSwitch(text: String, on: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onChange).heightIn(min = 48.dp),
    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    Text(text, Modifier.weight(1f), style = Type.label)
    Switch(on, null, colors = SwitchDefaults.colors(checkedThumbColor = Ink.ground, checkedTrackColor = Ink.text))
}

@Composable
private fun WifiSwitch(model: AppModel) = SettingSwitch("Only download on Wi-Fi", model.downloads.wifiOnly, model.downloads::changeWifiOnly)

@Composable
fun DownloadsScreen(model: AppModel) = Column(Modifier.fillMaxSize().statusBarsPadding()) {
    val downloads = model.downloads
    BackHeader("Downloads", model::back) { CastButton(model) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp)) {
        item {
            Column(Modifier.padding(horizontal = 20.dp)) {
                Text("${fileSize(downloads.usedBytes)} used, ${fileSize(downloads.freeBytes)} free on this phone.", color = Ink.muted, style = Type.body)
                WifiSwitch(model)
                SettingSwitch("Delete after watching", downloads.removeWatched, downloads::changeRemoveWatched)
            }
        }
        if (downloads.items.isEmpty()) item { Note("Open a movie or series and tap Download. You can then watch it without internet.") }
        items(downloads.items, { it.key }) { DownloadRow(model, it) }
    }
}

@Composable
private fun DownloadRow(model: AppModel, download: Download) {
    val video = download.video
    val done = download.state == Download.State.DONE
    val watched = model.watched(video)
    Row(
        Modifier.fillMaxWidth().clickable(done) { model.watch(video, model.downloads.around(video)) }.padding(start = 20.dp, top = 8.dp, bottom = 8.dp, end = 6.dp),
        Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
    ) {
        Poster("", model.downloads.picture(video), Modifier.width(52.dp), 6.dp)
        Column(Modifier.weight(1f)) {
            Text(video.heading, style = Type.strong, maxLines = 2)
            video.episode?.let { Line(it.full, Type.small, color = Ink.muted) }
            val seen = when {
                !done || watched == null -> ""
                watched.done -> ", watched"
                else -> ", ${watched.status.replaceFirstChar(Char::lowercase)}"
            }
            Text(download.status(model.downloads) + seen, color = if (download.state == Download.State.FAILED) Ink.error else Ink.muted, style = Type.small)
            if (done && watched != null && !watched.done) Progress(watched.fraction, Modifier.padding(top = 6.dp))
            if (!done && download.total > 0) Progress(download.fraction, Modifier.padding(top = 6.dp))
        }
        DownloadIcon(model, video)
    }
}

/** On the start screen, once there is something. */
@Composable
fun DownloadsCard(model: AppModel, modifier: Modifier = Modifier) {
    val items = model.downloads.items
    if (items.isEmpty()) return
    val ready = items.count { it.state == Download.State.DONE }
    val text = if (ready == items.size) "Downloads ($ready)" else "Downloads ($ready of ${items.size} ready)"
    BigButton(text, Icons.download, { model.open(Screen.Downloads) }, modifier)
}
