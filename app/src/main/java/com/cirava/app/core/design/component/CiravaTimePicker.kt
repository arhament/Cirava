package com.cirava.app.core.design.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.cirava.app.R
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Times as this phone's clock writes them (2026-11-23). */
object ClockFormat {
    /**
     * "19:00" where the person chose a 24-hour clock, "7:00 PM" (in their language's words for AM and
     * PM) where they did not. The locale's short style alone ignores that choice.
     */
    fun format(time: LocalTime, is24Hour: Boolean, locale: Locale): String =
        DateTimeFormatter.ofPattern(if (is24Hour) "HH:mm" else "h:mm a", locale).format(time)
}

/**
 * The phone's 12/24-hour choice for code that formats times outside composition (2026-11-23). Set by the
 * activity whenever it starts; null where nothing has set it (JVM tests), which keeps the language's own
 * default. Found on the phone: a 12-hour phone showed planner times as "20:30" while the time picker
 * said "8:30 pm".
 */
object PhoneClock {
    @Volatile var is24Hour: Boolean? = null

    /** A time formatter that follows [is24Hour] when it is known. */
    fun timeFormatter(): DateTimeFormatter = when (is24Hour) {
        true -> DateTimeFormatter.ofPattern("HH:mm")
        false -> DateTimeFormatter.ofPattern("h:mm a")
        null -> DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT)
    }

    /**
     * What every screen's short time uses (2026-11-23): safety, driving, messages, circles, the map,
     * guidance and sign-in all wrote "21:05" on a 12-hour phone, found while testing the app on it.
     */
    fun shortTime(): DateTimeFormatter = timeFormatter()

    /** A medium date followed by the time, the same way. */
    fun dateAndTimeFormatter(): DateTimeFormatter = when (is24Hour) {
        null -> DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM, java.time.format.FormatStyle.SHORT)
        else -> java.time.format.DateTimeFormatterBuilder()
            .appendLocalized(java.time.format.FormatStyle.MEDIUM, null)
            .appendLiteral(", ")
            .appendPattern(if (is24Hour == true) "HH:mm" else "h:mm a")
            .toFormatter()
    }
}

/** Whether this phone reads a 24-hour clock: the person's own setting, not a guess from the language. */
@Composable
fun rememberIs24HourClock(): Boolean {
    val context = LocalContext.current
    return remember(context) { android.text.format.DateFormat.is24HourFormat(context) }
}

/**
 * The one time picker in the app: Material's own clock, so the AM/PM selector, the dial and the
 * keyboard entry are the ones the person already knows from the phone's alarm app. Keyboard entry is
 * one tap away for anyone for whom a dial is hard to use. 12-hour with an explicit AM/PM, or 24-hour,
 * as [is24Hour] says.
 *
 * Replaces two stepper rows that had no AM/PM at all: ±30 minutes on a new gathering and ±1 hour on
 * quiet hours, where "7:00" could mean either.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CiravaTimePickerDialog(
    title: String,
    initial: LocalTime,
    is24Hour: Boolean,
    onConfirm: (LocalTime) -> Unit,
    onDismiss: () -> Unit,
    /** Test tags are `$tag.timePicker`, `$tag.timeMode` and `$tag.timeConfirm`. */
    tag: String
) {
    val state = rememberTimePickerState(initialHour = initial.hour, initialMinute = initial.minute, is24Hour = is24Hour)
    var typing by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth().testTag("$tag.timePicker")) {
                if (typing) TimeInput(state = state) else TimePicker(state = state)
                TextButton(onClick = { typing = !typing }, modifier = Modifier.testTag("$tag.timeMode")) {
                    Text(stringResource(if (typing) R.string.create_gathering_use_clock else R.string.create_gathering_type_time))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(LocalTime.of(state.hour, state.minute)) }, modifier = Modifier.testTag("$tag.timeConfirm")) {
                Text(stringResource(R.string.create_gathering_set))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
}
