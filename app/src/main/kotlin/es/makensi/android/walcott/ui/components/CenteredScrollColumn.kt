package es.makensi.android.walcott.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

/**
 * A column centred in the space it is given that scrolls once its content no longer fits.
 *
 * A plain centred column cannot scroll, so on a small phone with the keyboard up and a large
 * font the end of it — the button, the error, the line explaining why — was pushed off screen
 * with no way to reach it. Here the column is at least as tall as the space, so it still centres
 * when there is room, and grows past it (scrolling) when there is not.
 *
 * [modifier] sizes the space (with any imePadding); [contentModifier] pads the content inside it.
 */
@Composable
fun CenteredScrollColumn(
    modifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(modifier) {
        Column(
            Modifier.verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .fillMaxWidth()
                .then(contentModifier),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            content = content,
        )
    }
}
