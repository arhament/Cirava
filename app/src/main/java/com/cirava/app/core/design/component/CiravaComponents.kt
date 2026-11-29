package com.cirava.app.core.design.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.ui.theme.LocalCiravaExtendedColors

/**
 * A person's mark: initials on a colour that is theirs everywhere in the app, ringed by how
 * current their location is. The ring only reinforces — freshness is always also written
 * next to the avatar (see [FreshnessBadge]), so the avatar is hidden from TalkBack and the
 * row that holds it speaks for it.
 *
 * The colour comes from [key] (an account id), not the name, so renaming someone never
 * changes how they look on the map.
 */
@Composable
fun PersonAvatar(
    name: String,
    key: String,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    freshness: LocationFreshness? = null,
    dimmed: Boolean = false
) {
    val dark = MaterialTheme.colorScheme.background.luminanceIsDark()
    val tones = if (dark) DarkAvatarTones else LightAvatarTones
    val (fill, ink) = tones[Math.floorMod(key.hashCode(), tones.size)]
    val ring = ringColor(freshness)
    Box(
        modifier = modifier
            .size(size)
            .then(if (ring != null) Modifier.border(2.5.dp, ring, CircleShape).padding(3.5.dp) else Modifier)
            .clip(CircleShape)
            .background(if (dimmed) MaterialTheme.colorScheme.surfaceContainerHighest else fill)
            .clearAndSetSemantics { },
        contentAlignment = Alignment.Center
    ) {
        val tone = if (dimmed) MaterialTheme.colorScheme.onSurfaceVariant else ink
        // Their photo, when they chose one and this person may see it (2026-11-29); dimmed like the initials.
        val held = androidx.compose.runtime.produceState<com.cirava.app.data.people.PersonPhotos.Photo?>(null, key) {
            com.cirava.app.data.people.PersonPhotos.photos.collect { value = it[key] }
        }.value
        val photo = androidx.compose.runtime.remember(held) {
            held?.let { runCatching { android.graphics.BitmapFactory.decodeByteArray(it.jpeg, 0, it.jpeg.size)?.asImageBitmap() }.getOrNull() }
        }
        if (photo != null) {
            androidx.compose.foundation.Image(
                bitmap = photo, contentDescription = null, contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                alpha = if (dimmed) 0.5f else 1f, modifier = Modifier.fillMaxSize()
            )
        } else if (com.cirava.app.domain.identity.PersonNames.isUnnamed(name)) {
            Icon(Icons.Filled.Person, contentDescription = null, tint = tone, modifier = Modifier.size(size * 0.55f))
        } else {
            Text(initials(name), color = tone, fontWeight = FontWeight.SemiBold, fontSize = (size.value * 0.36f).sp)
        }
    }
}

@Composable
private fun ringColor(freshness: LocationFreshness?): Color? {
    val colors = LocalCiravaExtendedColors.current
    return when (freshness) {
        null -> null
        LocationFreshness.Live -> colors.success
        LocationFreshness.Recent -> MaterialTheme.colorScheme.outline
        LocationFreshness.Aging, LocationFreshness.Stale -> colors.warning
    }
}

/** Up to two letters; a name that is not letters at all (an id) gets its first two characters. */
internal fun initials(name: String): String {
    val words = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val letters = words.mapNotNull { w -> w.firstOrNull { it.isLetterOrDigit() } }
    return when {
        letters.size >= 2 -> "${letters[0]}${letters[1]}".uppercase()
        letters.size == 1 -> words[0].filter { it.isLetterOrDigit() }.take(2).uppercase()
        else -> "?"
    }
}

private fun Color.luminanceIsDark(): Boolean = (0.2126f * red + 0.7152f * green + 0.0722f * blue) < 0.5f

// Fill / ink pairs, each above 7:1, so initials read at any size.
private val LightAvatarTones = listOf(
    Color(0xFFC8EEE8) to Color(0xFF00201D),
    Color(0xFFFFDBD1) to Color(0xFF3B0900),
    Color(0xFFDCE6EC) to Color(0xFF16232A),
    Color(0xFFFFE08A) to Color(0xFF261A00),
    Color(0xFFEBDDFF) to Color(0xFF250059),
    Color(0xFFCDEDB5) to Color(0xFF0C2000)
)
private val DarkAvatarTones = listOf(
    Color(0xFF00504B) to Color(0xFF9EF2E7),
    Color(0xFF7E2B16) to Color(0xFFFFDBD1),
    Color(0xFF2E3D45) to Color(0xFFD5E4EC),
    Color(0xFF594400) to Color(0xFFFFE08A),
    Color(0xFF4F378A) to Color(0xFFEBDDFF),
    Color(0xFF2A4F14) to Color(0xFFCDEDB5)
)

/** A small, quiet heading over a group of rows. */
@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier, trailing: (@Composable RowScope.() -> Unit)? = null) {
    Row(
        modifier = modifier.fillMaxWidth().padding(top = CiravaSpacing.md, bottom = CiravaSpacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        trailing?.invoke(this)
    }
}

/**
 * One row of a settings-style list: an icon in a soft tile, a title, an optional line under
 * it, and a chevron when the row leads somewhere. [badge] is a short word at the end
 * ("On", "3 unread") — words, never a coloured dot alone.
 */
@Composable
fun ListRow(
    title: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    subtitle: String? = null,
    badge: String? = null,
    tint: Color = MaterialTheme.colorScheme.primary,
    tileColor: Color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
    showChevron: Boolean = true,
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(MaterialTheme.shapes.medium)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = CiravaSpacing.sm, vertical = CiravaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
    ) {
        when {
            leading != null -> leading()
            icon != null -> Box(
                modifier = Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(tileColor),
                contentAlignment = Alignment.Center
            ) { Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp)) }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            subtitle?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        badge?.let {
            Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (showChevron && onClick != null) {
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** A group of [ListRow]s on one raised card, the way settings read on a phone. */
@Composable
fun ListCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.large,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(CiravaSpacing.xs)) { content() }
    }
}

/** A floating circular control over the map. [label] is what TalkBack reads. */
@Composable
fun RoundIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    container: Color = MaterialTheme.colorScheme.surfaceContainerLowest,
    content: Color = MaterialTheme.colorScheme.onSurface
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = container,
        contentColor = content,
        shadowElevation = CiravaElevation.overlay,
        modifier = modifier.size(48.dp).semantics { contentDescription = label }
    ) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp)) }
    }
}

/** A floating pill with an icon and a word — the map's quick actions and its circle switcher. */
@Composable
fun ActionPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    container: Color = MaterialTheme.colorScheme.surfaceContainerLowest,
    content: Color = MaterialTheme.colorScheme.onSurface,
    trailingIcon: ImageVector? = null
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = container,
        contentColor = content,
        shadowElevation = CiravaElevation.overlay,
        // 48 dp: the minimum touch target, measured on the phone (infra/local/a11y-audit.mjs).
        modifier = modifier.heightIn(min = 48.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = CiravaSpacing.md, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
        ) {
            icon?.let { Icon(it, contentDescription = null, modifier = Modifier.size(18.dp)) }
            Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            trailingIcon?.let { Icon(it, contentDescription = null, modifier = Modifier.size(18.dp)) }
        }
    }
}

/** The grab bar at the top of a sheet. */
@Composable
fun SheetHandle(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .padding(vertical = CiravaSpacing.sm)
            .size(width = 36.dp, height = 4.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.outlineVariant)
    )
}

/**
 * A screen's title row: an optional back arrow, a large title, and actions on the right.
 * Top-level tabs pass no [onBack] — the bottom bar is how you leave them.
 */
@Composable
fun ScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    /** Space before the title; a screen that already pads its content passes less, so the title lines up with it. */
    inset: Dp = CiravaSpacing.lg,
    actions: @Composable RowScope.() -> Unit = {}
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = if (onBack != null) CiravaSpacing.xs else inset, end = CiravaSpacing.sm, top = CiravaSpacing.md, bottom = CiravaSpacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        onBack?.let {
            androidx.compose.material3.IconButton(onClick = it) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = androidx.compose.ui.res.stringResource(com.cirava.app.R.string.action_back))
            }
        }
        Text(
            title,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f).semantics { heading() }
        )
        actions()
    }
}

/** Back, with where it goes in words ("Messages", "Safety") beside the arrow. */
@Composable
fun BackLink(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    androidx.compose.material3.TextButton(onClick = onClick, modifier = modifier) {
        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
        androidx.compose.foundation.layout.Spacer(Modifier.size(CiravaSpacing.xs))
        Text(label)
    }
}
