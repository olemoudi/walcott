package es.makensi.android.walcott.ui.parent

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import es.makensi.android.walcott.R
import es.makensi.android.walcott.sync.ChildSnapshot

/**
 * What a child's device is called where the child's name is not enough: their phone beside their
 * tablet. The maker's model when the device reports one, else a short piece of its id, which is
 * at least stable and tells two rows apart.
 */
fun deviceLabel(context: Context, device: ChildSnapshot): String =
    device.deviceModel.ifBlank { context.getString(R.string.device_unnamed, device.deviceId.take(4)) }

@Composable
fun deviceLabel(device: ChildSnapshot): String = deviceLabel(LocalContext.current, device)
