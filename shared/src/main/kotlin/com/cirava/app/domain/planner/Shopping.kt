package com.cirava.app.domain.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

@JvmInline
value class ShoppingListId(val value: String) {
    init {
        require(value.isNotBlank()) { "ShoppingListId must not be blank" }
    }
}

@JvmInline
value class ShoppingItemId(val value: String) {
    init {
        require(value.isNotBlank()) { "ShoppingItemId must not be blank" }
    }
}

/**
 * A circle's shared list (docs/adr/0044).
 *
 * Not "groceries": a list is whatever the circle says it is — the chemist, the hardware
 * shop, things to pack. Constraining it to supermarkets would make the feature smaller
 * than the need it serves.
 */
data class ShoppingList(
    val id: ShoppingListId,
    val circleId: CircleId,
    val creator: AccountId,
    val title: String,
    val archived: Boolean = false,
    val createdAt: Instant,
    val updatedAt: Instant
) {
    init {
        require(title.isNotBlank() && title.length <= MAX_TITLE_LENGTH) {
            "a list title is 1 to $MAX_TITLE_LENGTH characters"
        }
        require(!updatedAt.isBefore(createdAt)) { "a list cannot be updated before it was created" }
    }

    override fun toString(): String = "ShoppingList(id=${id.value}, circleId=${circleId.value}, archived=$archived)"

    companion object {
        const val MAX_TITLE_LENGTH = 120
    }
}

/**
 * One line on a list.
 *
 * [quantity] is free text ("2", "a dozen", "500g") because a numeric field plus a unit
 * enum would be a worse answer to how people actually write shopping lists.
 */
data class ShoppingItem(
    val id: ShoppingItemId,
    val listId: ShoppingListId,
    val name: String,
    val quantity: String? = null,
    val notes: String? = null,
    val category: String? = null,
    val assignment: Assignment = Assignment.Unassigned,
    val completedBy: AccountId? = null,
    val completedAt: Instant? = null,
    val addedBy: AccountId,
    val createdAt: Instant,
    val updatedAt: Instant
) {
    init {
        require(name.isNotBlank() && name.length <= MAX_NAME_LENGTH) {
            "an item name is 1 to $MAX_NAME_LENGTH characters"
        }
        require(quantity == null || quantity.length <= MAX_QUANTITY_LENGTH) { "item quantity too long" }
        require(notes == null || notes.length <= MAX_NOTES_LENGTH) { "item notes too long" }
        require(category == null || category.length <= MAX_CATEGORY_LENGTH) { "item category too long" }
        require((completedAt == null) == (completedBy == null)) {
            "a completion records both who and when, or neither"
        }
        require(!updatedAt.isBefore(createdAt)) { "an item cannot be updated before it was created" }
    }

    val isCompleted: Boolean get() = completedAt != null

    /**
     * Ticks the item off. Idempotent for the same reason as [Task.complete]: two people in
     * the same shop tapping "Milk" is ordinary, and the second tap must not untick it.
     */
    fun complete(by: AccountId, at: Instant): ShoppingItem =
        if (isCompleted) this else copy(completedBy = by, completedAt = at, updatedAt = at)

    /** Unticks it — the one case where the person genuinely means to reverse the state. */
    fun uncomplete(at: Instant): ShoppingItem =
        if (!isCompleted) this else copy(completedBy = null, completedAt = null, updatedAt = at)

    override fun toString(): String =
        "ShoppingItem(id=${id.value}, listId=${listId.value}, completed=$isCompleted)"

    companion object {
        const val MAX_NAME_LENGTH = 140
        const val MAX_QUANTITY_LENGTH = 40
        const val MAX_NOTES_LENGTH = 500
        const val MAX_CATEGORY_LENGTH = 60
    }
}
