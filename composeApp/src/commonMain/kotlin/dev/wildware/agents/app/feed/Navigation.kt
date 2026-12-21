package dev.wildware.agents.app.feed

import dev.wildware.agents.app.RenderRefreshPolicy
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.semantics.SemanticsPropertyKey
import kotlinx.coroutines.delay
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import dev.wildware.agents.app.design.AgentTheme
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A request to show one project, and maybe one card in it. [project] null means every project.
 * [serial] tells two taps on the same notification apart, so the second one opens it again.
 * [server]: the team it is in, when it came from one that may not be open (a notification); null
 * means the open team.
 */
data class OpenCard(val project: String?, val cardId: String?, val serial: Long = 0, val server: String? = null) {
    companion object {
        /**
         * Reads a dashboard page path the way notifications, widgets and search carry it:
         * `/projects/garden-game?focus=abc` is card `abc` in Garden Game; `/` is every project.
         */
        fun fromPath(path: String): OpenCard {
            val route = path.substringBefore('#').substringBefore('?')
            val query = path.substringBefore('#').substringAfter('?', "")
            val parts = route.split('/').filter { it.isNotEmpty() }
            val project = if (parts.size >= 2 && parts[0] == "projects") parts[1] else null
            val focus = query.split('&')
                .map { it.split('=', limit = 2) }
                .firstOrNull { it.size == 2 && it[0] == "focus" }
                ?.get(1)
                ?.takeIf { it.isNotEmpty() }
            return OpenCard(project, focus)
        }
    }
}

/** Tells which links point at a page of a team's feed, so the app opens them itself. */
internal object FeedPageLinks {
    /**
     * [uri] as an address [AppNavigator.openUrl] takes (the team's own spelling of its address, then
     * the path), when it is a feed page (`/` or `/projects/<slug>`, with an optional `?focus=`) of one
     * of [servers]. Null for any other host, an `/api` or file path, or a path that isn't a feed place.
     */
    fun inApp(uri: String, servers: List<String>): String? {
        val text = uri.trim()
        val scheme = text.substringBefore("://", "").lowercase()
        if (scheme != "http" && scheme != "https") return null
        val rest = text.substringAfter("://")
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        val after = rest.substring(authority.length)
        val key = originKey(scheme, authority) ?: return null
        val server = servers.firstOrNull { s ->
            val sScheme = s.trim().substringBefore("://", "").lowercase()
            val sAuthority = s.trim().substringAfter("://").substringBefore('/')
            (sScheme == "http" || sScheme == "https") && originKey(sScheme, sAuthority) == key
        } ?: return null
        // The web app keeps its place after the `#` (`/#/projects/x?focus=y`). Any other fragment, such
        // as an invite, isn't a feed place, so the browser gets it.
        val fragment = after.substringAfter('#', "")
        if ('#' in after && fragment.isNotEmpty() && !fragment.startsWith("/")) return null
        val target = if (fragment.startsWith("/")) fragment else after.substringBefore('#')
        val route = target.substringBefore('?')
        val parts = route.split('/').filter { it.isNotEmpty() }
        val feedPlace = parts.isEmpty() || (parts.size == 2 && parts[0] == "projects")
        if (!feedPlace) return null
        val query = if ('?' in target) "?" + target.substringAfter('?') else ""
        val path = route.trimEnd('/').ifEmpty { "/" } + query
        return server.trim().trimEnd('/') + path
    }

    /** `scheme://host:port` in lower case, with the port a scheme uses anyway left out. */
    private fun originKey(scheme: String, authority: String): String? {
        val hostPort = authority.substringAfterLast('@').lowercase()
        if (hostPort.isEmpty()) return null
        val host = hostPort.substringBeforeLast(':', hostPort).takeIf { ':' in hostPort && !hostPort.endsWith("]") } ?: hostPort
        val port = if (':' in hostPort && !hostPort.endsWith("]")) hostPort.substringAfterLast(':') else ""
        val default = if (scheme == "https") "443" else "80"
        return "$scheme://$host" + if (port.isEmpty() || port == default) "" else ":$port"
    }
}

/**
 * How things outside the feed (a tapped notification, a widget, a search result, Siri) ask it to
 * show a card. A request made before the feed is on screen, such as the one that launched the app,
 * waits until it is, then is used once.
 */
class AppNavigator {
    private val pending = MutableStateFlow<OpenCard?>(null)
    private var serial = 0L

    val requests: StateFlow<OpenCard?> = pending.asStateFlow()

    fun open(project: String?, cardId: String?) {
        pending.value = OpenCard(project, cardId, ++serial)
    }

    /** Opens card [cardId] in [project] of the team at [server], switching to that team first. */
    fun open(project: String?, cardId: String?, server: String?) {
        pending.value = OpenCard(project, cardId, ++serial, server)
    }

    /** Opens a dashboard page path, such as `/projects/garden-game?focus=abc`. */
    fun openPath(path: String) {
        pending.value = OpenCard.fromPath(path).copy(serial = ++serial)
    }

    /**
     * Opens a whole dashboard address, such as a notification's
     * `https://acme.example.com/projects/garden-game?focus=abc`: in that team, switching to it
     * first when it isn't the open one. A bare path opens in the open team.
     */
    fun openUrl(url: String) {
        val scheme = url.indexOf("://")
        if (scheme < 0) return openPath(url)
        val pathStart = url.indexOf('/', scheme + 3).let { if (it < 0) url.length else it }
        val origin = url.substring(0, pathStart)
        val path = url.substring(pathStart).ifEmpty { "/" }
        pending.value = OpenCard.fromPath(path).copy(serial = ++serial, server = origin)
    }

    /** [request] is for a team this device isn't in: opens it in the open team instead. */
    internal fun anyTeam(request: OpenCard) {
        pending.compareAndSet(request, request.copy(server = null))
    }

    /** Marks [request] as handled, unless a newer one has already replaced it. */
    internal fun handled(request: OpenCard) {
        if (pending.compareAndSet(request, null)) openedThisTrip = request
    }

    /** The card and invite the screen took since the app last went away, kept for [replayThisTrip]. */
    private var openedThisTrip: OpenCard? = null
    private var invitedThisTrip: InviteLink? = null

    /** The app has gone to the background: what was opened before now is never opened again. */
    fun newTrip() {
        openedThisTrip = null
        invitedThisTrip = null
    }

    /**
     * The iPhone app is throwing its screen away and building a new one ([RenderRefreshPolicy]).
     * A tap the old screen already took on the way back would be lost with it, so it is offered to
     * the new screen. Once only, and never over one still waiting.
     */
    internal fun replayThisTrip() {
        openedThisTrip?.let { pending.compareAndSet(null, it.copy(serial = ++serial)) }
        invitedThisTrip?.let { pendingInvite.compareAndSet(null, it.copy(serial = ++serial)) }
        newTrip()
    }

    /**
     * Which screen is the live one. Each screen notes it when it starts; the iPhone moves it on when
     * it throws a screen away ([RenderRefreshPolicy]). A screen that is no longer the live one takes
     * no more requests or invites, so none can land on a screen that is going.
     */
    @kotlin.concurrent.Volatile
    var generation: Int = 0
        private set

    /** A new screen is being built in place of the one showing: the old one stops taking requests. */
    fun nextGeneration() {
        generation++
    }

    /** Whether the screen that started at [generation] is still the live one. */
    fun isLive(generation: Int): Boolean = generation == this.generation

    /**
     * Words written and not sent, per sign-in ([drafts]). Only kept here when [keepsDrafts]: the iPhone,
     * whose screen can be rebuilt under the owner. Elsewhere they stay with the screen, as before.
     */
    private val teamDrafts = mutableMapOf<String, MutableMap<String, String>>()

    /** Set by the iPhone app, whose screen can be thrown away and built again while it runs. */
    var keepsDrafts: Boolean = false

    /**
     * The unsent words of the sign-in [signIn] ([dev.wildware.agents.app.session.SavedSession.signInId]),
     * by box, kept for as long as the app runs, so a new screen finds what the last one had typed. Null
     * where drafts stay with the screen ([keepsDrafts]). One map per sign-in: words written in one team
     * never show in another's box, nor to whoever signs in next on the same server.
     */
    fun drafts(signIn: String): MutableMap<String, String>? =
        if (!keepsDrafts) null else teamDrafts.getOrPut(signIn) { mutableMapOf() }

    /** Forgets the unsent words of every sign-in not in [signIns]: it was signed out of. */
    fun keepDraftsOf(signIns: Set<String>) {
        teamDrafts.keys.retainAll(signIns)
    }

    private val pendingShare = MutableStateFlow<SharedDraft?>(null)

    /** Something shared into the app, waiting for the feed. */
    val shares: StateFlow<SharedDraft?> = pendingShare.asStateFlow()

    /**
     * Puts [text] and [files] shared from another app (Android's share sheet) into a project's
     * composer, to check and send. With every project showing, the projects open to pick one.
     */
    fun share(text: String, files: List<PendingFile>) {
        pendingShare.value = SharedDraft(text, files, ++serial)
    }

    internal fun handled(draft: SharedDraft) {
        pendingShare.compareAndSet(draft, null)
    }

    private val pendingInvite = MutableStateFlow<InviteLink?>(null)

    /** An invite link the app was opened with, waiting for the join screen. */
    val invites: StateFlow<InviteLink?> = pendingInvite.asStateFlow()

    /**
     * Opens the join screen with [link] filled in: an `agents://invite?server=…&token=…` link, a
     * `…/join/<code>` one, or the code itself. Anything else is ignored. Returns whether it was one.
     */
    fun openInvite(link: String): Boolean {
        val invite = InviteLink.of(link) ?: return false
        pendingInvite.value = invite.copy(serial = ++serial)
        return true
    }

    internal fun handled(invite: InviteLink) {
        if (pendingInvite.compareAndSet(invite, null)) invitedThisTrip = invite
    }
}

/**
 * An invite to join a team, as a link opened the app. [link] is what the join screen's box gets;
 * [server] is the address it names, when it names one. [serial] tells two opens of one link apart.
 */
data class InviteLink(val link: String, val server: String?, val serial: Long = 0) {
    companion object {
        private val Code = Regex("^[A-Za-z0-9_-]{43}$")
        private val JoinPath = Regex("/join/([A-Za-z0-9_-]{43})(?:[/?#]|$)")

        /** The invite code in a web address's fragment, `#invite=<code>`, as an invite's page links to the web app. */
        fun inFragment(hash: String): String? =
            hash.removePrefix("#").split('&').map { it.split('=', limit = 2) }
                .firstOrNull { it.size == 2 && it[0] == "invite" }?.get(1)?.takeIf { Code.matches(it) }

        /** [text] as an invite: the app's `agents://invite` link, a `/join/<code>` link, or a bare code. */
        fun of(text: String): InviteLink? {
            val trimmed = text.trim()
            val server = dev.wildware.agents.SignIn.serverOfInvite(trimmed)?.let(dev.wildware.agents.SignIn::normalise)
            return when {
                // Shown as the page's own link, `<server>/join/<code>`: the same invite, in words people read.
                trimmed.startsWith("agents://invite", ignoreCase = true) -> {
                    val token = Regex("[?&]token=([A-Za-z0-9_-]{43})(?:&|$)").find(trimmed)?.groupValues?.get(1) ?: return null
                    InviteLink(if (server != null) "$server/join/$token" else token, server)
                }
                trimmed.startsWith("agents:", ignoreCase = true) -> null
                Code.matches(trimmed) || JoinPath.containsMatchIn(trimmed) -> InviteLink(trimmed, server)
                else -> null
            }
        }
    }
}

/** Words and files shared in from another app. [serial] tells two shares of the same thing apart. */
class SharedDraft(val text: String, val files: List<PendingFile>, val serial: Long)

/** How long to wait for a card to load before leaving the project open without it. */
private const val CardWaitMillis = 10_000L

/** Follows the navigator's requests on this feed: picks the project, then opens the card's thread. */
@Composable
internal fun FollowNavigation(ui: FeedUi, navigator: AppNavigator?) {
    if (navigator == null) return
    val motion = AgentTheme.motion
    // A screen the iPhone has replaced leaves every request to the new one. The generation is the one
    // the screen was built with (taken once, at its root), not when this feed first appeared.
    val generation = LocalScreenGeneration.current
    LaunchedEffect(ui, navigator) {
        navigator.shares.filterNotNull().collect { draft ->
            if (!navigator.isLive(generation)) return@collect
            navigator.handled(draft)
            ui.menu = null
            ui.viewer = null
            ui.commandOpen = false
            ui.phoneThreadOpen = false
            ui.incoming = draft
            // Every project is showing, so there is no composer yet: offer the projects to pick one.
            if (ui.state.current.slug == null && ui.isPhone) ui.drawer.settle(true, motion.normal())
        }
    }
    // A folded card a link points at opens, as the website unfolds its focus.
    val folds = LocalCardFolds.current
    val here = LocalDashboardAddress.current
    LaunchedEffect(ui, navigator, here) {
        // One for another team waits: the app opens that team, and its feed takes it.
        navigator.requests.filterNotNull().filter { it.server == null || dev.wildware.agents.app.session.TeamList.sameServer(it.server, here) }.collect { open ->
            if (!navigator.isLive(generation)) return@collect
            navigator.handled(open)
            ui.goTo(open) { id -> if (folds.isFolded(id)) folds.set(id, false) }
        }
    }
    // The ring says "this one" for a moment, then the card is just a card again.
    val ringed = ui.highlighted
    LaunchedEffect(ringed) {
        if (ringed == null) return@LaunchedEffect
        delay(RingMillis)
        if (ui.highlighted == ringed) ui.highlighted = null
    }
}

/**
 * Shows [open]'s project, then its card with the thread open, as the website follows `?focus=`. The id
 * may be a reply or a question asked in a thread: its card is shown. A card the feed has loaded is
 * opened if folded ([unfold]), scrolled to and ringed for a moment. One it hasn't is never paged down
 * to: it opens on its own ([FeedUi.openAlone]), the feed left where it is; not found, the feed says so.
 */
internal suspend fun FeedUi.goTo(open: OpenCard, unfold: (String) -> Unit = {}) {
    menu = null
    viewer = null
    bellOpen = false
    missingLink = false
    drawer.snap(false)
    // A card opens in the feed, whichever tab was showing.
    if (open.cardId != null) {
        docsOpen = false
        boardOpen = false
        mediaOpen = false
        skillsOpen = false
    }
    if (open.project != state.current.slug) emit(FeedEvent.SelectProject(open.project))
    val id = open.cardId ?: return
    // Each look is a change in the feed: a project arriving, its first read landing. Never a page more.
    val item = withTimeoutOrNull(CardWaitMillis) {
        snapshotFlow { Look(cardFor(id), state.current.slug == open.project && state.loaded, state.loading) }
            .first { look -> look.card != null || look.here && !look.loading }
            .card
    }
    if (item == null) return openAlone(id, unfold)
    unfold(item.id)
    reveal(item.id)
    highlighted = item.id
    if (item is Threaded) {
        openThread(item.id, phone = isPhone)
        emit(FeedEvent.OpenThread(item.id))
    }
}

/**
 * Opens the card [link] points at, as a link to it would ([goTo]): its thread, at it. A reply opens
 * its card's thread with every reply showing, and is brought into view there and ringed. The
 * project on screen stays unless it is another one than the card's; every project stays every project.
 */
internal suspend fun FeedUi.openLinked(link: LinkedCard, unfold: (String) -> Unit = {}) {
    if (link.removed) return
    val project = if (state.current.slug == null) null else link.projectSlug ?: state.current.slug
    goTo(OpenCard(project, link.id), unfold)
    val card = cardFor(link.id) ?: return
    if (card.id == link.id) return
    expandedThreads.add(card.id)
    focusedReply = link.id
}

/** Which [AppNavigator.generation] the screen showing was built in; taken once at the screen's root. */
internal val LocalScreenGeneration = staticCompositionLocalOf { 0 }

/** Names the sign-in the feed shows ([dev.wildware.agents.app.session.SavedSession.signInId]), to keep its unsent words apart. */
internal val LocalSignInId = staticCompositionLocalOf { "" }

/** One look for a linked card: found yet, and the right feed showing with its first read in. */
private data class Look(val card: FeedItem?, val here: Boolean, val loading: Boolean)

/** How long a linked card wears its ring. */
internal const val RingMillis = 4_000L

/** Set on a card a link just opened, while it wears its ring. Read by tests and accessibility checks. */
val Highlighted = SemanticsPropertyKey<Boolean>("Highlighted")

/** Whether the card being drawn is the one a link just opened. */
internal val LocalLit = staticCompositionLocalOf { false }
