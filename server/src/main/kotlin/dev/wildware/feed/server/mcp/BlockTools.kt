package dev.wildware.feed.server.mcp

import dev.wildware.feed.server.App
import dev.wildware.feed.server.domain.BlockReads
import dev.wildware.feed.server.domain.Cards
import dev.wildware.feed.server.domain.feed
import dev.wildware.feed.server.domain.jsBoolean
import dev.wildware.feed.server.domain.mayReadCard
import dev.wildware.feed.server.domain.jsString
import dev.wildware.feed.server.domain.notFound
import dev.wildware.feed.server.domain.invalid
import dev.wildware.feed.server.domain.ThreadStatuses
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Blocks (migration 057, docs/BLOCKS.md): change one in place, and read them as they are now. And
 * the other thing an agent keeps current in place: its live status on a thread (migration 084,
 * docs/THREAD_STATUS.md).
 */
fun ToolRegistry.registerBlockTools(app: App) {
    register("update_block") { call ->
        val a = call.args
        val card = Cards.oneCard(update = a["update_id"].jsString, message = a["message_id"].jsString, request = a["request_id"].jsString)
        val blockId = a["block_id"].jsString!!
        val block = app.feed.blocks.change(
            card, blockId, call.agent.id,
            patch = a["patch"]?.takeIf { it !is JsonNull },
            block = a["block"]?.takeIf { it !is JsonNull },
            remove = a["remove"].jsBoolean == true,
        )
        if (block == null) {
            ToolResult.ok("Removed block \"$blockId\". It is gone from the card.", buildJsonObject { put("removed", true); put("block_id", blockId) })
        } else {
            // Only what changed hands back: the whole block (a long log) would fill the caller's context on every append.
            ToolResult.ok("Changed block \"$blockId\". Your owner sees it change in place.", buildJsonObject {
                put("block", buildJsonObject {
                    put("id", block["id"]!!)
                    put("type", block["type"]!!)
                    put("rev", block["rev"]!!)
                    put("updated_at", block["updated_at"]!!)
                })
            })
        }
    }

    register("get_blocks") { call ->
        val a = call.args
        val card = Cards.oneCard(update = a["update_id"].jsString, message = a["message_id"].jsString, request = a["request_id"].jsString)
        app.feed.cards.resolve(card)
        if (!app.feed.mayReadCard(call.agent.id, card)) throw notFound("no such ${card.kind}: ${card.id}")
        val all = BlockReads(app.db, app.clock).viewsOn(card)
        val wanted = a["block_id"].jsString
        val blocks = if (wanted == null) all else all.filter { it["id"].jsString == wanted }.ifEmpty { throw notFound("no block \"$wanted\" on that ${card.kind}") }
        val summary = if (blocks.size == 1) "1 block." else "${blocks.size} blocks."
        ToolResult.ok(summary, buildJsonObject { put("blocks", JsonArray(blocks)) })
    }

    register("set_thread_status") { call ->
        val a = call.args
        val card = Cards.oneCard(update = a["update_id"].jsString, message = a["message_id"].jsString, request = a["request_id"].jsString)
        val text = a["text"]
        if (text != null && text !is JsonNull && text.jsString == null) throw invalid("text must be a string, or null to clear your status")
        val state = a["state"]?.takeIf { it !is JsonNull }?.let { it.jsString ?: throw invalid("state must be one of: ${ThreadStatuses.STATES.joinToString(", ")}") }
        val clear = a["clear"].jsBoolean == true || (text != null && text is JsonNull)
        if (text == null && !clear) throw invalid("give text (your status, at most ${ThreadStatuses.TEXT_MAX} characters), or clear: true to remove it")
        val saved = app.feed.statuses.set(call.agent.id, card, text.jsString, state, clear)
        val root = app.feed.statuses.rootOf(card)
        if (saved == null) {
            ToolResult.ok("Cleared your status on that thread.", buildJsonObject {
                put("thread", root.json); put("cleared", true)
            })
        } else {
            val said = when (saved.state) {
                "blocked" -> " Your owner is told you are blocked."
                "waiting" -> " Your owner is told you are waiting on them."
                else -> ""
            }
            ToolResult.ok("Your status on that thread now reads \"${saved.state}: ${saved.text}\". Nothing was posted.$said", buildJsonObject {
                put("thread", root.json); put("status", saved.mcp)
            })
        }
    }
}
