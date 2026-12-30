package es.makensi.android.walcott.ui.parent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import es.makensi.android.walcott.R
import es.makensi.android.walcott.sync.PairingCode
import es.makensi.android.walcott.sync.PairingCodeRelay
import es.makensi.android.walcott.sync.PairingPayload
import es.makensi.android.walcott.ui.components.FlushTextButtonPadding
import es.makensi.android.walcott.ui.format.hhmm
import es.makensi.android.walcott.ui.theme.Tokens
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId

/** Where leaving the code on the relays stands. */
private const val PUBLISHING = -1

/**
 * The pairing QR as twelve symbols to type, for a phone that cannot scan it — a music player
 * with no camera, or one whose camera cannot be pointed at this screen.
 *
 * Nothing is generated until it is asked for: every code is a copy of the family's keys left on
 * the public relays (see [PairingCode]), and a parent who scans the QR never needs one.
 */
@Composable
internal fun TypedPairingCode(pairingText: String) {
    val spacing = Tokens.spacing
    var code by rememberSaveable { mutableStateOf<String?>(null) }
    var issuedAtMs by rememberSaveable { mutableLongStateOf(0L) }
    // Relays that took the code; PUBLISHING while the copies are on their way.
    var taken by rememberSaveable { mutableIntStateOf(PUBLISHING) }
    var expired by rememberSaveable { mutableStateOf(false) }

    fun newCode() {
        code = PairingCode.generate()
        issuedAtMs = System.currentTimeMillis()
        taken = PUBLISHING
        expired = false
    }

    val current = code
    if (current == null) {
        OutlinedButton(onClick = ::newCode, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.pairing_code_offer))
        }
        return
    }

    LaunchedEffect(current) {
        if (taken == PUBLISHING) {
            val payload = PairingPayload.decode(pairingText) ?: return@LaunchedEffect
            taken = PairingCodeRelay.publish(payload, current)
        }
    }
    LaunchedEffect(current, issuedAtMs) {
        val left = issuedAtMs + PairingCode.VALID_FOR_SEC * 1000 - System.currentTimeMillis()
        if (left > 0) delay(left)
        expired = true
    }

    Column(verticalArrangement = Arrangement.spacedBy(spacing.sm)) {
        Text(stringResource(R.string.pairing_code_title), style = MaterialTheme.typography.titleSmall)
        Text(
            PairingCode.display(current),
            style = MaterialTheme.typography.displaySmall,
            fontFamily = FontFamily.Monospace,
            fontSize = 30.sp,
            textAlign = TextAlign.Center,
            color = if (expired) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth(),
        )
        val status = when {
            expired -> stringResource(R.string.pairing_code_expired)
            taken == PUBLISHING -> null
            taken == 0 -> stringResource(R.string.pairing_code_unpublished)
            else -> stringResource(
                R.string.pairing_code_ready,
                Instant.ofEpochMilli(issuedAtMs + PairingCode.VALID_FOR_SEC * 1000)
                    .atZone(ZoneId.systemDefault()).toLocalTime().hhmm(),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (status == null) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(spacing.sm))
            }
            Text(
                status ?: stringResource(R.string.pairing_code_publishing),
                style = MaterialTheme.typography.bodySmall,
                color = if (taken == 0 && !expired) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (taken != PUBLISHING || expired) {
            TextButton(onClick = ::newCode, contentPadding = FlushTextButtonPadding, modifier = Modifier.padding(top = spacing.xs)) {
                Text(stringResource(R.string.pairing_code_another))
            }
        }
    }
}
