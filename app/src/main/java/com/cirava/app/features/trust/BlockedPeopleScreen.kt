package com.cirava.app.features.trust

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.R
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.BackLink
import com.cirava.app.core.design.component.PersonAvatar
import com.cirava.app.data.trust.BlockDirectory
import com.cirava.app.data.trust.BlockedPerson
import com.cirava.app.domain.identity.PersonNames

/**
 * The people this person blocked, with Unblock (2026-11-29). Shows nothing about them beyond the name this person may
 * still see; someone no longer in a shared circle appears by their short id.
 */
@Composable
fun BlockedPeopleScreen(onBack: () -> Unit, modifier: Modifier = Modifier, directory: BlockDirectory? = rememberBlockDirectory()) {
    LaunchedEffect(directory) { directory?.refresh() }
    val people = directory?.blocked?.collectAsStateWithLifecycle()?.value.orEmpty()
    BlockedPeopleContent(people, onBack, modifier)
}

@Composable
fun BlockedPeopleContent(people: List<BlockedPerson>, onBack: () -> Unit, modifier: Modifier = Modifier) {
    var unblocking by remember { mutableStateOf<BlockedPerson?>(null) }
    Scaffold(modifier = modifier.fillMaxSize().testTag("blocked.screen")) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
        ) {
            item { BackLink(stringResource(R.string.blocked_back), onClick = onBack) }
            item { Text(stringResource(R.string.blocked_title), style = MaterialTheme.typography.headlineSmall) }
            item { Text(stringResource(R.string.blocked_intro), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (people.isEmpty()) item {
                Text(stringResource(R.string.blocked_empty), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(vertical = CiravaSpacing.lg).testTag("blocked.empty"))
            }
            items(people, key = { it.account.value }) { p ->
                val name = p.name ?: PersonNames.unnamed(p.account)
                val unblockDescription = stringResource(R.string.unblock_title, name)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("blocked.row.${p.account.value}")) {
                    PersonAvatar(name = name, key = p.account.value)
                    Text(name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = { unblocking = p }, modifier = Modifier.semantics { contentDescription = unblockDescription }.testTag("blocked.unblock.${p.account.value}")) {
                        Text(stringResource(R.string.unblock_action))
                    }
                }
            }
        }
    }
    unblocking?.let { p -> UnblockDialog(p.account, p.name ?: PersonNames.unnamed(p.account), onDismiss = { unblocking = null }) }
}
