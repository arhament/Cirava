package com.cirava.app.features.onboarding

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.ui.theme.CiravaTheme

/**
 * What Cirava is, before asking for anything.
 *
 * Deliberately requests no permissions and collects nothing: identity onboarding and
 * location onboarding are separate concerns, and a permission asked for before the
 * feature that needs it exists is a permission asked for without a reason.
 */
@Composable
fun OnboardingScreen(
    onFinished: () -> Unit,
    modifier: Modifier = Modifier
) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    val current = OnboardingPages[page]
    val isLast = page == OnboardingPages.lastIndex

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.xl),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)) {
                val pageDescription = stringResource(R.string.onboarding_page_description, page + 1, OnboardingPages.size)
                Text(
                    text = stringResource(R.string.onboarding_page_counter, page + 1, OnboardingPages.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics {
                        contentDescription = pageDescription
                    }
                )
                Text(
                    text = stringResource(current.title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(current.body),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
            ) {
                if (page > 0) {
                    TextButton(onClick = { page -= 1 }) { Text(stringResource(R.string.onboarding_back)) }
                }
                Spacer(modifier = Modifier.weight(1f))
                Button(onClick = { if (isLast) onFinished() else page += 1 }) {
                    Text(if (isLast) stringResource(R.string.onboarding_get_started) else stringResource(R.string.onboarding_next))
                }
            }
        }
    }
}

internal data class OnboardingPage(@androidx.annotation.StringRes val title: Int, @androidx.annotation.StringRes val body: Int)

internal val OnboardingPages = listOf(
    OnboardingPage(title = R.string.onboarding_page1_title, body = R.string.onboarding_page1_body),
    OnboardingPage(title = R.string.onboarding_page2_title, body = R.string.onboarding_page2_body),
    OnboardingPage(title = R.string.onboarding_page3_title, body = R.string.onboarding_page3_body),
    OnboardingPage(title = R.string.onboarding_page4_title, body = R.string.onboarding_page4_body)
)

@Preview(name = "Onboarding · light", showBackground = true)
@Composable
private fun OnboardingPreviewLight() {
    CiravaTheme(darkTheme = false) { OnboardingScreen(onFinished = {}) }
}

@Preview(name = "Onboarding · dark", showBackground = true)
@Composable
private fun OnboardingPreviewDark() {
    CiravaTheme(darkTheme = true) { OnboardingScreen(onFinished = {}) }
}
