package app.brainram.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.ViewAgenda
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp

private enum class Size { Compact, Medium, Expanded }

/**
 * Window-size layouts from the Z Fold designs: tabs over one column (cover screen),
 * a rail beside the feed (main screen portrait), and rail + list + detail split at
 * the hinge (main screen landscape).
 */
@Composable
fun App(vm: AppViewModel) {
    val view by vm.view.collectAsState()
    val selected by vm.selected.collectAsState()
    val detail by vm.detail.collectAsState()

    BackHandler(enabled = selected != null || view != View.All) {
        when {
            selected != null -> vm.selected.value = null
            view is View.Group -> vm.open(View.Groups)
            else -> vm.open(View.All)
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Br.bg).safeDrawingPadding().imePadding()) {
        val width = maxWidth
        val size = when {
            maxWidth < 600.dp -> Size.Compact
            maxWidth < 840.dp -> Size.Medium
            else -> Size.Expanded
        }
        when (size) {
            Size.Compact -> DetailOverMain(vm, detail, size, Modifier.fillMaxSize())
            Size.Medium -> Row(Modifier.fillMaxSize()) {
                Rail(vm, labels = true)
                DetailOverMain(vm, detail, size, Modifier.weight(1f))
            }
            Size.Expanded -> Row(Modifier.fillMaxSize()) {
                val railWidth = 72.dp
                Rail(vm, labels = false)
                // The list pane ends at the hinge, so nothing interactive sits on the crease.
                val listWidth = (width / 2 - railWidth).coerceAtLeast(360.dp)
                Main(vm, size, Modifier.width(listWidth).fillMaxHeight())
                Box(Modifier.width(1.dp).fillMaxHeight().background(Br.line))
                val d = detail
                Box(Modifier.weight(1f).fillMaxHeight().background(Br.surface2)) {
                    if (d != null) key(d.item.id) { ItemDetail(vm, d, onClose = null) }
                    else EmptyFeed(if (view == View.Settings || view == View.Groups) "" else "Select an item to see its details")
                }
            }
        }
    }
}

/** Timing of the tab and detail slides. */
private val slide = tween<IntOffset>(durationMillis = 220, easing = FastOutSlowInEasing)

/** The item detail slides up over the feed when opened and back down when closed. */
@Composable
private fun DetailOverMain(vm: AppViewModel, detail: ItemDetailData?, size: Size, modifier: Modifier) {
    AnimatedContent(
        targetState = detail,
        modifier = modifier,
        contentKey = { it?.item?.id },
        transitionSpec = {
            when {
                initialState == null -> ContentTransform(slideInVertically(slide) { it }, ExitTransition.KeepUntilTransitionsFinished)
                targetState == null -> ContentTransform(EnterTransition.None, slideOutVertically(slide) { it }, targetContentZIndex = -1f)
                else -> ContentTransform(EnterTransition.None, ExitTransition.None)
            }
        },
        label = "detail",
    ) { d ->
        if (d != null) ItemDetail(vm, d, onClose = { vm.selected.value = null }, Modifier.fillMaxSize().background(Br.bg))
        else Main(vm, size, Modifier.fillMaxSize())
    }
}

/** Position of a view in the tab order, so switching slides toward the tab tapped. */
private fun View.order(): Float = when (this) {
    View.All -> 0f; View.Inbox -> 1f; View.Groups -> 2f; is View.Group -> 2.5f; View.Done -> 3f; View.Settings -> 4f
}

/** Header, view content, and the composer for feeds. */
@Composable
private fun Main(vm: AppViewModel, size: Size, modifier: Modifier) {
    val view by vm.view.collectAsState()
    val groups by vm.groups.collectAsState()
    val cards = vm.feed(view).collectAsState().value.orEmpty()
    val inbox by vm.inboxCount.collectAsState()
    val undo by vm.undo.collectAsState()
    val selected by vm.selected.collectAsState()
    val edge: Dp = if (size == Size.Compact) 16.dp else if (size == Size.Medium) 28.dp else 16.dp
    val group = (view as? View.Group)?.let { v -> groups.firstOrNull { it.group.id == v.id } }
    val colors = colorsOf(groups)

    // On the cover screen Settings is reached from the header, so it leads back to All.
    val back: Pair<String, View>? = when {
        group != null -> "Back to groups" to View.Groups
        size == Size.Compact && view == View.Settings -> "Back" to View.All
        else -> null
    }

    Column(modifier) {
        // Header
        Row(
            Modifier.fillMaxWidth().padding(start = if (back != null) 4.dp else edge + 4.dp, end = 8.dp, top = 16.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (back != null) IconButton(onClick = { vm.open(back.second) }) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, back.first, tint = Br.inkMuted)
            }
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (group != null) Box(Modifier.size(10.dp).clip(CircleShape).background(colors[group.group.id] ?: Br.inkMuted))
                Text(
                    when (view) {
                        View.All -> "All"; View.Inbox -> "Inbox"; View.Groups -> "Groups"; View.Done -> "Done"
                        View.Settings -> "Settings"; is View.Group -> group?.group?.name ?: ""
                    },
                    style = Br.display,
                    maxLines = 1,
                )
                val count = when (view) {
                    View.Groups -> "${groups.size} groups"
                    View.Settings -> null
                    is View.Group -> "${itemCount(cards.size)} · your order"
                    View.Done -> "${cards.size} done"
                    else -> itemCount(cards.size) + if (size != Size.Compact) " · newest first" else ""
                }
                if (count != null) Text(count, style = Br.meta.copy(fontSize = Br.label.fontSize))
            }
            if (size == Size.Compact && view != View.Settings) IconButton(onClick = { vm.open(View.Settings) }) {
                Icon(Icons.Outlined.Settings, "Settings", tint = Br.inkMuted)
            }
        }

        // Cover screen: views as tabs. Main screen: group filters on All.
        if (size == Size.Compact && view !is View.Group && view != View.Settings) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(start = edge, end = edge, top = 4.dp, bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PillTab("All", view == View.All) { vm.open(View.All) }
                PillTab("Inbox", view == View.Inbox, inbox) { vm.open(View.Inbox) }
                PillTab("Groups", view == View.Groups, groups.size) { vm.open(View.Groups) }
                PillTab("Done", view == View.Done) { vm.open(View.Done) }
            }
        } else if (view == View.All && groups.isNotEmpty()) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(start = edge, end = edge, top = 8.dp, bottom = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PillTab("All", true) { }
                for (g in groups) PillTab(g.group.name, false, dot = colors[g.group.id]) { vm.open(View.Group(g.group.id)) }
            }
        }

        val padding = PaddingValues(start = edge, end = edge, bottom = 12.dp)
        Box(Modifier.weight(1f)) {
            AnimatedContent(
                targetState = view,
                // Clipped so pages slide out of their own pane, not over the rail.
                modifier = Modifier.fillMaxSize().clipToBounds(),
                transitionSpec = {
                    // The landscape split switches views in place.
                    if (size == Size.Expanded) return@AnimatedContent EnterTransition.None togetherWith ExitTransition.None using null
                    val dir = if (targetState.order() > initialState.order()) 1 else -1
                    // No size animation: the composer showing or hiding resizes this area, and
                    // animating that made the incoming list drift vertically.
                    slideInHorizontally(slide) { w -> dir * w } togetherWith slideOutHorizontally(slide) { w -> -dir * w } using null
                },
                label = "view",
            ) { page ->
                val cards = vm.feed(page).collectAsState().value
                when (page) {
                    View.Groups -> GroupsList(vm, groups, Modifier.fillMaxSize(), padding)
                    View.Settings -> SettingsScreen(vm, Modifier.fillMaxSize().padding(horizontal = edge))
                    else -> if (cards == null) {
                        Box(Modifier.fillMaxSize())
                    } else if (cards.isEmpty()) {
                        EmptyFeed(
                            when (page) {
                                View.Done -> "Nothing done yet. Swipe an item left to mark it done."
                                View.Inbox -> "Inbox zero."
                                else -> "Nothing here yet. Capture something below."
                            }
                        )
                    } else {
                        FeedList(
                            cards = cards,
                            groups = groups,
                            reorderable = page is View.Group,
                            doneArchive = page == View.Done,
                            selectedId = if (size == Size.Expanded) selected else null,
                            wide = size != Size.Compact,
                            onOpen = { vm.selected.value = it },
                            onDone = vm::markDone,
                            onRestore = vm::restore,
                            onDelete = vm::delete,
                            onMove = vm::moveTo,
                            onMoveToNewGroup = vm::moveToNewGroup,
                            onReorder = vm::reorder,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = padding,
                        )
                    }
                }
            }
            undo?.let { u ->
                UndoToast(u, vm::runUndo, Modifier.align(Alignment.BottomCenter).padding(horizontal = edge, vertical = 12.dp).fillMaxWidth())
            }
        }

        if (view == View.All || view == View.Inbox || view is View.Group) {
            Composer(
                groups = groups,
                placeholder = group?.let { "Add to ${it.group.name}…" } ?: "Capture anything…  #group to file it",
                onSend = vm::capture,
                onAttach = vm::attach,
                currentGroupId = group?.group?.id,
                modifier = Modifier.padding(start = edge, end = edge, top = 8.dp, bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun Rail(vm: AppViewModel, labels: Boolean) {
    val view by vm.view.collectAsState()
    val inbox by vm.inboxCount.collectAsState()
    Column(
        Modifier.width(if (labels) 88.dp else 72.dp).fillMaxHeight().background(Br.surface1).padding(vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (labels) 18.dp else 10.dp),
    ) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Br.accent), contentAlignment = Alignment.Center) {
            Text("BR", style = Br.meta.copy(color = Br.accentInk, fontSize = Br.body.fontSize))
        }
        Spacer(Modifier.size(4.dp))
        RailItem("All", Icons.Outlined.ViewAgenda, view == View.All, labels) { vm.open(View.All) }
        RailItem("Inbox", Icons.Outlined.Inbox, view == View.Inbox, labels, badge = inbox) { vm.open(View.Inbox) }
        RailItem("Groups", Icons.Outlined.Folder, view == View.Groups || view is View.Group, labels) { vm.open(View.Groups) }
        RailItem("Done", Icons.Outlined.CheckCircle, view == View.Done, labels) { vm.open(View.Done) }
        Spacer(Modifier.weight(1f))
        RailItem("Settings", Icons.Outlined.Settings, view == View.Settings, labels) { vm.open(View.Settings) }
    }
}

@Composable
private fun RailItem(label: String, icon: ImageVector, active: Boolean, showLabel: Boolean, badge: Int = 0, onClick: () -> Unit) {
    Box {
        Column(
            Modifier.clip(RoundedCornerShape(14.dp)).clickable(role = Role.Tab, onClickLabel = label, onClick = onClick).padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                Modifier.size(width = if (showLabel) 56.dp else 48.dp, height = if (showLabel) 32.dp else 48.dp)
                    .clip(if (showLabel) CircleShape else RoundedCornerShape(14.dp))
                    .background(if (active) Br.accentSoft else Br.surface1),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, if (showLabel) null else label, tint = if (active) Br.accent else Br.inkMuted)
            }
            if (showLabel) Text(label, style = Br.label.copy(color = if (active) Br.ink else Br.inkMuted))
        }
        if (badge > 0) {
            Text(
                "$badge",
                style = Br.meta.copy(color = Br.accentInk, fontSize = Br.meta.fontSize * 0.9f),
                modifier = Modifier.align(Alignment.TopEnd).clip(CircleShape).background(Br.accent).padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
    }
}
