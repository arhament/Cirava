package com.cirava.app.features.membership

import com.cirava.app.core.text.resolve
import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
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
            ScreenHeader(title = stringResource(R.string.membership_membership), onBack = onBack)
            when (state) {
                MembershipState.NoBackend -> CiravaStateContainer {
                    Text(stringResource(R.string.membership_membership_isn_t_available_on_this_build), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.membership_every_feature_this_build_has_is_free_to), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                MembershipState.Loading -> CiravaStateContainer { CircularProgressIndicator() }
                MembershipState.Unreachable -> CiravaStateContainer {
                    Text(stringResource(R.string.membership_cirava_couldn_t_be_reached), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.membership_your_plan_is_unknown_right_now_safety_fe), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.membership_try_again)) }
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

        item { SectionHeader(stringResource(R.string.membership_always_free), modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
        item {
            ListCard {
                ListRow(stringResource(R.string.membership_location_sharing), icon = Icons.Filled.LocationOn, subtitle = stringResource(R.string.membership_with_the_people_you_choose_for_as_long_a), showChevron = false)
                ListRow(stringResource(R.string.membership_check_ins_and_asking_for_help), icon = CiravaIcons.Shield, subtitle = stringResource(R.string.membership_alerts_emergency_contacts_and_being_told), showChevron = false)
                ListRow(stringResource(R.string.membership_driving_mode), icon = CiravaIcons.Car, showChevron = false)
                ListRow(stringResource(R.string.membership_messages_and_calls), icon = Icons.Filled.Call, showChevron = false)
                ListRow(stringResource(R.string.membership_places_trips_and_the_planner), icon = Icons.Filled.DateRange, showChevron = false)
                ListRow(stringResource(R.string.membership_your_data), icon = Icons.Filled.Lock, subtitle = stringResource(R.string.membership_see_it_download_it_delete_it), showChevron = false)
            }
        }
        item {
            Text(
                stringResource(R.string.membership_safety_never_needs_plus_if_a_membership),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = CiravaSpacing.sm, vertical = CiravaSpacing.xs)
            )
        }

        item { SectionHeader(stringResource(R.string.membership_plus_adds), modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
        item {
            val tint = MaterialTheme.colorScheme.tertiary
            val tile = MaterialTheme.colorScheme.tertiaryContainer
            ListCard {
                ListRow(stringResource(R.string.membership_ask_about_your_circle), icon = Icons.Filled.Star, subtitle = stringResource(R.string.membership_the_assistant_answers_from_what_your_cir), tint = tint, tileColor = tile, showChevron = false)
                ListRow(stringResource(R.string.membership_more_automations), icon = CiravaIcons.Bolt, subtitle = stringResource(R.string.membership_free_includes_automations, e.freeAutomations), tint = tint, tileColor = tile, showChevron = false)
                ListRow(stringResource(R.string.membership_family_plan), icon = CiravaIcons.Group, subtitle = pluralStringResource(R.plurals.membership_family_up_to, BillingLimits.FAMILY_MAX_MEMBERS, BillingLimits.FAMILY_MAX_MEMBERS), tint = tint, tileColor = tile, showChevron = false)
            }
        }

        if (e.source == EntitlementSources.OWN && e.purchase?.productId == BillingProducts.PLUS_FAMILY && ownedCircles.isNotEmpty()) {
            item { SectionHeader(stringResource(R.string.membership_your_family_plan_covers), modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
            item {
                CirclePicker(ownedCircles, e.familyCircleId, onPick = { onSetFamilyCircle(it) }, busy = state.busy)
            }
        }

        if (e.source != EntitlementSources.OWN) {
            item { SectionHeader(stringResource(R.string.membership_plans), modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
            when (val store = state.store) {
                StoreState.Checking -> item { Row(Modifier.padding(CiravaSpacing.md)) { CircularProgressIndicator() } }
                StoreState.NotOnSale -> item { Note(stringResource(R.string.membership_plans_aren_t_on_sale_yet_everything_abov)) }
                StoreState.PlayUnavailable -> item { Note(stringResource(R.string.membership_google_play_isn_t_available_on_this_phon)) }
                is StoreState.Ready -> if (store.offers.isEmpty()) {
                    item { Note(stringResource(R.string.membership_google_play_didn_t_offer_any_plans_to_th)) }
                } else {
                    items(store.offers, key = { it.productId }) { offer ->
                        OfferCard(offer, state.busy, onBuy = { onBuy(offer, if (offer.productId == BillingProducts.PLUS_FAMILY) familyCircle else null) })
                    }
                    if (store.offers.any { it.productId == BillingProducts.PLUS_FAMILY } && ownedCircles.isNotEmpty()) {
                        item {
                            Text(stringResource(R.string.membership_a_family_plan_covers), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = CiravaSpacing.sm, top = CiravaSpacing.sm))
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
                    }) { Text(stringResource(R.string.membership_manage_in_google_play)) }
                }
                if (e.purchasable || e.purchase != null) Text(
                    stringResource(R.string.membership_paid_through_google_play_and_renews_unti),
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
        EntitlementSources.NOT_ENFORCED -> stringResource(R.string.membership_plan_everything_included) to stringResource(R.string.membership_cirava_isn_t_charging_for_plus_yet_you_h)
        EntitlementSources.FAMILY -> stringResource(R.string.membership_plan_plus) to stringResource(R.string.membership_included_in_a_family_plan_for_a_circle_y)
        EntitlementSources.OWN -> stringResource(R.string.membership_plan_plus) to purchaseLine(e.purchase, date).resolve()
        else -> stringResource(R.string.membership_plan_free) to stringResource(R.string.membership_every_safety_feature_for_as_long_as_you)
    }
    Surface(
        color = if (plus) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (plus) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().testTag("membership.plan")
    ) {
        Column(modifier = Modifier.padding(CiravaSpacing.lg), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(stringResource(R.string.membership_your_plan), style = MaterialTheme.typography.labelLarge)
            Text(title, style = MaterialTheme.typography.headlineSmall)
            Text(line, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** What Play last said about this person's own purchase, in words. */
internal fun purchaseLine(p: PurchaseDto?, date: DateTimeFormatter): UiText {
    p ?: return res(R.string.membership_purchase_active)
    val until = p.expiresAt?.let { date.format(it) }
    return when (p.state) {
        PurchaseStates.ACTIVE -> if (p.autoRenewing && until != null) res(R.string.membership_purchase_renews_on, until)
            else if (until != null) res(R.string.membership_purchase_active_until, until) else res(R.string.membership_purchase_active)
        PurchaseStates.IN_GRACE_PERIOD -> until?.let { res(R.string.membership_purchase_grace_until, it) } ?: res(R.string.membership_purchase_grace)
        PurchaseStates.CANCELED -> until?.let { res(R.string.membership_purchase_cancelled_until, it) } ?: res(R.string.membership_purchase_cancelled)
        else -> res(R.string.membership_purchase_active)
    }
}

@Composable
private fun OfferCard(offer: PlanOffer, busy: Boolean, onBuy: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(CiravaSpacing.md), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)) {
            Column(modifier = Modifier.weight(1f)) {
                Text(offer.name, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.membership_offer_price, offer.price, period(offer.period).resolve()), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Button(onClick = onBuy, enabled = !busy, modifier = Modifier.testTag("membership.buy.${offer.productId}")) { Text(stringResource(R.string.membership_choose)) }
        }
    }
}

/** Play's ISO-8601 period in words. Unknown periods are shown as Play wrote them, never guessed. */
internal fun period(iso: String): UiText = when (iso) {
    "P1W" -> res(R.string.membership_period_week)
    "P1M" -> res(R.string.membership_period_month)
    "P3M" -> res(R.string.membership_period_three_months)
    "P6M" -> res(R.string.membership_period_six_months)
    "P1Y" -> res(R.string.membership_period_year)
    else -> res(R.string.membership_period_other, iso)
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
        if (allowNone) FilterChip(selected = selected == null, enabled = !busy, onClick = { onPick(null) }, label = { Text(stringResource(R.string.membership_only_me)) })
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
                StoreState.Ready(listOf(PlanOffer(BillingProducts.PLUS, stringResource(R.string.membership_cirava_plus), stringResource(R.string.membership_rs_900), "P1M", Unit), PlanOffer(BillingProducts.PLUS_FAMILY, stringResource(R.string.membership_cirava_plus_family), stringResource(R.string.membership_rs_1_500), "P1M", Unit)))
            ),
            message = null, ownedCircles = listOf(OwnedCircle("c1", stringResource(R.string.membership_family))),
            onBack = {}, onRetry = {}, onBuy = { _, _ -> }, onSetFamilyCircle = {}, onConsumeMessage = {}
        )
    }
}
