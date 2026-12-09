package es.makensi.android.walcott.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Material's [AlertDialog] with a body that scrolls.
 *
 * Material lays the `text` slot out in a box that takes whatever height is left between the
 * title and the buttons, and does not scroll it: at a large font, in landscape or with the
 * keyboard up, the end of the body — often a field or the buttons a dialog puts in its body —
 * is simply cut off. Every app dialog goes through here so none of them can clip.
 *
 * A body holding its own lazy list must bound that list's height (as BonusDialog does), since
 * it now sits inside a scrolling column.
 */
@Composable
fun WalcottAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        modifier = modifier,
        dismissButton = dismissButton,
        icon = icon,
        title = title,
        text = text?.let { body -> { Column(Modifier.verticalScroll(rememberScrollState())) { body() } } },
    )
}
