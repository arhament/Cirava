package com.cirava.app.data.messaging

import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.Conversation
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationKind
import com.cirava.app.domain.messaging.ConversationMembership
import com.cirava.app.domain.messaging.ConversationMembershipState
import com.cirava.app.domain.messaging.ConversationRecord
import com.cirava.app.domain.messaging.DeliveryState
import com.cirava.app.domain.messaging.Draft
import com.cirava.app.domain.messaging.Message
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.messaging.MessagingIndex
import com.cirava.app.domain.messaging.MessagingRetentionPolicy
import com.cirava.app.domain.messaging.MessagingStorageException
import com.cirava.app.domain.messaging.MessagingStoreStatus
import com.cirava.app.domain.messaging.OperationId
import com.cirava.app.domain.messaging.PersonLabel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.time.Instant

/**
 * The messaging store against the real Keystore and file system (docs/adr/0029): two
 * kinds of record under one key, each bound to its own label; the index the authority;
 * deterministic recovery from every single-file fault; owner isolation; retention; and
 * nothing readable on disk.
 */
class KeystoreMessagingRepositoryTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.filesDir, "messaging")
    private val indexFile = File(directory, "index.bin")
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val family = CircleId("circle_family")
    private val c1 = ConversationId("conv_one")
    private val c2 = ConversationId("conv_two")
    private val now = Instant.parse("2026-09-17T12:00:00Z")

    private fun repo(retention: MessagingRetentionPolicy = MessagingRetentionPolicy.InitialDefaults) = KeystoreMessagingRepository(context, retention)

    private fun fileFor(id: ConversationId): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(id.value.toByteArray(Charsets.UTF_8))
        return File(directory, "c-" + digest.joinToString("") { "%02x".format(it) } + ".bin")
    }

    private fun conversation(id: ConversationId, kind: ConversationKind = ConversationKind.Circle) =
        Conversation(id, kind, if (kind == ConversationKind.Circle) family else null, me, now)

    private fun membership(id: ConversationId, account: AccountId = me, state: ConversationMembershipState = ConversationMembershipState.Active) =
        ConversationMembership(id, account, state, now.minusSeconds(60), if (state.isTerminal) now else null)

    private fun message(id: String, conversation: ConversationId, seq: Long, body: String = "body $id", sender: AccountId = me) =
        Message(MessageId(id), conversation, sender, now.plusSeconds(seq), body, seq, OperationId("op_$id"), delivery = DeliveryState.AwaitingRemote)

    private fun indexWith(ids: List<ConversationId>): MessagingIndex = MessagingIndex(
        owner = me,
        conversations = ids.map { conversation(it) },
        memberships = ids.flatMap { listOf(membership(it), membership(it, sara)) },
        circleIndex = ids.take(1).associate { family to it }
    )

    private suspend fun KeystoreMessagingRepository.seed(list: List<ConversationId>, messagesEach: Int = 2) {
        bind(me)
        updateIndex { indexWith(list) }
        list.forEach { id ->
            updateConversation(id) { r ->
                var out = r
                repeat(messagesEach) { i -> out = out.append { seq -> message("${id.value}_m$i", id, seq, body = "Secret body $i for ${id.value}") } }
                out
            }
        }
    }

    @Before
    fun clean(): Unit = runBlocking { repo().apply { bind(me); reset(); wipe() } }

    @After
    fun tidy(): Unit = runBlocking { repo().apply { bind(me); reset(); wipe() } }

    // ---- round trip -------------------------------------------------------------------------------

    @Test
    fun bothRecords_surviveANewInstance_andNothingReadableIsOnDisk(): Unit = runBlocking {
        val r = repo()
        r.seed(listOf(c1, c2))
        r.updateIndex { it.withDraft(Draft(c1, "draft: meet at the station", now), c1).copy(labels = listOf(PersonLabel(sara, "Sara (mum)", now))) }
        assertEquals(MessagingStoreStatus.Ready, r.status.value)
        assertTrue(indexFile.exists() && fileFor(c1).exists() && fileFor(c2).exists())
        assertFalse(File(directory, "index.bin.tmp").exists())
        assertFalse(File(directory, fileFor(c1).name + ".tmp").exists())
        directory.listFiles()!!.forEach { f ->
            val raw = String(f.readBytes(), Charsets.ISO_8859_1)
            listOf("acct_", "conv_", "circle_", "Secret body", "station", "Sara").forEach { needle -> assertFalse("${f.name} leaks '$needle'", raw.contains(needle)) }
        }

        val again = repo()
        again.bind(me)
        assertEquals(MessagingStoreStatus.Ready, again.status.value)
        assertEquals(0, again.recoveries.value)
        val index = again.getIndex()
        assertEquals(setOf(c1, c2), index.conversations.map { it.id }.toSet())
        assertEquals("draft: meet at the station", index.draft(c1)!!.text)
        assertEquals("Sara (mum)", index.label(sara)!!.label)
        assertEquals(listOf("Secret body 0 for conv_one", "Secret body 1 for conv_one"), again.getConversation(c1)!!.messages.map { it.body })
        assertEquals(2, again.getConversation(c2)!!.messages.size)
        assertEquals(2, again.getConversation(c2)!!.nextLocalSequence)
    }

    @Test
    fun anEmptyStore_isReadyAndEmpty_andAnUnboundStoreRefusesEverything(): Unit = runBlocking {
        val r = repo()
        assertEquals(MessagingStoreStatus.NoOwner, r.status.value)
        assertThrows(MessagingStorageException::class.java) { runBlocking { r.getIndex() } }
        assertThrows(MessagingStorageException::class.java) { runBlocking { r.updateIndex { it } } }
        assertThrows(MessagingStorageException::class.java) { runBlocking { r.updateConversation(c1) { it } } }
        r.bind(me)
        assertEquals(MessagingStoreStatus.Ready, r.status.value)
        assertEquals(MessagingIndex(me), r.getIndex())
        assertNull(r.getConversation(c1))
        assertFalse(indexFile.exists())
        r.unbind()
        assertEquals(MessagingStoreStatus.NoOwner, r.status.value)
        assertNull(r.owner.value)
        assertThrows(MessagingStorageException::class.java) { runBlocking { r.getIndex() } }
    }

    @Test
    fun aConversationAndIndexWrite_landsTheConversationFirst_andTheIndexNamesIt(): Unit = runBlocking {
        val r = repo()
        r.bind(me)
        r.updateConversationAndIndex(c1, conversation = { it.append { seq -> message("first", c1, seq) } }, index = { indexWith(listOf(c1)) })
        assertTrue(fileFor(c1).exists() && indexFile.exists())
        val again = repo().also { it.bind(me) }
        assertEquals(listOf("first"), again.getConversation(c1)!!.messages.map { it.id.value })
        assertEquals(listOf(c1), again.getIndex().conversations.map { it.id })
    }

    // ---- recovery -----------------------------------------------------------------------------------

    @Test
    fun aTamperedConversationFile_isDroppedAndCounted_theIndexKeepsTheConversation(): Unit = runBlocking {
        repo().seed(listOf(c1, c2))
        val bytes = fileFor(c1).readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        fileFor(c1).writeBytes(bytes)

        val r = repo()
        r.bind(me)
        assertEquals(MessagingStoreStatus.Ready, r.status.value)
        assertEquals(1, r.recoveries.value)
        assertEquals(setOf(c1, c2), r.getIndex().conversations.map { it.id }.toSet())
        assertNull("no cached messages, not a guess", r.getConversation(c1))
        assertEquals(2, r.getConversation(c2)!!.messages.size)
        assertFalse(fileFor(c1).exists())
        // The conversation is writable again from a clean record.
        r.updateConversation(c1) { it.append { seq -> message("fresh", c1, seq) } }
        assertEquals(listOf("fresh"), repo().also { it.bind(me) }.getConversation(c1)!!.messages.map { it.id.value })
    }

    @Test
    fun aTamperedIndex_isCorrupt_refusesWrites_keepsTheFiles_andResetRecovers(): Unit = runBlocking {
        repo().seed(listOf(c1))
        val bytes = indexFile.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x01).toByte()
        indexFile.writeBytes(bytes)

        val r = repo()
        r.bind(me)
        assertEquals(MessagingStoreStatus.Corrupt, r.status.value)
        assertThrows(MessagingStorageException::class.java) { runBlocking { r.getIndex() } }
        assertThrows(MessagingStorageException::class.java) { runBlocking { r.updateIndex { it } } }
        assertThrows(MessagingStorageException::class.java) { runBlocking { r.updateConversation(c1) { it } } }
        assertNull(r.getConversation(c1))
        assertTrue("nothing is deleted on the person's behalf", indexFile.readBytes().contentEquals(bytes) && fileFor(c1).exists())

        r.reset()
        assertEquals(MessagingStoreStatus.Ready, r.status.value)
        assertEquals(MessagingIndex(me), r.getIndex())
        assertFalse(indexFile.exists() || fileFor(c1).exists())
        r.updateIndex { indexWith(listOf(c2)) }
        assertEquals(listOf(c2), repo().also { it.bind(me) }.getIndex().conversations.map { it.id })
    }

    @Test
    fun aConversationFile_cannotStandInForTheIndex_norForAnotherConversation(): Unit = runBlocking {
        repo().seed(listOf(c1, c2))
        val one = fileFor(c1).readBytes()
        val two = fileFor(c2).readBytes()
        val index = indexFile.readBytes()

        // Same key, different associated data: a conversation's bytes as the index are not an index.
        indexFile.writeBytes(one)
        val r = repo()
        r.bind(me)
        assertEquals(MessagingStoreStatus.Corrupt, r.status.value)
        r.reset()

        // And one conversation's bytes under another's name are not that conversation.
        repo().seed(listOf(c1, c2))
        fileFor(c1).writeBytes(fileFor(c2).readBytes())
        val r2 = repo()
        r2.bind(me)
        assertEquals(MessagingStoreStatus.Ready, r2.status.value)
        assertEquals(1, r2.recoveries.value)
        assertNull(r2.getConversation(c1))
        assertEquals(2, r2.getConversation(c2)!!.messages.size)
        assertTrue(one.size > 0 && two.size > 0 && index.size > 0)
    }

    @Test
    fun anOrphanFile_isRemovedOnBind_andAMissingFileIsAnEmptyConversation(): Unit = runBlocking {
        repo().seed(listOf(c1))
        // An orphan: a conversation file the index does not name.
        val orphan = fileFor(ConversationId("conv_orphan"))
        orphan.writeBytes(fileFor(c1).readBytes())
        // A vanished file: the index names c1 but its file is gone.
        assertTrue(fileFor(c1).delete())
        val r = repo()
        r.bind(me)
        assertEquals(MessagingStoreStatus.Ready, r.status.value)
        assertFalse(orphan.exists())
        assertEquals(1, r.recoveries.value)
        assertEquals(listOf(c1), r.getIndex().conversations.map { it.id })
        assertNull(r.getConversation(c1))
    }

    // ---- owner isolation -------------------------------------------------------------------------

    @Test
    fun aDifferentOwner_findsAFreshStore_andTheFormerOwnersFilesAreGone(): Unit = runBlocking {
        repo().seed(listOf(c1))
        val r = repo()
        r.bind(sara)
        assertEquals(MessagingStoreStatus.Ready, r.status.value)
        assertEquals(MessagingIndex(sara), r.getIndex())
        assertNull(r.getConversation(c1))
        assertFalse(fileFor(c1).exists())
        // The former owner, back on this phone, starts empty too: nothing of theirs survived the other sign-in.
        val mine = repo()
        mine.bind(me)
        assertEquals(MessagingIndex(me), mine.getIndex())
    }

    @Test
    fun wipe_removesEveryFileAndTheKey_andLeavesNoOwner(): Unit = runBlocking {
        val r = repo()
        r.seed(listOf(c1, c2))
        r.wipe()
        assertEquals(MessagingStoreStatus.NoOwner, r.status.value)
        assertNull(r.owner.value)
        assertTrue(directory.listFiles().orEmpty().none { it.name.endsWith(".bin") })
        assertThrows(MessagingStorageException::class.java) { runBlocking { r.getIndex() } }
        val again = repo()
        again.bind(me)
        assertEquals(MessagingIndex(me), again.getIndex())
        assertNull(again.getConversation(c1))
    }

    @Test
    fun deleteConversation_removesTheFileAndTheCache_andRevisionMovesOnEveryWrite(): Unit = runBlocking {
        val r = repo()
        r.seed(listOf(c1, c2))
        val before = r.revision.value
        r.deleteConversation(c1)
        assertFalse(fileFor(c1).exists())
        assertNull(r.getConversation(c1))
        assertEquals(before + 1, r.revision.value)
        r.updateIndex { it }
        assertEquals(before + 2, r.revision.value)
    }

    // ---- retention -----------------------------------------------------------------------------------

    @Test
    fun retention_trimsPerConversation_onWriteAndOnLoad_andPurgesAnEndedMembership(): Unit = runBlocking {
        val policy = MessagingRetentionPolicy(maxMessagesPerConversation = 3, maxMessagesTotal = 5, maxDrafts = 1)
        val r = repo(policy)
        r.seed(listOf(c1, c2), messagesEach = 4)
        // Per conversation: the newest three. Across the store: 3 + 3 = 6 > 5, so the oldest one anywhere goes — c1's first.
        assertEquals(listOf(2L, 3L), r.getConversation(c1)!!.messages.map { it.localSequence })
        assertEquals(listOf(1L, 2L, 3L), r.getConversation(c2)!!.messages.map { it.localSequence })
        assertEquals(4, r.getConversation(c1)!!.nextLocalSequence)
        assertEquals(5, r.getConversation(c1)!!.messages.size + r.getConversation(c2)!!.messages.size)
        // Drafts beyond the bound: the newest stays.
        r.updateIndex { it.withDraft(Draft(c1, "older", now), c1).withDraft(Draft(c2, "newer", now.plusSeconds(1)), c2) }
        assertEquals(listOf(c2), r.getIndex().drafts.map { it.conversationId })

        // On load with a tighter policy the store is trimmed again.
        val tighter = repo(MessagingRetentionPolicy(maxMessagesPerConversation = 1, maxMessagesTotal = 2))
        tighter.bind(me)
        assertEquals(1, tighter.getConversation(c1)!!.messages.size)
        assertEquals(1, tighter.getConversation(c2)!!.messages.size)
        assertEquals(1, repo(MessagingRetentionPolicy(maxMessagesPerConversation = 1, maxMessagesTotal = 2)).also { it.bind(me) }.getConversation(c1)!!.messages.size)

        // The owner's membership ended: the cached messages of that conversation go on the next write.
        val ended = repo(policy)
        ended.bind(me)
        ended.updateIndex { it.withMembership(membership(c1, state = ConversationMembershipState.Removed)) }
        assertTrue(ended.getConversation(c1)!!.messages.isEmpty())
        assertTrue(ended.getConversation(c1)!!.outbox.isEmpty())
        assertEquals(1, ended.getConversation(c2)!!.messages.size)
    }
}
