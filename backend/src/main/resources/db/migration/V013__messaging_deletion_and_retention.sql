-- Phase 16 checkpoint F: what account deletion takes with it, and what retention drops
-- (docs/adr/0045).
--
-- V011 got one of these wrong, and it is the kind of wrong that only shows up the first time somebody
-- actually deletes an account.

-- **`conversations.created_by` cascaded.** Deleting the person who opened a circle's conversation
-- would therefore have deleted the conversation - and with it every message anybody else had ever
-- sent in it. One person leaving Cirava would have emptied a family's chat.
--
-- The creator is a *recorded fact about the past*, not a dependency of the row. So the reference goes
-- and the column stays, holding an id that may name an account which no longer exists - which is
-- honestly what it is. The same shape `safety_alerts.session_id` uses, for the same reason.
--
-- It cannot become `ON DELETE SET NULL` instead: the column is NOT NULL because the domain's
-- `Conversation.createdBy` is non-null, and a conversation that could not be read back into the
-- domain would be worse than one whose creator is a stranger.
ALTER TABLE conversations DROP CONSTRAINT conversations_created_by_fkey;

-- What deletion *does* take, and deliberately:
--
--   * `messages.sender_id` still cascades. Somebody who deletes their account has asked to be
--     forgotten, and the server's copy of what they said is the part Cirava controls. Copies already
--     delivered to other people's phones are on those phones and stay theirs - this is the server
--     forgetting, not a promise to reach into somebody else's device.
--   * `conversation_members`, `message_reactions`, `message_deliveries` and
--     `safety_acknowledgements` cascade: a membership, a reaction and an acknowledgement are all
--     statements by a person, and a deleted account makes no statements.
--   * `messages.deleted_by` is already SET NULL: the tombstone stays, because somebody's message
--     having been withdrawn is a fact about the conversation rather than about them.
--
-- Nothing else is added here. Account deletion works through the references it already has, which is
-- what makes it hard to forget a table.

-- The change log's own retention read needs no index here: V011 already has
-- `conversation_changes_at_idx ON conversation_changes (at)`, added for exactly this sweep. (A first
-- draft of this migration added a second one with `WHERE at IS NOT NULL`, which is a predicate that
-- is always true on a NOT NULL column — a non-partial duplicate wearing a partial index's clothes.)

-- **And a defect this work surfaced, older than this phase.** `circles.created_by` is
-- `ON DELETE RESTRICT`, so deleting an account that ever created a circle fails outright — the
-- statement errors, the purge transaction rolls back, and the account is never deleted. Every real
-- user creates a circle, so the deletion grace period led nowhere: a person who asked to be forgotten
-- would simply have stayed.
--
-- The same reasoning applies as for a conversation's creator: who opened a circle is a recorded fact
-- about the past, not a dependency of the row. RESTRICT would only be right if something in the
-- product made the person transfer ownership first, and nothing does. So the reference goes and the
-- column stays.
--
-- What this deliberately does not do is dissolve the circle. Deleting the founder's account must not
-- take a family's circle away from the people still in it; their memberships are theirs, and the
-- founder's own membership cascades out as it should.
ALTER TABLE circles DROP CONSTRAINT circles_created_by_fkey;

-- Conversations nobody is in any more. A direct conversation both people left, or a circle
-- conversation whose circle dissolved, is not a conversation; it is rows waiting for a sweep. The
-- partial index is the sweep's read.
CREATE INDEX conversations_closed_idx ON conversations (closed_at) WHERE closed_at IS NOT NULL;
