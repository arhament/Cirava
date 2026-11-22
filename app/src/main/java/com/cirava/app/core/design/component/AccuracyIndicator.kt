package com.cirava.app.core.design.component

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.ui.theme.CiravaTheme
import com.cirava.app.ui.theme.LocalCiravaExtendedColors

/**
 * States how precise a position is allowed to be *and* how accurate this one is.
 *
 * The two are different facts and are shown as two words: the mode ("Approximate")
 * comes from the permission the person granted; the radius ("~120 m") comes from the
 * platform's own estimate for this fix, and is omitted — never invented — when the
 * platform did not supply one.
 *
 * Approximate is rendered with the info role, not warning: it is a choice the person
 * made, not a fault (UX_SYSTEM.md).
 */
@Composable
fun AccuracyIndicator(
    mode: LocationAccuracyMode,
    accuracyRadiusMeters: Float?,
    modifier: Modifier = Modifier
) {
    val colors = LocalCiravaExtendedColors.current
    val modeLabel = when (mode) {
        LocationAccuracyMode.Precise -> stringResource(R.string.accuracy_indicator_precise)
        LocationAccuracyMode.Approximate -> stringResource(R.string.accuracy_indicator_approximate)
        LocationAccuracyMode.Unknown -> stringResource(R.string.accuracy_indicator_accuracy_mode_unknown)
    }
    val modeTint = when (mode) {
        LocationAccuracyMode.Precise -> MaterialTheme.colorScheme.onSurface
        LocationAccuracyMode.Approximate -> colors.info
        LocationAccuracyMode.Unknown -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val radiusLabel = if (accuracyRadiusMeters == null) stringResource(R.string.accuracy_indicator_accuracy_not_reported) else stringResource(R.string.accuracy_indicator_within, accuracyRadiusMeters.toInt())

    Row(
        modifier = modifier.clearAndSetSemantics { contentDescription = "$modeLabel, $radiusLabel" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
    ) {
        Text(text = modeLabel, style = MaterialTheme.typography.labelMedium, color = modeTint)
        Text(text = "·", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text = radiusLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Preview(name = "Accuracy · light", showBackground = true)
@Composable
private fun AccuracyPreview() {
    CiravaTheme(darkTheme = false) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
            AccuracyIndicator(LocationAccuracyMode.Precise, 12f)
            AccuracyIndicator(LocationAccuracyMode.Approximate, 1800f)
            AccuracyIndicator(LocationAccuracyMode.Precise, null)
        }
    }
}
