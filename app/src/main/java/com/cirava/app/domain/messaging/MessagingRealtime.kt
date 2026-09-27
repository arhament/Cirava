package com.cirava.app.domain.messaging

/**
 * One nudge that something in a conversation changed (docs/adr/0045).
 *
 * A kind, the sequence the server assigned, and the id of what moved — and no body. The phone reads
 * the conversation afterwards through the authorized endpoint, which is what keeps a realtime frame
 * from ever becoming a way around a permission. [sequence] is here so a device can tell at a glance
 * whether the frame is news or something it already holds.
 */
data class MessagingChange(
    val conversationId: ConversationId,
    /** One of `MessagingChangeKinds`; an unfamiliar kind is a reason to sync, not to guess. */
    val kind: String,
    val sequence: Long,
    val id: String
)
