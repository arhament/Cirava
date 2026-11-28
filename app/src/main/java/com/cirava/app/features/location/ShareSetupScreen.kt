package com.cirava.app.features.location

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.R
import com.cirava.app.core.design.CiravaIcons
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.PersonAvatar
import com.cirava.app.domain.identity.PersonNames

/**
 * "Let your people know where you are" (2026-11-28): the guided way to start sharing, opened after creating or
 * joining a circle and from the map, so nobody has to find You → Your location. What sharing does, exactly who can
 * see, for how long, then Cirava's disclosure and Android's permission prompts in Android's order, and a
 * confirmation naming who can now see the person. Nothing is shared before **Share my location**; **Not now**
 * changes nothing. One grant per person (docs/adr/0038), on top of the person's own decision (docs/adr/0054).
 */
@Composable
fun ShareSetupScreen(
    host: CloudSharingHost,
    /** The circle just created or joined; null shows every circle. */
    circleId: String?,
    onDone: () -> Unit,
    onInvite: ((String) -> Unit)?,
    modifier: Modifier = Modifier
) {
    val ui by host.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    fun foregroundNow() = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    var foreground by remember { mutableStateOf(foregroundNow()) }
    var pendingShare by remember { mutableStateOf<(() -> Unit)?>(null) }
    val foregroundLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        foreground = foregroundNow(); host.permissionsChanged()
        pendingShare?.invoke(); pendingShare = null
    }
    val backgroundLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { foreground = foregroundNow(); host.permissionsChanged() }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) { foreground = foregroundNow(); host.permissionsChanged(); onPauseOrDispose { } }
    val label = remember { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching { context.packageManager.backgroundPermissionOptionLabel.toString() }.getOrNull() else null }

    ShareSetupContent(
        ui = ui,
        circleId = circleId,
        foregroundGranted = foreground,
        backgroundLabel = label,
        onShare = { people, duration, done ->
            host.turnOnContinuous()
            val share = { host.shareWith(people, duration.seconds) { done(it) } }
            if (foregroundNow()) share() else { pendingShare = share; foregroundLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) }
        },
        onRequestBackground = { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) backgroundLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) },
        onDone = onDone,
        onInvite = onInvite,
        modifier = modifier
    )
}

/** Who the screen offers: everyone the person could share with in [circleId] (or in all circles), not yet shared with. */
internal fun setupCandidates(ui: CloudSharingUi, circleId: String?): List<Shareable> =
    ui.shareable.filter { circleId == null || it.circleId.value == circleId }

/** Pure rendering, so tests drive every step without a platform. */
@Composable
fun ShareSetupContent(
    ui: CloudSharingUi,
    circleId: String?,
    foregroundGranted: Boolean,
    backgroundLabel: String?,
    onShare: (List<Shareable>, ShareDuration, (ShareResult) -> Unit) -> Unit,
    onRequestBackground: () -> Unit,
    onDone: () -> Unit,
    onInvite: ((String) -> Unit)?,
    modifier: Modifier = Modifier
) {
    val candidates = setupCandidates(ui, circleId)
    val alreadyHere = ui.given.filter { circleId == null || it.grant.circleId.value == circleId }
    var chosen by rememberSaveable(candidates.size) { mutableStateOf(candidates.map { it.account.value + "@" + it.circleId.value }.toSet()) }
    var duration by rememberSaveable { mutableStateOf(ShareDuration.UntilStopped) }
    var disclosing by rememberSaveable { mutableStateOf(false) }
    var result by remember { mutableStateOf<ShareResult?>(null) }
    fun keyOf(s: Shareable) = s.account.value + "@" + s.circleId.value

    Scaffold(modifier = modifier.fillMaxSize().testTag("share.setup")) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            Box(Modifier.size(64.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                Icon(CiravaIcons.MyLocation, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(32.dp))
            }
            val done = result
            if (done == null) {
                Text(stringResource(R.string.share_setup_title), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(stringResource(R.string.share_setup_body), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)

                if (candidates.isEmpty()) {
                    Card(Modifier.fillMaxWidth().testTag("share.setup.nobody")) {
                        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                            Text(stringResource(if (alreadyHere.isEmpty()) R.string.share_setup_nobody_title else R.string.share_setup_everyone_already), style = MaterialTheme.typography.titleSmall)
                            if (alreadyHere.isEmpty()) Text(stringResource(R.string.share_setup_nobody_body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (circleId != null && onInvite != null) TextButton(onClick = { onInvite(circleId) }) { Text(stringResource(R.string.share_setup_invite)) }
                        }
                    }
                } else {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                            Text(stringResource(R.string.share_setup_who), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                            candidates.groupBy { it.circleName }.forEach { (circleName, people) ->
                                val picked = people.count { keyOf(it) in chosen }
                                val all = when (picked) { 0 -> ToggleableState.Off; people.size -> ToggleableState.On; else -> ToggleableState.Indeterminate }
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().toggleable(value = all == ToggleableState.On, role = Role.Checkbox) { on ->
                                    chosen = if (on) chosen + people.map(::keyOf) else chosen - people.map(::keyOf).toSet()
                                }.testTag("share.setup.everyone")) {
                                    TriStateCheckbox(state = all, onClick = null)
                                    Text(stringResource(R.string.cloud_sharing_everyone_in_circle, circleName), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = CiravaSpacing.sm))
                                }
                                people.forEach { p ->
                                    val name = PersonNames.of(p.account)
                                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(start = CiravaSpacing.lg).toggleable(value = keyOf(p) in chosen, role = Role.Checkbox) { on ->
                                        chosen = if (on) chosen + keyOf(p) else chosen - keyOf(p)
                                    }.testTag("share.setup.person." + p.account.value)) {
                                        Checkbox(checked = keyOf(p) in chosen, onCheckedChange = null)
                                        PersonAvatar(name = name, key = p.account.value, size = 32.dp, modifier = Modifier.padding(horizontal = CiravaSpacing.sm))
                                        Text(name, style = MaterialTheme.typography.bodyLarge)
                                    }
                                }
                            }
                        }
                    }
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                            Text(stringResource(R.string.share_setup_how_long), style = MaterialTheme.typography.titleSmall)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                                ShareDuration.entries.forEach { d ->
                                    FilterChip(selected = duration == d, onClick = { duration = d }, label = { Text(stringResource(d.label)) }, modifier = Modifier.testTag("share.setup.duration." + d.name))
                                }
                            }
                            Text(stringResource(R.string.share_setup_closed_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (!foregroundGranted) Text(stringResource(R.string.share_setup_permission_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val picked = candidates.filter { keyOf(it) in chosen }
                    Button(onClick = { disclosing = true }, enabled = picked.isNotEmpty() && !ui.busy, modifier = Modifier.fillMaxWidth().testTag("share.setup.share")) {
                        Text(stringResource(R.string.share_setup_share))
                    }
                    if (disclosing) com.cirava.app.core.design.component.ConfirmDialog(
                        title = stringResource(R.string.cloud_sharing_disclosure_title),
                        body = stringResource(R.string.cloud_sharing_disclosure_body),
                        confirmLabel = stringResource(R.string.cloud_sharing_disclosure_confirm),
                        onConfirm = { disclosing = false; onShare(picked, duration) { result = it } },
                        onDismiss = { disclosing = false },
                        tag = "share.setup.disclosure"
                    )
                }
                if (alreadyHere.isNotEmpty()) Text(
                    stringResource(R.string.share_setup_already, alreadyHere.joinToString { PersonNames.of(it.grant.recipient) }),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = onDone, modifier = Modifier.fillMaxWidth().testTag("share.setup.notNow")) { Text(stringResource(if (candidates.isEmpty()) R.string.share_setup_go_to_map else R.string.share_setup_not_now)) }
            } else {
                // The confirmation: exactly who can now see the person, and what is still missing.
                Text(
                    if (done.shared.isEmpty()) stringResource(R.string.share_setup_none_added)
                    else pluralStringResource(R.plurals.share_setup_now_see_you, done.shared.size, done.shared.joinToString { PersonNames.of(it.account) }),
                    style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("share.setup.confirmation")
                )
                Text(stringResource(R.string.share_setup_until, stringResource(duration.label)), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (done.failed.isNotEmpty()) Text(
                    stringResource(R.string.share_setup_failed, done.failed.joinToString { PersonNames.of(it.account) }),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error
                )
                if (!foregroundGranted) Text(stringResource(R.string.share_setup_needs_location), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                else if (!ui.backgroundAllowed) com.cirava.app.core.design.component.PermissionPrompt(
                    title = stringResource(R.string.cloud_sharing_background_title),
                    benefit = stringResource(R.string.cloud_sharing_background_body, backgroundLabel ?: stringResource(R.string.cloud_sharing_background_fallback_label)),
                    grantLabel = stringResource(R.string.cloud_sharing_background_button),
                    onGrant = onRequestBackground,
                    modifier = Modifier.testTag("share.setup.background")
                )
                Button(onClick = onDone, modifier = Modifier.fillMaxWidth().testTag("share.setup.toMap")) { Text(stringResource(R.string.share_setup_go_to_map)) }
            }
        }
    }
}
