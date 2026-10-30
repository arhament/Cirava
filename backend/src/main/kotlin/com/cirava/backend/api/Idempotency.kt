package com.cirava.backend.api

import com.cirava.backend.infrastructure.sha256Hex
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.instant
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.respondText
import java.sql.SQLException
import java.time.Clock
import java.time.Duration

/**
 * Idempotent mutations (docs/adr/0032). A client sends `Idempotency-Key` on any
 * meaningful write; the server records the outcome under (scope, key) and replays it
 * for a retry with the same request, answers `Conflict` for the same key with a
 * different request, and `Conflict` again while a first attempt is still in flight.
 * The scope is the actor (account) when there is one, else the client address, so
 * one caller's key can never replay another's response.
 *
 * Storage is PostgreSQL, not Redis: a retry after a cache eviction must still be safe.
 */
class IdempotencyStore(private val db: Db, private val clock: Clock = Clock.systemUTC(), private val retention: Duration = Duration.ofHours(24)) {

    class Stored(val status: Int, val body: String, val contentType: String)

    sealed interface Claim {
        /** This call owns the key: run the operation and [complete] it. */
        data object Owned : Claim
        /** A finished attempt with the same request: replay. */
        data class Replay(val stored: Stored) : Claim
        /** Same key, different request, or an attempt still running. */
        data object Conflict : Claim
    }

    suspend fun claim(scope: String, key: String, requestHash: String): Claim = db.transaction { tx ->
        val now = clock.instant()
        val inserted = tx.execute(
            """INSERT INTO idempotency_keys (scope, idem_key, request_hash, created_at, expires_at)
               VALUES (?, ?, ?, ?, ?) ON CONFLICT (scope, idem_key) DO NOTHING""",
            scope, key, requestHash, now, now.plus(retention)
        )
        if (inserted == 1) return@transaction Claim.Owned
        tx.queryOne(
            "SELECT request_hash, status_code, response_body, content_type, created_at, expires_at FROM idempotency_keys WHERE scope = ? AND idem_key = ?",
            scope, key
        ) { rs ->
            val expired = rs.instant("expires_at").isBefore(now)
            val sameRequest = rs.getString("request_hash") == requestHash
            val status = rs.getObject("status_code") as Int?
            when {
                expired -> {
                    tx.execute("UPDATE idempotency_keys SET request_hash = ?, status_code = NULL, response_body = NULL, content_type = NULL, created_at = ?, expires_at = ? WHERE scope = ? AND idem_key = ?",
                        requestHash, now, now.plus(retention), scope, key)
                    Claim.Owned
                }
                !sameRequest -> Claim.Conflict
                // An attempt with no outcome after the lease died with its process (the claim, the
                // operation and the outcome are separate transactions). Without this the key answered
                // Conflict for 24 hours and the client could never retry. Operations carry their own
                // ids, so re-running one that did commit is idempotent at the service.
                status == null && rs.instant("created_at").isBefore(now.minus(IN_FLIGHT_LEASE)) -> {
                    tx.execute("UPDATE idempotency_keys SET created_at = ? WHERE scope = ? AND idem_key = ?", now, scope, key)
                    Claim.Owned
                }
                status == null -> Claim.Conflict
                else -> Claim.Replay(Stored(status, rs.getString("response_body"), rs.getString("content_type")))
            }
        } ?: Claim.Conflict
    }

    suspend fun complete(scope: String, key: String, status: Int, body: String, contentType: String) {
        db.transaction { tx ->
            tx.execute("UPDATE idempotency_keys SET status_code = ?, response_body = ?, content_type = ? WHERE scope = ? AND idem_key = ?", status, body, contentType, scope, key)
        }
    }

    /** Releases a claim whose operation threw, so the client's retry can run instead of seeing Conflict forever. */
    suspend fun release(scope: String, key: String) {
        db.transaction { tx -> tx.execute("DELETE FROM idempotency_keys WHERE scope = ? AND idem_key = ? AND status_code IS NULL", scope, key) }
    }

    companion object {
        /** Longer than any request may run (the engine closes one after 30 s), so a live attempt is never taken over. */
        val IN_FLIGHT_LEASE: Duration = Duration.ofSeconds(60)
    }

    suspend fun purgeExpired(): Int = db.transaction { tx -> tx.execute("DELETE FROM idempotency_keys WHERE expires_at < ?", clock.instant()) }
}

/** What a handler produces under an idempotency key: a status and a JSON body, both replayable. */
data class IdempotentResult(val status: HttpStatusCode, val json: String)

/**
 * Runs [operation] at most once per (scope, key). Without the header the operation
 * simply runs — routes decide whether to *require* the header (`requireKey`).
 */
suspend fun ApplicationCall.idempotently(
    store: IdempotencyStore,
    scope: String,
    requestBody: String,
    requireKey: Boolean = true,
    operation: suspend () -> IdempotentResult
) {
    val key = request.header("Idempotency-Key")?.trim()
    if (key == null) {
        if (requireKey) throw ApiException(ErrorCode.ValidationFailed, "Idempotency-Key header is required for this request.")
        val r = operation()
        respondText(r.json, ContentType.Application.Json, r.status)
        return
    }
    if (key.length !in 8..128 || !key.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
        throw ApiException(ErrorCode.ValidationFailed, "Idempotency-Key must be 8–128 characters of letters, digits, - or _.")
    }
    val requestHash = sha256Hex(request.local.method.value + " " + request.local.uri + "\n" + requestBody)
    when (val claim = store.claim(scope, key, requestHash)) {
        is IdempotencyStore.Claim.Replay -> respondText(claim.stored.body, ContentType.parse(claim.stored.contentType), HttpStatusCode.fromValue(claim.stored.status))
        IdempotencyStore.Claim.Conflict -> throw ApiException(ErrorCode.Conflict, "This Idempotency-Key was already used for a different request, or that request is still in progress.")
        IdempotencyStore.Claim.Owned -> {
            val result = try {
                operation()
            } catch (t: Throwable) {
                runCatching { store.release(scope, key) }
                throw t
            }
            store.complete(scope, key, result.status.value, result.json, ContentType.Application.Json.toString())
            respondText(result.json, ContentType.Application.Json, result.status)
        }
    }
}

/** Unique-violation detection for the few places that race by design (invitation redemption, ownership). */
fun Throwable.isUniqueViolation(): Boolean = (this as? SQLException)?.sqlState == "23505" || (cause as? SQLException)?.sqlState == "23505"
