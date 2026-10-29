package com.cirava.backend.assistant

import com.cirava.backend.infrastructure.sha256Hex
import com.cirava.backend.persistence.RedisStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Proposals in Redis (docs/adr/0049 decision 5). Transient by nature: losing one means the person
 * asks again, never that something was done. The key carries the account, so nobody else's id can
 * even find it, and confirmation consumes it, so it can be confirmed once.
 */
class RedisProposalStore(private val redis: RedisStore, private val clock: java.time.Clock) : ProposalStore {

    override suspend fun save(proposal: TaskProposal) {
        val ttl = Duration.between(clock.instant(), proposal.expiresAt)
        require(!ttl.isNegative && !ttl.isZero) { "a proposal that has already expired" }
        redis.setWithTtl(key(proposal.actor, proposal.id), json.encodeToString(Stored.serializer(), Stored.of(proposal)), ttl)
    }

    override suspend fun consume(actor: UUID, id: UUID): TaskProposal? {
        val raw = redis.consume(key(actor, id)) ?: return null
        val proposal = runCatching { json.decodeFromString(Stored.serializer(), raw).toProposal() }.getOrNull() ?: return null
        // Redis expires the key; the clock check covers the gap between its expiry and ours.
        return proposal.takeIf { it.actor == actor && it.expiresAt.isAfter(clock.instant()) }
    }

    private fun key(actor: UUID, id: UUID) = "assistant:proposal:${sha256Hex(actor.toString()).take(32)}:$id"

    @Serializable
    private data class Stored(val id: String, val actor: String, val circleId: String, val title: String, val notes: String?, val dueAt: String?, val expiresAt: String) {
        fun toProposal() = TaskProposal(
            UUID.fromString(id), UUID.fromString(actor), UUID.fromString(circleId), title, notes,
            dueAt?.let(Instant::parse), Instant.parse(expiresAt)
        )

        companion object {
            fun of(p: TaskProposal) = Stored(p.id.toString(), p.actor.toString(), p.circleId.toString(), p.title, p.notes, p.dueAt?.toString(), p.expiresAt.toString())
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = false }
    }
}
