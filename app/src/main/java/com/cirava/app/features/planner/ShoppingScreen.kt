package com.cirava.app.features.planner

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.domain.planner.ShoppingItem
import com.cirava.app.domain.planner.ShoppingItemId
import com.cirava.app.domain.planner.ShoppingListId

/**
 * The circle's shopping (docs/adr/0044).
 *
 * The one interaction that matters — add a thing, tick a thing — is always one tap, never
 * behind a menu. Completed items stay in place, struck through, rather than vanishing: in
 * a shop you want to see what has been got as much as what has not, and a line that
 * disappears the instant somebody else ticks it is disorienting.
 *
 * Items are grouped by category when the circle uses them, and left in one list when it
 * does not, so the feature costs nothing to those who never categorise anything.
 */
@Composable
fun ShoppingScreen(
    ui: PlannerUi,
    onCreateList: (String) -> Unit,
    onAddItem: (ShoppingListId, String) -> Unit,
    onToggleItem: (ShoppingItemId, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    /** Takes an item off the list. Null where removing is not offered. */
    onRemoveItem: ((ShoppingItemId) -> Unit)? = null
) {
    var selected by remember(ui.lists) { mutableStateOf(ui.lists.firstOrNull()?.id) }
    var draft by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }

    Column(modifier.fillMaxSize().testTag("planner.shopping")) {
        PlannerCopy.sync(ui.sync)?.resolve()?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = CiravaSpacing.md).testTag("shopping.sync")
            )
        }

        if (ui.lists.isEmpty()) {
            var listName by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
            Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                EmptyState(
                    title = stringResource(R.string.shopping_no_lists_yet),
                    description = stringResource(R.string.shopping_a_list_can_be_anything_the_circle_shops),
                    modifier = Modifier.testTag("shopping.empty")
                )
                OutlinedTextField(
                    value = listName,
                    onValueChange = { listName = it },
                    label = { Text(stringResource(R.string.shopping_name_a_list)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        if (listName.isNotBlank()) { onCreateList(listName); listName = "" }
                    }),
                    trailingIcon = {
                        PlannerAddButton(enabled = listName.isNotBlank(), description = stringResource(R.string.shopping_create_list_button), tag = "shopping.newlist.add") {
                            onCreateList(listName); listName = ""
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("shopping.newlist")
                )
            }
            return@Column
        }

        if (ui.lists.size > 1) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.md, vertical = CiravaSpacing.xs),
                horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
            ) {
                ui.lists.forEach { list ->
                    FilterChip(
                        selected = list.id == selected,
                        onClick = { selected = list.id },
                        label = { Text(list.title) },
                        modifier = Modifier.testTag("shopping.list.${list.id.value}")
                    )
                }
            }
        }

        val listId = selected ?: return@Column
        val items = ui.items[listId.value].orEmpty()

        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            label = { Text(stringResource(R.string.shopping_add_an_item)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = {
                if (draft.isNotBlank()) { onAddItem(listId, draft); draft = "" }
            }),
            trailingIcon = {
                PlannerAddButton(enabled = draft.isNotBlank(), description = stringResource(R.string.shopping_add_item_button), tag = "shopping.input.add") {
                    onAddItem(listId, draft); draft = ""
                }
            },
            modifier = Modifier.fillMaxWidth().padding(CiravaSpacing.md).testTag("shopping.input")
        )

        val grouped = items.groupBy { it.category?.takeIf { c -> c.isNotBlank() } }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
        ) {
            grouped.forEach { (category, lines) ->
                if (category != null) {
                    item(key = "category-$category") {
                        Text(
                            category,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = CiravaSpacing.sm)
                        )
                    }
                }
                items(lines, key = { it.id.value }) { ItemLine(it, onToggleItem, onRemoveItem) }
            }
        }
    }
}

@Composable
private fun ItemLine(item: ShoppingItem, onToggle: (ShoppingItemId, Boolean) -> Unit, onRemove: ((ShoppingItemId) -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = CiravaSpacing.xs).testTag("item.${item.id.value}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
    ) {
        val checkDescription = if (item.isCompleted) stringResource(R.string.shopping_item_got_it, item.name) else stringResource(R.string.shopping_item_still_to_get, item.name)
        val removeDescription = stringResource(R.string.shopping_item_remove, item.name)
        Checkbox(
            checked = item.isCompleted,
            onCheckedChange = { onToggle(item.id, it) },
            modifier = Modifier
                .semantics { contentDescription = checkDescription }
                .testTag("item.check.${item.id.value}")
        )
        Column(Modifier.weight(1f)) {
            Text(
                item.name,
                style = MaterialTheme.typography.bodyLarge,
                color = if (item.isCompleted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                // Struck through as well as dimmed, so "got it" does not rely on colour.
                textDecoration = if (item.isCompleted) TextDecoration.LineThrough else null
            )
            item.quantity?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        onRemove?.let { remove ->
            androidx.compose.material3.IconButton(
                onClick = { remove(item.id) },
                modifier = Modifier.semantics { contentDescription = removeDescription }.testTag("item.remove.${item.id.value}")
            ) {
                androidx.compose.material3.Icon(
                    androidx.compose.material.icons.Icons.Filled.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
