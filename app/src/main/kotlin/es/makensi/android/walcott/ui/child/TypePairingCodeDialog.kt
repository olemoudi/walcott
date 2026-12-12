package es.makensi.android.walcott.ui.child

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import es.makensi.android.walcott.R
import es.makensi.android.walcott.sync.PairingCode
import es.makensi.android.walcott.sync.PairingCodeRelay
import es.makensi.android.walcott.sync.PairingPayload
import es.makensi.android.walcott.ui.components.WalcottAlertDialog
import es.makensi.android.walcott.ui.theme.Tokens
import kotlinx.coroutines.launch

/**
 * Where a phone that cannot scan types the code the parent's phone shows (see [PairingCode]).
 *
 * The code is checked as it is typed — its last symbol is a check symbol — so a mistyped one is
 * said at once, on the phone, rather than after a round trip that would answer "not found" and
 * leave the person wondering whether the code or the network is wrong. What it finds goes to
 * [onFound], which is the same confirmation a scanned QR gets.
 */
@Composable
internal fun TypePairingCodeDialog(onDismiss: () -> Unit, onFound: (PairingPayload) -> Unit) {
    val spacing = Tokens.spacing
    val scope = rememberCoroutineScope()
    var field by remember { mutableStateOf(TextFieldValue("")) }
    var looking by remember { mutableStateOf(false) }
    // Why the last attempt failed; cleared by any edit.
    var failure by remember { mutableStateOf<Int?>(null) }
    val entry = PairingCode.read(field.text)

    fun join() {
        val code = (entry as? PairingCode.Entry.Valid)?.code ?: return
        if (looking) return
        looking = true
        failure = null
        scope.launch {
            when (val found = PairingCodeRelay.lookup(code)) {
                is PairingCodeRelay.Lookup.Found -> onFound(found.payload)
                PairingCodeRelay.Lookup.NotFound -> failure = R.string.pairing_code_not_found
                PairingCodeRelay.Lookup.Unreachable -> failure = R.string.pairing_code_unreachable
            }
            looking = false
        }
    }

    // The last symbol is the "join" tap, as the rescue code's sixth digit is: on a 4" screen the
    // keyboard covers the button. Keyed on the code, so a failed attempt is not retried in a loop.
    LaunchedEffect(entry) { if (entry is PairingCode.Entry.Valid) join() }

    WalcottAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.pairing_code_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(spacing.md)) {
                Text(stringResource(R.string.pairing_code_dialog_body), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = field,
                    onValueChange = { typed ->
                        // Grouped in fours as it is typed, the way the parent's screen shows it,
                        // so comparing the two is reading the same shapes.
                        val symbols = typed.text.filter { it.isLetterOrDigit() }.uppercase().take(PairingCode.LENGTH)
                        val shown = PairingCode.display(symbols)
                        field = TextFieldValue(shown, selection = TextRange(shown.length))
                        failure = null
                    },
                    label = { Text(stringResource(R.string.pairing_code_field)) },
                    singleLine = true,
                    enabled = !looking,
                    isError = entry == PairingCode.Entry.Typo,
                    textStyle = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Characters,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { join() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                when {
                    looking -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(spacing.sm))
                        Text(stringResource(R.string.pairing_code_looking), style = MaterialTheme.typography.bodySmall)
                    }
                    entry == PairingCode.Entry.Typo -> Text(
                        stringResource(R.string.pairing_code_typo),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    failure != null -> Text(
                        stringResource(failure!!),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = entry is PairingCode.Entry.Valid && !looking, onClick = ::join) {
                Text(stringResource(R.string.pairing_code_join))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
