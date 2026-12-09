package es.makensi.android.walcott.ui.format

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import es.makensi.android.walcott.R
import java.util.Locale

/**
 * "Ana", "Ana and Leo", "Ana, Leo and Mar" — in the reader's language, and uncapped. For any
 * list read as a sentence: members, apps, days of the week.
 *
 * Two patterns rather than one per length: the comma folds the head, the conjunction joins the
 * last. A count ("and 2 others") was the alternative and is worse here — the whole value of the
 * line is knowing WHICH child is not listening, and a family of four is not a crowd.
 *
 * The patterns are resolved before the fold because `stringResource` cannot be called from
 * inside `reduce`, whose lambda is not composable.
 */
@Composable
fun joinList(names: List<String>): String {
    if (names.size <= 1) return names.firstOrNull().orEmpty()
    val comma = stringResource(R.string.list_join_more)
    val conjunction = stringResource(R.string.list_join_two)
    val locale = Locale.getDefault()
    val head = names.dropLast(1).reduce { acc, name -> String.format(locale, comma, acc, name) }
    return String.format(locale, conjunction, head, names.last())
}
