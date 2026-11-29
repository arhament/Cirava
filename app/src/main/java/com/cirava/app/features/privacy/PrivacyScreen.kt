package com.cirava.app.features.privacy

import com.cirava.app.core.text.resolve
import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.BuildConfig
import com.cirava.app.R
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.contract.v1.PrivacySectionDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Privacy & data (docs/adr/0051). What the server keeps, counted now, with how long each kind is kept;
 * all of it as one file saved where the person chooses; and deleting the location trail. Account
 * deletion stays on the Account screen, one tap back, where it has always been.
 */
@Composable
fun PrivacyScreen(
    state: PrivacyState,
    message: String?,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onExport: (write: suspend (String) -> Unit) -> Unit,
    onDeleteLocationData: () -> Unit,
    modifier: Modifier = Modifier,
    /** Terms of use (2026-11-29): what was accepted, or that nothing was yet; null when not known. */
    terms: String? = null,
    onOpenTerms: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        onExport { text ->
            withContext(Dispatchers.IO) {
                (context.contentResolver.openOutputStream(uri) ?: error("cannot open")).use { it.write(text.toByteArray(Charsets.UTF_8)) }
            }
        }
    }
    var confirmTrail by remember { mutableStateOf(false) }
    Scaffold(modifier = modifier.fillMaxSize()) { inner ->
        Column(
            modifier = Modifier.fillMaxSize().padding(inner).verticalScroll(rememberScrollState()).padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.privacy_account)) }
            Text(stringResource(R.string.privacy_privacy_data), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
            when (state) {
                PrivacyState.NoBackend -> Text(
                    stringResource(R.string.privacy_this_build_isn_t_connected_to_a_cirava_s),
                    style = MaterialTheme.typography.bodyMedium
                )
                PrivacyState.Loading -> Text(stringResource(R.string.privacy_reading_what_cirava_keeps), style = MaterialTheme.typography.bodyMedium)
                PrivacyState.Unreachable -> CiravaStateContainer {
                    Text(stringResource(R.string.privacy_cirava_can_t_be_reached_right_now), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.privacy_try_again)) }
                }
                is PrivacyState.Content -> {
                    state.summary.deletionScheduledFor?.let { at ->
                        DegradedBanner(
                            message = stringResource(R.string.privacy_your_account_is_waiting_to_be_deleted),
                            detail = stringResource(R.string.privacy_deletion_on, PrivacyCopy.date(at))
                        )
                    }
                    Text(PrivacyCopy.INTRO.resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    state.summary.sections.forEach { Section(it) }
                    HorizontalDivider()
                    Button(
                        onClick = { save.launch("cirava-data-${LocalDate.now()}.json") },
                        enabled = !state.busy,
                        modifier = Modifier.testTag("privacy.export")
                    ) { Text(stringResource(R.string.privacy_download_my_data)) }
                    Text(PrivacyCopy.EXPORT_NOTE.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick = { confirmTrail = true }, enabled = !state.busy, modifier = Modifier.testTag("privacy.deleteTrail")) {
                        Text(stringResource(R.string.privacy_delete_my_location_trail))
                    }
                    Text(PrivacyCopy.ACCOUNT_NOTE.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            // The terms of use, always readable from the app (they are bundled), with what this person accepted.
            if (onOpenTerms != null) {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onOpenTerms).padding(vertical = CiravaSpacing.sm).testTag("privacy.terms"),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.privacy_terms_row), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                        terms?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
            // The published policy, readable whatever state the server is in (Play requires it in the app).
            if (BuildConfig.PRIVACY_POLICY_URL.isNotEmpty()) {
                val uris = LocalUriHandler.current
                TextButton(onClick = { uris.openUri(BuildConfig.PRIVACY_POLICY_URL) }, modifier = Modifier.testTag("privacy.policy")) {
                    Text(stringResource(R.string.privacy_read_the_privacy_policy))
                }
            }
        }
    }
    if (confirmTrail) {
        AlertDialog(
            onDismissRequest = { confirmTrail = false },
            title = { Text(stringResource(R.string.privacy_delete_your_location_trail)) },
            text = { Text(PrivacyCopy.TRAIL_CONFIRM.resolve()) },
            confirmButton = { TextButton(onClick = { confirmTrail = false; onDeleteLocationData() }) { Text(stringResource(R.string.privacy_delete)) } },
            dismissButton = { TextButton(onClick = { confirmTrail = false }) { Text(stringResource(R.string.privacy_keep_it)) } }
        )
    }
}

@Composable
private fun Section(section: PrivacySectionDto) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Column(modifier = Modifier.weight(1f)) {
            Text(section.title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(stringResource(R.string.privacy_kept, section.kept), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(PrivacyCopy.count(section.count).resolve(), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}

object PrivacyCopy {
    val INTRO: UiText = res(R.string.privacy_copy_intro)
    val EXPORT_NOTE: UiText = res(R.string.privacy_copy_export_note)
    val TRAIL_CONFIRM: UiText = res(R.string.privacy_copy_trail_confirm)
    val ACCOUNT_NOTE: UiText = res(R.string.privacy_copy_account_note)

    fun count(n: Int): UiText = if (n == 0) res(R.string.privacy_copy_none) else UiText.Raw(n.toString())

    fun date(at: java.time.Instant): String = DateTimeFormatter.ofPattern("d MMM yyyy").format(at.atZone(ZoneId.systemDefault()))
}
