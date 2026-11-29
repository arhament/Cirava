package com.cirava.app.features.trust

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import com.cirava.app.BuildConfig
import com.cirava.app.R
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.data.trust.TermsDirectory
import com.cirava.app.data.trust.TermsOutcome
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun rememberTermsDirectory(): TermsDirectory? {
    val context = LocalContext.current
    return remember { runCatching { EntryPointAccessors.fromApplication(context.applicationContext, ReportingEntryPoint::class.java).termsDirectory() }.getOrNull() }
}

/** The bundled text, read once per screen. */
@Composable
private fun rememberTermsBlocks(): List<TermsText.Block> {
    val context = LocalContext.current
    var blocks by remember { mutableStateOf<List<TermsText.Block>>(emptyList()) }
    LaunchedEffect(Unit) {
        blocks = withContext(Dispatchers.IO) {
            runCatching { context.assets.open(TERMS_ASSET).bufferedReader().use { TermsText.parse(it.readText()) } }.getOrDefault(emptyList())
        }
    }
    return blocks
}

const val TERMS_ASSET = "legal/terms-of-use.md"

/**
 * Terms of use (2026-11-29): the whole approved text, the privacy policy one tap away, an unticked box, Accept and Not
 * now. Already accepted, it says which version and when, and only closes. "Not now" is always there: reading, safety,
 * location sharing, reports, blocks and the person's data never wait for it.
 */
@Composable
fun TermsScreen(onClose: () -> Unit, modifier: Modifier = Modifier, directory: TermsDirectory? = rememberTermsDirectory()) {
    val flow = remember(directory) { directory?.status ?: kotlinx.coroutines.flow.MutableStateFlow(null) }
    val status by flow.collectAsState()
    val blocks = rememberTermsBlocks()
    var agreed by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    val uris = LocalUriHandler.current
    LaunchedEffect(directory) { directory?.markAsked(); runCatching { directory?.refresh() } }
    val accepted = status?.upToDate == true

    Scaffold(modifier = modifier.fillMaxSize().testTag("terms.screen")) { inner ->
        Column(Modifier.fillMaxSize().padding(inner)) {
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
                verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
            ) {
                TextButton(onClick = { directory?.markAsked(); onClose() }) { Text(stringResource(R.string.terms_back)) }
                blocks.forEach { TermsBlock(it) }
                if (BuildConfig.PRIVACY_POLICY_URL.isNotEmpty()) {
                    TextButton(onClick = { uris.openUri(BuildConfig.PRIVACY_POLICY_URL) }, modifier = Modifier.testTag("terms.privacy")) {
                        Text(stringResource(R.string.terms_read_privacy))
                    }
                }
            }
            HorizontalDivider()
            Column(Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                message?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("terms.message")) }
                when {
                    directory == null -> {
                        Text(stringResource(R.string.terms_no_server), style = MaterialTheme.typography.bodyMedium)
                        Button(onClick = onClose) { Text(stringResource(R.string.terms_close)) }
                    }
                    accepted -> {
                        val s = status!!
                        Text(
                            stringResource(R.string.terms_accepted_on, s.acceptedVersion ?: s.currentVersion, s.acceptedAt?.let(::date) ?: ""),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("terms.accepted")
                        )
                        Button(onClick = onClose, modifier = Modifier.testTag("terms.close")) { Text(stringResource(R.string.terms_close)) }
                    }
                    else -> {
                        Text(stringResource(R.string.terms_until_you_accept), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().toggleable(value = agreed, enabled = !working, role = Role.Checkbox) { agreed = it }.testTag("terms.agree")
                        ) {
                            Checkbox(checked = agreed, onCheckedChange = null)
                            Text(stringResource(R.string.terms_agree), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = CiravaSpacing.sm))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                            OutlinedButton(onClick = { directory.markAsked(); onClose() }, enabled = !working, modifier = Modifier.testTag("terms.notNow")) {
                                Text(stringResource(R.string.terms_not_now))
                            }
                            Button(
                                onClick = {
                                    working = true; message = null
                                    scope.launch {
                                        message = when (directory.accept()) {
                                            is TermsOutcome.Accepted -> R.string.terms_saved
                                            TermsOutcome.Outdated -> R.string.terms_outdated
                                            TermsOutcome.Unreachable -> R.string.terms_unreachable
                                            TermsOutcome.NoServer -> R.string.terms_no_server
                                            TermsOutcome.Refused -> R.string.terms_refused
                                        }
                                        working = false
                                    }
                                },
                                enabled = agreed && !working,
                                modifier = Modifier.testTag("terms.accept")
                            ) { Text(stringResource(R.string.terms_accept)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TermsBlock(block: TermsText.Block) {
    when (block) {
        is TermsText.Block.Title -> Text(block.text, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.semantics { heading() })
        is TermsText.Block.Heading -> Text(block.text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(top = CiravaSpacing.sm).semantics { heading() })
        is TermsText.Block.Paragraph -> RichText(block.text)
        is TermsText.Block.Bullet -> Row { Text("•  ", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface); RichText(block.text) }
        is TermsText.Block.Numbered -> Row { Text("${block.number}.  ", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface); RichText(block.text) }
    }
}

@Composable
private fun RichText(text: String) {
    val linkColor = MaterialTheme.colorScheme.primary
    val annotated = remember(text, linkColor) {
        buildAnnotatedString {
            TermsText.spans(text).forEach { span ->
                when (span) {
                    is TermsText.Span.Plain -> append(span.text)
                    is TermsText.Span.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(span.text) }
                    is TermsText.Span.Link -> withLink(LinkAnnotation.Url(span.url, TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)))) { append(span.text) }
                }
            }
        }
    }
    Text(annotated, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
}

private fun date(iso: String): String =
    runCatching { DateTimeFormatter.ofPattern("d MMM yyyy").format(Instant.parse(iso).atZone(ZoneId.systemDefault())) }.getOrDefault(iso)

/** "Accepted 29 Nov 2026", for the Privacy & data row. */
fun termsAcceptedDate(iso: String?): String? = iso?.let(::date)
