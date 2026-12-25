package es.makensi.android.walcott.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import es.makensi.android.walcott.WalcottApplication
import es.makensi.android.walcott.data.PolicySettings
import es.makensi.android.walcott.sync.DeviceMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/**
 * Debug-build-only test hook: seeds this device with a policy and a device mode from adb, so
 * an emulator can be driven into child mode with a mocked policy and real enforcement can be
 * observed without a second (parent) device. Lives in the debug source set — release builds
 * do not contain it.
 *
 * Usage:
 *   adb shell am broadcast -n es.makensi.android.walcott/.debug.PolicySeedReceiver \
 *       --es mode child --es policy_b64 "$(base64 -w0 policy.json)"
 *
 * `policy`/`policy_b64` is a full [PolicySettings] JSON (replaces the stored one); `mode` is
 * "child", "parent" or "reset" (forget the identity, as a fresh install would start — useful
 * on a Device Owner emulator where `pm clear` is refused). Either extra may be omitted.
 */
class PolicySeedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as WalcottApplication
        val mode = intent.getStringExtra("mode")
        val policyJson = intent.getStringExtra("policy")
            ?: intent.getStringExtra("policy_b64")?.let { String(java.util.Base64.getDecoder().decode(it)) }

        // Optional fake child snapshot so the parent's app list / catalog populates on a
        // single emulator: "childId:Device Name:pkg=Label,pkg=Label" (no shell-special chars).
        val childApps = intent.getStringExtra("child_apps")

        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // `--es family_new "Name"` creates an ADDITIONAL family and logs its id; passing
                // that id back as `--es family <id>` aims every other extra at it. Together they
                // let one emulator play a parent who manages two families, which is otherwise a
                // two-phone scenario.
                intent.getStringExtra("family_new")?.let { name ->
                    val id = app.hub.createFamily(name)
                    DebugLog.i("WalcottSeed", "family created: id=$id name=$name")
                }
                val target = intent.getStringExtra("family")?.let { app.hub.scopeOf(it) } ?: app.hub.own
                if (policyJson != null) {
                    val decoded = Json { ignoreUnknownKeys = true }
                        .decodeFromString(PolicySettings.serializer(), policyJson)
                    // Handed over one version BELOW the one asked for, because the write bumps it:
                    // `updateSettings` sets `current.version + 1` on every edit, which is right for
                    // the parent's own editor and wrong for a seed, whose whole job is to put this
                    // device into a stated state. Without this the seeded version is ignored and
                    // simply climbs — so a device that has been through a few scenarios silently
                    // stops accepting a policy pushed at a low version, and the scenario that
                    // pushes the LOWEST one fails first, months after it was written, for a reason
                    // that has nothing to do with what it tests.
                    target.repository.updateSettings { decoded.copy(version = decoded.version - 1) }
                }
                when (mode) {
                    // Mark it a paired child (role=CHILD) so child-only UI (requests, asks) shows;
                    // a generated family key keeps the sync layer from choking on empty crypto.
                    "child" -> target.identityStore.save(
                        target.identityStore.current().copy(
                            mode = DeviceMode.CHILD,
                            role = es.makensi.android.walcott.sync.Role.CHILD,
                            topic = "debug-topic",
                            familyKeyB64 = es.makensi.android.walcott.sync.FamilyCrypto.toB64(
                                es.makensi.android.walcott.sync.FamilyCrypto.generateFamilyKey().encoded,
                            ),
                        ),
                    )
                    "parent" -> target.identityStore.save(target.identityStore.current().copy(mode = DeviceMode.PARENT))
                    // `--es mode pair --es pair_with "walcott1:…"`: joins this device to a family
                    // as a real child, through the same code path the QR uses — so one emulator
                    // can play the parent, publish, and then become the child that receives it.
                    "pair" -> {
                        // `--ez fresh true` wipes first, in THIS coroutine. Doing it as a separate
                        // `mode reset` broadcast looks equivalent and is not: each broadcast
                        // finishes its own goAsync work independently, so a wipe can land after
                        // the pairing it was meant to precede and quietly un-pair the device.
                        if (intent.getBooleanExtra("fresh", false)) {
                            target.identityStore.save(es.makensi.android.walcott.sync.FamilyIdentity())
                            target.syncStore.update { es.makensi.android.walcott.sync.SyncState() }
                        }
                        val ok = target.syncManager.pairAsChild(intent.getStringExtra("pair_with").orEmpty(), leavingFamilyAllowed = true)
                        DebugLog.i("WalcottSeed", "pairAsChild ok=$ok fresh=${intent.getBooleanExtra("fresh", false)}")
                    }
                    // `--es mode pair_code --es code ABCD-EFGH-JKMN --es relay http://127.0.0.1:…`:
                    // joins through a typed pairing code, looked up on [relay] (the harness's
                    // relay) instead of the public ones. Logs what the lookup found, for the
                    // scenario to wait on.
                    // `--es mode adb_enroll --es code 123456 --ei pair_port N --ei connect_port M`:
                    // the whole computer-less enrollment, through the real SelfEnrollment command.
                    "adb_enroll" -> {
                        val result = runCatching {
                            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) error("needs Android 12")
                            val client = es.makensi.android.walcott.enrollment.AdbSelfClient()
                            client.pair("127.0.0.1", intent.getIntExtra("pair_port", 0), intent.getStringExtra("code").orEmpty())
                            client.shell(
                                "127.0.0.1",
                                intent.getIntExtra("connect_port", 0),
                                es.makensi.android.walcott.enrollment.SelfEnrollment.enrollCommand(context.packageName),
                            )
                        }
                        val output = result.getOrNull().orEmpty()
                        DebugLog.i(
                            "WalcottSeed",
                            "adb_enroll outcome=${es.makensi.android.walcott.enrollment.SelfEnrollment.outcome(output)} " +
                                "output=${output.trim().replace('\n', '|')} error=${result.exceptionOrNull()}",
                        )
                    }
                    "pair_code" -> {
                        val entry = es.makensi.android.walcott.sync.PairingCode.read(intent.getStringExtra("code").orEmpty())
                        val code = (entry as? es.makensi.android.walcott.sync.PairingCode.Entry.Valid)?.code
                        val relay = intent.getStringExtra("relay").orEmpty()
                        val found = if (code == null) null else es.makensi.android.walcott.sync.PairingCodeRelay.lookup(code, listOf(relay))
                        DebugLog.i("WalcottSeed", "pair_code lookup=${found?.javaClass?.simpleName ?: "TYPO"}")
                        if (found is es.makensi.android.walcott.sync.PairingCodeRelay.Lookup.Found) {
                            val ok = target.syncManager.pairAsChild(found.payload.encode(), leavingFamilyAllowed = true)
                            DebugLog.i("WalcottSeed", "pairAsChild ok=$ok via code")
                        }
                    }
                    // A fresh install has no identity AND no history: no pending requests, no
                    // applied-command ledger, no quarantine cases, no baseline. Clearing only the
                    // identity left all of that behind, which is not what "as a fresh install
                    // would start" means — and on a Device Owner device, where `pm clear` is
                    // refused, this hook is the only wipe there is.
                    "reset" -> {
                        target.identityStore.save(es.makensi.android.walcott.sync.FamilyIdentity())
                        target.syncStore.update { es.makensi.android.walcott.sync.SyncState() }
                        // The marker the harness waits on: a broadcast returns when it was
                        // dispatched, not when the write landed (see ChildDevice.reset).
                        DebugLog.i("WalcottSeed", "identity reset")
                    }
                    // `--es mode change_mode`: what "Change device mode" in the child's settings does
                    // after the PIN — give the phone back, unlink, forget the rules. Through the real
                    // path, because the thing to prove is that nothing stays suspended afterwards,
                    // and `reset` (above) only wipes the stores.
                    // `--es mode provisioning_checksum`: logs the checksum the enrollment QR carries
                    // beside what GET_SIGNATURES reports for this install, which is what Android's
                    // provisioning compares. On a build signed with the release key they must match.
                    "provisioning_checksum" -> {
                        val qr = es.makensi.android.walcott.provisioning.DeviceOwnerProvisioning.PUBLISHED_SIGNATURE_CHECKSUM
                        val installed = es.makensi.android.walcott.provisioning.DeviceOwnerProvisioning.installedSignatureChecksum(context)
                        DebugLog.i("WalcottSeed", "provisioning checksum qr=$qr installed=$installed match=${qr == installed}")
                    }
                    "change_mode" -> {
                        target.syncManager.resetDeviceMode()
                        DebugLog.i("WalcottSeed", "device mode changed")
                    }
                    // `--es mode clear_extra`: forgets every granted minute, so a scenario that
                    // expects a zero-minute budget to bite is not undone by an hour an earlier
                    // scenario handed the same fixture (extra time outlives a re-pairing).
                    "clear_extra" -> {
                        target.repository.clearExtraTimeForDebug()
                        DebugLog.i("WalcottSeed", "extra time cleared")
                    }
                    // `--es mode local_backup [--es local_backup_slots daily,weekly,monthly]`:
                    // writes the shared-storage copies now, and logs what this install can see
                    // afterwards. Exists to answer the scoped-storage question on a device rather
                    // than from documentation: does the write need a permission, does the file
                    // outlive an uninstall, and can a reinstalled app still enumerate it.
                    // `--es mode local_backup --es local_backup_pass <passphrase>`: creates a
                    // family if needed, seals the on-device copies under that passphrase and
                    // writes them through the real path — so the resulting file can be pulled
                    // off the device and decrypted elsewhere to prove it is genuinely restorable.
                    "local_backup" -> {
                        if (target.identityStore.current().role != es.makensi.android.walcott.sync.Role.PARENT) {
                            target.syncManager.becomeParent("DebugFamily")
                        }
                        target.repository.setPin(intent.getStringExtra("local_backup_pin") ?: "429100")
                        val passphrase = intent.getStringExtra("local_backup_pass") ?: "debug-passphrase-1234"
                        target.syncManager.enableLocalBackups(passphrase.toCharArray())
                        val written = target.syncManager.writeDueLocalBackups(java.time.LocalDate.now())
                        DebugLog.i("WalcottSeed", "local backup wrote=$written")
                        DebugLog.i("WalcottSeed", "visible to this install: ${es.makensi.android.walcott.sync.LocalBackupStore.listOwn(app)}")
                    }
                    // `--es mode clear_do`: drops Device Owner so the app can be uninstalled.
                    // `dpm remove-active-admin` refuses to do this from adb, and without it an
                    // uninstall-and-reinstall — the whole scenario the local backup exists for —
                    // can't be rehearsed. Re-provision afterwards with `dpm set-device-owner`.
                    "clear_do" -> {
                        val dpm = app.getSystemService(android.app.admin.DevicePolicyManager::class.java)
                        val ok = runCatching { dpm.clearDeviceOwnerApp(app.packageName) }.isSuccess
                        DebugLog.i("WalcottSeed", "clearDeviceOwnerApp ok=$ok")
                    }
                    // `--es mode upgraded_parent`: a parent that existed BEFORE the on-device
                    // copies did — PIN set, no backup key. Reproduces what every current family
                    // sees the first time they update, which is the only way to check that the
                    // "turn it on" card actually shows up for them.
                    "upgraded_parent" -> {
                        if (target.identityStore.current().role != es.makensi.android.walcott.sync.Role.PARENT) {
                            target.syncManager.becomeParent("DebugFamily")
                        }
                        target.repository.setPin(intent.getStringExtra("local_backup_pin") ?: "4291")
                        target.syncManager.clearLocalBackupKeyForDebug()
                        DebugLog.i("WalcottSeed", "upgraded parent: pin set, local backup key cleared")
                    }
                    // `--es mode local_backup_list`: only enumerates, so a freshly installed app
                    // can be asked what it sees without writing anything first.
                    "local_backup_list" ->
                        DebugLog.i("WalcottSeed", "visible to this install: ${es.makensi.android.walcott.sync.LocalBackupStore.listOwn(app)}")
                }
                // `--es open_install_window com.some.app`: opens the tight, single-app install
                // window a parent's approval would open, without needing the parent half. The
                // point of testing is what happens when a DIFFERENT app lands in it (see
                // InstallGuard) — which cannot be reproduced any other way, since with the block
                // armed nothing, adb included, can install at all.
                intent.getStringExtra("open_install_window")?.let { pkg ->
                    target.syncManager.openInstallForPush(pkg, "debug-cmd", pkg.substringAfterLast('.'))
                    DebugLog.i("WalcottSeed", "install window open for $pkg")
                }
                // `--es reopen_install com.some.app`: what tapping that app's "you can install it"
                // card or notification does — reopens ITS window, and only while its approval is
                // still on file. InstallPromptActivity is not exported, so nothing else can.
                intent.getStringExtra("reopen_install")?.let { pkg ->
                    target.syncManager.reopenInstallWindow(pkg)
                    DebugLog.i("WalcottSeed", "reopened the install window for $pkg")
                }
                // `--es clear_approvals now`: forgets every pushed-install approval. They live a
                // week and outlast a re-pair, so one scenario's approval would otherwise turn the
                // next scenario's "unapproved" app into an approved one.
                if (intent.getStringExtra("clear_approvals") != null) {
                    target.syncStore.update {
                        it.copy(
                            pendingPushes = emptyList(),
                            pendingInstallPackage = "",
                            pendingInstallCommandId = "",
                            pendingInstallLabel = "",
                        )
                    }
                    DebugLog.i("WalcottSeed", "approvals cleared")
                }
                // `--es allow_installs_ms 600000`: the blanket window a parent opens at the phone
                // with their PIN, without a PIN pad. 0 (or less) ends whatever window is open.
                //
                // The point of testing it is that a blanket window forgives what is installed in
                // it — it is the parent doing the installing — and that promise has no other way
                // of being exercised: nothing else on this device can enter the PIN.
                intent.getStringExtra("allow_installs_ms")?.toLongOrNull()?.let { ms ->
                    if (ms > 0) target.syncManager.allowInstallsFor(ms)
                    else target.syncManager.endInstallExemption()
                    DebugLog.i("WalcottSeed", "blanket install window: $ms ms")
                }
                // `--es curfew now`: what the DNS filter would refuse right now, asked of the very
                // code the packet loop asks (see NetworkCurfew.cutOffNow) — live rules, live
                // clock, live app list.
                //
                // A probe rather than a real lookup because a real one cannot be relied on: the
                // emulator this is exercised on has no external network and its browser sits on a
                // first-run screen, so no app ever issues the query that would prove it. This is
                // the same answer by the same path.
                if (intent.getStringExtra("curfew") != null) {
                    val cut = es.makensi.android.walcott.net.NetworkCurfew.cutOffNow(
                        target.repository, rescued = target.syncManager.rescueOpenNow(),
                    )
                    DebugLog.i("WalcottSeed", "curfew now: ${cut.sorted().joinToString(",").ifEmpty { "-" }}")
                    // And the standing half on its own. The sum cannot say which half named a
                    // package, and the difference is the whole reason the standing half exists:
                    // it is what the filter works out for ITSELF, from the rules and the clock,
                    // on a phone whose enforcement loop is not running (a reboot restores the
                    // always-on VPN long before it restores the service).
                    val window = es.makensi.android.walcott.net.NetworkCurfew.standingNow
                    DebugLog.i("WalcottSeed", "curfew window now: ${window.sorted().joinToString(",").ifEmpty { "-" }}")
                }
                // `--es reconcile_installs now`: runs the install guard's reconciliation on demand,
                // instead of waiting for a package broadcast or the next heartbeat.
                if (intent.getStringExtra("reconcile_installs") != null) {
                    target.syncManager.reconcileInstalls()
                    DebugLog.i("WalcottSeed", "install reconciliation done")
                }
                // `--es block_uninstall com.pkg` / `--es unblock_uninstall com.pkg`: makes the OS
                // itself refuse to remove a package.
                //
                // This is how the case the quarantine ledger exists for — a removal that keeps
                // failing — is reproduced for real instead of mocked. On an emulator a Device
                // Owner uninstall always succeeds within a second, so without this the retry
                // loop, the "their phone couldn't remove it" reporting and the parent's "let it
                // stay" answer are all unreachable: the app is gone before anyone can look.
                intent.getStringExtra("block_uninstall")?.let { pkg ->
                    val dpm = app.getSystemService(android.app.admin.DevicePolicyManager::class.java)
                    val admin = es.makensi.android.walcott.WalcottAdminReceiver.componentName(app)
                    runCatching { dpm.setUninstallBlocked(admin, pkg, true) }
                        .onSuccess { DebugLog.i("WalcottSeed", "uninstall blocked for $pkg") }
                        .onFailure { DebugLog.w("WalcottSeed", "could not block uninstall of $pkg", it) }
                }
                intent.getStringExtra("unblock_uninstall")?.let { pkg ->
                    val dpm = app.getSystemService(android.app.admin.DevicePolicyManager::class.java)
                    val admin = es.makensi.android.walcott.WalcottAdminReceiver.componentName(app)
                    runCatching { dpm.setUninstallBlocked(admin, pkg, false) }
                        .onSuccess { DebugLog.i("WalcottSeed", "uninstall unblocked for $pkg") }
                }
                // `--es ask "kind:text"` and `--es request_time "target:minutes:reason"`: the two
                // things a CHILD initiates, through the real paths a tap on its home screen takes.
                // Without them the child→parent direction can only be tested by driving a UI,
                // which is the one thing a headless harness cannot do.
                intent.getStringExtra("ask")?.let { spec ->
                    val kind = spec.substringBefore(':')
                    val text = spec.substringAfter(':', "")
                    // The help button has its own path on the phone — it may not be sent twice in
                    // a moment and it MAY be sent again later (see SyncManager.askForHelp) — so
                    // the harness has to press the button the screen presses, not the one beside it.
                    if (kind == es.makensi.android.walcott.sync.ChildRequest.KIND_HELP) {
                        target.syncManager.askForHelp(text)
                    } else {
                        target.syncManager.askFor(kind, text)
                    }
                    DebugLog.i("WalcottSeed", "asked for $spec")
                }
                intent.getStringExtra("request_time")?.let { spec ->
                    val parts = spec.split(":", limit = 3)
                    target.syncManager.requestExtraTime(
                        categoryId = parts.getOrElse(0) { es.makensi.android.walcott.rules.ExtraTime.ALL_APPS },
                        minutes = parts.getOrNull(1)?.toIntOrNull() ?: 15,
                        reason = parts.getOrElse(2) { "" },
                    )
                    DebugLog.i("WalcottSeed", "requested extra time: $spec")
                }
                // `--ez start_panic true` / `--ez cancel_panic true`: the emergency release, from
                // the child's side, through the same gated call its own screen makes. Pair with
                // `--ez panic_ready true`, which satisfies the gates (fresh channel, a parent new
                // enough) that would otherwise need a day of real elapsed time.
                if (intent.getBooleanExtra("start_panic", false)) {
                    val ok = target.syncManager.startPanic()
                    DebugLog.i("WalcottSeed", "startPanic ok=$ok")
                }
                if (intent.getBooleanExtra("cancel_panic", false)) {
                    target.syncManager.cancelPanic()
                    DebugLog.i("WalcottSeed", "panic withdrawn")
                }
                // `--es add_usage "com.some.app=1800,com.other=600"`: seconds onto this device's
                // OWN counters, through the same call the usage sampler makes. An emulator that
                // nobody has used has no screen time to report, so the reporting path — the one
                // that silently shipped empty stats to every parent for six releases — could not
                // otherwise be exercised at all.
                // `--es rescue_code 123456`: types a rescue code into this phone, through the
                // very call the dialog makes. The dialog itself is Compose and unreachable from
                // adb; everything below it — the verification, the grant, the single-use slot —
                // is what a scenario needs to be able to reach.
                intent.getStringExtra("rescue_code")?.let { code ->
                    val result = target.syncManager.redeemRescueCode(code)
                    DebugLog.i("WalcottSeed", "rescue code: $result")
                }
                // `--es rescue_clear now`: ends a running rescue grant the way its own expiry
                // would, so a scenario can prove a code is spent without waiting out the hour it
                // bought.
                intent.getStringExtra("rescue_clear")?.let {
                    target.syncManager.clearRescueGrant()
                    DebugLog.i("WalcottSeed", "rescue grant cleared")
                }
                intent.getStringExtra("add_usage")?.let { spec ->
                    for (entry in spec.split(",").filter { it.isNotBlank() }) {
                        val pkg = entry.substringBefore('=')
                        val seconds = entry.substringAfter('=', "").toLongOrNull() ?: continue
                        target.repository.addUsageSeconds(pkg, seconds)
                    }
                    DebugLog.i("WalcottSeed", "usage seeded: $spec")
                }
                // `--es lower_ringer now`: put this phone's ringer where a pocket or a stray
                // volume key would leave it. Silent first, which is the real failure and also the
                // one that broadcasts RINGER_MODE_CHANGED; the platform refuses that without
                // notification-policy access, so a volume below the family's floor is the
                // fallback — the same guard answers both, by a different trigger (see AudioGuard).
                if (intent.getStringExtra("lower_ringer") != null) {
                    val audio = context.getSystemService(android.media.AudioManager::class.java)
                    val silenced = runCatching {
                        audio.ringerMode = android.media.AudioManager.RINGER_MODE_SILENT
                    }.isSuccess
                    if (!silenced) {
                        runCatching {
                            audio.setStreamVolume(android.media.AudioManager.STREAM_RING, 1, 0)
                        }
                    }
                    DebugLog.i("WalcottSeed", "ringer lowered (silent=$silenced)")
                }
                // `--ei alarm_volume N`: the alarm stream at a known level, from inside the app.
                // The shell's own `cmd media_session volume` reports success on the emulator and
                // changes nothing, and a ring-on-request scenario needs "turned up to full" to
                // be something that happened here rather than the image's default.
                val alarmVolume = intent.getIntExtra("alarm_volume", -1)
                if (alarmVolume >= 0) {
                    val audio = context.getSystemService(android.media.AudioManager::class.java)
                    runCatching { audio.setStreamVolume(android.media.AudioManager.STREAM_ALARM, alarmVolume, 0) }
                    DebugLog.i("WalcottSeed", "alarm volume set to $alarmVolume")
                }
                // `--es assert_ringer now`: the watchdog's ringer pass on demand. The periodic one
                // runs on WorkManager's own schedule, which a test cannot wait out, and it is the
                // pass that matters most — the one that notices a phone silenced while the process
                // was dead and no broadcast reached anybody.
                if (intent.getStringExtra("assert_ringer") != null) {
                    val settings = target.repository.settingsFlow.first()
                    es.makensi.android.walcott.enforcement.AudioGuard.liftDoNotDisturb(context)
                    val restored = es.makensi.android.walcott.enforcement.AudioGuard
                        .enforce(context, settings.minRingVolumePercent)
                    if (restored) target.syncManager.recordRingerRestore()
                    DebugLog.i("WalcottSeed", "ringer asserted (restored=$restored)")
                }
                // `--es publish now`: publish this device's snapshot immediately. The regular
                // heartbeat is throttled (it must be — it rides on wakeups that happen anyway),
                // so a test that has just changed something on the device has no other way to
                // make it say so without waiting the throttle out.
                if (intent.getStringExtra("publish") != null) {
                    target.syncManager.publishHealthUpdate()
                    DebugLog.i("WalcottSeed", "published on request")
                }
                // `--es heartbeat now`: the whole ~30-minute check-in, on demand — self-test,
                // socket repair, health check, expiries, install reconciliation and the publish.
                // HeartbeatReceiver itself is (rightly) not exported, so without this a test
                // would have to wait half an hour or depend on `adb root`, and the second is not
                // available on every image the app has to work on.
                if (intent.getStringExtra("heartbeat") != null) {
                    es.makensi.android.walcott.sync.HeartbeatAlarm.runCheckIn(context)
                    DebugLog.i("WalcottSeed", "heartbeat check-in done")
                }
                // `--es hunt now`: looks for the parent's switch order on every candidate relay at
                // once (see SyncManager.huntCheck), instead of after an hour without the parent.
                if (intent.getStringExtra("hunt") != null) {
                    target.syncManager.huntNow()
                    DebugLog.i("WalcottSeed", "hunted for a switch order")
                }
                // `--es repoint <code>`: what scanning a re-connection code from the child's home
                // does (see SyncManager.acceptRepointCode), without a camera.
                intent.getStringExtra("repoint")?.let { code ->
                    val result = target.syncManager.acceptRepointCode(code)
                    DebugLog.i("WalcottSeed", "re-connection code: $result")
                }
                // `--es reconnect now`: rebuilds the relay connection on the spot — catch-up poll,
                // then the socket — the way a phone coming back into coverage does, without
                // waiting out the reconnect backoff a test cannot see.
                if (intent.getStringExtra("reconnect") != null) {
                    target.syncManager.start()
                    DebugLog.i("WalcottSeed", "reconnecting to the relay")
                }
                // `--ei safe_mode_drill N`: writes down N start-ups in a row that died before
                // enforcing (see CrashBreaker) and kills this process, so the next start is the one
                // that opens the phone — or N=0 forgets them. A crash on purpose would need a build
                // that crashes; this is the same state with an ordinary kill, which counts nothing.
                val drill = intent.getIntExtra("safe_mode_drill", -1)
                if (drill >= 0) {
                    java.io.File(context.filesDir, es.makensi.android.walcott.debug.CrashBreaker.FILE_NAME).writeText(
                        es.makensi.android.walcott.debug.BreakerStateFormat.format(
                            es.makensi.android.walcott.debug.BreakerState(drill, es.makensi.android.walcott.BuildConfig.VERSION_CODE, 0),
                        ),
                    )
                    DebugLog.w("WalcottSeed", "safe mode drill: $drill early crash(es) written; dying now")
                    pending.finish()
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
                // `--ei crash_drill N`: the next N starts of this app die at start-up for real (see
                // CrashBreaker.crashDrill), and this process is killed so the first of them begins.
                // Unlike the drill above, Android itself sees crashes: two inside a minute and it
                // stops restarting the app, which is what the breaker has to survive.
                val crashes = intent.getIntExtra("crash_drill", -1)
                if (crashes >= 0) {
                    java.io.File(context.filesDir, es.makensi.android.walcott.debug.CrashBreaker.CRASH_DRILL_FILE).writeText(crashes.toString())
                    DebugLog.w("WalcottSeed", "crash drill: the next $crashes start(s) will die; dying now")
                    pending.finish()
                    if (crashes > 0) android.os.Process.killProcess(android.os.Process.myPid())
                }
                // `--es last_gasp battery|shutdown`: the phone's last word, without faking the
                // battery or pulling the plug (see LastGasp). `--es ring_stop now` ends a ring.
                intent.getStringExtra("last_gasp")?.let { kind ->
                    target.syncManager.recordLastGasp(kind, freshFix = kind == es.makensi.android.walcott.sync.LastGasp.KIND_BATTERY)
                    DebugLog.i("WalcottSeed", "last word recorded: $kind")
                }
                // `--es lost_mode on|off [--es lost_message "..."]`: lost mode without a parent to
                // ask for it, so the child's own half — the line on the lock screen, the sentence
                // on its notification — can be looked at on a single emulator.
                intent.getStringExtra("lost_mode")?.let { state ->
                    if (state == "on") {
                        val message = intent.getStringExtra("lost_message") ?: "Lost phone - call 600 000 000"
                        target.syncManager.enableLostMode(message)
                    } else {
                        target.syncManager.disableLostMode()
                    }
                    DebugLog.i("WalcottSeed", "lost mode seeded: $state")
                }
                if (intent.getStringExtra("ring_stop") != null) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        es.makensi.android.walcott.enforcement.Ringer.stop(context, "seed")
                    }
                }
                // `--es ntfy_server http://10.0.2.2:8099`: points this device's channel at a local
                // sink, so a parent->child exchange can be exercised when ntfy.sh is rate-limiting.
                intent.getStringExtra("ntfy_server")?.let { url ->
                    target.identityStore.save(target.identityStore.current().copy(ntfyServer = url))
                    // Reconnect on the spot: the transport captures its URL when it is built, and
                    // a Device Owner refuses `am force-stop`, so there is no restarting into it.
                    target.syncManager.start()
                    DebugLog.i("WalcottSeed", "ntfy server -> $url")
                }
                // `--es apply_msg_b64 <base64 of an envelope>`: feeds one message into the real
                // receive path (decode, signature check, resolveForChild, settings write). Lets the
                // parent->child half be verified without depending on the public server's mood.
                intent.getStringExtra("apply_msg_b64")?.let { b64 ->
                    val raw = String(java.util.Base64.getDecoder().decode(b64))
                    target.syncManager.applyIncoming(raw, System.currentTimeMillis() / 1000)
                    DebugLog.i("WalcottSeed", "applied incoming message (${raw.length} bytes)")
                }
                // `--ez legacy_keys true` converts this parent family to a pre-v0.11 one
                // (signing key in the Android Keystore, not exportable), so the backup's
                // legacy branch — recovery keypair + RotationCert minted by the Keystore
                // key — can be exercised end-to-end on one emulator.
                if (intent.getBooleanExtra("legacy_keys", false)) {
                    es.makensi.android.walcott.sync.ParentKeystore.ensureKeyPair()
                    target.identityStore.save(
                        target.identityStore.current().copy(
                            parentPublicKeyB64 = es.makensi.android.walcott.sync.FamilyCrypto.toB64(
                                es.makensi.android.walcott.sync.ParentKeystore.publicKey().encoded,
                            ),
                            parentPrivateKeyB64 = "",
                            rotationCertB64 = "",
                        ),
                    )
                    DebugLog.i("WalcottSeed", "converted to legacy Keystore signing key")
                }
                // Family backup e2e hooks: `--es backup_pass P [--es backup_to F]` writes the
                // encrypted backup into the app's files dir; `--es restore_from F --es
                // restore_pass P` restores from it. Together with mode=reset they exercise
                // the full lose-the-phone → restore path on one emulator.
                intent.getStringExtra("backup_pass")?.let { pass ->
                    // Basename only: the receiver is exported (adb), don't allow traversal.
                    val name = (intent.getStringExtra("backup_to") ?: "debug-backup.json").substringAfterLast('/')
                    val text = target.syncManager.createBackup(pass.toCharArray())
                    java.io.File(context.filesDir, name).writeText(text)
                    DebugLog.i("WalcottSeed", "backup written: $name (${text.length} bytes)")
                }
                intent.getStringExtra("restore_from")?.let { rawName ->
                    val name = rawName.substringAfterLast('/')
                    val pass = intent.getStringExtra("restore_pass") ?: ""
                    val ok = target.syncManager.restoreBackup(
                        java.io.File(context.filesDir, name).readText(),
                        pass.toCharArray(),
                    )
                    DebugLog.i("WalcottSeed", "restore from $name -> ok=$ok")
                }
                if (childApps != null) seedChild(target, childApps, intent)
                // `--ez child_request_notify true`: also post the request notification the
                // parent would get over the channel, so its Approve/Deny actions can be driven
                // on one emulator. The receiver behind them is (rightly) not exported, so the
                // shade is the only way to fire them as the app itself.
                if (intent.getBooleanExtra("child_request_notify", false)) {
                    val request = target.syncStore.current().children.flatMap { it.requests }.lastOrNull()
                    val child = target.syncStore.current().children.lastOrNull()
                    if (request != null && child != null) {
                        es.makensi.android.walcott.sync.SyncNotifications.notifyRequest(
                            context, child.displayName, request.minutes, request.requestId,
                            quickAnswer = !target.identityStore.current().appLock,
                        )
                    }
                }
                // Optional: back-date the child-side channel-health stamp (--el channel_ok_ago_ms N)
                // so the "no connection with your family" card can be exercised without cutting
                // the network and waiting hours.
                val channelAgo = intent.getLongExtra("channel_ok_ago_ms", -1)
                if (channelAgo >= 0) {
                    target.syncStore.update { it.copy(lastChannelOkMs = System.currentTimeMillis() - channelAgo) }
                }
                // `--el self_skew_ms N` fakes THIS device's measured clock drift, so the
                // fail-closed-on-a-wrong-clock path (and the child's card for it) can be driven
                // without actually moving the clock and waiting for a server timestamp.
                val selfSkew = intent.getLongExtra("self_skew_ms", Long.MIN_VALUE)
                if (selfSkew != Long.MIN_VALUE) {
                    target.syncStore.update { it.copy(clockSkewMs = selfSkew) }
                }
                // Emergency-release hooks (see PanicProtocol). `--ei panic_self N` puts THIS
                // device N checkpoints into a request, with the gates satisfied (fresh channel
                // proof, a server clock, a parent new enough), so the child screens and the
                // hourly checkpoint can be driven without waiting a day. `--el panic_due_ago_sec S`
                // back-dates the last checkpoint so the next incoming message lands a notice
                // (or, past the grace, cancels the request).
                val panicSelf = intent.getIntExtra("panic_self", -1)
                if (panicSelf >= 0) {
                    val nowSec = System.currentTimeMillis() / 1000
                    val dueAgo = intent.getLongExtra("panic_due_ago_sec", 0)
                    target.syncStore.update {
                        it.copy(
                            panic = es.makensi.android.walcott.sync.PanicRequest(
                                id = "debug-panic",
                                startedAtSec = nowSec - panicSelf * es.makensi.android.walcott.sync.PanicProtocol.CHECKPOINT_INTERVAL_SEC,
                                lastCheckpointSec = nowSec - dueAgo,
                                checkpoints = panicSelf,
                            ),
                            ntfySinceSec = nowSec,
                            lastChannelOkMs = System.currentTimeMillis(),
                            parentAppVersionCode = es.makensi.android.walcott.BuildConfig.VERSION_CODE,
                        )
                    }
                }
                // `--ez panic_clear true` puts the emergency release back to how it ships: no
                // request, no standing lockout, no alarm, and an hour that is an hour again — a
                // scenario that compressed the clock must not leave it compressed for the next one.
                if (intent.getBooleanExtra("panic_clear", false)) {
                    target.syncStore.update {
                        it.copy(
                            panic = null,
                            panicBlockedUntilSec = 0,
                            panicIntervalSec = es.makensi.android.walcott.sync.PanicProtocol.CHECKPOINT_INTERVAL_SEC,
                        )
                    }
                    es.makensi.android.walcott.sync.PanicAlarm.cancel(context)
                }
                // `--el panic_hour_sec <n>` makes one "hour" of an emergency release last n real
                // seconds on this device. The twelve-hour window is the one rule whose end-to-end
                // test would otherwise take twelve hours, and a rule nobody can afford to exercise
                // is a rule nobody exercises. Debug builds only — this receiver is not in a
                // release APK, and nothing else ever writes that field.
                intent.getLongExtra("panic_hour_sec", 0L).takeIf { it > 0 }?.let { seconds ->
                    target.syncStore.update { it.copy(panicIntervalSec = seconds) }
                    DebugLog.i("WalcottSeed", "an emergency-release hour is now ${seconds}s here")
                }
                // Release hooks (see PanicRelease). `--es pin 4291` sets the family PIN through
                // the real path, so this device carries a genuine hash to verify against — the
                // harness cannot compute one, and a fake would prove nothing about the door.
                intent.getStringExtra("pin")?.let { pin ->
                    target.repository.setPin(pin)
                    DebugLog.i("WalcottSeed", "pin set")
                }
                // `--es release_with_pin 4291`: exactly what the settings screen does when the
                // parent PIN is typed on this phone — the guarded verify (lockout and all), and
                // on success the whole release. The result is logged either way.
                intent.getStringExtra("release_with_pin")?.let { pin ->
                    val result = target.syncManager.verifyPinGuarded(pin)
                    DebugLog.i("WalcottSeed", "release_with_pin: $result")
                    if (result is es.makensi.android.walcott.data.PinResult.Ok) app.releaseDevice()
                }
                // `--ez release_die_before_clear true`: the next release kills this process right
                // before it would give up Device Owner, so a scenario can watch the next start-up
                // finish it. `am force-stop` cannot do this on a Device Owner.
                if (intent.getBooleanExtra("release_die_before_clear", false)) {
                    es.makensi.android.walcott.enforcement.PanicRelease.dieBeforeClearForTest = true
                    DebugLog.i("WalcottSeed", "the next release will die before clearing device owner")
                }
                // `--ez panic_ready true` just satisfies the start gates (channel + parent build),
                // for exercising the child's "Request release" button itself.
                if (intent.getBooleanExtra("panic_ready", false)) {
                    target.syncStore.update {
                        it.copy(
                            ntfySinceSec = System.currentTimeMillis() / 1000,
                            lastChannelOkMs = System.currentTimeMillis(),
                            parentAppVersionCode = es.makensi.android.walcott.BuildConfig.VERSION_CODE,
                        )
                    }
                }
                // Optional: render an installed app's icon and cache it under the fake apps'
                // packages, so the parent app list exercises the remote-icon render path.
                val iconFrom = intent.getStringExtra("child_icon_from")
                if (iconFrom != null && childApps != null) seedIcons(app, childApps, iconFrom)
                DebugLog.i("WalcottSeed", "seeded mode=$mode policy=${policyJson != null} childApps=${childApps != null}")
            } catch (t: Throwable) {
                DebugLog.e("WalcottSeed", "seed failed", t)
            } finally {
                pending.finish()
            }
        }
    }

    /**
     * Writes a fake child snapshot ("childId:Name:pkg|Label,...") into the parent's sync store.
     * Optional extras drive the reliability UI on a single emulator: `--es child_gaps a,b`
     * (failed self-test), `--el child_skew_ms N` (clock tamper), `--es child_update_error e`
     * (e.g. waiting_parent), `--ez child_diag true` (a synthesized health report),
     * `--es child_usage "com.whatsapp=1800,com.roblox=600"` (today's per-app seconds),
     * `--ei child_history_days N` (a ledger of N past days, for the dashboard average),
     * `--ez child_feed true` (a handful of activity-feed entries for the wall),
     * `--ei child_tz_offset_min N` (a child in another timezone, reporting its own day),
     * `--ei child_battery N` + `--ez child_charging true` (what the tracking controls show),
     * `--ei child_live_min N` (a close-tracking session with N minutes left),
     * `--es child_locations "lat,lng;lat,lng"` (a trail for the map, newest first),
     * `--ei child_locations_total N` (the child holds N but only published the trail above),
     * `--es child_drain "normalPct,livePct,lastDrop,lastMinutes"` (what close tracking costs it).
     */
    private suspend fun seedChild(target: es.makensi.android.walcott.FamilyScope, spec: String, intent: Intent) {
        val (childId, name, appsPart) = spec.split(":", limit = 3).let {
            Triple(it.getOrElse(0) { "c1" }, it.getOrElse(1) { "Device" }, it.getOrElse(2) { "" })
        }
        val apps = appsPart.split(",").filter { it.isNotBlank() }.map {
            val (pkg, label) = it.split("=", limit = 2).let { p -> p[0] to p.getOrElse(1) { p[0] } }
            es.makensi.android.walcott.sync.InstalledAppInfo(pkg, label)
        }
        val usage = intent.getStringExtra("child_usage")?.split(",")?.filter { it.isNotBlank() }?.map {
            val (cat, secs) = it.split("=", limit = 2).let { p -> p[0] to (p.getOrNull(1)?.toLongOrNull() ?: 0L) }
            es.makensi.android.walcott.sync.UsageEntry(cat, secs)
        } ?: emptyList()
        // `--ei child_tz_offset_min N`: pretend this child is in another timezone, so its own
        // calendar day differs from the parent's and the dashboard can be checked against a
        // travelling child. Derived independently of ChildStats.localNow — the point is to test
        // that function, not to agree with it.
        val tzOffsetMinutes = intent.getIntExtra("child_tz_offset_min", Int.MIN_VALUE)
            .takeIf { it != Int.MIN_VALUE }
        val today = tzOffsetMinutes?.let {
            java.time.LocalDateTime
                .ofInstant(java.time.Instant.now(), java.time.ZoneOffset.ofTotalSeconds(it * 60))
                .toLocalDate().toEpochDay()
        } ?: java.time.LocalDate.now().toEpochDay()
        val snapshot = es.makensi.android.walcott.sync.ChildSnapshot(
            tzOffsetMinutes = tzOffsetMinutes,
            deviceId = "dev-$childId",
            displayName = name,
            version = System.currentTimeMillis(),
            epochDay = today,
            childId = childId,
            apps = apps,
            usage = usage,
            batteryPercent = intent.getIntExtra("child_battery", -1),
            // `--ez child_charging true`, and `--ei child_live_min N` for a close-tracking
            // session with N minutes left: the two halves of what the location card and the
            // quick-actions sheet show about tracking, neither of which a single emulator can
            // produce on its own.
            charging = intent.getBooleanExtra("child_charging", false),
            // `--es child_locations "lat,lng;lat,lng"`, NEWEST first — the first pair is stamped
            // now and each one after it a minute earlier, so a path written in walking order
            // comes out reversed on the map. A trail for the map, which is otherwise the one
            // parent screen a single emulator cannot show anything on.
            // Re-seeding with a further point is how the camera's behaviour while a session runs
            // gets looked at without a second phone walking down a street.
            locations = intent.getStringExtra("child_locations")
                ?.split(";")?.filter { it.isNotBlank() }
                ?.mapIndexed { index, pair ->
                    val (lat, lng) = pair.split(",", limit = 2)
                        .let { it[0].trim().toDouble() to it.getOrElse(1) { "0" }.trim().toDouble() }
                    es.makensi.android.walcott.sync.LocationPoint(
                        lat = lat,
                        lng = lng,
                        epochMs = System.currentTimeMillis() - (index * 60_000L),
                        accuracyM = 12f,
                    )
                }?.sortedBy { it.epochMs } ?: emptyList(),
            // `--ei child_locations_total N`: what the child says it actually HOLDS, when a
            // squeezed check-in published fewer than that. Drives the timeline's "84 of 171"
            // line, which is otherwise unreachable on one emulator - the seeded trail always
            // arrives whole, so the count and the total always agree.
            locationsTotal = intent.getIntExtra("child_locations_total", 0),
            // `--es child_drain "normalPct,livePct,lastDrop,lastMinutes"`: what this fake child
            // claims close tracking costs it. Real figures take fifteen days and a few sessions
            // to accumulate, which is not a thing a screenshot can wait for.
            batteryDrain = intent.getStringExtra("child_drain")?.split(",")?.let { parts ->
                es.makensi.android.walcott.sync.BatteryDrain.Summary(
                    normalPct = parts.getOrNull(0)?.trim()?.toFloatOrNull() ?: -1f,
                    normalMinutes = 15 * 8 * 60,
                    livePct = parts.getOrNull(1)?.trim()?.toFloatOrNull() ?: -1f,
                    liveSessions = 3,
                    lastDrop = parts.getOrNull(2)?.trim()?.toIntOrNull() ?: 0,
                    lastMinutes = parts.getOrNull(3)?.trim()?.toIntOrNull() ?: 0,
                )
            },
            liveTrackingUntilMs = intent.getIntExtra("child_live_min", 0)
                .takeIf { it > 0 }
                ?.let { System.currentTimeMillis() + it * 60_000L } ?: 0L,
            enforcementGaps = intent.getStringExtra("child_gaps")?.split(",")?.filter { it.isNotBlank() }
                ?: emptyList(),
            clockSkewMs = intent.getLongExtra("child_skew_ms", 0),
            // `--ez child_lost true`: this fake child reports it is in lost mode, so the parent's
            // "Find this phone" card can be seen in its locked-down state on one emulator.
            lostMode = intent.getBooleanExtra("child_lost", false),
            // `--es child_gasp battery|shutdown`: a last word, so the map, home row and card can
            // be seen saying where a phone was when it went quiet without waiting for one to die.
            lastGasp = intent.getStringExtra("child_gasp")?.let { kind ->
                val saidAt = System.currentTimeMillis() - 20 * 60_000L
                es.makensi.android.walcott.sync.LastGasp(
                    kind = kind,
                    atMs = saidAt,
                    // The first of the seeded coordinates, so the word's position and the trail's
                    // head are the same place — which is what a real one would be.
                    fix = intent.getStringExtra("child_locations")?.substringBefore(";")?.split(",")
                        ?.takeIf { it.size == 2 }
                        ?.let {
                            es.makensi.android.walcott.sync.LocationPoint(
                                lat = it[0].trim().toDouble(),
                                lng = it[1].trim().toDouble(),
                                epochMs = saidAt,
                                accuracyM = 14f,
                            )
                        },
                    batteryPercent = if (kind == es.makensi.android.walcott.sync.LastGasp.KIND_BATTERY) 3 else -1,
                )
            },
            updateError = intent.getStringExtra("child_update_error") ?: "",
            // `--ei child_app_version N`: report an app build for this fake child (N below the
            // parent's own drives the "outdated" chip and the Update-now emphasis).
            appVersionCode = intent.getIntExtra("child_app_version", 0),
            appVersionName = if (intent.getIntExtra("child_app_version", 0) > 0) "seeded" else "",
            // `--el child_applied_version N`: the policy version this fake child claims to run
            // (N >= 1 but below the parent's own drives the "updating rules" chip).
            appliedPolicyVersion = intent.getLongExtra("child_applied_version", 0),
            // `--es child_ask "install:pkg:Label"` (or "app:text" / "other:text"): one pending
            // ask from this fake child, so the parent's request cards can be driven locally.
            asks = intent.getStringExtra("child_ask")?.let { spec ->
                val parts = spec.split(":", limit = 3)
                val kind = parts.getOrElse(0) { "other" }
                listOf(
                    es.makensi.android.walcott.sync.ChildRequest(
                        requestId = "debug-ask-${spec.hashCode()}",
                        kind = kind,
                        text = parts.getOrElse(2) { parts.getOrElse(1) { "" } },
                        pkg = if (kind == es.makensi.android.walcott.sync.ChildRequest.KIND_INSTALL) parts.getOrElse(1) { "" } else "",
                        createdAtEpochMs = System.currentTimeMillis(),
                    ),
                )
            } ?: emptyList(),
            // `--es child_request "pkg:Label:minutes:reason"`: one pending extra-time request
            // from this fake child, so the parent's request card — the counter-offer chips and
            // the "already X today" line — can be driven on a single emulator. Pair it with
            // `--es child_usage "pkg=SECONDS"` to give that line something to report.
            requests = intent.getStringExtra("child_request")?.let { spec ->
                val parts = spec.split(":", limit = 4)
                listOf(
                    es.makensi.android.walcott.sync.ExtraTimeRequest(
                        requestId = "debug-req-${spec.hashCode()}",
                        categoryId = parts.getOrElse(0) { es.makensi.android.walcott.rules.ExtraTime.ALL_APPS },
                        minutes = parts.getOrElse(2) { "" }.toIntOrNull() ?: 30,
                        reason = parts.getOrElse(3) { "" },
                        createdAtEpochMs = System.currentTimeMillis(),
                        targetLabel = parts.getOrElse(1) { "" },
                    ),
                )
            } ?: emptyList(),
            // `--es child_setup_unmet "usage_access,notifications"`: what this fake child says
            // its enrollment never granted, so the parent's "that phone isn't ready" card, chip
            // and checklist step can be driven without a second device to leave half-configured.
            setupUnmet = intent.getStringExtra("child_setup_unmet")?.split(",")?.filter { it.isNotBlank() }
                ?: emptyList(),
            // `--ei child_panic N`: this fake child is N checkpoints into an emergency release,
            // so the parent's alert card, home banner and refusal can be driven on one emulator.
            panic = intent.getIntExtra("child_panic", -1).takeIf { it >= 0 }?.let { checkpoints ->
                val nowSec = System.currentTimeMillis() / 1000
                es.makensi.android.walcott.sync.PanicRequest(
                    id = "debug-panic",
                    startedAtSec = nowSec - checkpoints * es.makensi.android.walcott.sync.PanicProtocol.CHECKPOINT_INTERVAL_SEC,
                    lastCheckpointSec = nowSec,
                    checkpoints = checkpoints,
                )
            },
        )
        target.syncStore.update { s ->
            s.copy(
                children = s.children.filterNot { it.deviceId == snapshot.deviceId } + snapshot,
                lastSeen = s.lastSeen + (snapshot.deviceId to System.currentTimeMillis()),
            )
        }
        val historyDays = intent.getIntExtra("child_history_days", 0)
        if (historyDays > 0) {
            // Route through the real merge so the seeded ledger is exactly what snapshots build.
            // Spread over the apps this fake child reports, so the per-app ledger the report
            // reads has something app-shaped in it rather than one synthetic package.
            val packages = apps.map { it.packageName }.ifEmpty { listOf("com.seeded.app") }
            val history = (1..historyDays).map { d ->
                es.makensi.android.walcott.sync.DayUsage(
                    today - d,
                    packages.mapIndexed { i, pkg ->
                        es.makensi.android.walcott.sync.UsageEntry(pkg, 5400L / (i + 1) + (d % 5) * 900L)
                    },
                )
            }
            val key = es.makensi.android.walcott.sync.UsageLedger.keyOf(childId, snapshot.deviceId)
            target.syncStore.update { s ->
                s.copy(
                    usageHistory = s.usageHistory + (
                        key to es.makensi.android.walcott.sync.UsageLedger.merge(
                            s.usageHistory[key].orEmpty(), history, today, usage.sumOf { it.seconds },
                        )
                        ),
                    usageByApp = s.usageByApp + (
                        key to es.makensi.android.walcott.sync.UsageLedger.mergeByApp(
                            s.usageByApp[key].orEmpty(), history, today, usage,
                        )
                        ),
                )
            }
        }
        // `--es child_domains "com.game=Game=a.com,b.com"`: a domain selection from this fake
        // child, folded in through the real DomainInbox so the parent's card, review screen and
        // rule creation can be driven on one emulator. `--ez child_domains_partial true` holds the
        // last slice back, which is how the "not actionable yet" case is checked.
        intent.getStringExtra("child_domains")?.let { spec ->
            val parts = spec.split("=", limit = 3)
            val pkg = parts.getOrElse(0) { "com.example" }
            val label = parts.getOrElse(1) { pkg }
            val domains = parts.getOrElse(2) { "" }.split(",").filter { it.isNotBlank() }
            val slices = es.makensi.android.walcott.sync.DomainDelivery.chunk("debug-batch", pkg, label, domains)
            val delivered = if (intent.getBooleanExtra("child_domains_partial", false)) {
                slices.dropLast(1)
            } else {
                slices
            }
            target.syncStore.update { s ->
                s.copy(
                    domainInbox = es.makensi.android.walcott.sync.DomainInbox.merge(
                        inbox = s.domainInbox,
                        incoming = delivered,
                        deviceId = snapshot.deviceId,
                        childId = childId,
                        childName = name,
                        handled = s.domainsHandled,
                        nowMs = System.currentTimeMillis(),
                    ),
                    domainAcks = es.makensi.android.walcott.sync.DomainInbox.withAcks(s.domainAcks, delivered),
                )
            }
        }
        if (intent.getBooleanExtra("child_feed", false)) {
            val now = System.currentTimeMillis()
            fun entry(type: String, agoMs: Long, detail: String = "", count: Int = 0) = es.makensi.android.walcott.sync.ParentEvent(
                id = java.util.UUID.randomUUID().toString(),
                atMs = now - agoMs, type = type, childId = childId, childName = name,
                detail = detail, count = count,
            )
            val feed = listOf(
                entry(es.makensi.android.walcott.sync.ParentEvent.TYPE_BEDTIME, 11 * 3_600_000L),
                entry(es.makensi.android.walcott.sync.ParentEvent.TYPE_APP_TIME_OUT, 4 * 3_600_000L, detail = "Roblox"),
                entry(es.makensi.android.walcott.sync.ParentEvent.TYPE_SCREEN_FREE, 3 * 3_600_000L),
                entry(es.makensi.android.walcott.sync.ParentEvent.TYPE_BONUS, 3 * 24 * 3_600_000L, count = 15),
                entry(es.makensi.android.walcott.sync.ParentEvent.TYPE_ENFORCEMENT_GAP, 26 * 3_600_000L, count = 2),
                entry(es.makensi.android.walcott.sync.ParentEvent.TYPE_ENFORCEMENT_GAP_CLEARED, 25 * 3_600_000L),
                entry(es.makensi.android.walcott.sync.ParentEvent.TYPE_NEW_APP, 2 * 3_600_000L, detail = "Instagram"),
                entry(es.makensi.android.walcott.sync.ParentEvent.TYPE_TIME_REQUEST, 20 * 60_000L, count = 30),
            )
            target.syncStore.update { s -> feed.fold(s) { acc, e -> acc.plusEvent(e) } }
        }
        // `--ei child_block_days N`: N days of synthetic block statistics for this fake child,
        // folded in through the real ledger so what the screen renders is what a year of
        // reports would actually leave behind — archive included, once N passes the window.
        val blockDays = intent.getIntExtra("child_block_days", 0)
        if (blockDays > 0) {
            val domains = listOf(
                "doubleclick.net", "google-analytics.com", "pornhub.com", "bet365.com",
                "app-measurement.com", "criteo.com", "adnxs.com", "taboola.com",
            )
            val apps = apps.map { it.packageName }.ifEmpty { listOf("com.seeded.app") }
            var ledger = es.makensi.android.walcott.sync.BlockLedger.Ledger()
            for (back in (blockDays - 1) downTo 0) {
                val day = today - back
                val scale = (back % 7) + 1
                ledger = es.makensi.android.walcott.sync.BlockLedger.merge(
                    ledger,
                    es.makensi.android.walcott.sync.BlockReport(
                        epochDay = day,
                        netToday = (domains.size * 13L * scale),
                        ruleToday = (apps.size * 1L * scale),
                        domains = domains.mapIndexed { i, d ->
                            es.makensi.android.walcott.sync.BlockCount(d, 13L * scale * (domains.size - i) / domains.size)
                        },
                        netApps = apps.mapIndexed { i, p ->
                            es.makensi.android.walcott.sync.BlockCount(p, 11L * scale * (apps.size - i) / apps.size)
                        },
                        ruleApps = apps.take(3).map { es.makensi.android.walcott.sync.BlockCount(it, scale.toLong()) } +
                            es.makensi.android.walcott.sync.BlockCount(es.makensi.android.walcott.data.BlockKinds.DEVICE_BEDTIME, 1),
                    ),
                    todayEpochDay = day,
                )
            }
            val key = es.makensi.android.walcott.sync.UsageLedger.keyOf(childId, snapshot.deviceId)
            target.syncStore.update { s -> s.copy(blockLedgers = s.blockLedgers + (key to ledger)) }
            DebugLog.i("WalcottSeed", "seeded $blockDays days of block stats for $childId")
        }
        if (intent.getBooleanExtra("child_diag", false)) {
            val report = es.makensi.android.walcott.sync.DiagPayload(
                deviceId = snapshot.deviceId,
                atMs = System.currentTimeMillis(),
                enforcement = es.makensi.android.walcott.sync.EnforcementStatus.DEVICE_OWNER,
                deviceOwner = true,
                usageAccess = false,
                gpsOn = true,
                networkLocationOn = false,
                locationPermission = true,
                batteryPercent = 37,
                charging = false,
                updateError = snapshot.updateError,
                suspendFailures = snapshot.enforcementGaps,
                appVersionCode = es.makensi.android.walcott.BuildConfig.VERSION_CODE,
                appVersionName = es.makensi.android.walcott.BuildConfig.VERSION_NAME,
                logLines = DebugLog.tail(20).ifEmpty { listOf("(empty log)") },
            )
            // `--ei child_diag_copies N`: file the SAME report N times into the history, which is
            // what a replayed DIAG message used to do to a parent (see applyDiagPayload).
            val copies = intent.getIntExtra("child_diag_copies", 0)
            if (copies > 0) {
                val filed = List(copies) { es.makensi.android.walcott.sync.StoredDiag(report, es.makensi.android.walcott.BuildConfig.VERSION_CODE) }
                target.syncStore.update {
                    it.copy(diagHistory = it.diagHistory + (snapshot.deviceId to filed))
                }
            } else {
                target.syncStore.update { it.copy(diagReports = it.diagReports + (snapshot.deviceId to report)) }
            }
        }
    }

    /** Caches [iconFrom]'s (an installed app) icon under each fake app's package, for the remote-render path. */
    private fun seedIcons(app: WalcottApplication, spec: String, iconFrom: String) {
        val pkgs = spec.substringAfter(":", "").substringAfter(":", "")
            .split(",").filter { it.isNotBlank() }.map { it.substringBefore("=") }
        val drawable = runCatching { app.packageManager.getApplicationIcon(iconFrom) }.getOrNull() ?: return
        val bytes = es.makensi.android.walcott.sync.IconStore.encode(drawable)
            ?.let { es.makensi.android.walcott.sync.IconStore.decodeBase64(it) } ?: return
        val store = es.makensi.android.walcott.sync.IconStore(app)
        pkgs.forEach { store.store(it, bytes) }
        DebugLog.i("WalcottSeed", "seeded ${pkgs.size} icons from $iconFrom")
    }
}
