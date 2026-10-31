package com.cirava.app.data.messaging

import com.cirava.app.data.location.cloud.LocationCloudService
import com.cirava.app.domain.messaging.MessagingChange
import com.cirava.app.domain.messaging.MessagingRepository
import com.cirava.app.domain.messaging.MessagingSyncGateway
import com.cirava.app.domain.messaging.RemoteBatch
import com.cirava.app.domain.messaging.RemoteMessagingDelivery
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Other people's messages, arriving while the app is running (docs/adr/0045).
 *
 * The realtime frame is a **nudge, not the delivery**. It says which conversation moved and how far;
 * this then pulls the authoritative change through the gateway, which is the same call a device makes
 * after being offline for a day. So there is exactly one path by which a message enters this phone,
 * and a frame that was lost, duplicated or arrived out of order cannot produce a different outcome
 * from one that arrived cleanly.
 *
 * That is also why no body travels in the frame: what a person may read is decided by the server on
 * the fetch, not by whatever a socket happened to push.
 *
 * Rides the socket the location cloud already holds open. Cirava has one realtime stack, and this is
 * the third feature to use it rather than the first to duplicate it.
 */
class SocketMessagingDelivery(
    private val cloud: LocationCloudService,
    private val gateway: MessagingSyncGateway,
    private val repository: MessagingRepository
) : RemoteMessagingDelivery {

    override fun batches(): Flow<RemoteBatch> = flow {
        cloud.messagingChanges.collect {
            // **From the stored cursor, not from nothing.** A pull with no cursor means "start
            // again", which would re-read every conversation on every frame — the unbounded refetch
            // that makes a chat app expensive to run and slow to use. The cursor lives in the
            // encrypted index because that is the thing that survives a restart; the service writes
            // it back after ingesting, so each frame costs one page at most.
            val cursor = runCatching { repository.getIndex().cursor }.getOrNull()
            val batch = runCatching { gateway.pull(cursor) }.getOrNull() ?: return@collect
            if (batch.changes.isNotEmpty() || batch.conversations.isNotEmpty()) emit(batch)
        }
    }
}
