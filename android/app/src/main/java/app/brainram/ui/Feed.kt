package app.brainram.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.DragIndicator
import androidx.compose.material.icons.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxState
import androidx.compose.material3.SwipeToDismissBoxValue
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.brainram.data.GroupSummary
import app.brainram.data.ItemCard

/** Colour of each group, by creation order. */
fun colorsOf(groups: List<GroupSummary>) = groups.withIndex().associate { (i, g) -> g.group.id to groupColor(i) }

/**
 * A feed: cards newest first, or in manual order with long-press drag in a group.
 * Double-tap marks done; in the Done archive cards offer restore instead.
 * Swiping a card left marks it done, or restores it in the Done archive (the undo
 * toast brings it back); swiping right opens a sheet to move it to another group.
 */
@Composable
fun FeedList(
    cards: List<ItemCard>,
    groups: List<GroupSummary>,
    reorderable: Boolean,
    doneArchive: Boolean,
    selectedId: String?,
    wide: Boolean,
    onOpen: (String) -> Unit,
    onDone: (String) -> Unit,
    onRestore: (String) -> Unit,
    onDelete: (String) -> Unit,
    onMove: (id: String, groupId: String?) -> Unit,
    onMoveToNewGroup: (id: String, name: String) -> Unit,
    onReorder: (id: String, beforeKey: String?, afterKey: String?) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(),
) {
    val colors = remember(groups) { colorsOf(groups) }
    val listState = rememberLazyListState()
    // Local order while dragging, so the list moves under the finger before the write lands.
    val order = remember { mutableStateListOf<ItemCard>() }
    var dragging by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    // The card whose move-to-group sheet is open.
    var moving by remember { mutableStateOf<String?>(null) }
    val density = LocalDensity.current
    LaunchedEffect(cards) {
        if (dragging == null) { order.clear(); order.addAll(cards) }
    }
    val shown = if (dragging != null) order else cards
    // The list keeps its anchor on the old first card, so a new capture would land
    // above the viewport. Scroll up to a card that was just captured, or when already at the top.
    val top = cards.firstOrNull()?.item
    LaunchedEffect(top?.id) {
        if (top == null || dragging != null) return@LaunchedEffect
        val fresh = System.currentTimeMillis() - top.createdAt < 10_000
        if (fresh || listState.firstVisibleItemIndex <= 1) listState.animateScrollToItem(0)
    }

    fun move(id: String, by: Int) {
        val i = order.indexOfFirst { it.item.id == id }
        val j = i + by
        if (i < 0 || j !in order.indices) return
        order.add(j, order.removeAt(i))
    }
    fun commit(id: String) {
        val i = order.indexOfFirst { it.item.id == id }
        if (i < 0) return
        onReorder(id, order.getOrNull(i - 1)?.item?.sortKey, order.getOrNull(i + 1)?.item?.sortKey)
    }

    LazyColumn(
        modifier,
        state = listState,
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(if (wide) 10.dp else 8.dp),
    ) {
        itemsIndexed(shown, key = { _, c -> c.item.id }) { index, card ->
            val id = card.item.id
            val isDragged = dragging == id
            val dragModifier = if (reorderable) Modifier.pointerInput(id) {
                detectDragGesturesAfterLongPress(
                    onDragStart = {
                        order.clear(); order.addAll(cards)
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
            } else Modifier

            val actions = buildList {
                if (doneArchive) add(CustomAccessibilityAction("Restore") { onRestore(id); true })
                else add(CustomAccessibilityAction("Mark done") { onDone(id); true })
                if (reorderable) {
                    if (index > 0) add(CustomAccessibilityAction("Move up") {
                        onReorder(id, shown.getOrNull(index - 2)?.item?.sortKey, shown[index - 1].item.sortKey); true
                    })
                    if (index < shown.lastIndex) add(CustomAccessibilityAction("Move down") {
                        onReorder(id, shown[index + 1].item.sortKey, shown.getOrNull(index + 2)?.item?.sortKey); true
                    })
                }
                if (!doneArchive) add(CustomAccessibilityAction("Move to group") { moving = id; true })
                add(CustomAccessibilityAction("Delete") { onDelete(id); true })
            }

            // Not rememberSwipeToDismissBoxState: that is saveable, so a card brought back by
            // Undo would come back swiped away and act on itself again. The fixed 56 dp default
            // threshold fires on a short sideways nudge; ask for 40% of the card.
            // A swipe right never settles: the card springs back and the group sheet opens.
            val swipe = remember {
                SwipeToDismissBoxState(
                    SwipeToDismissBoxValue.Settled,
                    density,
                    confirmValueChange = { v -> if (v == SwipeToDismissBoxValue.StartToEnd) { moving = id; false } else true },
                    positionalThreshold = { it * 0.4f },
                )
            }
            SwipeToDismissBox(
                state = swipe,
                backgroundContent = { SwipeBackground(swipe.dismissDirection, doneArchive) },
                modifier = Modifier
                    .then(if (isDragged) Modifier.zIndex(1f).graphicsLayer { translationY = dragOffset } else Modifier.animateItem())
                    .then(if (isDragged) Modifier.shadow(12.dp, RoundedCornerShape(14.dp)) else Modifier),
                enableDismissFromStartToEnd = !doneArchive,
                gesturesEnabled = dragging == null,
                onDismiss = {
                    if (it == SwipeToDismissBoxValue.EndToStart) {
                        if (doneArchive) onRestore(id) else onDone(id)
                    }
                },
            ) {
                ItemCardView(
                    card = card,
                    groupColor = card.item.groupId?.let { colors[it] },
                    selected = id == selectedId,
                    reorderable = reorderable,
                    doneArchive = doneArchive,
                    wide = wide,
                    onRestore = { onRestore(id) },
                    modifier = Modifier
                        .semantics { customActions = actions }
                        .then(dragModifier)
                        .combinedClickable(
                            onClick = { onOpen(id) },
                            onDoubleClick = if (doneArchive) null else ({ onDone(id) }),
                        ),
                )
            }
        }
    }

    val movingCard = moving?.let { m -> cards.firstOrNull { it.item.id == m } }
    if (movingCard != null) {
        val mid = movingCard.item.id
        MoveToGroupSheet(
            current = movingCard.item.groupId,
            groups = groups,
            colors = colors,
            onPick = { g -> moving = null; onMove(mid, g) },
            onNew = { n -> moving = null; onMoveToNewGroup(mid, n) },
            onDismiss = { moving = null },
        )
    }
}

@Composable
fun ItemCardView(
    card: ItemCard,
    groupColor: androidx.compose.ui.graphics.Color?,
    selected: Boolean,
    reorderable: Boolean,
    doneArchive: Boolean,
    wide: Boolean,
    onRestore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val item = card.item
    val shape = RoundedCornerShape(14.dp)
    val link = LinkMeta.parse(item.linkMeta)
    // A bare shared link reads better as its page title.
    val text = if (item.url != null && item.text.trim() == item.url && link?.title != null) link.title else item.text
    val title = text.ifBlank { link?.title ?: card.fileName ?: item.url ?: if (item.kind == "image") "Image" else "Untitled" }
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) Br.accentSoft else Br.surface1)
            .border(1.dp, if (selected) Br.accent else Br.line, shape)
            .padding(start = if (reorderable) 10.dp else 16.dp, end = 14.dp, top = 13.dp, bottom = 13.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (reorderable) Icon(Icons.Outlined.DragIndicator, null, tint = Br.inkFaint, modifier = Modifier.padding(top = 1.dp).size(20.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(title, style = Br.headline, maxLines = 4)
            val sub = link?.line() ?: card.fileName?.takeIf { item.text.isNotBlank() && item.kind == "file" }
            if (sub != null) Text(sub, style = Br.bodySm, maxLines = 1)
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                if (!reorderable) GroupChip(card.groupName, groupColor)
                if (card.subTotal > 0) Text("${card.subDone}/${card.subTotal}", style = Br.meta)
                PriorityTag(item.priority)
                if (card.nextReminderAt != null && !doneArchive) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        Icon(Icons.Outlined.NotificationsNone, "Reminder", tint = Br.inkMuted, modifier = Modifier.size(13.dp))
                        Text(upcomingTime(card.nextReminderAt), style = Br.meta)
                    }
                }
                Text(relativeTime(if (doneArchive) item.doneAt ?: item.createdAt else item.createdAt), style = Br.meta)
            }
        }
        CardThumb(card.imageHash, item.kind, if (wide) 64.dp else 56.dp)
        if (doneArchive) {
            IconButton(onClick = onRestore, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Outlined.Restore, "Restore", tint = Br.inkMuted)
            }
        }
    }
}

/** What a swiped card uncovers: move to a group on the left, done (or restore) on the right. */
@Composable
private fun SwipeBackground(direction: SwipeToDismissBoxValue, doneArchive: Boolean) {
    if (direction == SwipeToDismissBoxValue.Settled) return
    val move = direction == SwipeToDismissBoxValue.StartToEnd
    Box(
        Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(14.dp))
            .background(if (move) Br.accent else Br.lineStrong)
            .padding(horizontal = 20.dp),
        contentAlignment = if (move) Alignment.CenterStart else Alignment.CenterEnd,
    ) {
        if (move) Icon(Icons.Outlined.DriveFileMove, null, tint = Br.accentInk)
        else if (doneArchive) Icon(Icons.Outlined.Restore, null, tint = Br.ink)
        else Icon(Icons.Outlined.Check, null, tint = Br.accent)
    }
}

/** Where a card swiped right can go: the Inbox, any group, or a new one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MoveToGroupSheet(
    current: String?,
    groups: List<GroupSummary>,
    colors: Map<String, Color>,
    onPick: (String?) -> Unit,
    onNew: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var naming by remember { mutableStateOf(false) }
    if (naming) {
        TextPrompt(title = "New group", initial = "", confirm = "Create", onDismiss = onDismiss, onConfirm = onNew)
        return
    }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Br.surface1) {
        Text("MOVE TO", style = Br.meta.copy(color = Br.inkFaint), modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            item { GroupChoice("Inbox", current == null, { onPick(null) }) { GroupDot(Br.inkMuted) } }
            items(groups.size) { i ->
                val g = groups[i].group
                GroupChoice(g.name, current == g.id, { onPick(g.id) }) { GroupDot(colors[g.id] ?: Br.inkMuted) }
            }
            item { GroupChoice("New group…", false, { naming = true }) { Icon(Icons.Outlined.Add, null, tint = Br.inkMuted) } }
        }
    }
}

@Composable
private fun GroupDot(color: Color) = Box(Modifier.size(8.dp).clip(CircleShape).background(color))

@Composable
private fun GroupChoice(label: String, current: Boolean, onClick: () -> Unit, lead: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) { lead() }
        Text(label, style = Br.body, modifier = Modifier.weight(1f))
        if (current) Icon(Icons.Outlined.Check, "Current", tint = Br.accent, modifier = Modifier.size(18.dp))
    }
}

/** "Marked done · Undo", floating above the composer for about 5 s. */
@Composable
fun UndoToast(undo: Undo, onUndo: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(22.dp)
    Row(
        modifier
            .shadow(24.dp, shape)
            .clip(shape)
            .background(Br.surface2)
            .border(1.dp, Br.lineStrong, shape)
            .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (undo.action != null) {
            Icon(Icons.Outlined.Check, null, tint = Br.accent, modifier = Modifier.size(18.dp))
        } else {
            Icon(Icons.Outlined.ErrorOutline, null, tint = Br.danger, modifier = Modifier.size(18.dp))
        }
        Text(undo.message, style = Br.body.copy(fontSize = Br.bodySm.fontSize), modifier = Modifier.weight(1f).padding(vertical = 12.dp))
        if (undo.action != null) {
            TextButton(onClick = onUndo) { Text("Undo", style = Br.label.copy(color = Br.accent, fontSize = Br.body.fontSize)) }
        }
    }
}

@Composable
fun EmptyFeed(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, style = Br.bodySm.copy(color = Br.inkFaint))
    }
}

/** A filled-pill tab or filter chip; accent when active. */
@Composable
fun PillTab(text: String, active: Boolean, count: Int? = null, dot: androidx.compose.ui.graphics.Color? = null, onClick: () -> Unit) {
    val shape = CircleShape
    Row(
        Modifier
            .clip(shape)
            .background(if (active) Br.accent else Br.surface1)
            .then(if (active) Modifier else Modifier.border(1.dp, Br.line, shape))
            .combinedClickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (dot != null) Box(Modifier.size(7.dp).clip(CircleShape).background(dot))
        Text(text, style = Br.label.copy(fontSize = Br.bodySm.fontSize, color = if (active) Br.accentInk else if (dot != null) Br.ink else Br.inkMuted))
        if (count != null && count > 0) Text("$count", style = Br.meta.copy(color = if (active) Br.accentInk else Br.inkMuted))
    }
}
