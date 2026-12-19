package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Tenant
import kotlin.test.Test
import kotlin.test.assertEquals

/** A name as written finds that agent first; the same name without its "@" is the fallback. */
class AgentNameLookupTest {
    private val agents = Agents(Database.memory(), "t".repeat(32))

    @Test
    fun `the name as written wins over the same name without its at`() = Tenant.with(Tenant.HOME) {
        val (withAt, _) = agents.mint("@dev")
        val (plain, _) = agents.mint("dev")
        assertEquals(withAt.id, agents.named("@dev").id)
        assertEquals(plain.id, agents.named("dev").id)
        assertEquals(plain.id, agents.named("DEV").id)
        assertEquals(withAt.id, agents.named(withAt.id).id)
    }

    @Test
    fun `a lone name finds its agent with or without the at`() = Tenant.with(Tenant.HOME) {
        val (scout, _) = agents.mint("scout")
        assertEquals(scout.id, agents.named("@scout").id)
        assertEquals(scout.id, agents.named("scout").id)
    }
}
