# workstation-connect-android: agent notes

Fork of KDE Connect Android (GPL) = phone side of workstation-connect: own home screen, auto hotspot (Bluetooth RFCOMM control link + Shizuku tethering), trackpad, Tailscale address swap, updater, log upload. KDE Connect stays the engine (pairing, encryption, notifications, clipboard, files).
`WORKSTATION-CONNECT.md` = per-feature reference (layout + every upstream hook, link, Battery Saver, Tailscale, clipboard, pairing, upstream merges, updates + publish, emulator test, screen session, Bluetooth release + takeover, log upload): read the matching section before changing a feature. `README.md` is upstream's: don't edit.
Link protocol: single source in the laptop repo README (Rutger505/workstation-connect, `~/Source/workstation-connect`, section "How it works", "Protocol vN"). Laptop side of every contract: `laptop/src/proto.rs`, `screenwire.rs`, `logs.rs`/`sigv4.rs`.

## Commands

```bash
export ANDROID_HOME=~/.local/share/android-sdk JAVA_HOME=/usr/lib/jvm/java-17-openjdk   # local.properties: sdk.dir=$ANDROID_HOME
./gradlew -q assembleDebug          # build/outputs/apk/debug/kdeconnect-android-debug.apk (the shipped build)
./gradlew -q testDebugUnitTest --tests 'com.rutger.workstationconnect.*'                  # our JVM tests
./gradlew -q testDebugUnitTest --tests 'com.rutger.workstationconnect.TailscaleLogicTest' # one class (or .method)
./gradlew -q lintDebug              # abortOnError off; CI (.gitlab-ci.yml, upstream's) runs assembleDebug lintDebug testDebugUnitTest
workstation-connect/upstream-check  # merged vs latest upstream tag + new upstream log calls, exit 1 = behind
DRY_RUN=1 workstation-connect/publish build/outputs/apk/debug/kdeconnect-android-debug.apk   # its checks; CI does the real one
```

- Single-module project (root `build.gradle.kts` is the app): no `:app:` prefix.
- Version needs full git history (no shallow clone): `v<n>`, n = first-parent commits since `wsVersionBase` (`workstation-connect.gradle`), versionCode 10000 + n. Never move the base or lower the offset.

## Map

All ours under `workstation-connect/` (`java/com/rutger/workstationconnect/` = `.` below), wired into upstream's source sets by `workstation-connect.gradle`.
- `WorkstationConnect.kt`: `init` = single entry from upstream `KdeConnect.kt` (starts AppLog, LogUpload, Tether, Clipboard, LinkService, Updater, Diag, Pairing; forces KDE Bluetooth on + MPRIS keep-watching off); `isHelperProcess`; prefs (link on/off, chosen laptop); `BootReceiver` (boot, MY_PACKAGE_REPLACED).
- `PrefsMigration.kt` (+ `PrefsMigrationLogic`), TRANSITIONAL: prefs, log file and worker stored under the old name `wsconnect`; runs first in `WorkstationConnect.init`.
- `LinkService.kt`: foreground service, RFCOMM server (multi-client, reader thread + writer per socket), `command()` dispatch, `stateBytes()`/`pushState()`, battery/signal, Shizuku warning 7702, owns `BatterySaver`, 3 min gone timeout.
- `Proto.kt`: wire constants, `VERSION`, `screenReply`, `btReleaseReply`, log helpers. `StatusNotification.kt`: the one ongoing notification (ID 1, shared with upstream's `BackgroundService`).
- `Tether.kt`: binds the Shizuku UserService (`processNameSuffix("tether")`), hotspot on/off + wanted/error state, tether broadcast, `shell()`, `pullHelperLog`, update save/restore. `Tether.helper` = the `ITetherControl` for other features.
- `TetherControlService.kt`: helper side (shell uid): reflective `TetheringManager`, shell, clip watch, scrcpy spike, screen session, `btRelease` (AIDL 12, reflective `BluetoothDevice.disconnect`), `btConnect` (AIDL 13). AIDL in `aidl/…/ITetherControl.aidl` (+ `IClipWatchCallback`, `IScreenCallback`; explicit transaction numbers).
- `BatterySaver.kt` (+ `BatterySaverLogic`): EBS warnings 7703. `Tailscale.kt` (+ `TailscaleLogic`): own VPN IPv4 + paused flag, laptops' IPs (cmd 6) into LanLinkProvider, warning 7704.
- `Links.kt`: reflection on `Device.links`/`LanLink.socket`, `dropLaptopLan` (cmd 3). `Diag.kt`: per-device + notification-filter debug lines (mirrors `NotificationsPlugin.sendNotification`). `NotificationTrace.kt`: id + result of every notification sent (twin: laptop `notif_trace.rs`). `Pairing.kt` (+ `PairingLogic`): pairing callbacks, add-by-IP.
- Clipboard: `Clipboard.kt` (history, auto-sync setup), `ClipWatch.kt` (logcat trigger in helper or in-app), `ClipFile.kt` (laptop → phone image/file, `ClipFileProvider`), `ClipSend.kt` (phone → laptop images); the last three have a `*Logic` object.
- Logging: `AppLog.kt` + `LogFormat.kt`; `KdeLog.kt` + `KdeLogFilter.kt` (upstream `Log` calls, redirected by `build-logic/…/WsKdeLogFactory.java`); `logs/` `LogUpload` + pure `LogUploadLogic`, `SigV4`.
- `update/`: `Updater` (check, download, PackageInstaller, notification 7705), `UpdateLogic`, `UpdateWorker` (2 h WorkManager), `UpdateReceiver`.
- `screen/ScreenSession.kt` (cmd 7 → helper `screenOpen` → reply 129). `bluetooth/BluetoothRelease.kt` (cmd 8 → helper `btRelease` → reply 130), `bluetooth/BluetoothTakeover.kt` (+ `BluetoothTakeoverLogic`; phone's connect fails → frame 131 → cmd 9 → helper `btConnect`). `scrcpy/`: helper side `ScreenHost` (listener, auth, relay), `ScreenWire` (pure crypto/framing), `ServerProcess`; spike-only `ScrcpyProbe`/`ScrcpyServer`/`ScrcpySpike`; `assets/scrcpy-server.jar` (v5.0.1 = `ScrcpyProbe.VERSION`).
- `ui/`: Compose `HomeActivity` (launcher), `LogActivity` (log view, upload, Test buttons), `NotificationFilterActivity`, `ClipboardActivity`; View-based `TrackpadActivity` (+ `SwipeNav`); `HomeRedirect` (upstream MainActivity → us).
- Build: `workstation-connect.gradle` (version, BuildConfig `UPDATE_URL`/`LOGS_*`, rebrand overlay, manifest strips, source sets); `build-logic/` (included build, `workstation-connect.kdelog` plugin applied in `build.gradle.kts`). `res/xml/` FileProvider paths. Scripts `publish`, `upstream-check`, `upstream-log-calls`.
- Tests: `workstation-connect/test/` (same packages). Upstream hooks: list in WORKSTATION-CONNECT.md "Layout"; grep `workstation-connect` in `src/main/java` + `AndroidManifest.xml` (our block at the end).

## Data flow

- Start: upstream `KdeConnect.onCreate` → helper process? stop : `WorkstationConnect.init`. Helper process = `TetherControlService` only.
- Laptop → phone: RFCOMM frame → `LinkService` reader → `command()` → `Tether.on/off` | `Links.dropLaptopLan` | `Tailscale.laptopSent` | `ScreenSession.request` | `BluetoothRelease.request` | `BluetoothTakeover.reply`.
- Phone → laptop: any state change (Tether listener, battery, signal, Tailscale) → `pushState()` → 8-byte state frame to every client when it differs; also on accept and as ping reply.
- Hotspot: `Tether.on` → worker → `ITetherControl.startHotspot` (helper, shell uid) → `TETHER_STATE_CHANGED` broadcast → `Tether.hotspotOn` → listeners → state frame.
- Helper logs: helper buffers lines → app calls `takeLog` after every call / on `onLog` callbacks → AppLog tag `helper`.
- Logs: `AppLog` → memory + `files/workstation-connect.log` + logcat `wsc.<tag>` → `LogUpload.trigger(reason)` → SigV4 PUT to bucket `workstation-connect-logs/phone/…`.
- Clipboard: KDE Connect's `ClipboardListener`/`ClipboardPlugin` hooks call into `Clipboard`/`ClipWatch`/`ClipFile`/`ClipSend`; the KDE Connect protocol itself stays upstream's.

## Recipes

- **Protocol command/field**: laptop README first → `Proto.kt` (constant, `cmdName`/`stateString`, bump `VERSION`) → `LinkService.command()` arm or `stateBytes()` → laptop `proto.rs` in the same go (separate repo, merge both). Never reuse retired cmds 2/4 or flag 2; typed phone → laptop frames have bit 128 set. Test: pure encoder test like `ProtoScreenReplyTest`.
- **Shizuku helper capability**: AIDL method with the next free transaction number → `TetherControlService` impl (log via AppLog, results as "OK …"/"FAIL …" strings) → app side through `Tether.helper`, `Tether.pullHelperLog()` after the call → no-helper path (helper is gone until wireless debugging after every reboot). Callbacks: new oneway AIDL interface with `onLog`.
- **Upstream hook** (clipboard, LAN, notifications): smallest possible call into our code in the upstream file, marked `// workstation-connect`, logic in our file → add the file + what it does to WORKSTATION-CONNECT.md "Layout". Reflection/mirrored logic instead of a hook → also its recheck note there.
- **Warning notification**: next free ID (1 status, 7702 Shizuku, 7703 BatterySaver, 7704 Tailscale, 7705 Updater: keep the list in `Updater.kt` current), channel `highpriority`, not ongoing (so NotificationsPlugin forwards it to the laptop), alert once per step, clear on recovery; thresholds/decisions in a `*Logic` with tests.
- **New feature in general**: Android glue in `Foo.kt`, decisions in pure `FooLogic` (JVM test in `test/`), started from `WorkstationConnect.init` or `LinkService`, AppLog tag, WORKSTATION-CONNECT.md section, issue number `(#N)` in commit subjects.
- **Trackpad gesture/button**: `TrackpadActivity` (+ pure helper like `SwipeNav`, tested with synthetic events in `SwipeNavTest`); input goes out as upstream mousepad packets (`specialKey` from `KeyListenerView.SpecialKeysMap`).
- **Upstream merge**: branch `upstream-vX.Y.Z`, `git merge vX.Y.Z`, conflicts only in hooked files (modify/delete on dropped receivers: `git rm` again) → recheck `KeyListenerView` routing, `mpris_keepwatching_key`, mirrored `sendNotification`, new upstream `Log` calls (listed by `upstream-check` before the merge) for `KdeLogFilter` → build + tests → PR, merge (never squash).
- **Release**: merge to main + push; CI releases it (WORKSTATION-CONNECT.md "Updates"). A new build input outside the listed paths → add it to `.github/workflows/release.yml`.

## Rules

- **Git**: no PRs, never commit on `main` itself: branch in a worktree `../workstation-connect-android-<name>`, commit there, then in the main checkout `git pull --ff-only && git merge --no-ff <branch> && git push`. Exception: upstream merges in a branch `upstream-vX.Y.Z` + PR. Remote `upstream` = invent.kde.org.
- Our code only in `workstation-connect/` + the marked upstream hooks listed in WORKSTATION-CONNECT.md. Keep own changes in few separate files/commits so upstream merges stay cheap.
- Never edit upstream strings: "Workstation Connect" rebrand happens at build time in `workstation-connect.gradle`. apply-from scripts can't see AGP classes: load them reflectively; classes implementing AGP API go in `workstation-connect/build-logic` (Gradle 9 rejects them from other classloaders).
- Unwanted upstream code (mouse/keyboard receivers): delete, never exclude; KSP's plugin index ignores source-set excludes.
- App id `com.rutger.workstationconnect` (was `com.rutger.wsconnect`: different app to Android), version `v<n>`, ship the **debug** build (upstream `debug.keystore`, so updates install over each other). Build of a dirty tree = `-dirty`, `WORKSTATION_CONNECT_UPDATE_URL` = `-local`: publish refuses both.
- **Every push to main that changes the app is a release and an update on Rutger's phone**: merge only checked builds, then check that the release run is green.
- Logs key never in git (public repo): read at build time from `~/.config/workstation-connect-logs/env`.
- **Logging**: every change ships with AppLog lines (`AppLog.tag(...)`, never `android.util.Log` in our code): state changes/lifecycle `i`, decisions/skips + frames `d`, failures `w`/`e` with context + throwable (no silent `runCatching`), changes not repeats in loops. Every `w`/`e` of ours uploads the log (limited), every `i` makes the periodic upload run: routine lines are `d`. Never secrets or content (clipboard/notification text, keys, signed URLs).
- **Contracts with the laptop repo** change together: protocol (README + `proto.rs` + `Proto.kt`), screen wire format (README test vector + `screenwire.rs` + `ScreenWire.kt`), log upload (`logs.rs`/`sigv4.rs` + `logs/`), notification id + log lines (`notif_trace.rs` + `NotificationTrace.kt`).
- **Docs**: behaviour or hook change → WORKSTATION-CONNECT.md section. Moving/renaming a file, class, AIDL method or notification ID → update the Map/Recipes here in the same change.
- UI text in our screens is Dutch (hardcoded in Compose); code, docs, commits English. Name: always `workstation-connect`, never `wsconnect` (also in code and prefs; left only in `PrefsMigration.kt`).

## Testing

- JVM tests only for pure `*Logic`/`ScreenWire`/`SigV4`; Android glue is checked on a device. Upstream's `src/test` stubs `android.util.Log` and `SystemClock`.
- Emulator, as `adb root`: `am start` of non-exported screens, fake tethering via `am broadcast -a android.net.conn.TETHER_STATE_CHANGED --esal tetherArray wlan1` (`rndis0` = idle). Update test: WORKSTATION-CONNECT.md "Updates".
- No Bluetooth link, Shizuku or real hotspot on the emulator: hardware flows (laptop link, hotspot, trackpad) are Rutger's. Check uploaded logs (`mcli ls/cat rcdn/workstation-connect-logs/phone/…`) before asking him.
- adb can't do multi-finger: 3-finger test by writing the pref, swipe via `SwipeNavTest`.

## Pitfalls

- Shizuku tethering: run as UserService (shell uid has TETHER_PRIVILEGED); `TetheringManager.startTethering/stopTethering` are @SystemApi → reflection; rebase context onto `com.android.shell` (TetheringService checks package vs uid); try `setExemptFromEntitlementCheck(true)` first. Reference github.com/carlelieser/shizzi: no license, read, don't copy.
- Shizuku UserService process also runs `App.onCreate`: main-process-only init guarded by process name (`WorkstationConnect.isHelperProcess`).
- Shizuku needs a wireless-debugging restart after every phone reboot; wireless debugging only works on Wi-Fi. Reboot on the road = no auto hotspot until some Wi-Fi. `LinkService` warns (7702, 15 s grace) while `Tether.ready` is false.
- Extreme Battery Saver pauses the app and stops the hotspot (even for essential apps); `BatterySaver` warns ahead (7703). It pauses Tailscale too: VPN stays up with a dead address → `Tailscale` reports none + flag, warns (7704). Never suggest essential apps (Rutger's wish).
- Tailscale IP: VPN network LinkProperties only, never interface scans (mobile data rmnet has a carrier CGNAT 100.64/10 address too).
- Android kills background links: foreground service + battery optimization exemption. LinkService start from `Application.onCreate` after an update is refused (background FGS start): `BootReceiver` on MY_PACKAGE_REPLACED restarts it.
- No new `logcat` readers in the app (upstream logs: `KdeLog` redirect): with READ_LOGS each app-uid start needs consent, background = declined + cached 60 s. Only `ClipWatch` fallback runs one.
- Background clipboard reads (Android 10+): READ_CLIPBOARD appop doesn't help; upstream's READ_LOGS trick (granted via Shizuku shell, plus SYSTEM_ALERT_WINDOW), logcat in `ClipWatch`: in the Shizuku helper (shell uid, no consent prompt); without helper in-app, started only in the foreground (consent prompt shown, not auto-declined). Password filter = `ClipDescription.EXTRA_IS_SENSITIVE`.
- Never resend an image/file clip's content URI as text (`ClipSend.isFileClipText`, `setClip` for `ClipFile`): it echoes back on reconnect.
- App uid can't `connectto` shell's abstract sockets (SELinux): scrcpy socket is read/relayed in the helper. scrcpy-server refuses other client versions: jar, `ScrcpyProbe.VERSION` and laptop scrcpy must match.
- Silent update: never use `setAppNotInteractingRequired` (KDE Connect always has traffic) or `setAppNotForegroundRequired` (counts the FGS). Shizuku rebind after MY_PACKAGE_REPLACED untested on a Pixel.
- Play Protect blocks browser-installed APKs with notification-listener/SMS perms (Rutger turned scanning off); `adb install` is the clean route.
- Upstream internals read by reflection (`Device.links`, `LanLink.socket` in `Links.kt`): `UpstreamContractTest`, add new ones there. Mirrored logic (`NotificationsPlugin.sendNotification` in `Diag.kt`): recheck on every upstream merge.
- Trackpad: volume keys = mouse buttons only while it's in the foreground (`dispatchKeyEvent` routes them around `KeyListenerView`, whose `onKeyUp` eats every key but BACK). Sideways: 3-finger tap then swipe = "up" (pref `workstation_connect_trackpad`/`up_edge`, activity portrait-locked). Fast 2-finger swipe right/left = back/forward (`SwipeNav`, Alt+Left/Right specialKey: virtual pointer can't swipe, mousepad has no buttons 8/9); fires once, not again on finger lift.
- Notification IDs collide silently (7703 was reused once): check the list before picking one.
- Phone side verified on Pixel 9 (Android 17, sdk 37): hotspot on ~2.7 s, off <0.5 s.
