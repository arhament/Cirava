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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.domain.planner.Assignment
import com.cirava.app.domain.planner.Task
import com.cirava.app.domain.planner.TaskId
import com.cirava.app.domain.planner.TaskState
import java.time.Instant
import java.time.ZoneId

/**
 * The circle's tasks (docs/adr/0044).
 *
 * Built to be operated quickly: the box to add one is at the top and stays there, and
 * ticking a task off is a single tap on the row. Nothing important is hidden behind a
 * menu, because a shared chore list that takes four taps to use stops being used.
 */
@Composable
fun TasksScreen(
    ui: PlannerUi,
    now: Instant,
    readerZone: ZoneId,
    onCreate: (String) -> Unit,
    onToggle: (Task) -> Unit,
    onDelete: (TaskId) -> Unit,
    modifier: Modifier = Modifier
) {
    var draft by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }

    Column(modifier.fillMaxSize().testTag("planner.tasks")) {
        PlannerCopy.sync(ui.sync)?.resolve()?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = CiravaSpacing.md).testTag("tasks.sync")
            )
        }

        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            label = { Text(stringResource(R.string.tasks_add_a_task)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = {
                if (draft.isNotBlank()) { onCreate(draft); draft = "" }
            }),
            trailingIcon = {
                PlannerAddButton(enabled = draft.isNotBlank(), description = stringResource(R.string.tasks_add_button), tag = "tasks.add") {
                    onCreate(draft); draft = ""
                }
            },
            modifier = Modifier.fillMaxWidth().padding(CiravaSpacing.md).testTag("tasks.input")
        )

        val doneHere = RecentlyDone.shown(ui)
        if (ui.tasks.isEmpty() && doneHere.isEmpty()) {
            EmptyState(
                title = stringResource(R.string.tasks_nothing_to_do),
                description = stringResource(R.string.tasks_tasks_your_circle_adds_show_up_here_anyo),
                modifier = Modifier.testTag("tasks.empty")
            )
            return@Column
        }

        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
        ) {
            items(ui.tasks, key = { it.id.value }) { task ->
                TaskLine(task, now, readerZone, onToggle, onDelete)
            }
            if (doneHere.isNotEmpty()) {
                item {
                    Text(
                        stringResource(R.string.tasks_done_just_now),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = CiravaSpacing.md).testTag("tasks.donejustnow")
                    )
                }
                items(doneHere, key = { "done-" + it.id.value }) { task ->
                    TaskLine(task, now, readerZone, onToggle, onDelete)
                }
            }
        }
    }
}

@Composable
private fun TaskLine(
    task: Task,
    now: Instant,
    readerZone: ZoneId,
    onToggle: (Task) -> Unit,
    onDelete: (TaskId) -> Unit
) {
    val done = task.state == TaskState.Completed
    val overdue = task.isOverdueAt(now)
    Row(
        Modifier.fillMaxWidth().padding(vertical = CiravaSpacing.xs).testTag("task.${task.id.value}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
    ) {
        val doneDescription = if (done) stringResource(R.string.tasks_done) else stringResource(R.string.tasks_not_done)
        Checkbox(
            checked = done,
            onCheckedChange = { onToggle(task) },
            modifier = Modifier
                .semantics { contentDescription = doneDescription }
                .testTag("task.check.${task.id.value}")
        )
        Column(Modifier.weight(1f)) {
            Text(task.title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            val detail = buildList {
                // Overdue is a word, not a colour, so it survives a colour-blind reader and a screen reader.
                if (overdue) add(stringResource(R.string.tasks_overdue))
                task.dueAt?.let { add(PlannerCopy.dateAndTimeOf(it, readerZone)) }
                when (val a = task.assignment) {
                    is Assignment.Member -> add(stringResource(R.string.tasks_assigned))
                    Assignment.WholeCircle -> add(stringResource(R.string.tasks_anyone))
                    Assignment.Unassigned -> Unit
                }
            }
            if (detail.isNotEmpty()) {
                Text(
                    detail.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (overdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        TextButton(onClick = { onDelete(task.id) }, modifier = Modifier.testTag("task.delete.${task.id.value}")) {
            Text(stringResource(R.string.tasks_remove))
        }
    }
}
