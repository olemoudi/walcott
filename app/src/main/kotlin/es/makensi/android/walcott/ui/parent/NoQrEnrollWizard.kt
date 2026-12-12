package es.makensi.android.walcott.ui.parent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import es.makensi.android.walcott.Distribution
import es.makensi.android.walcott.R
import es.makensi.android.walcott.ui.components.ChoiceChip
import es.makensi.android.walcott.ui.qr.rememberQrBitmap
import es.makensi.android.walcott.ui.theme.Tokens

/** The two ways to Device Owner once the setup wizard's QR is out of the picture. */
private enum class NoQrRoute { ON_DEVICE, COMPUTER }

private enum class NoQrStep { RESET, INSTALL, ROUTE, PROTECT, CHECK, LINK }

/**
 * Walks a parent through enrolling a phone whose setup wizard has no QR reader, or whose reader
 * failed — an Android music player like the HiFi Walker G7, a tablet without Google's setup
 * screens. Shown from the parent's phone, which is the one in a free hand while the other is
 * being set up, so each step says what to do ON THE OTHER DEVICE and what it should look like.
 *
 * It ends where the normal enrollment continues: [onDone] takes the parent to the pairing step,
 * where the code to type is offered for a device that cannot scan.
 */
@Composable
internal fun NoQrEnrollWizard(onDone: () -> Unit, onExit: () -> Unit) {
    val spacing = Tokens.spacing
    val steps = NoQrStep.entries
    var index by rememberSaveable { mutableIntStateOf(0) }
    var route by rememberSaveable { mutableStateOf(NoQrRoute.ON_DEVICE) }
    val step = steps[index]

    // A screen, not a dialog: a full-screen dialog window was measured taller than the space
    // between the system bars, and its footer ended up under the navigation bar.
    androidx.activity.compose.BackHandler { if (index > 0) index-- else onExit() }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = spacing.sm, vertical = spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(start = spacing.sm)) {
                    Text(stringResource(R.string.noqr_title), style = MaterialTheme.typography.titleLarge)
                    Text(
                        stringResource(R.string.wizard_progress, index + 1, steps.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onExit) {
                    Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.action_cancel))
                }
            }
            val progress by animateFloatAsState(
                targetValue = (index + 1f) / steps.size,
                animationSpec = tween(Tokens.motion.medium, easing = Tokens.motion.emphasized),
                label = "noQrProgress",
            )
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.screen))

            AnimatedContent(
                targetState = step,
                transitionSpec = {
                    val dir = if (targetState.ordinal >= initialState.ordinal) 1 else -1
                    (slideInHorizontally(tween(220)) { w -> dir * w / 4 } + fadeIn(tween(180)))
                        .togetherWith(slideOutHorizontally(tween(220)) { w -> -dir * w / 4 } + fadeOut(tween(140)))
                },
                label = "noQrStep",
                modifier = Modifier.weight(1f),
            ) { current ->
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                        .padding(horizontal = spacing.screen, vertical = spacing.lg),
                    verticalArrangement = Arrangement.spacedBy(spacing.md),
                ) {
                    when (current) {
                        NoQrStep.RESET -> ResetStep()
                        NoQrStep.INSTALL -> InstallStep()
                        NoQrStep.ROUTE -> RouteStep(route) { route = it }
                        NoQrStep.PROTECT -> if (route == NoQrRoute.ON_DEVICE) OnDeviceStep() else ComputerStep()
                        NoQrStep.CHECK -> CheckStep(route)
                        NoQrStep.LINK -> LinkStep()
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth().padding(horizontal = spacing.screen, vertical = spacing.md),
                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                if (index > 0) {
                    OutlinedButton(onClick = { index-- }, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.back))
                    }
                }
                val last = index == steps.size - 1
                Button(onClick = { if (last) onDone() else index++ }, modifier = Modifier.weight(2f)) {
                    Text(stringResource(if (last) R.string.noqr_to_pairing else R.string.enroll_next))
                }
            }
        }
    }
}

@Composable
private fun ResetStep() {
    Header(Icons.Outlined.RestartAlt, R.string.noqr_reset_title)
    Para(R.string.noqr_reset_body)
    Numbered(R.string.noqr_reset_1, R.string.noqr_reset_2, R.string.noqr_reset_3)
    Note(R.string.noqr_reset_note)
}

@Composable
private fun InstallStep() {
    Header(Icons.Outlined.Download, R.string.noqr_install_title)
    Para(R.string.noqr_install_body)
    QrCard(rememberQrBitmap(Distribution.CHILD_APK_URL, size = 200.dp))
    Para(R.string.noqr_install_type)
    Copyable(Distribution.CHILD_APK_URL)
    Note(R.string.noqr_install_note)
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun RouteStep(route: NoQrRoute, onPick: (NoQrRoute) -> Unit) {
    val spacing = Tokens.spacing
    Header(Icons.Outlined.Shield, R.string.noqr_route_title)
    Para(R.string.noqr_route_body)
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(spacing.sm)) {
        ChoiceChip(
            selected = route == NoQrRoute.ON_DEVICE,
            onClick = { onPick(NoQrRoute.ON_DEVICE) },
            label = stringResource(R.string.noqr_route_device),
        )
        ChoiceChip(
            selected = route == NoQrRoute.COMPUTER,
            onClick = { onPick(NoQrRoute.COMPUTER) },
            label = stringResource(R.string.enroll_mode_computer),
        )
    }
    Note(if (route == NoQrRoute.ON_DEVICE) R.string.noqr_route_device_note else R.string.noqr_route_computer_note)
}

@Composable
private fun OnDeviceStep() {
    Header(Icons.Outlined.TouchApp, R.string.noqr_device_title)
    Numbered(
        R.string.noqr_device_1,
        R.string.noqr_device_2,
        R.string.noqr_device_3,
        R.string.noqr_device_4,
        R.string.noqr_device_5,
        R.string.noqr_device_6,
    )
    Note(R.string.noqr_device_note)
}

@Composable
private fun ComputerStep() {
    Header(Icons.Outlined.Computer, R.string.noqr_computer_title)
    Numbered(R.string.noqr_computer_1, R.string.noqr_computer_2, R.string.noqr_computer_3)
    Copyable(ENROLL_ADB_COMMANDS)
    Note(R.string.enroll_computer_script)
}

@Composable
private fun CheckStep(route: NoQrRoute) {
    Header(Icons.Outlined.TaskAlt, R.string.noqr_check_title)
    Para(if (route == NoQrRoute.ON_DEVICE) R.string.noqr_check_device else R.string.noqr_check_computer)
    Text(stringResource(R.string.noqr_check_problems), style = MaterialTheme.typography.titleSmall)
    Bullets(R.string.noqr_check_accounts, R.string.noqr_check_code, R.string.noqr_check_managed, R.string.noqr_check_old)
}

@Composable
private fun LinkStep() {
    Header(Icons.Outlined.Link, R.string.noqr_link_title)
    Para(R.string.noqr_link_body)
}

@Composable
private fun Header(icon: ImageVector, title: Int) {
    val spacing = Tokens.spacing
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
        Spacer(Modifier.width(spacing.sm))
        Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun Para(text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Note(text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Steps to follow in order, numbered: "do this, then this" reads better than paragraphs. */
@Composable
private fun Numbered(vararg items: Int) {
    val spacing = Tokens.spacing
    Column(verticalArrangement = Arrangement.spacedBy(spacing.sm)) {
        items.forEachIndexed { i, item ->
            Row {
                Text(
                    "${i + 1}.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.width(24.dp),
                )
                Text(stringResource(item), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun Bullets(vararg items: Int) {
    val spacing = Tokens.spacing
    Column(verticalArrangement = Arrangement.spacedBy(spacing.sm)) {
        items.forEach { item ->
            Row {
                Text("•", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(16.dp))
                Text(stringResource(item), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun Copyable(text: String) {
    SelectionContainer {
        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(Tokens.spacing.md),
            )
        }
    }
}
