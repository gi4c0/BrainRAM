package app.brainram.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DragIndicator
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.brainram.data.GroupSummary

/**
 * Every group with its active item count; rename and delete from the row menu.
 * Long-press and drag a row to reorder the groups.
 */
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

    val listState = rememberLazyListState()
    // Local order while dragging, so the list moves under the finger before the write lands.
    val order = remember { mutableStateListOf<GroupSummary>() }
    var dragging by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(groups) {
        if (dragging == null) { order.clear(); order.addAll(groups) }
    }
    val shown = if (dragging != null) order else groups

    fun move(id: String, by: Int) {
        val i = order.indexOfFirst { it.group.id == id }
        val j = i + by
        if (i < 0 || j !in order.indices) return
        order.add(j, order.removeAt(i))
    }
    fun commit(id: String) {
        val i = order.indexOfFirst { it.group.id == id }
        if (i < 0 || order.map { it.group.id } == groups.map { it.group.id }) return
        vm.reorderGroup(id, order.getOrNull(i - 1)?.group?.sortKey, order.getOrNull(i + 1)?.group?.sortKey)
    }

    LazyColumn(modifier, state = listState, contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(shown, key = { _, g -> g.group.id }) { index, g ->
            val id = g.group.id
            val isDragged = dragging == id
            var menu by remember { mutableStateOf(false) }
            val shape = RoundedCornerShape(14.dp)
            val actions = buildList {
                if (index > 0) add(CustomAccessibilityAction("Move up") {
                    vm.reorderGroup(id, shown.getOrNull(index - 2)?.group?.sortKey, shown[index - 1].group.sortKey); true
                })
                if (index < shown.lastIndex) add(CustomAccessibilityAction("Move down") {
                    vm.reorderGroup(id, shown[index + 1].group.sortKey, shown.getOrNull(index + 2)?.group?.sortKey); true
                })
            }
            Row(
                Modifier.fillMaxWidth()
                    .then(if (isDragged) Modifier.zIndex(1f).graphicsLayer { translationY = dragOffset }.shadow(12.dp, shape) else Modifier.animateItem())
                    .clip(shape).background(Br.surface1).border(1.dp, Br.line, shape)
                    .semantics { customActions = actions }
                    .pointerInput(id) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = {
                                order.clear(); order.addAll(groups)
                                dragging = id; dragOffset = 0f
                            },
                            onDrag = { change, amount ->
                                change.consume()
                                dragOffset += amount.y
                                val info = listState.layoutInfo.visibleItemsInfo
                                val me = info.firstOrNull { it.key == id } ?: return@detectDragGesturesAfterLongPress
                                val center = me.offset + dragOffset + me.size / 2
                                val next = info.firstOrNull { it.index == me.index + 1 }
                                val prev = info.firstOrNull { it.index == me.index - 1 }
                                if (next != null && center > next.offset + next.size / 2) {
                                    move(id, 1); dragOffset -= next.size
                                } else if (prev != null && center < prev.offset + prev.size / 2) {
                                    move(id, -1); dragOffset += prev.size
                                }
                            },
                            onDragEnd = { commit(id); dragging = null; dragOffset = 0f },
                            onDragCancel = { dragging = null; dragOffset = 0f },
                        )
                    }
                    .clickable { vm.open(View.Group(id)) }
                    .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Icons.Outlined.DragIndicator, null, tint = Br.inkFaint, modifier = Modifier.size(20.dp))
                Box(Modifier.size(10.dp).clip(CircleShape).background(colors[id] ?: Br.inkMuted))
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
