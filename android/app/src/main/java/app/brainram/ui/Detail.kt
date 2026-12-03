package app.brainram.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.brainram.data.AttachmentRow
import app.brainram.data.SubItemRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The item detail: text, link, attachments, group, priority, description and
 * sub-items. Text fields save shortly after typing stops.
 */
@Composable
fun ItemDetail(vm: AppViewModel, itemId: String, onClose: (() -> Unit)?, modifier: Modifier = Modifier) {
    val repo = vm.graph.repo
    val item by remember(itemId) { repo.items.observe(itemId) }.collectAsState(null)
    val subs by remember(itemId) { repo.subItems.forItem(itemId) }.collectAsState(emptyList())
    val files by remember(itemId) { repo.attachments.forItem(itemId) }.collectAsState(emptyList())
    val groups by vm.groups.collectAsState()
    val context = LocalContext.current
    val it = item ?: return
    val colors = remember(groups) { colorsOf(groups) }
    val group = groups.firstOrNull { g -> g.group.id == it.groupId }?.group
    val link = LinkMeta.parse(it.linkMeta)
    var menu by remember { mutableStateOf(false) }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (onClose != null) IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", tint = Br.inkMuted) }
            GroupChip(group?.name, group?.let { g -> colors[g.id] })
            Text("Added ${relativeTime(it.createdAt)}", style = Br.meta, modifier = Modifier.weight(1f))
            val done = it.doneAt != null
            Row(
                Modifier.clip(CircleShape).background(if (done) Br.surface3 else Br.accent)
                    .clickable { if (done) vm.restore(it.id) else vm.markDone(it.id) }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(if (done) Icons.Outlined.Restore else Icons.Outlined.Check, null, tint = if (done) Br.ink else Br.accentInk, modifier = Modifier.size(16.dp))
                Text(if (done) "Restore" else "Done", style = Br.label.copy(color = if (done) Br.ink else Br.accentInk))
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "More actions", tint = Br.inkMuted) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Delete", color = Br.danger) }, onClick = { menu = false; vm.delete(it.id) })
                }
            }
        }

        EditableText(
            value = it.text,
            placeholder = "Untitled",
            style = Br.title,
            onSave = { t -> vm.launch { repo.updateItem(itemId) { r -> r.copy(text = t) } } },
        )

        if (it.url != null) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Br.surface1).border(1.dp, Br.line, RoundedCornerShape(14.dp))
                    .clickable { open(context, Uri.parse(it.url), null) }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Icons.Outlined.Link, null, tint = Br.inkMuted)
                Column(Modifier.weight(1f)) {
                    Text(link?.title ?: it.url, style = Br.body, maxLines = 2)
                    Text(link?.line() ?: Uri.parse(it.url).host.orEmpty(), style = Br.bodySm, maxLines = 1)
                }
            }
        }

        for (a in files) AttachmentView(vm, a)

        Section("Group") {
            GroupPicker(vm, itemId, it.groupId)
        }

        Section("Priority") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("None", "Low", "Medium", "High").forEachIndexed { p, label ->
                    PillTab(label, active = it.priority == p) { vm.launch { repo.updateItem(itemId) { r -> r.copy(priority = p) } } }
                }
            }
        }

        Section("Description") {
            EditableText(
                value = it.description,
                placeholder = "Add notes…",
                style = Br.body,
                singleLine = false,
                onSave = { t -> vm.launch { repo.updateItem(itemId) { r -> r.copy(description = t) } } },
            )
        }

        val doneCount = subs.count { s -> s.doneAt != null }
        Section(if (subs.isEmpty()) "Checklist" else "Checklist  $doneCount/${subs.size}") {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for (s in subs) SubItemRowView(vm, s)
                AddSubItem { t -> vm.launch { repo.addSubItem(itemId, t) } }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title.uppercase(), style = Br.meta.copy(color = Br.inkFaint))
        content()
    }
}

@Composable
private fun GroupPicker(vm: AppViewModel, itemId: String, current: String?) {
    val groups by vm.groups.collectAsState()
    val colors = remember(groups) { colorsOf(groups) }
    var open by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf<String?>(null) }
    Box {
        val g = groups.firstOrNull { it.group.id == current }?.group
        Row(Modifier.clip(CircleShape).clickable { open = true }) { GroupChip(g?.name, g?.let { colors[it.id] }) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Inbox") }, onClick = { open = false; vm.launch { vm.graph.repo.moveItem(itemId, null) } })
            for (s in groups) {
                DropdownMenuItem(
                    text = { Text(s.group.name) },
                    leadingIcon = { Box(Modifier.size(8.dp).clip(CircleShape).background(colors[s.group.id] ?: Br.inkMuted)) },
                    onClick = { open = false; vm.launch { vm.graph.repo.moveItem(itemId, s.group.id) } },
                )
            }
            DropdownMenuItem(text = { Text("New group…") }, leadingIcon = { Icon(Icons.Outlined.Add, null) }, onClick = { open = false; newName = "" })
        }
    }
    newName?.let { name ->
        TextPrompt(
            title = "New group",
            initial = name,
            confirm = "Create",
            onDismiss = { newName = null },
            onConfirm = { n ->
                newName = null
                vm.launch { vm.graph.repo.moveItem(itemId, vm.graph.repo.groupNamed(n).id) }
            },
        )
    }
}

@Composable
private fun SubItemRowView(vm: AppViewModel, s: SubItemRow) {
    val repo = vm.graph.repo
    val done = s.doneAt != null
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)) {
        Box(
            Modifier.size(22.dp).clip(RoundedCornerShape(6.dp))
                .background(if (done) Br.accent else Br.bg)
                .border(1.5.dp, if (done) Br.accent else Br.lineStrong, RoundedCornerShape(6.dp))
                .clickable { vm.launch { repo.toggleSubItem(s.id) } },
            contentAlignment = Alignment.Center,
        ) {
            if (done) Icon(Icons.Outlined.Check, "Done", tint = Br.accentInk, modifier = Modifier.size(16.dp))
        }
        Box(Modifier.weight(1f)) {
            EditableText(
                value = s.text,
                placeholder = "",
                style = Br.body.copy(
                    color = if (done) Br.inkMuted else Br.ink,
                    textDecoration = if (done) TextDecoration.LineThrough else null,
                ),
                onSave = { t -> vm.launch { repo.updateSubItem(s.id) { r -> r.copy(text = t) } } },
            )
        }
        IconButton(onClick = { vm.launch { repo.deleteSubItem(s.id) } }, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Outlined.Close, "Remove", tint = Br.inkFaint, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun AddSubItem(onAdd: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.heightIn(min = 44.dp)) {
        Icon(Icons.Outlined.Add, null, tint = Br.inkFaint, modifier = Modifier.size(22.dp))
        Box(Modifier.weight(1f)) {
            if (text.isEmpty()) Text("Add an item", style = Br.body.copy(color = Br.inkFaint))
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                textStyle = Br.body,
                singleLine = true,
                cursorBrush = SolidColor(Br.accent),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onAdd(text); text = "" }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun AttachmentView(vm: AppViewModel, a: AttachmentRow) {
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    fun openFile() = scope.launch {
        val file = vm.graph.sync.fetchBlob(a.blobHash) ?: return@launch
        open(context, FileProvider.getUriForFile(context, "${context.packageName}.files", file), a.mime)
    }
    if (a.mime.startsWith("image/")) {
        val ratio = if (a.width != null && a.height != null && a.height > 0) a.width.toFloat() / a.height else 4f / 3
        BlobImage(
            a.blobHash, 1600,
            Modifier.fillMaxWidth().aspectRatio(ratio.coerceIn(0.5f, 2.5f)).clip(RoundedCornerShape(14.dp)).clickable { openFile() },
            ContentScale.Crop,
        )
    } else {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Br.surface1).border(1.dp, Br.line, RoundedCornerShape(14.dp))
                .clickable { openFile() }.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.AutoMirrored.Outlined.InsertDriveFile, null, tint = Br.inkMuted)
            Column(Modifier.weight(1f)) {
                Text(a.fileName ?: "File", style = Br.body, maxLines = 1)
                Text("${a.mime} · ${formatSize(a.sizeBytes)}", style = Br.bodySm, maxLines = 1)
            }
        }
    }
}

private fun formatSize(b: Long): String = when {
    b >= 1 shl 20 -> "%.1f MB".format(b / 1048576.0)
    b >= 1 shl 10 -> "${b / 1024} KB"
    else -> "$b B"
}

private fun open(context: android.content.Context, uri: Uri, mime: String?) {
    val intent = Intent(Intent.ACTION_VIEW).apply {
        if (mime != null) setDataAndType(uri, mime) else data = uri
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        android.widget.Toast.makeText(context, "No app can open this", android.widget.Toast.LENGTH_SHORT).show()
    }
}

/**
 * Plain text that saves itself: typing is local until it pauses; a synced change
 * from elsewhere replaces it only while the field isn't being edited.
 */
@Composable
fun EditableText(value: String, placeholder: String, style: TextStyle, onSave: (String) -> Unit, singleLine: Boolean = false) {
    var text by remember { mutableStateOf(value) }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(value) { if (!focused) text = value }
    LaunchedEffect(text) {
        if (text == value) return@LaunchedEffect
        delay(500)
        onSave(text)
    }
    Box {
        if (text.isEmpty()) Text(placeholder, style = style.copy(color = Br.inkFaint))
        BasicTextField(
            value = text,
            onValueChange = { text = it },
            textStyle = style,
            singleLine = singleLine,
            cursorBrush = SolidColor(Br.accent),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
        )
    }
}
