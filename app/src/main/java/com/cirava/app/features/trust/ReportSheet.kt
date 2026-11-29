package com.cirava.app.features.trust

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.cirava.app.R
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.data.trust.ReportGateway
import com.cirava.app.data.trust.ReportResult
import com.cirava.contract.v1.ReportLimits
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ReportingEntryPoint {
    fun reportGateway(): ReportGateway
    fun blockDirectory(): com.cirava.app.data.trust.BlockDirectory
    fun peopleDirectory(): com.cirava.app.data.people.PeopleDirectory
    fun termsDirectory(): com.cirava.app.data.trust.TermsDirectory
}

/**
 * Reporting, in one sheet (2026-11-29): what is reported, why, optional words, a review, then a calm confirmation.
 * Never says or implies that the reported person will learn who reported them; never blocks anybody by itself.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReportSheet(subject: ReportSubject, onDismiss: () -> Unit, gateway: ReportGateway = rememberReportGateway()) {
    var form by remember(subject) { mutableStateOf(ReportForm(subject)) }
    var refusal by remember(subject) { mutableStateOf<String?>(null) }
    var already by remember(subject) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    fun send() {
        if (form.step == ReportForm.Step.Sending) return
        form = form.sending(); refusal = null
        scope.launch {
            when (val r = gateway.submit(form.request())) {
                is ReportResult.Sent -> { already = r.alreadyReceived; form = form.sent() }
                is ReportResult.Refused -> { refusal = r.message; form = form.failed() }
                ReportResult.Unreachable, ReportResult.NoServer -> { refusal = null; form = form.failed() }
            }
        }
    }
    ModalBottomSheet(onDismissRequest = { if (form.step != ReportForm.Step.Sending) onDismiss() }, sheetState = sheet, modifier = Modifier.testTag("report.sheet")) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = CiravaSpacing.lg).navigationBarsPadding().padding(bottom = CiravaSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            when (form.step) {
                ReportForm.Step.Choose -> ChooseStep(form, onForm = { form = it })
                ReportForm.Step.Review, ReportForm.Step.Sending, ReportForm.Step.Failed -> ReviewStep(form, refusal, onBack = { form = form.back() }, onSend = ::send)
                ReportForm.Step.Sent -> SentStep(form.subject.name, already, onDone = onDismiss)
            }
        }
    }
}

@Composable
fun rememberReportGateway(): ReportGateway {
    val context = LocalContext.current
    return remember { runCatching { EntryPointAccessors.fromApplication(context.applicationContext, ReportingEntryPoint::class.java).reportGateway() }.getOrDefault(ReportGateway.None) }
}

@Composable
private fun Title(text: String) = Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })

@Composable
private fun ChooseStep(form: ReportForm, onForm: (ReportForm) -> Unit) {
    val s = form.subject
    Title(if (s is ReportSubject.Message) stringResource(R.string.report_title_message) else stringResource(R.string.report_title_person, s.name))
    if (s is ReportSubject.Message) {
        Text(stringResource(R.string.report_message_from, s.name), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(s.preview.take(280), style = MaterialTheme.typography.bodyMedium, maxLines = 4, modifier = Modifier.testTag("report.preview"))
    }
    if (form.choices.size > 1) {
        Text(stringResource(R.string.report_what_title), style = MaterialTheme.typography.titleSmall)
        Column(Modifier.selectableGroup()) {
            form.choices.forEach { w -> Choice(stringResource(w.label), selected = form.what == w, tag = "report.what.${w.name}") { onForm(form.choose(w)) } }
        }
    }
    if (form.what != null) {
        Text(stringResource(R.string.report_reason_title), style = MaterialTheme.typography.titleSmall)
        Column(Modifier.selectableGroup()) {
            form.reasons.forEach { r -> Choice(stringResource(r.label), selected = form.reason == r, tag = "report.reason.${r.name}") { onForm(form.reason(r)) } }
        }
        OutlinedTextField(
            value = form.details,
            onValueChange = { onForm(form.details(it.take(ReportLimits.MAX_DETAILS + 50))) },
            label = { Text(stringResource(R.string.report_details_label)) },
            supportingText = {
                Text(if (form.detailsTooLong) stringResource(R.string.report_details_too_long, ReportLimits.MAX_DETAILS) else stringResource(R.string.report_details_hint))
            },
            isError = form.detailsTooLong,
            minLines = 3, maxLines = 6,
            modifier = Modifier.fillMaxWidth().testTag("report.details")
        )
    }
    Button(onClick = { onForm(form.review()) }, enabled = form.canReview, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("report.next")) {
        Text(stringResource(R.string.report_next))
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, tag: String, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = selected, role = Role.RadioButton, onClick = onClick).testTag(tag)
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = CiravaSpacing.sm))
    }
}

@Composable
private fun ReviewStep(form: ReportForm, refusal: String?, onBack: () -> Unit, onSend: () -> Unit) {
    Title(stringResource(R.string.report_review_title))
    val what = form.what?.let { stringResource(it.label) } ?: ""
    Text(stringResource(R.string.report_review_what, what, form.subject.name), style = MaterialTheme.typography.bodyLarge)
    form.reason?.let { Text(stringResource(R.string.report_review_reason, stringResource(it.label)), style = MaterialTheme.typography.bodyLarge) }
    form.details.trim().takeIf { it.isNotEmpty() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    Text(stringResource(R.string.report_review_private, form.subject.name), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (form.step == ReportForm.Step.Failed) {
        Text(
            refusal ?: stringResource(R.string.report_failed_offline),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("report.error")
        )
    }
    val sending = form.step == ReportForm.Step.Sending
    Button(onClick = onSend, enabled = !sending, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("report.send")) {
        if (sending) CircularProgressIndicator(modifier = Modifier.heightIn(max = 20.dp), strokeWidth = 2.dp)
        else Text(stringResource(if (form.step == ReportForm.Step.Failed) R.string.report_try_again else R.string.report_send))
    }
    TextButton(onClick = onBack, enabled = !sending, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.report_back)) }
}

@Composable
private fun SentStep(name: String, already: Boolean, onDone: () -> Unit) {
    Title(stringResource(R.string.report_sent_title))
    Text(
        if (already) stringResource(R.string.report_sent_already) else stringResource(R.string.report_sent_body, name),
        style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("report.sent")
    )
    Text(stringResource(R.string.report_sent_danger), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Button(onClick = onDone, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("report.done")) { Text(stringResource(R.string.report_done)) }
}
