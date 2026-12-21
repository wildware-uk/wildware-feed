package dev.wildware.agents.app.feed

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.runtime.key
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.onPlaced
import dev.wildware.agents.app.design.AgentColors
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.hoverable
import dev.wildware.agents.app.design.focusRing
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import kotlinx.coroutines.delay
import androidx.compose.runtime.remember
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.Icons
import androidx.compose.foundation.focusable
import dev.wildware.agents.app.design.gesture.DismissDrag
import dev.wildware.agents.app.design.gesture.EdgeProgress
import dev.wildware.agents.app.design.gesture.GestureAction
import dev.wildware.agents.app.design.gesture.SwipeActions
import dev.wildware.agents.app.design.gesture.SwipeActionsState
import dev.wildware.agents.app.design.gesture.contextGestures
import dev.wildware.agents.app.design.gesture.edgeSwipe
import dev.wildware.agents.app.design.gesture.swipeDownToDismiss
import dev.wildware.agents.app.design.pressable
import dev.wildware.agents.app.design.AppMark
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** One row of a context menu, with its icon: a [FeedEvent], or [run] for what the device does itself (saving). */
private data class MenuRow(val label: String, val icon: ImageVector, val destructive: Boolean, val event: FeedEvent?, val run: (() -> Unit)? = null)

/**
 * [phone] adds "Select text": on a phone a press anywhere on a card opens this menu, so picking out
 * some of its words starts here. On the desktop a drag selects.
 */
private fun menuRows(
    target: MenuTarget, phone: Boolean = false, save: ((List<FileAttachment>) -> Unit)? = null, ui: FeedUi? = null,
): List<MenuRow> = buildList {
    // A card's thread; a line in a thread is already in one.
    if (ui != null && target.following != null) {
        add(MenuRow("Open thread", Icons.Expand, false, FeedEvent.OpenThread(target.id)) {
            ui.openThread(target.id, phone = phone)
            ui.emit(FeedEvent.OpenThread(target.id))
        })
    }
    add(MenuRow("Reply", Icons.Reply, false, FeedEvent.Reply(target.id)))
    if (target.quotable) add(MenuRow("Quote", Icons.Reply, false, FeedEvent.Quote(target.id)))
    add(MenuRow("Copy text", Icons.Copy, false, FeedEvent.CopyText(target.id)))
    if (phone) add(MenuRow("Select text", Icons.SelectText, false, FeedEvent.SelectText(target.id)))
    add(MenuRow("Copy link", Icons.Link, false, FeedEvent.CopyLink(target.id)))
    if (target.markUnread) add(MenuRow("Mark unread", Icons.Inbox, false, FeedEvent.MarkUnread(target.id)))
    // Each picture and video has its own Save button too, which is what a screen reader is offered.
    if (save != null && target.saves.isNotEmpty()) add(MenuRow(saveLabel(target.saves), Icons.Download, false, null) { save(target.saves) })
    if (target.hasDetails) add(MenuRow("Details…", Icons.Details, false, FeedEvent.OpenDetails(target.id)))
    if (target.taggable) add(MenuRow("Tags…", Icons.Hash, false, FeedEvent.EditTags(target.id)))
    if (target.work) add(MenuRow(if (target.status == null) "Mark as work…" else "Work state…", Icons.Check, false, FeedEvent.ChooseStatus(target.id, target.status)))
    target.pinned?.let { pinned ->
        add(MenuRow(if (pinned) "Unpin" else "Pin", Icons.Pin, false, FeedEvent.Pin(target.id, pinned = !pinned)))
    }
    target.following?.let { following ->
        add(MenuRow(if (following) "Unfollow thread" else "Follow thread", if (following) Icons.BellOff else Icons.Bell, false, FeedEvent.FollowThread(target.id, !following)))
    }
    if (target.work) add(MenuRow("Assign…", Icons.People, false, FeedEvent.Assign(target.id)))
    add(MenuRow("Feedback…", Icons.Feedback, false, FeedEvent.FeedbackAbout(target.id)))
    if (target.editable) add(MenuRow("Edit", Icons.Pencil, false, FeedEvent.EditMessage(target.id, target.text)))
    if (target.deletable) add(MenuRow("Delete", Icons.Trash, true, FeedEvent.Delete(target.id)))
}

/** The menu's actions as gesture-free equivalents, for [dev.wildware.agents.app.design.gesture.contextGestures]. */
fun menuActionsFor(target: MenuTarget, ui: FeedUi?): List<dev.wildware.agents.app.design.gesture.MenuAction> =
    menuRows(target).mapNotNull { row ->
        row.event?.let { e -> dev.wildware.agents.app.design.gesture.MenuAction(row.label, row.destructive) { ui?.emit(e) } }
    } + dev.wildware.agents.app.design.gesture.MenuAction("React with $QuickReaction") {
        ui?.emit(FeedEvent.React(target.id, QuickReaction))
    }

/**
 * The gestures a card or comment answers to, wired to the feed: long-press or right-click
 * opens the menu, double-tap adds [QuickReaction], and each action is a screen reader action.
 */
@Composable
fun Modifier.feedItemGestures(target: MenuTarget): Modifier {
    val ui = LocalFeedUi.current ?: return this
    return contextGestures(
        openMenu = { at -> ui.menu = target.copy(at = at) },
        quickReact = { ui.emit(FeedEvent.React(target.id, QuickReaction)) },
        actions = menuActionsFor(target, ui),
        menuLabel = "Actions for ${target.author}'s message",
    )
}

/** Does what a menu row is for: the device's own job, closing the menu, or its event. */
private fun MenuRow.pick(ui: FeedUi, run: (FeedEvent) -> Unit) {
    val own = this.run
    if (own != null) {
        ui.menu = null
        own()
    } else {
        event?.let(run)
    }
}

/** Copies for real, then tells the data layer. */
@Suppress("DEPRECATION")
@Composable
private fun rememberRunner(ui: FeedUi, target: MenuTarget): (FeedEvent) -> Unit {
    val clipboard = LocalClipboardManager.current
    return { e ->
        when (e) {
            is FeedEvent.CopyText -> clipboard.setText(AnnotatedString(ui.textOf(target.id) ?: target.text))
            is FeedEvent.CopyLink -> clipboard.setText(AnnotatedString("agents://item/${target.id}"))
            else -> Unit
        }
        ui.emit(e)
    }
}

/** The desktop menu: opens at the pointer, closes on Escape or a click outside. */
@Composable
fun DesktopMenu(target: MenuTarget, anchorHeightPx: Int) {
    val ui = LocalFeedUi.current ?: return
    val colors = AgentTheme.colors
    val run = rememberRunner(ui, target)
    val save = rememberMediaSaver()
    val density = LocalDensity.current
    val offset = with(density) { DpOffset(target.at.x.toDp(), (target.at.y - anchorHeightPx).toDp()) }
    DropdownMenu(
        expanded = true,
        onDismissRequest = { ui.menu = null },
        offset = offset,
        shape = AgentTheme.shapes.medium,
        containerColor = colors.surfaceRaised,
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
    ) {
        Row(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            MenuReactions.forEach { emoji ->
                Box(
                    Modifier.clip(CircleShape).pressable("React with $emoji", CircleShape) { ui.emit(FeedEvent.React(target.id, emoji)) },
                    contentAlignment = Alignment.Center,
                ) { Text(emoji, fontSize = 18.sp) }
            }
        }
        menuRows(target, save = save, ui = ui).forEach { row ->
            DropdownMenuItem(
                text = { Text(row.label, style = AgentTheme.type.label) },
                leadingIcon = { Icon(row.icon, null, modifier = Modifier.size(16.dp)) },
                onClick = { row.pick(ui, run) },
                colors = MenuDefaults.itemColors(
                    textColor = if (row.destructive) colors.error else colors.text,
                    leadingIconColor = if (row.destructive) colors.error else colors.textMuted,
                ),
            )
        }
    }
}

/** A dimmed layer behind sheets and drawers. Tapping it closes what is on top. */
/**
 * Gives a feed item its gestures and, on desktop, its menu, which opens at the pointer.
 */
@Composable
fun WithMenu(target: MenuTarget, modifier: Modifier = Modifier, content: @Composable (Modifier) -> Unit) {
    val ui = LocalFeedUi.current
    val isPhone = LocalIsPhone.current
    var height by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    Box(modifier.onSizeChanged { height = it.height }) {
        content(Modifier.feedItemGestures(target))
        val open = ui?.menu
        if (open != null && open.id == target.id && !isPhone) DesktopMenu(open, height)
    }
}

@Composable
internal fun Scrim(alpha: () -> Float, label: String, onTap: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            // Read while drawing, so a scrim that fades with a drag redraws without recomposing.
            .drawBehind { drawRect(Color.Black.copy(alpha = alpha().coerceIn(0f, 1f))) }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = label,
                onClick = onTap,
            ),
    )
}

@Composable
internal fun DragHandle() {
    Box(
        Modifier
            .padding(top = 8.dp, bottom = 6.dp)
            .width(36.dp)
            .height(5.dp)
            .clip(CircleShape)
            .background(AgentTheme.colors.textFaint.copy(alpha = 0.45f))
            .clearAndSetSemantics { },
    )
}

/**
 * The phone menu: a sheet from the bottom with quick reactions and actions. Swipe it down,
 * tap outside, or press Cancel to close it.
 */
@Composable
fun ActionSheet(target: MenuTarget, safeArea: SafeArea, sheetModifier: Modifier = Modifier) {
    val ui = LocalFeedUi.current ?: return
    val colors = AgentTheme.colors
    val run = rememberRunner(ui, target)
    val save = rememberMediaSaver()
    val drag = remember { DismissDrag() }
    // Where a swipe let go, so the sheet sinks away from there rather than jumping back up first.
    var letGoAt by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val haptics = LocalHapticFeedback.current
    val shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)
    Box(Modifier.fillMaxSize()) {
        Scrim({ 0.38f }, "Close menu") { ui.menu = null }
        Column(
            sheetModifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .offset { IntOffset(0, maxOf(drag.offsetPx, letGoAt).roundToInt()) }
                .lift(AgentTheme.elevation.overlay, shape)
                .clip(shape)
                .background(colors.surfaceRaised)
                .swipeDownToDismiss(drag) {
                    letGoAt = drag.offsetPx
                    ui.menu = null
                }
                .semantics { paneTitle = "Actions" }
                .safePadding(safeArea, bottom = 0.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DragHandle()
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)) {
                MetaText(target.author, style = AgentTheme.type.label, color = colors.textMuted)
                Text(
                    target.text,
                    color = colors.text,
                    style = AgentTheme.type.body,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                MenuReactions.forEach { emoji ->
                    Box(
                        Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(colors.surfaceSunken)
                            .pressable("React with $emoji", CircleShape) {
                                haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                                ui.emit(FeedEvent.React(target.id, emoji))
                            },
                        contentAlignment = Alignment.Center,
                    ) { Text(emoji, fontSize = 22.sp) }
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
            // The rows scroll when there are more than a small phone shows; Cancel stays at the foot.
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                menuRows(target, phone = true, save = save, ui = ui).forEach { row -> SheetRow(row.label, row.icon, row.destructive) { row.pick(ui, run) } }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
            SheetRow("Cancel", Icons.Close, false) { ui.menu = null }
        }
    }
}

@Composable
internal fun SheetRow(label: String, icon: ImageVector, destructive: Boolean, onClick: () -> Unit) {
    val colors = AgentTheme.colors
    val tint = if (destructive) colors.error else colors.text
    Row(
        Modifier
            .fillMaxWidth()
            .pressable(label, AgentTheme.shapes.small, labelIsShown = true, onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (destructive) colors.error else colors.textMuted, modifier = Modifier.size(20.dp))
        Text(label, Modifier.padding(start = 16.dp), color = tint, style = AgentTheme.type.bodyStrong)
    }
}

/**
 * The projects drawer on phones. Opens with a swipe from the left edge or the Projects button;
 * closes with a swipe left, a tap outside, or Escape. Projects reorder by hold-and-drag.
 */
@Composable
fun ProjectsDrawer(ui: FeedUi, progress: EdgeProgress, widthPx: Float, safeArea: SafeArea) {
    // Whether it shows at all is read as a yes/no; how far it is open is read only while laying out
    // and drawing, so dragging it moves it without redrawing its rows each frame.
    val shown by remember(progress) { derivedStateOf { progress.value > 0f } }
    if (!shown) return
    val colors = AgentTheme.colors
    val motion = AgentTheme.motion
    val scope = rememberCoroutineScope()
    val close: () -> Unit = { scope.launch { progress.settle(false, motion.settle()) } }
    val density = LocalDensity.current
    val width = with(density) { widthPx.toDp() }
    val drag = remember { SidebarDrag() }
    val scroll = rememberScrollState()
    Box(
        Modifier
            .fillMaxSize()
            .edgeSwipe(progress, width = { widthPx }, reverse = true, onCommit = {})
            .onKeyEvent { e -> if (e.key == Key.Escape && e.type == KeyEventType.KeyUp) { close(); true } else false },
    ) {
        Scrim({ 0.42f * progress.value }, "Close projects", close)
        Column(
            Modifier
                .width(width)
                .fillMaxHeight()
                .offset { IntOffset(((progress.value - 1f) * widthPx).roundToInt(), 0) }
                .background(
                    when {
                        colors.sidebar.alpha >= 1f -> colors.sidebar
                        colors.isDark -> colors.surface
                        else -> colors.surfaceRaised
                    },
                )
                .semantics { paneTitle = "Projects" }
                .dragViewport(drag)
                .verticalScroll(scroll)
                .safePadding(safeArea, top = 8.dp, bottom = 12.dp)
                .padding(start = 14.dp, end = 14.dp),
        ) {
            Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                AppMark(30.dp)
                Text(
                    dev.wildware.agents.app.ProductName,
                    Modifier.padding(start = 10.dp).weight(1f).semantics { heading() },
                    color = colors.text,
                    style = AgentTheme.type.title.copy(fontSize = 18.sp, lineHeight = 22.sp),
                )
                IconAction(Icons.Close, "Close projects", onClick = close)
            }
            Spacer(Modifier.height(12.dp))
            LocalTeams.current?.let { teams ->
                TeamSwitcher(teams, close)
                Spacer(Modifier.height(8.dp))
            }
            // The way back to every channel's feed, as the sidebar has it at its top.
            DrawerAllRow(ui, close)
            DrawerWaitingRow(ui, close)
            if (ui.state.skills.available) DrawerNavRow(
                "Skills",
                spoken = "Skills",
                selected = ui.skillsOpen,
                icon = { Icon(Icons.File, null, tint = AgentTheme.colors.textMuted, modifier = Modifier.size(18.dp)) },
                badge = {},
            ) {
                ui.showSkills()
                close()
            }
            Spacer(Modifier.height(12.dp))
            // Hold a channel or a project to drag it; hold and let go for its menu.
            ArrangeableChannels(ui, ui.channelSections, ui.state.mayArrange, drag, scroll, drawer = true, hint = "Hold to reorder", onOpened = close)
            NewProjectRow(ui)
            NewGroupRow(ui)
            ArchivedProjects(ui)
            Spacer(Modifier.height(20.dp))
            MembersList(ui, inset = 10.dp)
            Spacer(Modifier.height(20.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
            LocalOpenSettings.current?.let { open ->
                SheetRow("This computer", Icons.Settings, destructive = false) {
                    close()
                    open()
                }
            }
            SheetRow("Send feedback", Icons.Feedback, destructive = false) {
                close()
                ui.openFeedback(FeedbackCompose())
            }
            SheetRow(signOutLabel(LocalTeams.current, LocalDemo.current), Icons.SignOut, destructive = false) { ui.emit(FeedEvent.SignOut) }
        }
    }
}

/** "All channels" in the drawer: every channel's feed together, with how many are unread. */
@Composable
private fun DrawerAllRow(ui: FeedUi, close: () -> Unit) {
    val unread = ui.state.totalUnread
    DrawerNavRow(
        "All channels",
        spoken = "All channels, $unread unread",
        selected = ui.state.current.slug == null && !ui.showingWaiting && !ui.skillsOpen,
        icon = { Icon(Icons.Inbox, null, tint = AgentTheme.colors.textMuted, modifier = Modifier.size(18.dp)) },
        badge = { UnreadBadge(unread) },
    ) {
        ui.showAll()
        close()
    }
}

/** "Waiting on you" in the drawer: every question from every project, with how many. */
@Composable
private fun DrawerWaitingRow(ui: FeedUi, close: () -> Unit) {
    val count = ui.state.waitingTotal
    DrawerNavRow(
        "Waiting on you",
        spoken = "Waiting on you, ${if (count == 0) "nothing" else questions(count)}",
        selected = ui.showingWaiting,
        icon = { Icon(Icons.Clock, null, tint = AgentTheme.colors.waiting, modifier = Modifier.size(18.dp)) },
        badge = { WaitingBadge(count) },
    ) {
        ui.showWaiting()
        close()
    }
}

/** One of the drawer's rows above the channels: an icon, its name, and its count. */
@Composable
private fun DrawerNavRow(
    label: String,
    spoken: String,
    selected: Boolean,
    icon: @Composable () -> Unit,
    badge: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.medium
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) colors.text.copy(alpha = if (colors.isDark) 0.08f else 0.06f) else Color.Transparent)
            .pressable(spoken, shape, role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon()
        Text(
            label,
            Modifier.padding(start = 10.dp).weight(1f),
            color = if (selected) colors.text else colors.textMuted,
            style = AgentTheme.type.label,
        )
        badge()
    }
}

@Composable
internal fun DrawerProjectRow(p: Project, selected: Boolean, dragging: Boolean, grip: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.medium
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                when {
                    dragging -> colors.surfaceRaised
                    selected -> colors.text.copy(alpha = if (colors.isDark) 0.08f else 0.06f)
                    else -> Color.Transparent
                },
            )
            .then(if (dragging) Modifier.border(1.dp, colors.borderStrong, shape) else Modifier)
            .pressable(
                projectSpoken(p),
                shape,
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(colors.agent(p.hue)))
        Text(
            p.name,
            Modifier.padding(start = 12.dp).weight(1f),
            color = if (selected) colors.text else colors.textMuted,
            style = AgentTheme.type.label,
        )
        if (p.pinned) Icon(Icons.Pin, null, tint = colors.accent, modifier = Modifier.padding(end = 8.dp).size(14.dp))
        WaitingBadge(p.waiting, Modifier.padding(end = 6.dp))
        UnreadBadge(p.unread, emphasised = selected)
        if (grip) Icon(Icons.Grip, null, tint = colors.textFaint, modifier = Modifier.padding(start = 10.dp).size(18.dp))
    }
}

/**
 * The surface a reply sits on: the owner's in the soft accent, like their side of a chat, and an
 * agent's a step off the card (set in, in light; lifted, in dark), where a card's own colour is.
 */
internal fun replySurface(colors: AgentColors, own: Boolean): Color = when {
    own -> colors.accentSoft
    colors.isDark -> colors.surfaceRaised
    else -> colors.surfaceSunken
}

/** Who "Replying to …" names: the agent, or "yourself" for the owner's own line. */
private fun replyingWho(reply: Reply): String = if (reply.author is Author.Owner) "yourself" else reply.author.name

/**
 * A reply that can be swiped right to answer it, long-pressed for its menu, double-tapped to react.
 * On desktop a Reply button shows in its corner while the pointer is over it.
 */
@Composable
fun InteractiveReply(reply: Reply, modifier: Modifier = Modifier) {
    // Who assigned whom: a small line, with nothing to answer or react to.
    if (reply.assignment) return AssignmentLine(reply, modifier)
    val ui = LocalFeedUi.current
    val colors = AgentTheme.colors
    val preview = LocalPreview.current
    val density = LocalDensity.current
    val swipe = remember {
        val start = if (preview.replySwipe == reply.id) with(density) { 72.dp.toPx() } else 0f
        SwipeActionsState(start)
    }
    val target = MenuTarget(
        id = reply.id,
        author = if (reply.author is Author.Owner) "You" else reply.author.name,
        text = reply.body,
        own = reply.author is Author.Owner,
        saves = reply.attachments.mapNotNull { it.saveable },
        quotable = true,
    )
    val shape = AgentTheme.shapes.medium
    val hover = remember { MutableInteractionSource() }
    // A linked card opened its thread at this reply: bring it into view, ring it a moment.
    val focused = ui != null && ui.focusedReply == reply.id
    // Open to edit in the message box: ringed while it is.
    val lit = focused || (ui != null && ui.boxEditing == reply.id)
    val bring = remember { BringIntoViewRequester() }
    val size = remember { intArrayOf(0, 0) }
    if (focused) {
        LaunchedEffect(reply.id) {
            // Once the card it is on has been scrolled to, and the thread has slid in. With room
            // under it, so the message box floating at the foot of the feed doesn't cover it.
            delay(FocusSettleMillis)
            val room = with(density) { FocusRoom.toPx() }
            runCatching { bring.bringIntoView(Rect(0f, 0f, size[0].toFloat(), size[1] + room)) }
            delay(RingMillis)
            if (ui?.focusedReply == reply.id) ui.focusedReply = null
        }
    }
    SwipeActions(
        shape = shape,
        // About 8 dp between one reply and the next.
        modifier = modifier.bringIntoViewRequester(bring).onSizeChanged { size[0] = it.width; size[1] = it.height }.padding(vertical = 4.dp),
        state = swipe,
        startAction = GestureAction("Reply", Icons.Reply, colors.accent, colors.onAccent) {
            ui?.emit(FeedEvent.Reply(reply.id))
        },
    ) {
        val shown = ui?.reactionsFor(reply.id, reply.reactions) ?: reply.reactions
        val phone = LocalIsPhone.current
        Box(if (phone) Modifier else Modifier.hoverable(hover)) {
            // Each reply on its own surface, so it is plain where one ends and the next begins. The
            // surface is opaque, so it also covers the action under it while it is swiped.
            ReplyView(
                reply.copy(reactions = shown),
                Modifier
                    .clip(shape)
                    .background(replySurface(colors, own = reply.author is Author.Owner))
                    .border(if (lit) 2.dp else 1.dp, if (lit) colors.accent else colors.border, shape)
                    .semantics { if (lit) this[Highlighted] = true }
                    .feedItemGestures(target)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            )
            // Phones swipe instead: a button on every line would crowd a narrow thread.
            if (!phone && ui != null) {
                HoverReply(hover, always = preview.replyHover == reply.id, who = replyingWho(reply), Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                    ui.emit(FeedEvent.Reply(reply.id))
                }
            }
        }
    }
}

/**
 * The Reply button in a reply's corner, shown while the pointer is over the reply ([always] for a
 * screenshot). Its own scope, so the pointer coming and going redraws only the button.
 */
@Composable
private fun HoverReply(hover: MutableInteractionSource, always: Boolean, who: String, modifier: Modifier, onClick: () -> Unit) {
    val hovered by hover.collectIsHoveredAsState()
    if (!hovered && !always) return
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.pill
    Row(
        modifier
            .lift(AgentTheme.elevation.raised, shape)
            .clip(shape)
            .background(colors.surfaceRaised)
            .border(1.dp, colors.borderStrong, shape)
            .focusRing(shape)
            .semantics { contentDescription = "Reply to $who" }
            .clickable(role = Role.Button, onClickLabel = "Reply to $who", onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Reply, null, tint = colors.textMuted, modifier = Modifier.size(14.dp))
        Text("Reply", Modifier.padding(start = 5.dp), color = colors.text, style = AgentTheme.type.label)
    }
}

/** How long a reply a linked card points at waits before it is brought into view: the feed's scroll and the thread's slide finish first. */
internal const val FocusSettleMillis = 400L

/** The room kept under that reply as it is brought into view: clear of the message box at the foot. */
private val FocusRoom = 140.dp

/** The thread on a phone: full screen, back with the button or a swipe from the left edge. */
@Composable
fun PhoneThreadScreen(ui: FeedUi, item: Threaded, widthPx: Float, safeArea: SafeArea) {
    val colors = AgentTheme.colors
    val motion = AgentTheme.motion
    val preview = LocalPreview.current
    val scope = rememberCoroutineScope()
    val back: () -> Unit = {
        scope.launch {
            ui.threadBack.settle(true, motion.settle())
            ui.phoneThreadOpen = false
            ui.threadBack.snap(false)
        }
    }
    LaunchedEffect(item.id) {
        if (!preview.threadOpen) {
            ui.threadBack.snap(true)
            ui.threadBack.settle(false, motion.settle())
        }
    }
    Box(Modifier.fillMaxSize()) {
        // Read while drawing: the thread slides in and out without its replies redrawing every frame.
        Box(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black.copy(alpha = 0.25f * (1f - ui.threadBack.value).coerceIn(0f, 1f))) })
        Column(
            Modifier
                .fillMaxSize()
                .offset { IntOffset((ui.threadBack.value * widthPx).roundToInt(), 0) }
                .lift(AgentTheme.elevation.overlay, androidx.compose.ui.graphics.RectangleShape)
                .windowBackground(colors)
                .edgeSwipe(ui.threadBack, width = { widthPx }, enabled = !LocalSystemBack.current.ownsLeftEdge, onCommit = {
                    ui.phoneThreadOpen = false
                    ui.threadBack.snap(false)
                })
                .semantics { paneTitle = "Thread" }
                .onKeyEvent { e -> if (e.key == Key.Escape && e.type == KeyEventType.KeyUp) { back(); true } else false },
        ) {
            Row(
                Modifier.fillMaxWidth().padding(top = safeArea.top + 4.dp, start = 6.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val shape = AgentTheme.shapes.pill
                Row(
                    Modifier.clip(shape).pressable(if (ui.tabName == "Feed") "Back to ${ui.state.current.name}" else "Back to ${ui.tabName.lowercase()}", shape, onClick = back).padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Back, null, tint = colors.accent, modifier = Modifier.padding(start = 8.dp).size(20.dp))
                    // The tab under it, which Back comes back to: the feed, or the board or Media it was opened from.
                    Text(ui.tabName, Modifier.padding(start = 4.dp), color = colors.accent, style = AgentTheme.type.label)
                }
                Text(
                    "Thread",
                    Modifier.weight(1f).semantics { heading() },
                    color = colors.text,
                    style = AgentTheme.type.bodyStrong,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                // Whether its replies alert the owner: lit while followed.
                val following = ui.following(item)
                FollowAction(following) { ui.emit(FeedEvent.FollowThread(item.id, !following)) }
                // The card's own menu, as a long press on it gives: pin, tags, details, work state, assign, delete.
                IconAction(Icons.More, "More thread actions") {
                    ui.menu = menuTargetFor(item, ui.isPinned(item.id, item.pinned), following)
                }
            }
            // A preview showing a swiped reply opens scrolled to the replies.
            val scroll = rememberScrollState(if (preview.replySwipe != null) 100_000 else 0)
            // Where the replies start. Not state: only the scroll below reads it.
            val repliesAt = remember { intArrayOf(0) }
            // The owner's reply lands at the top of the replies at once; bring it into view.
            val newest = item.replies.lastOrNull()
            LaunchedEffect(newest?.id) {
                if (newest?.sending == true && newest.author is Author.Owner) {
                    if (motion.reduced) scroll.scrollTo(repliesAt[0]) else scroll.animateScrollTo(repliesAt[0])
                }
            }
            // While the owner writes, nothing above the box moves it: an ack line, an edit, a reaction.
            val writing = ui.isWriting(item.id)
            Column(
                // Clear of the keyboard and the home indicator, as the box at the foot used to be.
                Modifier.weight(1f).safePadding(safeArea, bottom = 0.dp).verticalScroll(scroll).padding(horizontal = 16.dp),
            ) {
                // A touch on the card or the replies puts the open box away; one on the box itself never does.
                Column(Modifier.closesComposer(ui).keepsBelowStill(scroll, writing)) {
                    Spacer(Modifier.height(8.dp))
                    // Each agent's live status, pinned above the card.
                    // Who handles it, pinned above the card.
                    ThreadHandlerHeader(item, Modifier.padding(bottom = 6.dp), details = false)
                    PinnedStatuses(item, Modifier.padding(bottom = 8.dp))
                    // Lit while it is open to edit in the box below.
                    CompositionLocalProvider(LocalLit provides (ui.boxEditing == item.id)) {
                        FeedItemView(item, selected = false, density = Density.Compact, inThread = true)
                    }
                    HeadQuestions(item)
                    Spacer(Modifier.height(14.dp))
                    Row(Modifier.onPlaced { repliesAt[0] = it.positionInParent().y.roundToInt() }, verticalAlignment = Alignment.CenterVertically) {
                        SectionLabel(if (item.replyCount == 1) "1 reply" else "${item.replyCount} replies")
                        Spacer(Modifier.weight(1f))
                        if (item.replies.isNotEmpty()) MetaText("Swipe a reply right to answer it")
                    }
                    Spacer(Modifier.height(6.dp))
                }
                // The box sits at the top of the replies, right under the card: the newest reply is just below it.
                ThreadComposer(ui, item.id, Modifier.padding(bottom = 8.dp))
                Column(Modifier.closesComposer(ui)) {
                    // Newest first, under the box; the "N new" line under the new ones.
                    val order = remember(item.replies) { NewestFirst(item.replies, all = true) }
                    order.replies.forEachIndexed { i, reply ->
                        key(reply.id) { InteractiveReply(reply) }
                        if (i == order.newLineAfter) NewDivider(item.unreadReplies, newAbove = true)
                    }
                    // Work details at the foot on a phone, so the box keeps its place under the card.
                    if (item.workState != null) WorkDetailsSection(item, Modifier.padding(top = 8.dp))
                    Spacer(Modifier.height(12.dp))
                    // Room to scroll into while writing, so the card above growing can always be made up for.
                    if (writing) Spacer(Modifier.height(with(LocalDensity.current) { scroll.viewportSize.toDp() }))
                }
            }
        }
    }
}

/** What [keepsBelowStill] remembers between measures. */
private class HeldAbove {
    /** The height it last took, or -1 before the first measure. */
    var shown = -1
    /** The height it holds while [keepsBelowStill] is on: what it had then, or more once it grew. */
    var base = -1
}

/**
 * Keeps what sits under this part of a scrolling column still on screen while [hold] is on, as the
 * part changes height: an ack line or a reaction coming, an edit. Grown, the column scrolls by as
 * much; shrunk, the part keeps its height, with the room at its top. Done as it is measured, before
 * anything is drawn, so nothing moves even for a frame. The column needs room under its end to
 * scroll into.
 */
@Composable
internal fun Modifier.keepsBelowStill(scroll: ScrollState, hold: Boolean): Modifier {
    val held = remember { HeldAbove() }
    val holding by rememberUpdatedState(hold)
    return layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        val content = placeable.height
        val was = held.shown
        val shown = if (holding && was >= 0) {
            if (held.base < 0) held.base = was
            if (content > held.base) held.base = content
            held.base
        } else {
            held.base = -1
            content
        }
        // Read by the column as it places what it holds, after this measure: the same frame.
        if (holding && was >= 0 && shown > was) scroll.dispatchRawDelta((shown - was).toFloat())
        held.shown = shown
        layout(placeable.width, shown) { placeable.place(0, shown - content) }
    }
}

/** The reply box, with "Replying to …" above it after a swipe or a menu Reply. */
@Composable
fun ThreadComposer(ui: FeedUi?, threadId: String, modifier: Modifier = Modifier, focus: FocusRequester? = null) {
    val colors = AgentTheme.colors
    val keeper = LocalBoxKeeper.current
    // Only a box in the feed's own list takes the feed with its card when the reply moves it up.
    val inFeed = LocalInFeedList.current
    val placed = if (keeper == null || ui == null) Modifier else Modifier.onGloballyPositioned { keeper.placed(threadId, ui.isWriting(threadId), it) }
    Column(modifier.tourTarget(ui?.tour, TourTarget.Reply).then(placed)) {
        val replying = ui?.replyingTo
        val motion = AgentTheme.motion
        // "Replying to …" opens above the box, pushing it up smoothly, and folds away when done.
        Presence(replying, expandVertically(motion.settle()) + fadeIn(motion.normal()), shrinkVertically(motion.normal()) + fadeOut(motion.fast())) { shown ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
                    .clip(AgentTheme.shapes.medium)
                    .background(colors.accentSoft)
                    .padding(start = 12.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Reply, null, tint = colors.accent, modifier = Modifier.size(16.dp))
                val who = replyingWho(shown)
                Column(Modifier.padding(start = 8.dp).weight(1f)) {
                    Text("Replying to $who", color = colors.text, style = AgentTheme.type.label)
                    MetaText(shown.body.replace("**", ""), color = colors.textMuted)
                }
                IconAction(Icons.Close, "Stop replying to $who") { ui?.stopReplying(threadId) }
            }
        }
        Composer(
            placeholder = replying?.let { if (it.author is Author.Owner) "Add to what you said…" else "Answer ${it.author.name}…" } ?: "Reply to the thread…",
            label = "Reply",
            compact = true,
            onSend = { text, files ->
                if (inFeed) ui?.followReply(threadId)
                ui?.emit(FeedEvent.SendReply(threadId, text, replying?.id, files))
            },
            onSendVoice = { text, files, voice ->
                if (inFeed) ui?.followReply(threadId)
                ui?.emit(FeedEvent.SendReply(threadId, text, replying?.id, files, voice))
            },
            focus = focus,
            draftKey = "thread:$threadId",
            lastOwn = ui?.let { u -> { LastOwn.inThread((u.cardOrLone(threadId) ?: u.state.openThread?.takeIf { it.id == threadId }) as? Threaded) } },
            ask = ui?.mentionAsk?.takeIf { it.threadId == threadId },
            onAsked = { ui?.mentionAsk = null },
            onWriting = ui?.let { u -> remember(u, threadId) { val box = Any(); { how: Writing -> u.writing(box, threadId, how) } } },
        )
    }
}

/**
 * [BackToTop] while [shown] says so, dropping in from above and lifting away again. While [newCount]
 * updates wait above, it says "3 new updates" instead.
 */
@Composable
fun BackToTopPill(shown: () -> Boolean, modifier: Modifier = Modifier, newCount: () -> Int = { 0 }, onClick: () -> Unit) {
    val motion = AgentTheme.motion
    // Read here, not by the caller, so the pill coming and going redraws only the pill.
    Presence(
        Unit.takeIf { shown() },
        fadeIn(motion.fast()) + slideInVertically(motion.pop()) { -it } + scaleIn(motion.pop(), initialScale = 0.8f),
        fadeOut(motion.fast()) + slideOutVertically(motion.fast()) { -it / 2 },
        modifier,
    ) { BackToTop(newCount = newCount(), onClick = onClick) }
}

/**
 * "New message ↓" over a thread's foot: a message came in below while the owner was writing, so the
 * thread stayed where it was. A tap goes down to it.
 */
@Composable
fun NewMessagePill(shown: () -> Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val motion = AgentTheme.motion
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.pill
    Presence(
        Unit.takeIf { shown() },
        fadeIn(motion.fast()) + slideInVertically(motion.pop()) { it } + scaleIn(motion.pop(), initialScale = 0.8f),
        fadeOut(motion.fast()) + slideOutVertically(motion.fast()) { it / 2 },
        modifier,
    ) {
        Row(
            Modifier
                .lift(AgentTheme.elevation.raised, shape)
                .clip(shape)
                .background(if (colors.isDark) colors.accent else colors.text)
                .pressable("New message", shape, labelIsShown = true, onClick = onClick)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val fg = if (colors.isDark) colors.onAccent else colors.background
            Text("New message", color = fg, style = AgentTheme.type.label)
            Icon(Icons.ArrowDown, null, tint = fg, modifier = Modifier.padding(start = 6.dp).size(16.dp))
        }
    }
}

/** A pill that appears once the feed is scrolled, to jump back to the top. */
@Composable
fun BackToTop(modifier: Modifier = Modifier, newCount: Int = 0, onClick: () -> Unit) {
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.pill
    val label = when (newCount) {
        0 -> "Back to top"
        1 -> "1 new update"
        else -> "$newCount new updates"
    }
    Row(
        modifier
            .lift(AgentTheme.elevation.raised, shape)
            .clip(shape)
            .background(if (colors.isDark) colors.accent else colors.text)
            .pressable(label, shape, labelIsShown = true, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val fg = if (colors.isDark) colors.onAccent else colors.background
        Icon(Icons.ArrowUp, null, tint = fg, modifier = Modifier.size(16.dp))
        Text(label, Modifier.padding(start = 6.dp), color = fg, style = AgentTheme.type.label)
    }
}

/** The owner's own post or reply, its words in a box to change, with Cancel and Save. */
@Composable
fun EditMessageDialog(ui: FeedUi, ask: EditAsk) {
    val colors = AgentTheme.colors
    val words = remember(ask) { TextFieldState(ask.text) }
    val save = { ui.saveEdit(words.text.toString()) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { ui.editing = null },
        containerColor = colors.surfaceRaised,
        titleContentColor = colors.text,
        textContentColor = colors.textMuted,
        shape = AgentTheme.shapes.large,
        title = { Text("Edit message", style = AgentTheme.type.title) },
        text = { BoxedField("Message", words, "Message", "Message", multiline = true) },
        dismissButton = { AppButton("Cancel", ButtonTone.Secondary) { ui.editing = null } },
        confirmButton = { AppButton("Save", ButtonTone.Primary, enabled = words.text.isNotBlank()) { save() } },
    )
}

/** "Delete this update?" with Cancel and Delete. Escape, Back or a tap outside cancel. */
@Composable
fun DeleteConfirm(ui: FeedUi, ask: DeleteAsk) {
    val colors = AgentTheme.colors
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { ui.deleting = null },
        containerColor = colors.surfaceRaised,
        titleContentColor = colors.text,
        textContentColor = colors.textMuted,
        shape = AgentTheme.shapes.large,
        title = { Text(ask.question, style = AgentTheme.type.title) },
        text = { Text("It goes for everyone, and it can't be undone.", style = AgentTheme.type.body) },
        dismissButton = { AppButton("Cancel", ButtonTone.Secondary) { ui.deleting = null } },
        confirmButton = { AppButton("Delete", ButtonTone.Destructive) { ui.confirmDelete() } },
    )
}
