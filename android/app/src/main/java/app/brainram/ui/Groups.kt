package app.brainram.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import app.brainram.data.GroupSummary

/** Every group with its active item count; rename and delete from the row menu. */
@Composable
fun GroupsList(vm: AppViewModel, groups: List<GroupSummary>, modifier: Modifier, contentPadding: PaddingValues) {
    if (groups.isEmpty()) {
        EmptyFeed("No groups yet. Type #name in the composer to file an item and create one.")
        return
    }
    val colors = remember(groups) { colorsOf(groups) }
    var renaming by remember { mutableStateOf<GroupSummary?>(null) }
    var deleting by remember { mutableStateOf<GroupSummary?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LazyColumn(modifier, contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(groups, key = { it.group.id }) { g ->
            var menu by remember { mutableStateOf(false) }
            val shape = RoundedCornerShape(14.dp)
            Row(
                Modifier.fillMaxWidth().clip(shape).background(Br.surface1).border(1.dp, Br.line, shape)
                    .clickable { vm.open(View.Group(g.group.id)) }
                    .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(colors[g.group.id] ?: Br.inkMuted))
                Text(g.group.name, style = Br.headline, modifier = Modifier.weight(1f))
                Text("${g.activeCount}", style = Br.meta)
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "Group actions", tint = Br.inkMuted) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; renaming = g })
                        DropdownMenuItem(text = { Text("Delete", color = Br.danger) }, onClick = { menu = false; deleting = g })
                    }
                }
            }
        }
    }

    renaming?.let { g ->
        TextPrompt(
            title = "Rename group",
            initial = g.group.name,
            confirm = "Rename",
            error = error,
            onDismiss = { renaming = null; error = null },
            onConfirm = { name ->
                vm.launch {
                    if (vm.graph.repo.renameGroup(g.group.id, name)) { renaming = null; error = null }
                    else error = "A group with that name already exists"
                }
            },
        )
    }
    deleting?.let { g ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${g.group.name}?") },
            text = { Text(if (g.activeCount == 1) "Its item moves to the Inbox; it isn't deleted." else "Its ${itemCount(g.activeCount)} move to the Inbox; none of them are deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    vm.launch { vm.graph.repo.deleteGroup(g.group.id) }
                }) { Text("Delete group", color = Br.danger) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
fun TextPrompt(
    title: String,
    initial: String,
    confirm: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    error: String? = null,
) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                isError = error != null,
                supportingText = error?.let { { Text(it) } },
            )
        },
        confirmButton = { TextButton(enabled = text.isNotBlank(), onClick = { onConfirm(text.trim()) }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
