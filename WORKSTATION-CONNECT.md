# workstation-connect (Android)

Fork of [KDE Connect Android](https://invent.kde.org/network/kdeconnect-android) (GPL) with
workstation-connect built in: own home screen, auto Wi-Fi hotspot (Bluetooth RFCOMM control link + Shizuku; hotspot is the only tethering, no Bluetooth tethering), trackpad
with volume keys as mouse buttons and a keyboard button (phone keyboard types into the laptop's focused field). KDE Connect stays the engine (pairing, encryption,
notifications, clipboard, files). Laptop side: [Rutger505/workstation-connect](https://github.com/Rutger505/workstation-connect).

## Layout

- `workstation-connect/` all our code: `java/com/rutger/workstationconnect` (Kotlin), `aidl/`, `res/`, `workstation-connect.gradle`,
  `build-logic/` (included Gradle build: plugins that implement AGP API, which apply-from scripts can't see)
- Upstream files touched (keep it to these, marked `workstation-connect`):
  - `build.gradle.kts`: last line applies `workstation-connect/workstation-connect.gradle`; `plugins {}` applies
    `workstation-connect.kdelog` (same classloader as AGP)
  - `settings.gradle.kts`: `pluginManagement` includes `workstation-connect/build-logic`
  - `src/main/AndroidManifest.xml`: launcher moved to `HomeActivity`, one block of our components
  - `src/main/java/org/kde/kdeconnect/KdeConnect.kt`: helper-process guard + `WorkstationConnect.init`
  - `src/main/java/org/kde/kdeconnect/plugins/clipboard/ClipboardListener.kt`: `setText` → `Clipboard.fromLaptop` (history);
    constructor's logcat thread → `ClipWatch.start` (see "Clipboard auto sync"); `setClip` for `ClipFile` (no URI echo);
    `onClipboardChanged` → `ClipSend.fromPhone` (image clips, see "Image/file clipboard")
  - `src/main/java/org/kde/kdeconnect/plugins/clipboard/ClipboardPlugin.kt`: `kdeconnect.clipboard.file` in
    `supportedPacketTypes` + `outgoingPacketTypes` + `onPacketReceived` → `ClipFile.fromLaptop`;
    `sendConnectPacket` skips `ClipSend.isFileClipText` (see "Image/file clipboard")
  - `src/main/java/org/kde/kdeconnect/ui/MainActivity.kt`: `onCreate` → `HomeRedirect.toHome` (notifications/shortcuts land in our UI)
  - `src/main/java/org/kde/kdeconnect/ui/SettingsFragment.kt`: Bluetooth switch removed (always on, forced in `WorkstationConnect.init`)
  - `src/main/java/org/kde/kdeconnect/BackgroundService.kt`: `createForegroundNotification` public, returns via `StatusNotification.decorate`
    (one ongoing notification, ID 1, shared with `LinkService`: title KDE Connect status, text laptop link, upstream's actions)
  - `src/main/java/org/kde/kdeconnect/backends/lan/LanLinkProvider.kt`: `updateCustomDevicesList` adds `Tailscale.laptopAddresses`,
    its pref listener also fires on `Tailscale.PREF_KEY` (see "Tailscale")
  - `src/main/java/org/kde/kdeconnect/plugins/notifications/NotificationsPlugin.kt`: `sendNotification` sends with
    `NotificationTrace.callback` (see "Log upload")
  - `src/main/java/org/kde/kdeconnect/Device.kt`: bug fix, not a hook: `addLink`/`removeLink` agree under one lock on whether the
    send coroutine stays. Before, a link that arrived while the old one was being removed got none: "connected", but nothing
    was sent until the next full disconnect ("Device disconnected, packet … not sent"). Test at the end of `DeviceTest`; drop both once upstream has it
- No hook, but upstream internals read by reflection: `Device.links` (private) in `workstation-connect/.../Links.kt` (link type on Home,
  dropping the laptop's LAN link on `CMD_NET_CHANGED`) and `LanLink.socket` (remote address, add-by-IP). `UpstreamContractTest` is red when an upstream merge breaks one
- No hook, upstream class reused as-is: `KeyListenerView` (trackpad keyboard: IME → mousepad key packets). `TrackpadActivity.dispatchKeyEvent`
  routes volume keys around it (its `onKeyUp` eats every key but BACK); recheck after an upstream merge
- No hook, upstream pref forced: `mpris_keepwatching_key` (MPRIS "continue playing" notification) off in `WorkstationConnect.init`.
  After an upstream merge check the key still exists and MprisPlugin still reads it from the default SharedPreferences
- Bytecode, no source hook: `build-logic` `WsKdeLogFactory` (AGP ASM instrumentation) rewrites `android.util.Log.{v,d,i,w,e,wtf,println}`
  calls in `org.kde.kdeconnect.*` to `KdeLog` (same signatures); see "Log upload"
- Upstream files deleted: laptop→phone mouse/keyboard receivers (`plugins/{mousereceiver,remotekeyboard,remotekeyboardime,inputdevicesreceiver}`,
  `KdeConnectAccessibilityService.kt`, the IME test); `workstation-connect.gradle` strips their manifest services. Unwanted (scrcpy types on the phone);
  deleted, not excluded, because KSP's plugin index ignores source-set excludes
- Rebrand "KDE Connect" → "Workstation Connect" happens at build time in `workstation-connect.gradle` (generated res
  overlay of every upstream string containing it, all locales + merged-manifest label rewrite); never edit upstream strings
- App id `com.rutger.workstationconnect`, we ship the debug build. versionName `v<n>`, n = first-parent commits since
  `wsVersionBase` in `workstation-connect/workstation-connect.gradle` (upstream merge = 1); needs full history (no shallow clone).
  versionCode = 10000 + n, internal only (updater, downgrade check): the offset stays above the old
  commit-count scheme (last ~4971). UI/logs show versionName
  (signed with upstream's `debug.keystore`, so updates install over each other).

## Link (LinkService)

- Wire protocol (v9, classic Bluetooth RFCOMM): single source in the laptop repo README
  ([Protocol v9](https://github.com/Rutger505/workstation-connect#how-it-works)); constants in `workstation-connect/.../Proto.kt`, keep in sync with the laptop's `proto.rs`
- `LinkService` = RFCOMM server (`listenUsingRfcommWithServiceRecord`, secure: bonded + encrypted only); the laptop pages the phone, no advertising
- Multiple clients (laptop + desktop): one reader thread + one writer per socket, an I/O error closes only that client.
  Accept failure while Bluetooth is on → server reopened with backoff (2 s doubling to 60 s)
- Retired commands 2/4: logged + ignored. Last client gone 3 min while wanted → hotspot off

## Extreme Battery Saver (BatterySaver.kt)

- Pixel EBS turns on with Battery Saver: pauses non-essential apps (no notifications, ours hidden) and stops any hotspot,
  even for essential apps. Essential apps: never suggest them, also not for Tailscale (Rutger wants the app paused when the phone is nearly empty)
- `LinkService` owns `BatterySaver`: notification 7703 (channel `highpriority`, not ongoing so NotificationsPlugin forwards it to the
  laptop), each step alerting once while discharging: <= trigger + 1 % asks to charge (title shows the level, updated silently as it
  drops), Battery Saver on. Cleared on charging/level above. New warnings only while the hotspot is wanted/on or a laptop is connected.
  Tap → opens the app (paused: Android offers unpause there). Tailscale installed: text adds that it gets paused too (see "Tailscale")
- Trigger: `Settings.Global` `low_power_trigger_level` (@Readable, no Shizuku) when `automatic_power_save_mode` = 0 (percentage), else 20.
  Decisions in `BatterySaverLogic` (JVM tests)

## Tailscale

- KDE Connect without shared LAN (eduroam client isolation): both sides always on Tailscale, swap IPv4s over the link (`Tailscale.kt`)
- Ours: ConnectivityManager VPN network with an IPv4 in 100.64.0.0/10 in its LinkProperties (`TailscaleLogic.pick`:
  stable order; never interface scans: mobile data rmnet has a carrier CGNAT 100.64/10 address too), re-read (never cached) on VPN
  network callbacks, package (un)suspend broadcasts, Battery Saver change (+15 s) (`LinkService`) + 10 min tick;
  bytes 4-7 of every state frame, change → state frame + `ForceRefreshConnections`
- Paused Tailscale app (`com.tailscale.ipn` suspended: Extreme Battery Saver, Digital Wellbeing): its VPN stays up with the old
  address but is dead → reported as 0.0.0.0 + state flag 32 (v7). Notification 7704 (`highpriority`, not ongoing → forwarded)
  while paused and a laptop Tailscale IP is known: unpause. Never suggest essential apps (also not for Tailscale)
- Laptops': cmd 6 per client, stored by Bluetooth address in pref `workstation_connect_tailscale_laptops` (upstream's default prefs file,
  never upstream's custom device list), 0.0.0.0 = removed, kept across restarts. LanLinkProvider merges them into its custom
  devices: identity sent there, and their packets pass `isAllowedAddress` (100.64/10 isn't private). Change → rebroadcast
- Upstream's `broadcastUdpIdentityPacket(network)` binds to the network that came up: a Wi-Fi bind may not reach 100.x;
  the VPN's own onAvailable and our refreshes (network null, default route = VPN) cover it

## Clipboard auto sync (ClipWatch.kt)

- Upstream's READ_LOGS trick: phone copy → ClipboardService logs a denial for our package → logcat reader opens
  `ClipboardFloatingActivity`. Same logcat filter as upstream, `-T` as epoch (helper's time zone may differ)
- Shizuku helper (`ITetherControl.startClipWatch` + oneway `IClipWatchCallback`): shell uid, no Android 13+ consent
  prompt; logcat restarted with backoff (2 s doubling to 60 s), stops when the app process dies. Started on every helper (re)bind
- No helper (reboot until wireless debugging): in-app logcat, started only in the foreground (consent prompt shown;
  background = auto-declined), keeps running after; exit → restart on the next foreground. Stopped when the helper takes over.
  Triggers within 500 ms = one (handover)

## Image/file clipboard (ClipFile.kt, ClipSend.kt)

- kdeconnectd sends a copied image as `kdeconnect.clipboard.file` (body only `filename`, `<ms>.PNG`; PNG payload),
  a copied file the same way with its real name; only if the phone lists the type in `incomingCapabilities`
- Payload (cap 50 MB, kdeconnectd's default) → `cache/clipboard/<ms>/<name>` → clip with a `ClipFileProvider`
  content URI (`${applicationId}.clipboard`); newest 5 kept. Not in the text history
- Phone → laptop images (ClipSend.kt, #10): URI-only non-text clip, via `onClipboardChanged` (foreground listener and
  ClipWatch reads alike) → same packet (`filename` `<ms>.<ext>`, image payload); kdeconnectd (`receivePacket`) saves it
  in a temp dir, puts the file URL on its clipboard. PNG/JPEG/GIF/WebP/BMP/HEIC/HEIF/AVIF only, cap 128 MB (16 MB over Bluetooth), same photo copied again = sent again (clip timestamp), sensitive +
  own `ClipFileProvider` clips skipped; copied to `cache/clipboard-out/` first (exact size, deleted after send).
  Other file clips: skipped, never sent as URI text

## Pairing (Home)

- `Pairing.kt`: a `PairingCallback` on every device (logs outcome, last failure shown 1 min under the device).
  Pending request: "Wacht op laptop… (nog N s)" + Annuleren / Opnieuw vragen (re-sends pair; a laptop that already
  accepted re-prompts). Upstream's `PairingHandler` times out after 30 s → back to Koppelen
- No laptop visible: IP field. Adds the host to upstream's custom device list (pref `device_list_preference`, same
  as CustomDevicesActivity; LanLinkProvider watches it), refreshes discovery (again every 10 s), requests pairing
  once a reachable device has a LAN link to that address, gives up after 30 s
- Ontkoppelen (laptop card, also per other paired device, with confirmation): `Pairing.unpair` → upstream
  `Device.unpair` (sends `pair: false` if reachable so kdeconnectd drops it too, removes the trusted certificate,
  forgets the device once unreachable). Laptop unreachable: its next packet gets a `pair: false` back (upstream `Device.onPacketReceived`)

## Upstream updates

`main` = last merged upstream release tag + our commits. `workstation-connect/upstream-check` prints the
merged and latest upstream tags (exit 1 when behind) and, when behind, the log calls the update adds or changes
(`upstream-log-calls <from> <to>`): they all end up in the log upload, so one that prints private content needs a `KdeLogFilter` rule in the merge. Update:

```sh
git fetch upstream --tags
git switch -c upstream-vX.Y.Z
git merge vX.Y.Z            # conflicts only in the hooked files above; modify/delete on the dropped receivers: git rm them again
./gradlew assembleDebug
```

## Build

```sh
export ANDROID_HOME=~/.local/share/android-sdk JAVA_HOME=/usr/lib/jvm/java-17-openjdk
echo "sdk.dir=$ANDROID_HOME" > local.properties
./gradlew assembleDebug    # build/outputs/apk/debug/kdeconnect-android-debug.apk
```

## Updates

- `workstation-connect/java/.../update/Updater.kt`: checks `update.json` at app start, on every Home resume (skipped while one runs or <15 s after the last;
  header shows `v<n> · controleren…/nieuwste versie/v<m> beschikbaar/controle mislukt`), on Home pull-to-refresh or a tap on that
  version line (no throttle, waits for a running check; also refreshes connections, spinner until done, max 10 s),
  every 2 h via WorkManager (also with the link off; any network incl. mobile data); downloads, verifies sha256 and installs right away via a PackageInstaller
  session: no waiting for tethering, the app being on screen or install constraints (Rutger's wish). Base URL:
  `BuildConfig.UPDATE_URL` = `https://github.com/Rutger505/workstation-connect-android/releases/latest/download/`,
  `WORKSTATION_CONNECT_UPDATE_URL=<url>` at build time overrides it (adds `-local` to versionName). Uncommitted changes add `-dirty`.
- Silent = self-update (`UPDATE_PACKAGES_WITHOUT_USER_ACTION` + `USER_ACTION_NOT_REQUIRED`), also right after an
  adb/browser install, as long as "install unknown apps" is granted. Otherwise: Home card + notification, tap.
  A failed silent install of a version is retried after 1 h. Repeated checks log only new errors (every
  info/warn/error line makes the periodic log upload run; "up to date" and repeats are debug).
- **Hotspot across the update** (the install kills the process): before the commit `Tether.saveForUpdate` stores
  "wanted" with a timestamp (prefs `workstation-connect-tether`), then the log is uploaded (reason `update`). The new process
  (`WorkstationConnect.init`, also `BootReceiver` on MY_PACKAGE_REPLACED, idempotent) calls `Tether.restoreAfterUpdate`:
  wanted again right away (laptop sees FLAG_WANTED), hotspot on once the Shizuku helper binds; ignored when older
  than 5 min, gives up after 5 min without helper. No laptop reconnecting within 3 min → off (`armGoneTimeout`).
  Install failed/needs a tap → flag cleared.
- After an update `BootReceiver` (MY_PACKAGE_REPLACED) restarts LinkService: the start from `Application.onCreate`
  is refused there (background FGS start), the broadcast is exempt. Shizuku helper rebinds via `Tether.init`.
- Release: every push to main that changes the app (paths in `.github/workflows/release.yml`; not docs, tests or scripts) runs the
  unit tests, builds the debug APK and runs `workstation-connect/publish`: GitHub release `v<n>` with `workstation-connect.apk` +
  `update.json`. A newer push cancels a running build, a red one publishes nothing. By hand: `gh workflow run release.yml`.
  Log upload key: repo secret `WORKSTATION_CONNECT_LOGS_ENV_FILE`.
- Manual install: <https://github.com/Rutger505/workstation-connect-android/releases/latest/download/workstation-connect.apk>.
- v37 and older look at `https://cdn.rutgerpronk.com/artifacts/workstation-connect/update.json`, which stays at the first GitHub
  release. `version.json` there = retired channel of the old `com.rutger.wsconnect` app: never write it.

Device test (`emu workstation-connect`, redroid container, host = docker bridge `172.17.0.1`): build A and B (B = one commit later, e.g. a temporary empty
commit, dropped afterwards) with `WORKSTATION_CONNECT_UPDATE_URL=http://172.17.0.1:8765/`; serve B as
`workstation-connect-<code>.apk` + `update.json` with `python3 -m http.server 8765 --bind 172.17.0.1`; install A,
`appops set com.rutger.workstationconnect REQUEST_INSTALL_PACKAGES allow`, enable the link → B installs right away,
`dumpsys activity services com.rutger.workstationconnect` shows LinkService. Fake tethering (as `adb root`):
`am broadcast -a android.net.conn.TETHER_STATE_CHANGED --esal tetherArray wlan1` (`rndis0` = idle again).

## Screen session (Shizuku)

- Laptop `screen` fallback when wireless debugging can't reach the phone: laptop scrcpy with a fake `adb`, its jar + streams over TCP to the helper. Wire format + test vector: laptop README ("Screen session wire format"), protocol v8 cmd 7 / reply 129
- App: `screen/ScreenSession.kt` (cmd 7 from `LinkService`: one-time session id + key, `screenOpen`, reply with port + own IPv4s incl. Tailscale). Helper: `scrcpy/ScreenHost.kt` (listener, auth, PUSH/START/streams), `ScreenWire.kt` (pure crypto/framing, unit test = README vector), `ServerProcess.kt` (app_process spawn, shared with the spike). AIDL 10/11 + `IScreenCallback`
- Listener = `ServerSocket(0)` on all interfaces in the helper (shell uid has inet), only from cmd 7 until the session ends (30 s without an authenticated control connection, 5 failed auths, control EOF/STOP, server exit, any stream error, new request, app death)
- App uid can't `connectto` shell's abstract sockets (SELinux): the helper relays. Jar comes from the laptop (`/data/local/tmp/workstation-connect-scrcpy-<session>.jar`, deleted at end): versions always match
- Needs the Shizuku helper: wireless debugging once per boot (Pitfalls). AppLog tag `screen`; never key/nonces/content

## Bluetooth release (Shizuku)

- Laptop connects a Bluetooth device (speaker, headset) the phone may hold → protocol v9 cmd 8 `[8, req, mac]` first, so the
  device is free for the laptop. Reply 130 `[130, req, status]`: 0 released, 1 no Shizuku helper, 2 failed (+ UTF-8 reason,
  ≤ 200 bytes), 3 not connected on the phone
- App: `bluetooth/BluetoothRelease.kt` (cmd 8 from `LinkService`, own worker thread). Helper: `TetherControlService.btRelease`
  (AIDL 12): `BluetoothDevice.isConnected()`/`disconnect()` (@SystemApi, reflection; shell uid holds BLUETOOTH_CONNECT +
  BLUETOOTH_PRIVILEGED), then polls `isConnected` every 100 ms up to 4 s
- Disconnect only: the phone stays bonded and may reconnect the device later (e.g. when it powers on again)
- Needs the Shizuku helper: wireless debugging once per boot (Pitfalls). AppLog tag `btrelease` (MAC is logged, not secret)

## Bluetooth takeover (Shizuku)

- Phone connects a Bluetooth audio device (tap in Android's own Bluetooth settings) that a laptop holds: the device refuses
  or doesn't answer → protocol v10 frame `[131, req, mac]` to every connected laptop, answer cmd 9 `[9, req, status]`
  (0 released, 2 failed, 3 not connected there) → once released the phone connects it, retrying up to 20 s
- App: `bluetooth/BluetoothTakeover.kt` (A2DP/HFP/LE Audio state broadcasts, own worker thread) + `BluetoothTakeoverLogic`.
  Helper: `TetherControlService.btConnect` (AIDL 13, reflective `BluetoothDevice.connect()`)
- Only an attempt that fails or takes > 2 s counts: devices that take several hosts at once stay on the laptop too
- Left alone: attempts within 10 s after Bluetooth turned on (Android's own reconnects) and within 10 s after a laptop's
  release request (it's connecting the device itself; also stops a running takeover)
- Without the Shizuku helper the laptop still releases, only our retry is missing: tap the device again
- Audio devices only (no keyboards/mice). AppLog tag `bttakeover`

## scrcpy spike (branch scrcpy-spike, feasibility only)

- Question: can the Shizuku helper (shell uid) run scrcpy-server without adb? Later idea: laptop scrcpy with a fake `adb` (`ADB` env) tunnelling the socket over the link
- `workstation-connect/assets/scrcpy-server.jar` = official scrcpy-server **v5.0.1** release asset (Apache-2.0, github.com/Genymobile/scrcpy),
  `ScrcpyProbe.VERSION` must match (server refuses other client versions; laptop scrcpy must be the same version)
- Helper reads the jar from our APK (`applicationInfo.sourceDir`, readable by shell; app files dir isn't), copies it to
  `/data/local/tmp/workstation-connect-scrcpy-server.jar`, runs `app_process` as its child, reads `localabstract:scrcpy_<scid>` (`scrcpy/`)
- Trigger: Log screen → Test → "scrcpy". AppLog tag `scrcpy`: `verdict shell-uid:`, `verdict app-uid:`, `verdict tcp-listen`; then upload reason `scrcpy-spike`
- Emulator (API 35): shell uid OK (first frame ~0.9 s); app uid → SELinux denies `connectto` untrusted_app → shell unix_stream_socket:
  the socket must be read in the helper (or forwarded by it)

## Log upload

- `AppLog` (`AppLog.kt`, format in `LogFormat.kt`): `private val log = AppLog.tag("link")`, `log.d/i/w/e(msg[, throwable])`.
  Line `yyyy-MM-dd HH:mm:ss.SSS L tag: message`; multi-line messages and stack traces = one line each, same prefix.
  All levels: memory, `files/workstation-connect.log`, upload, logcat (`wsc.<tag>`, matching priority). Old lines without level
  still parse. Shizuku helper process: memory + logcat only; `Tether` pulls its lines via `ITetherControl.takeLog`
  after every call and on `IClipWatchCallback.onLog` (tag `helper`).

- `workstation-connect/java/.../logs/`: `LogUpload` (Android), `LogUploadLogic` + `SigV4` (pure, JVM tests in `workstation-connect/test/`,
  `./gradlew testDebugUnitTest --tests 'com.rutger.workstationconnect.*'`). Mirrors the laptop's `logs.rs`/`sigv4.rs`.
- PUT `https://cdn.rutgerpronk.com/workstation-connect-logs/phone/<Build.MODEL>/<YYYY-MM-DD>/<HHMMSS>-<reason>.log` (UTC,
  path-style, SigV4 header auth, signed payload, us-east-1, SeaweedFS). Body: header (device, app version, sdk,
  reasons, time) + AppLog lines after the marker (prefs `workstation-connect-logs`: last line of the last successful upload;
  gone after rotation/clear → whole file), newest ~1 MB.
- Reasons: `start` (process start, so also after an update), `link-connect`/`link-lost` (RFCOMM), `hotspot-on`/
  `hotspot-fail`, `update` (blocking right before the install commit; install failed), `crash` (uncaught exception
  handler writes the trace to AppLog synchronously, uploaded on the next start), `warn` (every W/E line AppLog appends: ours,
  the helper's; not `kde/` lines, routine network errors there use up the daily limit; not `upload`-tag lines, else a failed upload causes the next one: `LogUploadLogic.triggersUpload`),
  `periodic` (30 min `LinkService` upload tick / 2 h worker, only with new info/warn/error lines; debug and `upload`-tag lines
  don't count), `manual` (LogActivity "Logs uploaden", status as extra).
- Limits (`LogUploadLogic.delay`, same as Fastify and the laptop): triggers within 5 s = one upload, then min 5 min between
  counted attempts, failed ones too (crash excepted; prefs `last_attempt`), max 12 successful uploads per rolling 24 h
  (prefs `recent`; failed attempts don't count: offline they would use up the day); still limited when the timer
  fires → it waits again. `periodic` goes out right away, also while another upload waits for the limits (it takes those
  reasons along), and doesn't count; `uploadNow` (manual, before an update install,
  scrcpy spike) goes out right away, no limits. Failure keeps the marker, reasons retried with the next trigger.
- **Key never in git** (public repo): write-only key read at build time by `workstation-connect.gradle` from
  `~/.config/workstation-connect-logs/env` (`WORKSTATION_CONNECT_LOGS_ACCESS_KEY=…`, `WORKSTATION_CONNECT_LOGS_SECRET_KEY=…`; `WORKSTATION_CONNECT_LOGS_ENV`
  overrides the path) into `BuildConfig.LOGS_*`. Missing → empty → upload off (one AppLog line, button hidden).
  The build prints only found/MISSING. It does end up in the published APK: write-only, so worst case is junk uploads.
- **KDE Connect's own lines**: upstream `android.util.Log` calls are redirected at build time (see Layout) to
  `KdeLog.kt`: logcat unchanged, plus AppLog tag `kde/<tag>` (V/D → D, I → I, W → W, E/wtf → E), no second logcat
  line. `KdeLogFilter` drops/redacts content (run-command output, Bluetooth multiplexer dumps, identity packet,
  notification ticker, shared URL, SMS number; new upstream log calls: `upstream-check`) and rate-limits 30 lines/tag/min.
  Only `kde/` errors count as new lines for a periodic upload, none trigger one. Not via a logcat reader: with READ_LOGS granted every app-uid logcat start
  needs consent, auto-declined in the background and cached 60 s
- `NotificationTrace.kt`: per notification `notif: sent: id=… app=… to=<computer> [silent] at_ms=…` once it's written to the link,
  or the warning `not sent: …`. The computer logs the same id when its popup shows (laptop README "Log upload"), so a lost one can
  be found. id = hash of Android's notification key, twin of `trace_id` in the laptop's `notif_trace.rs` (same test value on both sides)
- Debug lines for upstream parts (`Diag.kt`, `Clipboard.kt`, `TrackpadActivity`): per paired device reachable/link
  types/plugin state on change, notification filter decisions mirrored from `NotificationsPlugin.sendNotification`
  (keep in sync on upstream merges), clipboard sent/received/skipped-sensitive + READ_LOGS state, trackpad
  open/close/keyboard open/close/dropped input (key counts only, never keys). Package names and lengths only, never clipboard or notification text.
