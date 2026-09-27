-- Phase 16: server-authoritative messaging (docs/adr/0045).
--
-- Until now the phone's encrypted store was the authority for what had been said. That was honest
-- for a single-device product and is the wrong shape for two: two devices cannot agree on an order
-- neither of them assigned, and a message that exists only on the phone that typed it is not a
-- message anybody received. From here the server owns identity and order, and the phone's store
-- becomes a bounded cache plus the queue of what it has not managed to send yet.
--
-- Four decisions run through every table below.
--
--   * **The client's ids are kept, never replaced.** `client_message_id` is the id the sending
--     device generated and `operation_id` is the identity of that attempt. The unique index on
--     (conversation, client_message_id) is what makes a retry after a lost response return the
--     message that already exists instead of a second one saying the same thing. Idempotency is a
--     constraint here, not a convention in a service.
--   * **Order is the server's, and it is per conversation.** Sequences are allocated under the
--     conversation row's own lock, so they are gap-free and monotonic.
--   * **Every change takes a sequence, in one log.** `conversation_changes` is the spine: a
--     message, an edit, a deletion, a reaction, a read position, an acknowledgement and a
--     membership change each append exactly one row. Catching a device up is therefore one indexed
--     query with one cursor, instead of six queries whose limits have to be reconciled - and a
--     device that missed a realtime frame recovers by the same path as one that was never
--     connected. The log holds **references only**: a kind, a message id, an account id and a
--     time. No bodies, so it never becomes a second copy of the history.
--   * **Nothing here is a guess about a recipient.** `message_deliveries` holds acknowledgements a
--     device actually sent. A push that was accepted, a websocket frame that was published and an
--     outbox row that dispatched are all absent from this schema on purpose: none of them proves
--     that anybody received anything.
--
-- What is deliberately absent: no media, no attachments, no coordinates, no presence, no typing
-- state, and no per-message per-reader read row - a read position is one column on the member,
-- because the alternative multiplies messages by members for an answer nobody needs at that
-- resolution.
--
-- Bodies are stored in plain columns and the server can read them; it has to, in order to order,
-- store and deliver them. Cirava does not claim end-to-end encryption, and ADR 0045 says so in
-- the same words rather than leaving it to be inferred from a schema.

-- One conversation. `Circle` conversations name their circle; `Direct` ones name the order-free
-- pair key instead, and exactly one of the two is set.
CREATE TABLE conversations (
    id              uuid PRIMARY KEY,
    kind            text        NOT NULL CHECK (kind IN ('Direct', 'Circle')),
    circle_id       uuid        REFERENCES circles (id) ON DELETE CASCADE,
    -- "The direct conversation between these two people", order-free, built from the two account
    -- ids sorted. An index into conversations, never an identity: the id above is the identity.
    direct_pair_key text        CHECK (direct_pair_key IS NULL OR char_length(direct_pair_key) BETWEEN 3 AND 160),
    created_by      uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    created_at      timestamptz NOT NULL,
    lifecycle       text        NOT NULL CHECK (lifecycle IN ('Active', 'Closed')),
    closed_at       timestamptz,
    -- The highest sequence allocated here. Bumped under `FOR UPDATE`, so it is the allocator as
    -- well as the answer to "what is the newest thing in this conversation".
    last_sequence   bigint      NOT NULL DEFAULT 0 CHECK (last_sequence >= 0),
    CHECK ((kind = 'Circle') = (circle_id IS NOT NULL)),
    CHECK ((kind = 'Direct') = (direct_pair_key IS NOT NULL)),
    CHECK ((lifecycle = 'Closed') = (closed_at IS NOT NULL))
);

-- **The uniqueness that matters.** Two devices opening the same direct conversation at the same
-- moment is ordinary, and an application-level check loses that race. The database settles it: the
-- loser is told about the row that already exists rather than creating a twin nobody can reconcile.
CREATE UNIQUE INDEX conversations_direct_pair_idx ON conversations (direct_pair_key) WHERE direct_pair_key IS NOT NULL;
-- At most one conversation per circle: the circle's one default place to talk.
CREATE UNIQUE INDEX conversations_circle_idx ON conversations (circle_id) WHERE circle_id IS NOT NULL;

-- Who has access, and since when. `joined_at` is the join-forward boundary: a message created
-- before it is never shown to this member. Fixed when the interval starts and never backdated, so
-- somebody who rejoins does not thereby acquire the history they were absent for.
CREATE TABLE conversation_members (
    conversation_id      uuid        NOT NULL REFERENCES conversations (id) ON DELETE CASCADE,
    account_id           uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    state                text        NOT NULL CHECK (state IN ('Active', 'Left', 'Removed')),
    joined_at            timestamptz NOT NULL,
    left_at              timestamptz,
    -- How far this member has read, as a **message id**: a sequence would be ambiguous between a
    -- device's local order and the server's, and the two must never be compared.
    last_read_message_id uuid,
    last_read_at         timestamptz,
    -- Whether this member lets the others see that position at all. Off by default, because the
    -- app ships with read receipts off and the server must not be the thing that leaks them.
    share_read_receipts  boolean     NOT NULL DEFAULT false,
    PRIMARY KEY (conversation_id, account_id),
    CHECK ((state = 'Active') = (left_at IS NULL)),
    CHECK (left_at IS NULL OR left_at >= joined_at),
    CHECK ((last_read_message_id IS NULL) = (last_read_at IS NULL))
);
-- The list read: "which conversations does this person have?"
CREATE INDEX conversation_members_account_idx ON conversation_members (account_id, conversation_id);

CREATE TABLE messages (
    id                  uuid PRIMARY KEY,
    conversation_id     uuid        NOT NULL REFERENCES conversations (id) ON DELETE CASCADE,
    sender_id           uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    -- The sending device's own id for this message, and for the attempt that created it.
    client_message_id   uuid        NOT NULL,
    operation_id        uuid        NOT NULL,
    -- The order this message was created in. Edits and deletions get sequences of their own in the
    -- change log; this one never moves, so a message never changes position because it was edited.
    server_sequence     bigint      NOT NULL CHECK (server_sequence > 0),
    -- Empty exactly when deleted: a tombstone keeps its place in the order and loses its words.
    body                text        NOT NULL CHECK (char_length(body) <= 10000),
    -- The server's clock. What every device renders and orders by.
    created_at          timestamptz NOT NULL,
    -- The sender's clock, kept for the record and never used to sort: a wrong device clock must
    -- not be able to place a message before one that was already delivered.
    client_created_at   timestamptz,
    revision            integer     NOT NULL DEFAULT 0 CHECK (revision >= 0),
    edited_at           timestamptz,
    deleted_at          timestamptz,
    deleted_by          uuid        REFERENCES accounts (id) ON DELETE SET NULL,
    CHECK ((revision > 0) = (edited_at IS NOT NULL)),
    CHECK ((deleted_at IS NULL) = (deleted_by IS NULL)),
    CHECK (deleted_at IS NULL OR body = '')
);

-- Idempotency as a constraint: the same device id twice is the same message, whatever the network
-- did to the first response.
CREATE UNIQUE INDEX messages_client_id_idx ON messages (conversation_id, client_message_id);
-- Order is unique per conversation, so a bug that allocated a sequence twice fails loudly here
-- rather than producing two messages that sort differently on different phones.
CREATE UNIQUE INDEX messages_sequence_idx ON messages (conversation_id, server_sequence);
-- The history page: newest first inside one conversation.
CREATE INDEX messages_conversation_created_idx ON messages (conversation_id, created_at DESC);

-- One reaction per person per message, which is the domain's own rule expressed where it cannot be
-- forgotten. A withdrawal deletes the row; there is no "empty reaction".
CREATE TABLE message_reactions (
    message_id      uuid        NOT NULL REFERENCES messages (id) ON DELETE CASCADE,
    account_id      uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    emoji           text        NOT NULL CHECK (char_length(emoji) BETWEEN 1 AND 16),
    created_at      timestamptz NOT NULL,
    PRIMARY KEY (message_id, account_id)
);

-- A device said it received a message. **The only thing that may ever produce "Delivered".**
CREATE TABLE message_deliveries (
    message_id      uuid        NOT NULL REFERENCES messages (id) ON DELETE CASCADE,
    account_id      uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    acknowledged_at timestamptz NOT NULL,
    PRIMARY KEY (message_id, account_id)
);

-- The cursor's spine: one row per change, in the order the server assigned, holding references and
-- never content. This is the only table a catching-up device reads to find out *what* changed; it
-- then reads the changed rows themselves, authorised.
--
-- `message_id` and `account_id` are nullable because different kinds name different things: a
-- message change names a message, a read position names a member, a membership change names both
-- the conversation and the person. The kind says which to expect.
CREATE TABLE conversation_changes (
    conversation_id uuid        NOT NULL REFERENCES conversations (id) ON DELETE CASCADE,
    sequence        bigint      NOT NULL CHECK (sequence > 0),
    kind            text        NOT NULL CHECK (kind IN ('message', 'edit', 'deletion', 'reaction', 'read', 'ack', 'membership')),
    message_id      uuid        REFERENCES messages (id) ON DELETE CASCADE,
    account_id      uuid        REFERENCES accounts (id) ON DELETE CASCADE,
    at              timestamptz NOT NULL,
    PRIMARY KEY (conversation_id, sequence),
    -- Every kind except a membership change is about a message or a member, and the log refuses a
    -- row that names neither: a change nobody can resolve is not a change.
    CHECK (message_id IS NOT NULL OR account_id IS NOT NULL)
);
-- The one sync query: "everything in this conversation after sequence X", bounded.
-- The primary key already serves it; this index exists for the retention sweep instead.
CREATE INDEX conversation_changes_at_idx ON conversation_changes (at);
