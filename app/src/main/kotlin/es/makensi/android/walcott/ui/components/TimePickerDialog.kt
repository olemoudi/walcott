package es.makensi.android.walcott.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerLayoutType
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import es.makensi.android.walcott.R
import java.time.LocalTime

/**
 * Time selection dialog built on Material 3's TimePicker, in the phone's 12- or 24-hour clock.
 *
 * Two things the stock picker gets wrong on real phones. Its landscape layout puts the dial
 * beside the fields, wider and taller than a dialog gets on a phone turned sideways, so the dial
 * was cut off: here the dial is always the vertical one, and on a short screen the dialog opens on
 * the typed entry instead, with a button to switch either way. And its digits sit in fixed-size
 * boxes, so a very large font (Android 13 and older scale it linearly) clipped them: the font
 * scale is capped inside the picker, whose digits are display-sized already.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimePickerDialog(
    initial: LocalTime,
    title: String,
    onDismiss: () -> Unit,
    onConfirm: (LocalTime) -> Unit,
) {
    val context = LocalContext.current
    val state = rememberTimePickerState(
        initialHour = initial.hour,
        initialMinute = initial.minute,
        is24Hour = android.text.format.DateFormat.is24HourFormat(context),
    )
    val shortScreen = LocalConfiguration.current.screenHeightDp < SHORT_SCREEN_DP
    var typing by rememberSaveable { mutableStateOf(shortScreen) }
    val density = LocalDensity.current
    WalcottAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, modifier = Modifier.weight(1f))
                IconButton(onClick = { typing = !typing }) {
                    Icon(
                        if (typing) Icons.Outlined.Schedule else Icons.Outlined.Keyboard,
                        contentDescription = stringResource(
                            if (typing) R.string.time_picker_dial else R.string.time_picker_type,
                        ),
                    )
                }
            }
        },
        text = {
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(MAX_FONT_SCALE)),
            ) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (typing) {
                        TimeInput(state = state)
                    } else {
                        TimePicker(state = state, layoutType = TimePickerLayoutType.Vertical)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(LocalTime.of(state.hour, state.minute)) }) {
                Text(stringResource(R.string.action_ok))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Below this height (a phone in landscape) the dial does not fit beside the buttons. */
private const val SHORT_SCREEN_DP = 480

/** The picker's digits are display-sized in fixed boxes; past this they clip. */
private const val MAX_FONT_SCALE = 1.3f
