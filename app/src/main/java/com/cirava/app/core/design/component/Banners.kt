package com.cirava.app.core.design.component

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.ui.theme.CiravaTheme
import com.cirava.app.ui.theme.LocalCiravaExtendedColors

/**
 * Inline notice that sits above content the user can still use.
 *
 * Banners never replace content — they qualify it. That distinction matters: when a
 * location is stale, hiding the map would be less honest than showing it with an
 * explicit caveat attached.
 */
@Composable
private fun CiravaBanner(
    message: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    detail: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(containerColor)
            .padding(horizontal = CiravaSpacing.md, vertical = CiravaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor
            )
            if (detail != null) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor
                )
            }
        }
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) {
                Text(text = actionLabel, color = contentColor)
            }
        }
    }
}

/**
 * The device has no connectivity. Data on screen is last-known, and the banner says so
 * rather than letting the user assume it is current.
 */
@Composable
fun OfflineBanner(
    message: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    val colors = LocalCiravaExtendedColors.current
    CiravaBanner(
        message = message,
        containerColor = colors.info,
        contentColor = colors.onInfo,
        modifier = modifier,
        detail = detail,
        actionLabel = actionLabel,
        onAction = onAction
    )
}

/**
 * Cirava is working, but impaired — background location off, battery optimisation on,
 * an OEM restriction in force.
 *
 * This is the surface that implements the self-healing pillar: it must name the cause
 * and offer the fix. Silently degraded tracking is the failure mode Cirava exists to
 * avoid, so this banner should never say only "something is wrong".
 */
@Composable
fun DegradedBanner(
    message: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    val colors = LocalCiravaExtendedColors.current
    CiravaBanner(
        message = message,
        containerColor = colors.warning,
        contentColor = colors.onWarning,
        modifier = modifier,
        detail = detail,
        actionLabel = actionLabel,
        onAction = onAction
    )
}

@Preview(name = "Banners · light", showBackground = true)
@Composable
private fun BannersPreviewLight() {
    CiravaTheme(darkTheme = false) {
        Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
            OfflineBanner(
                message = stringResource(R.string.banners_you_re_offline),
                detail = stringResource(R.string.banners_showing_the_last_locations_cirava_receiv),
                actionLabel = stringResource(R.string.banners_retry),
                onAction = {}
            )
            DegradedBanner(
                message = stringResource(R.string.banners_background_location_is_off),
                detail = stringResource(R.string.banners_cirava_can_only_update_while_the_app_is),
                actionLabel = stringResource(R.string.banners_fix),
                onAction = {}
            )
        }
    }
}

@Preview(name = "Banners · dark", showBackground = true)
@Composable
private fun BannersPreviewDark() {
    CiravaTheme(darkTheme = true) {
        Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
            OfflineBanner(
                message = stringResource(R.string.banners_you_re_offline),
                detail = stringResource(R.string.banners_showing_the_last_locations_cirava_receiv),
                actionLabel = stringResource(R.string.banners_retry),
                onAction = {}
            )
            DegradedBanner(
                message = stringResource(R.string.banners_background_location_is_off),
                detail = stringResource(R.string.banners_cirava_can_only_update_while_the_app_is),
                actionLabel = stringResource(R.string.banners_fix),
                onAction = {}
            )
        }
    }
}
