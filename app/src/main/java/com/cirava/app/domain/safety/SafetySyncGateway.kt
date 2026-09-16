package com.cirava.app.domain.safety

import com.cirava.app.domain.identity.AccountId

/**
 * The boundary a backend fills in: carrying a safety alert to the phones of its
 * audience and bringing their acknowledgements back. **No implementation exists and
 * nothing is bound** — Cirava has no server, no push and no token (docs/adr/0021).
 *
 * Until one exists, every audience delivery is [DeliveryStatus.AwaitingRemoteCapability]
 * and every surface says so. Nothing on this phone simulates the other side.
 */
interface SafetySyncGateway {
    /** Asks the backend to carry [alert] to [recipients]; the answer per person is the only source of Sent/Delivered/Failed. */
    suspend fun publish(alert: SafetyAlert, recipients: Set<AccountId>): Map<AccountId, DeliveryStatus>
}
