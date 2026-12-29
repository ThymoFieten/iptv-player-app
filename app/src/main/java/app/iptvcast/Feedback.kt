package app.iptvcast

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri

/**
 * The text of a problem or an idea, for the makers' Discord channel. The reader there looks for [MARK], so keep it.
 * This app holds no key to the channel: the user sends the text with their own Discord app.
 */
object Feedback {
    const val MARK = "--- IPTV Player details ---"
    const val MAX_WORDS = 1_000
    /** Discord refuses messages over 2000 characters. */
    private const val MAX_DETAILS = 850
    private const val DISCORD = "com.discord"
    /** Only members of the server can open these. */
    private const val SERVER = "https://discord.com/channels/1587506321937408102"
    private const val REPORTS = "$SERVER/1587506395786518549"
    private const val FEATURES = "$SERVER/1587509584040427631"

    fun text(isProblem: Boolean, words: String, details: String): String =
        "${if (isProblem) "Problem" else "Idea"}: ${words.trim().take(MAX_WORDS)}\n\n$MARK\n${details.trim().take(MAX_DETAILS)}"

    /** Takes out what could point to someone's subscription, in case an error message holds it. */
    fun clean(text: String, login: Login): String {
        val host = login.server.substringAfter("://").substringBefore('/').substringBefore(':')
        val secrets = listOf(login.server, host, login.username, login.password).filter { it.length > 2 }.sortedByDescending { it.length }
        val withoutAddresses = text.replace(Regex("""\w+://\S+"""), "[address]")
        return secrets.fold(withoutAddresses) { found, secret -> found.replace(secret, "[hidden]", ignoreCase = true) }
            .replace(Regex("""\b\d{1,3}(\.\d{1,3}){3}(:\d+)?\b"""), "[address]")
    }

    /** Discord has no way to fill in a message for the user, so the text goes along on the clipboard. Returns whether something opened. */
    fun send(context: Context, isProblem: Boolean, text: String): Boolean {
        copy(context, text)
        val open = Intent(Intent.ACTION_VIEW, (if (isProblem) REPORTS else FEATURES).toUri())
        // Without the Discord app the browser opens the same channel.
        return listOf(Intent(open).setPackage(DISCORD), open).any {
            try {
                context.startActivity(it)
                true
            } catch (_: ActivityNotFoundException) {
                false
            }
        }
    }

    fun copy(context: Context, text: String) =
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Report", text))
}

@Composable
fun FeedbackScreen(model: AppModel, problem: String?) = Column(Modifier.fillMaxSize().statusBarsPadding()) {
    val context = LocalContext.current
    var isProblem by rememberSaveable { mutableStateOf(true) }
    var words by rememberSaveable { mutableStateOf("") }
    var copied by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf(true) }
    val details = remember(problem) { model.feedbackDetails(problem) }
    BackHeader("Report a problem or idea", model::back)
    Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 20.dp), Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("Problem", isProblem) { isProblem = true }
            Pill("Idea", !isProblem) { isProblem = false }
        }
        OutlinedTextField(
            words, { words = it.take(Feedback.MAX_WORDS); copied = false }, Modifier.fillMaxWidth().heightIn(min = 140.dp),
            label = { Text(if (isProblem) "What went wrong, and what were you doing?" else "What would you like the app to do?") },
            shape = RoundedCornerShape(16.dp), keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
            colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = Ink.surface, unfocusedContainerColor = Ink.surface),
        )
        val text = Feedback.text(isProblem, words, details)
        BigButton("Copy and open Discord", null, { opened = Feedback.send(context, isProblem, text); copied = true }, color = Ink.text, enabled = words.isNotBlank())
        val channel = if (isProblem) "#reports" else "#features"
        Text(
            if (opened) "Discord opens in $channel. Hold your finger on the message box there, tap Paste, and send it." else "Discord could not be opened. Your report is copied, so you can paste it in $channel yourself.",
            color = Ink.muted, style = Type.small,
        )
        TextButton({ Feedback.copy(context, text); copied = true }, enabled = words.isNotBlank()) { Text(if (copied) "Copied" else "Only copy the text") }
        Text("This is added for you. It does not say what you watched, and leaves out your server, username and password.", color = Ink.muted, style = Type.small)
        SelectionContainer { Text(details, style = Type.small) }
    }
}
