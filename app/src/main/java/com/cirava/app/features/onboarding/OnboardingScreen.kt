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
                Text(
                    text = "${page + 1} of ${OnboardingPages.size}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics {
                        contentDescription = "Page ${page + 1} of ${OnboardingPages.size}"
                    }
                )
                Text(
                    text = current.title,
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = current.body,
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

internal data class OnboardingPage(val title: String, val body: String)

internal val OnboardingPages = listOf(
    OnboardingPage(
        title = "Know the people you care about are okay",
        body = "Cirava is for the small group of people who matter to you — family, close " +
            "friends, a household. It helps you know they're safe, where they said they'd " +
            "be, and whether anyone needs a hand."
    ),
    OnboardingPage(
        title = "Location is honest, not just a dot",
        body = "When Cirava shows where someone is, it also shows how recent that is and how " +
            "sure it is. If a location is out of date, you'll know. Cirava never pretends " +
            "to know more than it does."
    ),
    OnboardingPage(
        title = "You're always in control",
        body = "You decide who can see you, how precisely, and for how long — and you can " +
            "always see who's looking. There is no hidden mode. If someone can see you, " +
            "you can see them, and you can see that they looked."
    ),
    OnboardingPage(
        title = "Circles are agreements",
        body = "A circle is a group that agrees to share with each other. Some are ongoing, " +
            "like family. Some last for one trip or one evening and then end on their own. " +
            "You'll create your first one after you sign in."
    )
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
