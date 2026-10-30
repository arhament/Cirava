package com.cirava.app.features.membership

import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaIcons
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.ListCard
import com.cirava.app.core.design.component.ListRow
import com.cirava.app.core.design.component.ScreenHeader
import com.cirava.app.core.design.component.SectionHeader
import com.cirava.app.data.billing.PlanOffer
import com.cirava.contract.v1.BillingLimits
import com.cirava.contract.v1.BillingPlans
import com.cirava.contract.v1.BillingProducts
import com.cirava.contract.v1.EntitlementSources
import com.cirava.contract.v1.EntitlementsResponse
import com.cirava.contract.v1.PurchaseDto
import com.cirava.contract.v1.PurchaseStates
import com.cirava.app.ui.theme.CiravaTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** A circle this person owns, which a family plan may cover. */
data class OwnedCircle(val id: String, val name: String)

/**
 * Membership (docs/adr/0052). Safety first, in words: what is free forever comes before what Plus
 * adds. Prices are Play's; the plan is the server's. Nothing here can make a safety feature stop.
 */
@Composable
fun MembershipScreen(
    state: MembershipState,
    message: String?,
    ownedCircles: List<OwnedCircle>,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onBuy: (PlanOffer, String?) -> Unit,
    onSetFamilyCircle: (String?) -> Unit,
    onConsumeMessage: () -> Unit,
    modifier: Modifier = Modifier
) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        val m = message ?: return@LaunchedEffect
        snackbar.showSnackbar(m)
        onConsumeMessage()
    }
    Scaffold(modifier = modifier.fillMaxSize(), snackbarHost = { SnackbarHost(snackbar) }) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            ScreenHeader(title = "Membership", onBack = onBack)
            when (state) {
                MembershipState.NoBackend -> CiravaStateContainer {
                    Text("Membership isn't available on this build", style = MaterialTheme.typography.titleMedium)
                    Text("Every feature this build has is free to use.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                MembershipState.Loading -> CiravaStateContainer { CircularProgressIndicator() }
                MembershipState.Unreachable -> CiravaStateContainer {
                    Text("Cirava couldn't be reached", style = MaterialTheme.typography.titleMedium)
                    Text("Your plan is unknown right now. Safety features work either way.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = onRetry) { Text("Try again") }
                }
                is MembershipState.Content -> Content(state, ownedCircles, onBuy, onSetFamilyCircle)
            }
        }
    }
}

@Composable
private fun Content(state: MembershipState.Content, ownedCircles: List<OwnedCircle>, onBuy: (PlanOffer, String?) -> Unit, onSetFamilyCircle: (String?) -> Unit) {
    val e = state.entitlements
    var familyCircle by rememberSaveable { mutableStateOf(e.familyCircleId ?: ownedCircles.firstOrNull()?.id) }
    LazyColumn(
        contentPadding = PaddingValues(start = CiravaSpacing.md, end = CiravaSpacing.md, bottom = CiravaSpacing.xl),
        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
    ) {
        item { PlanCard(e) }

        item { SectionHeader("Always free", modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
        item {
            ListCard {
                ListRow("Location sharing", icon = Icons.Filled.LocationOn, subtitle = "With the people you choose, for as long as you choose", showChevron = false)
                ListRow("Check-ins and asking for help", icon = CiravaIcons.Shield, subtitle = "Alerts, emergency contacts, and being told when someone needs you", showChevron = false)
                ListRow("Driving mode", icon = CiravaIcons.Car, showChevron = false)
                ListRow("Messages and calls", icon = Icons.Filled.Call, showChevron = false)
                ListRow("Places, trips and the planner", icon = Icons.Filled.DateRange, showChevron = false)
                ListRow("Your data", icon = Icons.Filled.Lock, subtitle = "See it, download it, delete it", showChevron = false)
            }
        }
        item {
            Text(
                "Safety never needs Plus. If a membership ends, nothing that keeps you safe stops.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = CiravaSpacing.sm, vertical = CiravaSpacing.xs)
            )
        }

        item { SectionHeader("Plus adds", modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
        item {
            val tint = MaterialTheme.colorScheme.tertiary
            val tile = MaterialTheme.colorScheme.tertiaryContainer
            ListCard {
                ListRow("Ask about your circle", icon = Icons.Filled.Star, subtitle = "The assistant answers from what your circle shares with you", tint = tint, tileColor = tile, showChevron = false)
                ListRow("More automations", icon = CiravaIcons.Bolt, subtitle = "Free includes ${e.freeAutomations}. Rules you already have keep running if Plus ends.", tint = tint, tileColor = tile, showChevron = false)
                ListRow("Family plan", icon = CiravaIcons.Group, subtitle = "Plus for up to ${BillingLimits.FAMILY_MAX_MEMBERS} people in one circle you own", tint = tint, tileColor = tile, showChevron = false)
            }
        }

        if (e.source == EntitlementSources.OWN && e.purchase?.productId == BillingProducts.PLUS_FAMILY && ownedCircles.isNotEmpty()) {
            item { SectionHeader("Your family plan covers", modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
            item {
                CirclePicker(ownedCircles, e.familyCircleId, onPick = { onSetFamilyCircle(it) }, busy = state.busy)
            }
        }

        if (e.source != EntitlementSources.OWN) {
            item { SectionHeader("Plans", modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
            when (val store = state.store) {
                StoreState.Checking -> item { Row(Modifier.padding(CiravaSpacing.md)) { CircularProgressIndicator() } }
                StoreState.NotOnSale -> item { Note("Plans aren't on sale yet. Everything above is included for now.") }
                StoreState.PlayUnavailable -> item { Note("Google Play isn't available on this phone, so plans can't be shown. Safety features work either way.") }
                is StoreState.Ready -> if (store.offers.isEmpty()) {
                    item { Note("Google Play didn't offer any plans to this phone yet.") }
                } else {
                    items(store.offers, key = { it.productId }) { offer ->
                        OfferCard(offer, state.busy, onBuy = { onBuy(offer, if (offer.productId == BillingProducts.PLUS_FAMILY) familyCircle else null) })
                    }
                    if (store.offers.any { it.productId == BillingProducts.PLUS_FAMILY } && ownedCircles.isNotEmpty()) {
                        item {
                            Text("A family plan covers", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = CiravaSpacing.sm, top = CiravaSpacing.sm))
                            CirclePicker(ownedCircles, familyCircle, onPick = { familyCircle = it }, busy = state.busy, allowNone = false)
                        }
                    }
                }
            }
        }

        item {
            val context = LocalContext.current
            Column(modifier = Modifier.padding(horizontal = CiravaSpacing.sm, vertical = CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                e.purchase?.let { purchase ->
                    OutlinedButton(onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, "https://play.google.com/store/account/subscriptions?sku=${purchase.productId}&package=${context.packageName}".toUri()))
                        }
                    }) { Text("Manage in Google Play") }
                }
                if (e.purchasable || e.purchase != null) Text(
                    "Paid through Google Play and renews until you cancel. Cancel any time in Google Play; Plus stays on until the time you paid for ends.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun PlanCard(e: EntitlementsResponse) {
    val plus = e.plan == BillingPlans.PLUS
    val date = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()) }
    val (title, line) = when (e.source) {
        EntitlementSources.NOT_ENFORCED -> "Everything is included" to "Cirava isn't charging for Plus yet. You have every feature."
        EntitlementSources.FAMILY -> "Cirava Plus" to "Included in a family plan for a circle you're in."
        EntitlementSources.OWN -> "Cirava Plus" to purchaseLine(e.purchase, date)
        else -> "Free" to "Every safety feature, for as long as you like."
    }
    Surface(
        color = if (plus) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (plus) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().testTag("membership.plan")
    ) {
        Column(modifier = Modifier.padding(CiravaSpacing.lg), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text("Your plan", style = MaterialTheme.typography.labelLarge)
            Text(title, style = MaterialTheme.typography.headlineSmall)
            Text(line, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** What Play last said about this person's own purchase, in words. */
internal fun purchaseLine(p: PurchaseDto?, date: DateTimeFormatter): String {
    p ?: return "Active."
    val until = p.expiresAt?.let { date.format(it) }
    return when (p.state) {
        PurchaseStates.ACTIVE -> if (p.autoRenewing && until != null) "Renews on $until." else if (until != null) "Active until $until." else "Active."
        PurchaseStates.IN_GRACE_PERIOD -> "Google Play couldn't take the last payment. Plus stays on while it retries" + (until?.let { ", until $it." } ?: ".")
        PurchaseStates.CANCELED -> "Cancelled. Plus stays on until " + (until ?: "the paid time ends") + "."
        else -> "Active."
    }
}

@Composable
private fun OfferCard(offer: PlanOffer, busy: Boolean, onBuy: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(CiravaSpacing.md), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)) {
            Column(modifier = Modifier.weight(1f)) {
                Text(offer.name, style = MaterialTheme.typography.titleMedium)
                Text("${offer.price} ${period(offer.period)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Button(onClick = onBuy, enabled = !busy, modifier = Modifier.testTag("membership.buy.${offer.productId}")) { Text("Choose") }
        }
    }
}

/** Play's ISO-8601 period in words. Unknown periods are shown as Play wrote them, never guessed. */
internal fun period(iso: String): String = when (iso) {
    "P1W" -> "a week"
    "P1M" -> "a month"
    "P3M" -> "every 3 months"
    "P6M" -> "every 6 months"
    "P1Y" -> "a year"
    else -> "per $iso"
}

@Composable
private fun CirclePicker(circles: List<OwnedCircle>, selected: String?, onPick: (String?) -> Unit, busy: Boolean, allowNone: Boolean = true) {
    androidx.compose.foundation.layout.FlowRow(
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm),
        modifier = Modifier.padding(horizontal = CiravaSpacing.sm)
    ) {
        circles.forEach { c ->
            FilterChip(
                selected = selected == c.id, enabled = !busy, onClick = { onPick(c.id) }, label = { Text(c.name) },
                leadingIcon = if (selected == c.id) ({ androidx.compose.material3.Icon(Icons.Filled.Check, contentDescription = null) }) else null
            )
        }
        if (allowNone) FilterChip(selected = selected == null, enabled = !busy, onClick = { onPick(null) }, label = { Text("Only me") })
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(CiravaSpacing.sm))
}

@Preview(name = "Membership · free", showBackground = true, heightDp = 1100)
@Composable
private fun MembershipPreview() {
    CiravaTheme {
        MembershipScreen(
            state = MembershipState.Content(
                EntitlementsResponse(plan = BillingPlans.FREE, features = emptyList(), enforced = true, purchasable = true, serverTime = Instant.EPOCH),
                StoreState.Ready(listOf(PlanOffer(BillingProducts.PLUS, "Cirava Plus", "Rs 900", "P1M", Unit), PlanOffer(BillingProducts.PLUS_FAMILY, "Cirava Plus Family", "Rs 1,500", "P1M", Unit)))
            ),
            message = null, ownedCircles = listOf(OwnedCircle("c1", "Family")),
            onBack = {}, onRetry = {}, onBuy = { _, _ -> }, onSetFamilyCircle = {}, onConsumeMessage = {}
        )
    }
}
