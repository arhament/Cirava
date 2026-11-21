package com.cirava.backend.persistence

import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.SetArgs
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import java.time.Duration

/**
 * Redis for what is transient by nature (docs/adr/0032): rate-limit counters,
 * authentication challenges, short-lived caches and cross-instance fan-out. Nothing
 * here is an authority: the loss of every key is a slowdown, never a lost fact.
 */
class RedisStore(private val client: RedisClient, private val connection: StatefulRedisConnection<String, String>) : AutoCloseable {

    private val async get() = connection.async()

    suspend fun ping(): Boolean = runCatching { async.ping().await() == "PONG" }.getOrDefault(false)

    /** Atomically counts one hit in a fixed window; the first hit sets the window's expiry. */
    suspend fun countInWindow(key: String, window: Duration): Long {
        val count = async.incr(key).await()
        if (count == 1L) async.pexpire(key, window.toMillis()).await()
        return count
    }

    suspend fun ttlMillis(key: String): Long = async.pttl(key).await()

    suspend fun get(key: String): String? = async.get(key).await()

    suspend fun setWithTtl(key: String, value: String, ttl: Duration) {
        async.set(key, value, SetArgs.Builder.px(ttl.toMillis())).await()
    }

    /** Sets only if absent; true when this call created the key. The building block for one-time challenges. */
    suspend fun setIfAbsent(key: String, value: String, ttl: Duration): Boolean =
        async.set(key, value, SetArgs.Builder.nx().px(ttl.toMillis())).await() == "OK"

    /** Reads and removes in one step; null when it was not there (already consumed or expired). */
    suspend fun consume(key: String): String? = async.getdel(key).await()

    suspend fun delete(vararg keys: String): Long = async.del(*keys).await()

    suspend fun publish(channel: String, message: String): Long = async.publish(channel, message).await()

    /**
     * A dedicated pub/sub connection (a subscribed connection can do nothing else). Messages
     * on [channel] arrive on [onMessage] from Lettuce's event loop; keep the handler short.
     * The returned handle closes the connection. Cross-instance fan-out only — nothing that
     * arrives here is remembered anywhere (docs/adr/0039).
     */
    fun subscribe(channel: String, onMessage: (String) -> Unit): AutoCloseable {
        val pubsub = client.connectPubSub()
        pubsub.addListener(object : io.lettuce.core.pubsub.RedisPubSubAdapter<String, String>() {
            override fun message(ch: String, message: String) { if (ch == channel) onMessage(message) }
        })
        pubsub.sync().subscribe(channel)
        return AutoCloseable { runCatching { pubsub.close() } }
    }

    override fun close() {
        runCatching { connection.close() }
        runCatching { client.shutdown() }
    }

    companion object {
        fun open(uri: String, timeout: Duration = Duration.ofSeconds(2)): RedisStore {
            val client = RedisClient.create(RedisURI.create(uri).apply { this.timeout = timeout })
            return RedisStore(client, client.connect())
        }
    }
}
