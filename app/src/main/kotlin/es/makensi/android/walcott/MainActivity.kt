package es.makensi.android.walcott

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import es.makensi.android.walcott.enforcement.Enforcer
import es.makensi.android.walcott.enforcement.EnforcementService
import es.makensi.android.walcott.sync.SyncNotifications
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.ui.WalcottApp
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.update.UpdateWorker
import es.makensi.android.walcott.ui.theme.SystemBarsFollowTheme
import es.makensi.android.walcott.ui.theme.WalcottTheme
import es.makensi.android.walcott.ui.theme.resolvesToDark

class MainActivity : ComponentActivity() {

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* best-effort */ }

    // Fine with coarse: Android 12+ ignores a request for fine alone. Only approximate granted is
    // left to the setup card, which explains "precise" (see rememberFixAction).
    private val locationPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { /* best-effort */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()

        val app = application as WalcottApplication
        // Enforcement only runs on devices that enforce rules; a parent phone that was
        // already running the service (pre-mode versions) gets it stopped here.
        lifecycleScope.launch {
            if (app.identityStore.current().enforcesLocally) {
                // With a recheck: opened, the app is in front, which is the one moment a service
                // started from the background can be given while-in-use location (Android 11+).
                EnforcementService.start(this@MainActivity, recheck = true)
                requestLocationPermissionIfNeeded()
            } else {
                EnforcementService.stop(this@MainActivity)
            }
        }

        setContent {
            val themeMode by app.themeStore.mode.collectAsStateWithLifecycle(
                initialValue = es.makensi.android.walcott.data.ThemeMode.SYSTEM,
            )
            val dark = themeMode.resolvesToDark()
            SystemBarsFollowTheme(dark)
            WalcottTheme(darkTheme = dark) {
                // One ViewModel per family, keyed by it: switching families rebuilds every flow
                // from that family's stores instead of trying to re-point the live ones, so no
                // screen can ever show one family's children beside another's rules.
                val familyId by app.hub.activeId.collectAsStateWithLifecycle()
                val family = familyId
                if (family == null) {
                    // Same hold as WalcottApp's own: paint the background rather than nothing,
                    // so the one DataStore read this needs can't flash a white frame.
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {}
                    return@WalcottTheme
                }
                val scope = remember(family) { app.hub.scopeOf(family) }
                val vm: WalcottViewModel = viewModel(
                    key = family,
                    factory = WalcottViewModel.Factory(scope.repository, scope.syncManager, app.hub),
                )
                val deviceOwner = remember { Enforcer(this).isDeviceOwner() }
                // Deep-link target from a notification tap (e.g. "new app" -> Apps screen).
                var dest by remember { mutableStateOf(intent?.getStringExtra(SyncNotifications.EXTRA_DEST)) }
                LaunchedEffect(newIntentDest) { newIntentDest?.let { dest = it } }
                WalcottApp(vm, deviceOwner, startDest = dest, onDestConsumed = { dest = null })
                // Above everything, and outside the per-family key: the app updated itself, and
                // the parent is the one person in the family who chose that it would. A
                // supervised phone gets nothing (see WhatsNew.isAnnouncedOn).
                val identity by app.identityStore.identity.collectAsStateWithLifecycle(
                    initialValue = es.makensi.android.walcott.sync.FamilyIdentity(),
                )
                if (es.makensi.android.walcott.ui.WhatsNew.isAnnouncedOn(identity.effectiveMode)) {
                    val whatsNewStore = remember { es.makensi.android.walcott.data.WhatsNewStore(applicationContext) }
                    es.makensi.android.walcott.ui.WhatsNewSheet(whatsNewStore)
                }
            }
        }
    }

    // Notification taps while the activity is alive arrive here (SINGLE_TOP), not via a new onCreate.
    private var newIntentDest by mutableStateOf<String?>(null)

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        newIntentDest = intent.getStringExtra(SyncNotifications.EXTRA_DEST)
    }

    override fun onResume() {
        super.onResume()
        // Catch up on updates whenever the app regains focus; throttled internally.
        UpdateWorker.runIfStale(this)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /**
     * On the child, Device Owner force-grants location ([es.makensi.android.walcott.location.LocationPolicy]); the
     * non-owner fallback can't, so we must ask at runtime or the periodic location check-in silently
     * never starts. Re-asks each launch until granted; recovery after a hard denial is the in-app
     * nudge on the child screen.
     */
    private fun requestLocationPermissionIfNeeded() {
        if (Enforcer(this).isDeviceOwner()) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) locationPermission.launch(es.makensi.android.walcott.ui.setup.LOCATION_PERMISSIONS)
    }
}
