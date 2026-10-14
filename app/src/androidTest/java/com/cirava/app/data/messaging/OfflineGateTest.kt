package com.cirava.app.data.messaging

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.BuildConfig
import com.cirava.app.data.circle.BackendCircleCommands
import com.cirava.app.data.circle.CachedCircleRepository
import com.cirava.app.data.circle.KeystoreCircleCacheStore
import com.cirava.app.data.circle.KtorCircleApi
import com.cirava.app.data.identity.BackendIdentityRepository
import com.cirava.app.data.identity.DeviceDescriptorProvider
import com.cirava.app.data.identity.KeystoreCredentialStore
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.DeliveryState
import com.cirava.app.domain.messaging.MessagePolicy
import com.cirava.app.domain.messaging.MessagingOutcome
import com.cirava.app.domain.messaging.MessagingRetentionPolicy
import com.cirava.app.domain.messaging.RetryPolicy
import com.cirava.app.domain.messaging.service.MessagingService
import com.cirava.app.domain.messaging.SendResult
import com.cirava.contract.v1.DeviceDescriptor
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.time.Clock
import java.util.Optional

/**
 * The offline gate (Phase 17 Checkpoint I), in four phases that are four separate processes.
 *
 * A single test cannot prove that a queued send survives the app dying, because the thing it would
 * have to survive is the test's own process. So each phase is its own `-e class#method` run, and the
 * steps that need the network off or on happen from `adb` in between:
 *
 * ```
 * am instrument ... -e class com.cirava.app.data.messaging.OfflineGateTest#a_signInAndOpenAConversation
 * cmd -w wifi set-wifi-enabled disabled
 * am instrument ... #b_sendWhileOfflineAndCheckItIsPendingAndEncrypted
 * am force-stop com.cirava.app
 * am instrument ... #c_thePendingSendSurvivedTheProcessDying
 * cmd -w wifi set-wifi-enabled enabled
 * am instrument ... #d_itReachesTheServerExactlyOnce
 * ```
 *
 * The state that has to cross those boundaries is held by the **real** persistent stores —
 * `KeystoreCredentialStore` for the session and `KeystoreMessagingRepository` for the conversation —
 * so nothing here is a memory double standing in for durability. The accounts are addressed by fixed
 * e-mails rather than timestamped ones, because phase D has to sign in as the same person phase A did.
 *
 * Every phase re-asserts the mail sink first: these sign in for real, and a backend on a live provider
 * would send real messages to those addresses.
 */
class OfflineGateTest {

    private val baseUrl = BuildConfig.BACKEND_BASE_URL.trim()
    private val http = KtorIdentityApi.defaultClient()
    private val clock: Clock = Clock.systemUTC()
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** Fixed, so that a later phase in a later process addresses the same account. */
    private val senderEmail = "device-offline-sender@example.com"
    private val recipientEmail = "device-offline-recipient@example.com"

    /** Where the phases leave notes for each other. The app's own files dir, so it dies with a wipe. */
    private fun note(name: String) = File(context.filesDir, "offline-gate-$name.txt")

    private class MemoryCredentials : com.cirava.app.data.identity.SecureCredentialStore {
        private var value: com.cirava.app.data.identity.StoredSession? = null
        override suspend fun read() = value
        override suspend fun write(stored: com.cirava.app.data.identity.StoredSession) { value = stored }
        override suspend fun clear() { value = null }
    }

    private class MemoryCircleCache : com.cirava.app.data.circle.CircleCacheStore {
        private var bytes: ByteArray? = null
        override fun read() = bytes
        override fun write(bytes: ByteArray) { this.bytes = bytes }
        override fun clear() { bytes = null }
    }

    /**
     * One person's stack, wired as production wires it.
     *
     * [withGateway] is what the offline phases turn off: `MessagingService` takes the gateway as an
     * `Optional`, and with none bound a send rests at `AwaitingRemote` rather than failing — the same
     * durable state a send reaches when the network is down, and what the phone does on a build with
     * no backend configured at all.
     *
     * [persistent] decides whether this person's session and circle cache are the **real** on-device
     * stores. Only the sender needs them, and only the sender may have them: both stores are keyed by
     * the app's context, so two persistent stacks on one phone would be two people sharing one
     * session and one cache, and the second sign-in would silently evict the first. The recipient
     * exists only to make the circle real in phase A, so memory is right for it.
     *
     * The circle cache has to be persistent for the sender because a circle conversation is
     * reconciled against circle membership on every read: with an empty cache the conversation phase
     * A created reads as one this person is not in, and `send` answers `ConversationNotFound`. That
     * was the service being right and the first version of this test being wrong.
     */
    private inner class Stack(val scope: CoroutineScope, withGateway: Boolean, persistent: Boolean) {
        val credentials = if (persistent) KeystoreCredentialStore(context) else MemoryCredentials()
        val identity = BackendIdentityRepository(
            credentials, clock, scope, Optional.of(KtorIdentityApi(baseUrl)),
            object : DeviceDescriptorProvider {
                override fun describe(deviceId: String) = DeviceDescriptor(deviceId, "Xiaomi (offline gate)", "android", "test")
            }
        )
        val circleApi = KtorCircleApi(baseUrl)
        val circles = CachedCircleRepository(
            if (persistent) KeystoreCircleCacheStore(context) else MemoryCircleCache(), scope
        )
        val circleCommands = BackendCircleCommands(circleApi, identity, circles, clock)
        val repository = KeystoreMessagingRepository(context, MessagingRetentionPolicy.InitialDefaults)
        val gateway: Optional<com.cirava.app.domain.messaging.MessagingSyncGateway> =
            if (withGateway) Optional.of(BackendMessagingSyncGateway(baseUrl, identity)) else Optional.empty()
        val messaging = MessagingService(
            repository, circles, identity, gateway, Optional.empty(),
            MessagePolicy.InitialDefaults, RetryPolicy.InitialDefaults, clock, scope
        )
    }

    private suspend fun lastCode(email: String): String {
        val body = http.get("$baseUrl/v1/_local/mail?to=$email").bodyAsText()
        val text = Json.parseToJsonElement(body).jsonArray.last().jsonObject["text"]!!.jsonPrimitive.content
        return Regex("code is (\\d{6})").find(text)!!.groupValues[1]
    }

    private suspend fun Stack.signIn(email: String): AccountId {
        val started = identity.startEmailSignIn(email)
        assertTrue("sign-in did not start: $started", started is AuthAttemptState.AwaitingCode)
        assertEquals(AuthAttemptState.Idle, identity.verifyEmailCode(lastCode(email)))
        return (identity.sessionState.value as SessionState.Authenticated).session.accountId
    }

    /** The session that is already on this phone, restored from the real credential store. */
    private suspend fun Stack.resume(): AccountId {
        repeat(100) {
            (identity.sessionState.value as? SessionState.Authenticated)?.let { return it.session.accountId }
            delay(50)
        }
        throw AssertionError("no session survived on this phone: ${identity.sessionState.value}")
    }

    private fun conversationFile(id: ConversationId): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(id.value.toByteArray(Charsets.UTF_8))
        return File(File(context.filesDir, "messaging"), "c-" + digest.joinToString("") { "%02x".format(it) } + ".bin")
    }

    @Before
    fun requireConfigured() {
        assumeTrue("CIRAVA_BACKEND_BASE_URL is not configured on this build", baseUrl.isNotEmpty())
        // Only when the orchestrator asks. These four phases are not independent tests: each one
        // assumes the state the previous left, and B and C assume the phone's network is *off*,
        // which only `infra/local/offline-gate.sh` arranges. Run as part of an ordinary suite they
        // would execute in some order with the network up, fail for reasons that say nothing about
        // the product, and leave another "Offline gate" circle behind on every run -- the phone had
        // accumulated a screenful of them before this guard existed.
        assumeTrue(
            "the offline gate runs under infra/local/offline-gate.sh, which passes -e offlineGate 1",
            InstrumentationRegistry.getArguments().getString("offlineGate") == "1"
        )
    }

    /**
     * The mail-sink guard, asserted only by the phases that sign in.
     *
     * It cannot live in `@Before`: phases B and C run with the network **off**, which is the point of
     * them, and a reachability check there fails the gate for the one reason it is supposed to be
     * testing. Those phases never sign in, so there is nothing they could cause to be e-mailed.
     */
    private fun requireMailSink() = com.cirava.app.testing.RequireMailSink.orFail(http, baseUrl)

    // ---- phase A: online, set the scene ----------------------------------------------------------

    @Test
    fun a_signInAndOpenAConversation(): Unit = runBlocking {
        requireMailSink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sender = Stack(scope, withGateway = true, persistent = true)
        val recipient = Stack(scope, withGateway = true, persistent = false)

        // Both sign in for real. The sender's session lands in the real credential store, which is
        // what the later phases resume from.
        val senderId = sender.signIn(senderEmail)
        val recipientId = recipient.signIn(recipientEmail)

        val created = sender.circleCommands.create(senderId, "Offline gate", CircleKind.Permanent)
        assertTrue("$created", created is CircleOutcome.Ok)
        val circle = (created as CircleOutcome.Ok).value
        val invitation = sender.circleCommands.createInvitationLink(senderId, circle.id)
        assertTrue("$invitation", invitation is CircleOutcome.Ok)
        val link = com.cirava.app.domain.circle.InvitationLink.build((invitation as CircleOutcome.Ok).value.token)
        val joined = recipient.circleCommands.join(recipientId, com.cirava.app.domain.circle.InvitationLink.parse(link)!!)
        assertTrue("$joined", joined is CircleOutcome.Ok)
        val confirmed = sender.circleCommands.confirm(senderId, circle.id, recipientId)
        assertTrue("$confirmed", confirmed is CircleOutcome.Ok)

        sender.messaging.start()
        sender.repository.bind(senderId)
        val conversation = sender.messaging.openCircleConversation(senderId, circle.id)
        assertTrue("$conversation", conversation is MessagingOutcome.Ok)
        val id = (conversation as MessagingOutcome.Ok).value.id

        // One message while the network is up, so the conversation exists **on the server** before
        // anything goes offline. `openCircleConversation` creates it locally; the server learns of it
        // when something is actually sent. Without this the queued message was later refused with
        // `ConversationUnavailable` — the server being right about a conversation it had never heard
        // of, and this gate testing a situation no real person is in. A person who types offline has
        // a conversation that already works.
        val warmUp = sender.messaging.send(senderId, id, "hello from the offline gate")
        assertTrue("$warmUp", warmUp is MessagingOutcome.Ok)
        assertTrue(
            "the warm-up message did not reach the server: ${(warmUp as MessagingOutcome.Ok).value}",
            warmUp.value is SendResult.Sent
        )

        note("conversation").writeText(id.value)
        note("sender").writeText(senderId.value)
        note("recipient").writeText(recipientId.value)
        note("circle").writeText(circle.id.value)
    }

    // ---- phase B: offline, send ------------------------------------------------------------------

    @Test
    fun b_sendWhileOfflineAndCheckItIsPendingAndEncrypted(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // No gateway: the durable outcome of a send the network cannot carry.
        val sender = Stack(scope, withGateway = false, persistent = true)
        val senderId = AccountId(note("sender").readText())
        val id = ConversationId(note("conversation").readText())

        val indexFile = File(File(context.filesDir, "messaging"), "index.bin")
        val sizeBefore = if (indexFile.exists()) indexFile.length() else -1L
        sender.repository.bind(senderId)
        val sizeAfter = if (indexFile.exists()) indexFile.length() else -1L
        // Diagnostic in the assertion itself: when this fails, the message has to say what the store
        // actually came back with, or the next person debugs it by guessing.
        val loaded = sender.repository.getIndex()
        val present = loaded.conversations.map { it.id.value }
        assertTrue(
            "the conversation phase A created is not in the index: owner=${loaded.owner.value} wanted=${id.value} " +
                "present=$present status=${sender.repository.status.value} recoveries=${sender.repository.recoveries.value} " +
                "indexBytesBeforeBind=$sizeBefore afterBind=$sizeAfter",
            present.contains(id.value)
        )
        val body = "ZZOFFLINESENTINEL queued while the network was down"
        val sent = sender.messaging.send(senderId, id, body)
        assertTrue("$sent", sent is MessagingOutcome.Ok)
        val result = (sent as MessagingOutcome.Ok).value
        // Pending, and said so: never "Sent" for something no server has seen.
        assertTrue("a send with no route reported $result", result is SendResult.AwaitingRemote || result is SendResult.Failed)
        val message = when (result) {
            is SendResult.AwaitingRemote -> result.message
            is SendResult.Failed -> result.message
            is SendResult.Sent -> throw AssertionError("a send with no gateway claimed to be Sent")
        }
        assertFalse("a message nobody has acknowledged carries a server sequence", message.serverSequence != null)
        note("message").writeText(message.id.value)

        // The pending state is on disk, and it is encrypted: the body must not be readable in the
        // file. This is the part a JVM test cannot check, because the cipher is the Android Keystore.
        val file = conversationFile(id)
        assertTrue("no conversation file at ${file.path}", file.exists())
        val raw = file.readBytes()
        assertFalse("the pending body is readable on disk", String(raw, Charsets.ISO_8859_1).contains("ZZOFFLINESENTINEL"))
        assertTrue("the conversation file is suspiciously small: ${raw.size} bytes", raw.size > 32)
    }

    // ---- phase C: still offline, after the process died -------------------------------------------

    @Test
    fun c_thePendingSendSurvivedTheProcessDying(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sender = Stack(scope, withGateway = false, persistent = true)
        val senderId = AccountId(note("sender").readText())
        val id = ConversationId(note("conversation").readText())
        val messageId = note("message").readText()

        sender.repository.bind(senderId)
        val record = sender.repository.getConversation(id)
        assertNotNull("the conversation did not survive the process dying", record)
        val message = record!!.messages.firstOrNull { it.id.value == messageId }
        assertNotNull("the queued message did not survive the process dying", message)
        // Still pending, and still not claiming to have been sent.
        assertTrue(
            "the message came back as ${message!!.delivery}",
            message.delivery is DeliveryState.AwaitingRemote || message.delivery is DeliveryState.Failed
        )
        assertEquals("the body changed across the restart", "ZZOFFLINESENTINEL queued while the network was down", message.body)
    }

    // ---- phase D: online again ---------------------------------------------------------------------

    @Test
    fun d_itReachesTheServerExactlyOnce(): Unit = runBlocking {
        requireMailSink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sender = Stack(scope, withGateway = true, persistent = true)
        val senderId = AccountId(note("sender").readText())
        val id = ConversationId(note("conversation").readText())
        val messageId = com.cirava.app.domain.messaging.MessageId(note("message").readText())

        // The session has to be settled before the gateway can carry anything: the credential store
        // is read asynchronously, which is the same fact that caused the defect this gate found.
        sender.identity.awaitSessionState()
        sender.repository.bind(senderId)

        // `drain` is the mechanism, not `retry`. A send that never reached a gateway rests at
        // `AwaitingRemote`, and `retry` is for a **failed** send a person tapped — it answers
        // `NothingToRetry` here, which is correct and was the first version of this phase being
        // wrong. `drain` is what runs when a session becomes usable again (docs/adr/0045).
        val before = sender.repository.getConversation(id)?.messages?.firstOrNull { it.id.value == messageId.value }
        val drained = sender.messaging.drain()
        assertTrue(
            "drain sent nothing ($drained). session=${sender.identity.sessionState.value} " +
                "owner=${sender.repository.owner.value?.value} status=${sender.repository.status.value} " +
                "indexConversations=${sender.repository.getIndex().conversations.size} " +
                "deliveryBefore=${before?.delivery} deliveryAfter=${sender.repository.getConversation(id)?.messages?.firstOrNull { it.id.value == messageId.value }?.delivery}",
            drained >= 1
        )

        val afterDrain = sender.repository.getConversation(id)!!.messages.first { it.id.value == messageId.value }
        assertTrue("after draining the message is ${afterDrain.delivery}", afterDrain.delivery is DeliveryState.Sent || afterDrain.delivery is DeliveryState.Delivered)
        assertNotNull("a sent message with no server sequence", afterDrain.serverSequence)

        // And again. Every operation carries the id the device generated and every server write
        // keyed on one is idempotent, so a drain that runs twice cannot produce a second message.
        sender.messaging.drain()
        val afterSecond = sender.repository.getConversation(id)!!.messages.first { it.id.value == messageId.value }
        assertEquals(
            "a second drain changed the server sequence, so it created a second message",
            afterDrain.serverSequence, afterSecond.serverSequence
        )

        // Exactly one copy in this phone's own record of the conversation, which is the client half
        // of exactly-once. The server half is a row count, and it is asserted from the host after
        // this phase — `infra/local/offline-gate-rows.sh` — because "one row in `messages`" is a
        // statement about the database and should be read from the database.
        val mine = sender.repository.getConversation(id)!!.messages.count { it.body.contains("ZZOFFLINESENTINEL") }
        assertEquals("this phone holds the wrong number of copies of one message", 1, mine)
    }
}
