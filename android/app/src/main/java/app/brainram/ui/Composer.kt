package app.brainram.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.brainram.data.CaptureParser
import app.brainram.data.GroupSummary
import java.io.File

/** A `#group` suggestion: an existing group, or one to create. */
private data class Suggestion(val name: String, val count: Int?, val color: androidx.compose.ui.graphics.Color?)

/**
 * The chat-style capture input: attach, text, Send. Typing `#` suggests existing
 * groups first, so near-duplicates like #film and #films don't appear. While the
 * field has focus, the four most recently used groups (bar [currentGroupId]) sit
 * above it as one-tap picks.
 */
@Composable
fun Composer(
    groups: List<GroupSummary>,
    placeholder: String,
    onSend: (String) -> Unit,
    onAttach: (List<Uri>, String) -> Unit,
    modifier: Modifier = Modifier,
    currentGroupId: String? = null,
) {
    var value by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    var menu by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val colors = remember(groups) { colorsOf(groups) }

    fun attach(uris: List<Uri>) {
        if (uris.isEmpty()) return
        onAttach(uris, value.text)
        value = TextFieldValue()
    }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { attach(it) }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { attach(it) }
    var cameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        cameraUri?.takeIf { ok }?.let { attach(listOf(it)) }
    }

    val tag = CaptureParser.tagAt(value.text, value.selection.end)
    val suggestions = remember(tag, groups) {
        if (tag == null) return@remember emptyList()
        val prefix = CaptureParser.normalize(tag.second)
        val matches = groups.filter { CaptureParser.normalize(it.group.name).contains(prefix) }
            .sortedBy { !CaptureParser.normalize(it.group.name).startsWith(prefix) }
            .map { Suggestion(it.group.name, it.activeCount, colors[it.group.id]) }
        val exact = groups.any { CaptureParser.normalize(it.group.name) == prefix }
        if (prefix.isNotEmpty() && !exact) matches + Suggestion(tag.second, null, null) else matches
    }

    val recent = remember(groups, currentGroupId) {
        groups.filter { it.group.id != currentGroupId }.sortedByDescending { it.lastUsedAt }.take(4)
    }
    val filedInto = CaptureParser.tagOf(value.text)?.let(CaptureParser::normalize)

    /** Files into [name], or unfiles when it's the group already chosen. */
    fun quickPick(name: String) {
        val text = CaptureParser.withTag(value.text, name.takeIf { CaptureParser.normalize(it) != filedInto })
        value = TextFieldValue(text, TextRange(text.length))
    }

    fun pick(name: String) {
        val (start, _) = tag ?: return
        val end = value.selection.end
        val text = value.text.replaceRange(start, end, "#$name ")
        value = TextFieldValue(text, TextRange(start + name.length + 2))
    }

    fun send() {
        if (value.text.isBlank()) return
        onSend(value.text)
        value = TextFieldValue()
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (suggestions.isNotEmpty()) {
            val shape = RoundedCornerShape(14.dp)
            Column(
                Modifier.fillMaxWidth().shadow(24.dp, shape).clip(shape).background(Br.surface2)
                    .border(1.dp, Br.line, shape).padding(vertical = 6.dp),
            ) {
                Text("FILE INTO GROUP", style = Br.meta.copy(color = Br.inkFaint), modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                // Every match is listed; past ~5 rows the list scrolls.
                Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                    for (s in suggestions) {
                        Row(
                            Modifier.fillMaxWidth().clickable { pick(s.name) }.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (s.count == null) {
                                Icon(Icons.Outlined.Add, null, tint = Br.accent, modifier = Modifier.size(16.dp))
                                Text("Create group #${s.name}", style = Br.body, modifier = Modifier.weight(1f))
                            } else {
                                Box(Modifier.size(8.dp).clip(CircleShape).background(s.color ?: Br.inkMuted))
                                Text("#${s.name}", style = Br.body, modifier = Modifier.weight(1f))
                                Text(itemCount(s.count), style = Br.meta)
                            }
                        }
                    }
                }
            }
        } else if (focused && recent.isNotEmpty()) {
            // Accent-tinted, so they don't read as the grey group tags on feed cards.
            // Full names; past the screen's width the row scrolls.
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (g in recent) {
                    val on = CaptureParser.normalize(g.group.name) == filedInto
                    val chip = RoundedCornerShape(16.dp)
                    Row(
                        Modifier.clip(chip)
                            .background(if (on) Br.accent else Br.accentSoft)
                            .border(1.dp, Br.accent.copy(alpha = if (on) 1f else 0.45f), chip)
                            .clickable(role = Role.Checkbox, onClickLabel = "File into ${g.group.name}") { quickPick(g.group.name) }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(colors[g.group.id] ?: Br.inkMuted))
                        Text("#${g.group.name}", style = Br.body.copy(color = if (on) Br.accentInk else Br.ink), maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        val shape = RoundedCornerShape(22.dp)
        Row(
            Modifier.fillMaxWidth().clip(shape).background(Br.surface2).border(1.dp, Br.line, shape).padding(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.size(44.dp)) {
                    Icon(Icons.Outlined.Add, "Attach", tint = Br.inkMuted)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text("Photos") },
                        leadingIcon = { Icon(Icons.Outlined.PhotoLibrary, null) },
                        onClick = {
                            menu = false
                            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Camera") },
                        leadingIcon = { Icon(Icons.Outlined.PhotoCamera, null) },
                        onClick = {
                            menu = false
                            val dir = File(context.cacheDir, "camera").apply { mkdirs() }
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", File(dir, "capture-${System.currentTimeMillis()}.jpg"))
                            cameraUri = uri
                            takePhoto.launch(uri)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("File") },
                        leadingIcon = { Icon(Icons.AutoMirrored.Outlined.InsertDriveFile, null) },
                        onClick = { menu = false; pickFiles.launch(arrayOf("*/*")) },
                    )
                }
            }
            Box(Modifier.weight(1f).padding(vertical = 10.dp)) {
                if (value.text.isEmpty()) Text(placeholder, style = Br.body.copy(color = Br.inkFaint), maxLines = 1)
                BasicTextField(
                    value = value,
                    onValueChange = { value = it },
                    textStyle = Br.body,
                    cursorBrush = SolidColor(Br.accent),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 22.dp).onFocusChanged { focused = it.isFocused },
                )
            }
            IconButton(
                onClick = ::send,
                modifier = Modifier.size(44.dp).clip(CircleShape).background(Br.accent),
            ) {
                Icon(Icons.Outlined.ArrowUpward, "Send", tint = Br.accentInk)
            }
        }
    }
}
