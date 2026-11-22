package com.cirava.app.core.design.component

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.ui.theme.CiravaTheme
import com.cirava.app.ui.theme.LocalCiravaExtendedColors

/**
 * States how old a location reading is.
 *
 * Freshness is encoded by **shape and text**, never by colour alone: a reading's
 * trustworthiness is safety-relevant information, and a colour-blind user must be able
 * to read it. Colour reinforces, it does not carry the meaning.
 *
 * Note that [LocationFreshness.Stale] uses the warning role rather than danger. Danger
 * is reserved for actual safety events — an old reading is uncertainty, not an emergency,
 * and overloading the danger role would blunt it where it matters.
 *
 * [ageLabel] is supplied by the caller and must state the real age ("18 min ago"). It is
 * never rounded up into "just now": misreporting freshness is the specific failure mode
 * this component exists to prevent.
 */
@Composable
fun FreshnessBadge(
    freshness: LocationFreshness,
    ageLabel: String,
    modifier: Modifier = Modifier
) {
    val colors = LocalCiravaExtendedColors.current
    val tint = when (freshness) {
        LocationFreshness.Live -> colors.success
        LocationFreshness.Recent -> MaterialTheme.colorScheme.onSurfaceVariant
        LocationFreshness.Aging -> colors.warning
        LocationFreshness.Stale -> colors.warning
    }
    val label = when (freshness) {
        LocationFreshness.Live -> stringResource(R.string.freshness_badge_live)
        LocationFreshness.Recent -> stringResource(R.string.freshness_badge_recent)
        LocationFreshness.Aging -> stringResource(R.string.freshness_badge_aging)
        LocationFreshness.Stale -> stringResource(R.string.freshness_badge_stale)
    }

    val badgeDescription = stringResource(R.string.freshness_badge_description, label, ageLabel)
    Row(
        modifier = modifier.clearAndSetSemantics {
            contentDescription = badgeDescription
        },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
    ) {
        FreshnessGlyph(freshness = freshness, tint = tint)
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = tint
        )
        Text(
            text = ageLabel,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * The shape half of the encoding: filled, ringed, hollow, or struck through. Drawn
 * rather than sourced from an icon font so the set stays closed and adds no dependency.
 */
@Composable
private fun FreshnessGlyph(
    freshness: LocationFreshness,
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(GLYPH_SIZE)) {
        val radius = size.minDimension / 2f
        val center = Offset(size.width / 2f, size.height / 2f)
        val strokeWidth = radius * 0.45f

        when (freshness) {
            // Solid: the strongest possible mark for the strongest claim.
            LocationFreshness.Live -> drawCircle(color = tint, radius = radius, center = center)

            // Thick ring: present but no longer streaming.
            LocationFreshness.Recent -> drawCircle(
                color = tint,
                radius = radius - strokeWidth / 2f,
                center = center,
                style = Stroke(width = strokeWidth)
            )

            // Thin ring: emptier mark for weaker information.
            LocationFreshness.Aging -> drawCircle(
                color = tint,
                radius = radius - strokeWidth / 4f,
                center = center,
                style = Stroke(width = strokeWidth / 2f)
            )

            // Thin ring struck through: visibly negated.
            LocationFreshness.Stale -> {
                drawCircle(
                    color = tint,
                    radius = radius - strokeWidth / 4f,
                    center = center,
                    style = Stroke(width = strokeWidth / 2f)
                )
                val inset = radius * 0.35f
                drawLine(
                    color = tint,
                    start = Offset(center.x - inset, center.y + inset),
                    end = Offset(center.x + inset, center.y - inset),
                    strokeWidth = strokeWidth / 2f,
                    cap = StrokeCap.Round
                )
            }
        }
    }
}

private val GLYPH_SIZE = 10.dp

@Preview(name = "Freshness · light", showBackground = true)
@Composable
private fun FreshnessBadgePreviewLight() {
    CiravaTheme(darkTheme = false) {
        Column(
            modifier = Modifier.padding(CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
        ) {
            FreshnessBadge(LocationFreshness.Live, "now")
            FreshnessBadge(LocationFreshness.Recent, stringResource(R.string.freshness_badge_3_min_ago))
            FreshnessBadge(LocationFreshness.Aging, stringResource(R.string.freshness_badge_18_min_ago))
            FreshnessBadge(LocationFreshness.Stale, stringResource(R.string.freshness_badge_2_hours_ago))
        }
    }
}

@Preview(name = "Freshness · dark", showBackground = true)
@Composable
private fun FreshnessBadgePreviewDark() {
    CiravaTheme(darkTheme = true) {
        Column(
            modifier = Modifier.padding(CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
        ) {
            FreshnessBadge(LocationFreshness.Live, "now")
            FreshnessBadge(LocationFreshness.Recent, stringResource(R.string.freshness_badge_3_min_ago))
            FreshnessBadge(LocationFreshness.Aging, stringResource(R.string.freshness_badge_18_min_ago))
            FreshnessBadge(LocationFreshness.Stale, stringResource(R.string.freshness_badge_2_hours_ago))
        }
    }
}
