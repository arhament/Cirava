package com.cirava.app.core.design.component

import androidx.compose.ui.res.pluralStringResource
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.ui.theme.CiravaTheme
import com.cirava.app.ui.theme.LocalCiravaExtendedColors

/** Whether the current user is sharing, and on what terms. */
enum class SharingMode {
    /** Sharing precise location. */
    Precise,

    /** Sharing at zone level by choice — a deliberate setting, not a fault. */
    Approximate,

    /** Sharing only for a bounded window (an event, a trip). */
    Temporary,

    /** Not sharing. */
    Off
}

/**
 * Persistent, glanceable answer to "am I sharing right now?".
 *
 * Cirava's trust promise depends on a user never having to go looking for this, so it is
 * designed to sit in always-visible chrome. [viewerCount] and [expiresInLabel] are shown
 * when known, because "sharing" without "with whom" and "until when" is the vague
 * reassurance Cirava is trying to replace.
 *
 * State is conveyed by label text, not colour alone.
 */
@Composable
fun SharingIndicator(
    mode: SharingMode,
    modifier: Modifier = Modifier,
    viewerCount: Int? = null,
    expiresInLabel: String? = null
) {
    val colors = LocalCiravaExtendedColors.current
    val container = when (mode) {
        SharingMode.Precise -> colors.success
        SharingMode.Approximate -> colors.info
        SharingMode.Temporary -> colors.warning
        SharingMode.Off -> MaterialTheme.colorScheme.surfaceVariant
    }
    val content = when (mode) {
        SharingMode.Precise -> colors.onSuccess
        SharingMode.Approximate -> colors.onInfo
        SharingMode.Temporary -> colors.onWarning
        SharingMode.Off -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val label = when (mode) {
        SharingMode.Precise -> stringResource(R.string.sharing_indicator_sharing)
        SharingMode.Approximate -> stringResource(R.string.sharing_indicator_sharing_approximately)
        SharingMode.Temporary -> stringResource(R.string.sharing_indicator_sharing_temporarily)
        SharingMode.Off -> stringResource(R.string.sharing_indicator_not_sharing)
    }

    val detail = buildList {
        viewerCount?.let { add(pluralStringResource(R.plurals.sharing_indicator_people_can_see_you, it, it)) }
        expiresInLabel?.let { add(stringResource(R.string.sharing_indicator_ends_in, it)) }
    }.joinToString(" · ")

    Row(
        modifier = modifier
            .background(container, RoundedCornerShape(50))
            .padding(horizontal = CiravaSpacing.md, vertical = CiravaSpacing.xs)
            .semantics {
                contentDescription = if (detail.isEmpty()) label else "$label, $detail"
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = content
        )
        if (detail.isNotEmpty()) {
            Text(
                text = detail,
                style = MaterialTheme.typography.labelMedium,
                color = content
            )
        }
    }
}

@Preview(name = "Sharing · light", showBackground = true)
@Composable
private fun SharingIndicatorPreviewLight() {
    CiravaTheme(darkTheme = false) {
        androidx.compose.foundation.layout.Column(
            modifier = Modifier.padding(CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SharingIndicator(SharingMode.Precise, viewerCount = 3)
            SharingIndicator(SharingMode.Approximate, viewerCount = 1)
            SharingIndicator(SharingMode.Temporary, viewerCount = 6, expiresInLabel = "4h")
            SharingIndicator(SharingMode.Off)
        }
    }
}

@Preview(name = "Sharing · dark", showBackground = true)
@Composable
private fun SharingIndicatorPreviewDark() {
    CiravaTheme(darkTheme = true) {
        androidx.compose.foundation.layout.Column(
            modifier = Modifier.padding(CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SharingIndicator(SharingMode.Precise, viewerCount = 3)
            SharingIndicator(SharingMode.Approximate, viewerCount = 1)
            SharingIndicator(SharingMode.Temporary, viewerCount = 6, expiresInLabel = "4h")
            SharingIndicator(SharingMode.Off)
        }
    }
}
