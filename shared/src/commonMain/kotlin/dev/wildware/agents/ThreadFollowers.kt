package dev.wildware.agents

import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * An agent that hears a thread (docs/THREAD_FOLLOWERS.md). [via] is "thread" when it follows the
 * thread itself, "channel" when it only hears it through its channel or group. Only a thread-level
 * follower can be taken off from here ([canRemove]).
 */
@Serializable
data class ThreadFollowerView(
    val agentId: String = "",
    val name: String = "",
    val via: String = "thread",
    val canRemove: Boolean = false,
)

/** An agent the owner could add to a thread. [canRead] is false when it can't read the channel. */
@Serializable
data class FollowerCandidateView(
    val agentId: String = "",
    val name: String = "",
    val canRead: Boolean = true,
)

/** `GET /api/cards/{kind}/{id}/agents`: who hears the thread, and who could be added. */
@Serializable
data class ThreadFollowers(
    val card: CardRef,
    val followers: List<ThreadFollowerView> = emptyList(),
    val candidates: List<FollowerCandidateView> = emptyList(),
)

private fun CardRef.followersPath() = "api/cards/${kind.encodeURLPathPart()}/${id.encodeURLPathPart()}/agents"

/** Who hears [card]'s thread, and who could be added. */
@Throws(Exception::class)
suspend fun DashboardClient.threadFollowers(card: CardRef): ThreadFollowers =
    http.get(card.followersPath()) { authorise() }.decoded()

/** Makes [agentId] follow ([follows] true) or stop following the thread of [card]. Owner only. */
@Throws(Exception::class)
suspend fun DashboardClient.setThreadFollower(card: CardRef, agentId: String, follows: Boolean) {
    http.put("${card.followersPath()}/${agentId.encodeURLPathPart()}") {
        authorise()
        contentType(ContentType.Application.Json)
        setBody(buildJsonObject { put("follows", JsonPrimitive(follows)) })
    }.decoded<JsonObject>()
}

/** The stream event that says the thread's followers changed: read the list again. */
const val ThreadFollowersEvent = "thread.followers"

/** The card in a `thread.followers` event, or null when the payload isn't one (an old or odd event is ignored). */
fun threadFollowersCard(event: StreamEvent): CardRef? {
    if (event.type != ThreadFollowersEvent) return null
    val kind = (event.payload?.get("kind") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val id = (event.payload?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return CardRef(kind, id)
}
