package app.iptvcast

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** Chooses which languages the lists show. */
@Composable
fun LanguagesScreen(model: AppModel) = Column(Modifier.fillMaxSize().statusBarsPadding()) {
    val chosen = model.chosenLanguages
    val counts by produceState<Map<String, Int>?>(null, model.catalogs.keys.toSet()) { value = model.countLanguages() }
    BackHeader("Languages", model::back) {
        if (chosen.isNotEmpty()) TextButton({ model.chooseLanguages(emptySet()) }) { Text("Show all", color = Ink.text, style = Type.label) }
    }
    Note(
        if (chosen.isEmpty()) {
            "Everything shows now. Choose your languages to hide channels, movies and series that your provider marks as another one."
        } else {
            "What your provider marks as another language is hidden. What has no mark, your favourites and what you are watching stay."
        },
    )
    val found = counts ?: return@Column Note("Looking for languages…")
    // A chosen one stays in the list, also when the provider has nothing in it any more.
    val languages = (found.keys + chosen).sortedBy(LanguageMarks::nameOf)
    if (languages.isEmpty()) {
        val complete = Section.entries.all { it in model.catalogs }
        Note(if (complete) "Your provider does not mark languages, so there is nothing to choose." else "Not all lists are there yet.")
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp)) {
        items(languages) { language ->
            val on = language in chosen
            Row(
                Modifier.fillMaxWidth().toggleable(on, role = Role.Checkbox) { model.chooseLanguages(if (it) chosen + language else chosen - language) }
                    .heightIn(min = 56.dp).padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(on, null, Modifier.padding(end = 16.dp))
                Column {
                    Text(LanguageMarks.nameOf(language), style = Type.strong)
                    val count = found[language] ?: 0
                    Text(if (count == 1) "1 title or channel" else "$count titles and channels", color = Ink.muted, style = Type.small)
                }
            }
        }
    }
}

/** Tells someone who misses something that it may be hidden, and where to change that. */
@Composable
fun HiddenNote(model: AppModel, sections: List<Section>) {
    if (sections.sumOf(model::hiddenIn) <= 0) return
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Other languages are hidden.", Modifier.weight(1f), Ink.muted, style = Type.small)
        TextButton({ model.open(Screen.Languages) }) { Text("Languages", color = Ink.text, style = Type.label) }
    }
}
