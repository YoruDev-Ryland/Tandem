# Tandem for Linux: design

Date: 2026-11-28. Branch `feat/linux-client`. Mockups: `.superpowers/brainstorm/1564258-1795930695/content/`
(`linux-window.html`, direction A; `linux-setup.html`).

## Intent

The owner is setting up Eden on their Linux PC (KDE Plasma, Wayland, CachyOS) and wants its saves to sync with the
handhelds, so a game played on the PC continues on a handheld and back. This is the first desktop client, and it is
meant for public release: a stranger must be able to install it without running several installers. The Steam Deck
(part 2 in the original spec, §12) is the next step after this, so the design must not block it.

Success: the owner downloads one file, runs it, pairs, and from then on Eden saves on the PC and the handhelds stay
in step without them thinking about it. Closing a window or the tray never stops syncing.

## Goals

- Eden **saves** sync between a Linux PC and every other device, with the same rules as Android: never write while
  Eden runs, back up what is overwritten, conflicts and first-sync reviews never overwrite.
- A background sync service that starts at login and keeps running with no window open.
- A tray icon showing status, with a short menu.
- A small window (direction A, "one status sheet") opened from the tray: status, what needs you, what is waiting,
  recent activity, emulators found, and links into the web UI.
- Desktop notifications for a save waiting on Eden, a conflict, and sign-in or server problems.
- One download: a single AppImage that holds the service, the tray and the window, and installs itself on first run.
- Updates itself from GitHub releases, like the Android app.

## Non-goals (this release)

- Eden **configs** on Linux. The PC uses `qt-config.ini`, a different format from Android's `config.ini`; the Linux
  client sends no config bundle and joins no config group.
- Other emulators on Linux (RetroArch, Dolphin, …). The module list on Linux has only Eden.
- The vault on Linux (the PC already has its keys; keys are never copied off a device anyway).
- The library shelf. The web UI has it; the window links there.
- Settling conflicts in the window. "Choose" opens the web UI page.
- Flatpak, .deb, .rpm, AUR packages. Windows. The Steam Deck's Gaming Mode and Decky.

## Anti-goals

- Sync that silently stops because a window or the tray was closed.
- Any write into Eden's folders while Eden runs, or any overwrite without a backup.
- An install that needs a terminal, root, or several downloads.
- A generic-looking desktop app: it uses the handheld app's look (tokens, Barlow / Barlow Semi Condensed / JetBrains
  Mono, ink hierarchy, amber = wait, red = problem, inverted-ink focus row), and no AI-slop tells.
- Changing how the Android app behaves. Its tests stay green and the handhelds see no difference.

## What exists today

- `android/` is one Gradle project with one module, `:app` (AGP 9.5.1, Kotlin 2.4.21, Java 21).
- Android-free already: `sync/` (SyncEngine, DeliveryApplier, StateStore, LocalBackups, SyncConfig), `api/`
  (ApiClient over OkHttp, EventStream over OkHttp SSE), `modules/` (all emulator modules, Fs-based),
  `fs/Fs.kt` + `fs/LocalFs.kt`, `service/ExitDetector`, `WorkQueue`, `SyncWork`/`WorkPlanner`, `SessionFlows`,
  `StatusText`, most of `update/` (Release, ReleaseTag, Decision, UpdateStore).
- Android-bound: `service/SyncService` (the session loop lives inside an Android `Service`), `AppGraph`, `Notifier`,
  `Watchdog`, `BootReceiver`, `LogBuffer`, `fs/RemoteFs` + `ShizukuGate`, `update/AppUpdates` + `ApkCheck`, all UI.
- `EdenModule` assumes Android paths (`/storage/emulated/0`, `Android/data/<pkg>/files`, `config/config.ini`).
- The server accepts any platform string; nothing server-side is needed. `DeviceStatusRequest.ShizukuOk` is a
  required bool; the web shows "Shizuku off" only when it is `false`.

## Found on the owner's PC

- Eden is the AppImage `~/Applications/Eden/Eden.AppImage` (v0.2.1). Running, its process is
  `/tmp/.mount_Eden-…/bin/eden` (`comm` = `eden`).
- Data: `~/.local/share/eden` (`nand`, `sdmc`, `keys`, …). Config: `~/.config/eden/qt-config.ini`.
- `qt-config.ini [Data%20Storage]`: `nand_directory=/home/…/eden/nand`, `save_directory=` (empty, default true),
  keys with `\default` suffixes as on Android. `[UI]`: `Paths\gamedirs\N\path` = `SDMC`, `UserNAND`, `SysNAND` and
  real folders.
- One profile, `0A71A7EBB08686350E7C09F363F65DFE` (named "Eden"), under `nand/user/save/0000000000000000/`, with an
  empty save folder. `nand/system/save/8000000000000010/su/avators/profiles.dat` exists.

## Approaches considered

1. **Background service + separate tray/window app, one AppImage** (chosen by the owner). Sync survives the UI; the
   Deck's Gaming Mode can run the service alone. Costs a small local link between the two.
2. One tray app that also syncs. Simpler, but quitting the tray stops sync, and it doesn't carry to the Deck.
3. Service + tray whose window is the web UI. Cheapest, but not the window the owner asked for, and needs the server
   to show anything.

Packaging considered: **one AppImage** (chosen: same kind of file as the owner's Eden, any distro, works on the
Deck); Flatpak (its sandbox makes another app's folders awkward); per-distro packages (a build each).

## Design

### Code layout

`android/` becomes a three-module Gradle build:

- `:core`: a plain Kotlin/JVM library (Java 21 bytecode). Moves the Android-free code listed above out of `:app`
  unchanged, keeping package names (`dev.tandem.app.*`) so the move is mechanical and history stays readable.
  Includes a platform-neutral **session loop** extracted from `SyncService` (see below). Unit tests for moved code
  move with it.
- `:app`: the Android app, depending on `:core`. `SyncService` keeps its Android shell (foreground service, Shizuku
  gate, notifications, wake/screen handling) and delegates the session to `:core`.
- `:desktop`: the Linux client (Kotlin/JVM + Compose for Desktop), depending on `:core`.

**Session loop extraction.** Today the session (scan, watch, queue, ticker, process monitor, event stream, delivery
poll, full scan, update gate) lives in `SyncService.runSession`. It moves to `:core` as `SyncSession`, taking a small
`SessionHost` interface for what differs per platform: the `Fs` to use, how to watch folders, the clock, screen state
(always "on" on desktop), status reporting, the update hook, and the logger. Android's `SyncService` becomes a host.
This is the riskiest step for the handhelds; it lands first, alone, with the full Android suite green before any
desktop code. *(Claude's call: one shared loop instead of a desktop copy, because two loops would drift on exactly
the safety rules this project exists for. Cost if wrong: a regression on the handhelds, caught by the existing
SyncService/SyncWork tests plus a device check before release.)*

### The Linux service (`tandem service`)

- Runs as a **systemd user unit** `tandem.service` (`Restart=on-failure`, `WantedBy=default.target`), started at
  login. Without systemd (rare), the XDG autostart entry starts the service instead.
- `Fs`: `LocalFs` (plain file access). Watching: `java.nio.file.WatchService` (inotify on Linux), recursive over the
  module's watch dirs. Process check: scan `/proc/*/comm` and `/proc/*/exe`; fails closed (treats Eden as running)
  if `/proc` can't be read.
- `installedPackages()` has no meaning on Linux; the desktop `Fs` reports the detected install kinds instead (see
  Eden below), so `activePackage` keeps working.
- State: `StateStore` file under `$XDG_STATE_HOME/tandem` (default `~/.local/state/tandem`). Local backups of
  overwritten saves under `$XDG_DATA_HOME/tandem/backups`. Device key in the same state dir with mode 0600.
  *(Claude's call: a file with 0600, not the KDE wallet/Secret Service, because the service runs at login before a
  wallet may be unlocked and on the Deck in Gaming Mode. Cost if wrong: anyone with access to the user's account can
  read the key, which is already true of their saves.)*
- Device status: `platform = "linux"`, `ShizukuOk = true` (there is no Shizuku), app version from the build.
- Auto-apply defaults **on** for Linux (the owner approved in the mockup review). The never-while-running and
  backup-first rules are unchanged.

### Local link between service and UI

- A Unix domain socket at `$XDG_RUNTIME_DIR/tandem/ui.sock` (directory 0700), JSON lines, one request/response
  type set plus a pushed `state` message. Only the same user can connect.
- The service is the only process that syncs or writes into emulator folders. The tray and window are views plus
  commands: get state, sync now, pause for 1 h / resume, set a setting, sign out, check for update, uninstall.
- If the UI can't reach the service, the window says so in red with a "Start syncing" action
  (`systemctl --user start tandem`).

### The tray and window (`tandem ui`)

- One UI process holds the tray icon and, on demand, the window. Started at login by an XDG autostart entry
  `tandem-tray.desktop` when "Show the tray icon" is on, and by the app-menu entry (which opens the window).
- **Tray:** a StatusNotifierItem over D-Bus (KDE's native tray protocol, also GNOME with the AppIndicator
  extension). Icon: two blocks side by side; states synced / waiting (amber) / needs you or problem (red) / paused or
  signed out (outlined), as in the mockup. Menu: status line, Open Tandem, Open web UI, Sync now, Pause syncing for
  1 hour (Resume while paused), Hide tray icon ("Syncing keeps running without it").
  *(Claude's call: SNI over D-Bus rather than AWT `SystemTray`, which on Wayland KDE falls back to a blurry XEmbed
  proxy. Library left to the builder; `dbus-java` is the expected choice.)*
- **Window (direction A):** title line in the app's title style — the most urgent state ("1 save to choose" in red,
  "Waiting for Eden to close" in amber, "Synced" in ink); meta line: server, last check, this PC's name. Sections
  "Needs you" (conflicts, first-sync reviews; "Choose ↗" opens that web UI page), "Waiting for Eden to close",
  "Recent" (last 10 local events), "Emulators on this PC" (Eden, folder, game count). Bottom bar: Settings, Sync now,
  Open web UI ↗. Empty sections are hidden; "Synced" with nothing else shows the recent list only.
- **Settings page** (mockup): Syncing (write incoming saves automatically, notifications, start at login, tray
  icon); Emulators (Eden folder, Change folder); Account (server, Sign out; this PC's name, Rename); About (version,
  Check now; Uninstall in red: "Removes the service and menu entry. Your saves stay.").
- **First launch** (no device key): setup in the window, four steps — server address (checks `/v1/server-info`),
  pair with a code (or sign in with email and password), emulators found (with what the server already holds and
  what will happen), and the three background choices (start at login, tray icon, app menu entry), all on.
- Keyboard: arrows/Tab move the focus row, Enter activates, Esc goes back. Gamepad support is not needed on the PC
  this release.
- Both themes follow the system (KDE's light/dark via the XDG settings portal, falling back to dark). Reduced motion
  respected (no motion is planned anyway).

### Notifications

Through `org.freedesktop.Notifications` over D-Bus, sent by the **service** (so they work with no tray):
- "<Game> waits for Eden to close" once per delivery, with "Open Tandem".
- "<Game> has two different saves" once per conflict, with "Choose in web UI".
- Signed out / device revoked, and the server unreachable for 30 minutes (once until it recovers).
Nothing for routine syncs. A setting turns them off.

### Eden on Linux

A Linux path profile for `EdenModule` (same save logic, different roots), chosen by the desktop build:
- Install kinds, checked in order: portable (`user/` beside a configured Eden executable — only if the user points
  at one), Flatpak (`~/.var/app/<eden app id>/data/eden` + `…/config/eden`, any app id containing `eden`), and the
  default XDG install used by the AppImage and distro packages (`$XDG_DATA_HOME/eden`, `$XDG_CONFIG_HOME/eden`).
  The first that has a `nand` folder wins; Settings › Change folder overrides it.
- Config: `qt-config.ini`, same flattened-ini reading as Android (`\default` keys skipped, `%20` in section names
  irrelevant since sections are ignored). `nand_directory`, `save_directory` as on Android.
- Installed games: `Paths\gamedirs\N\path` entries that are real folders (`SDMC`, `UserNAND`, `SysNAND` are
  special names: `UserNAND` maps to `<nand>/user/Contents/registered`, the others are skipped), plus save title ids,
  as today.
- Running: any process whose `comm` or `exe` basename is `eden` (AppImage mounts and distro installs), or a Flatpak
  instance of the Eden app id.
- `configBundle` returns nothing on Linux. `vaultTarget` returns null.

### Install, update, uninstall (one AppImage)

- Release assets gain `Tandem-x86_64.AppImage` (+ `.sha256`, + `.sig`). Built in `release.yml` on Ubuntu:
  `jlink`ed Java 21 runtime + the `:desktop` app via Compose's `createDistributable`, wrapped with `appimagetool`.
  x86_64 only this release (the Deck is x86_64).
- **First run** (setup step 4, "Finish"): copies the AppImage to `~/.local/share/tandem/Tandem.AppImage` (a stable
  path), writes the systemd user unit and the autostart/app-menu `.desktop` entries pointing there, installs the
  icon, and runs `systemctl --user enable --now tandem`. Running the downloaded file again later just opens the
  window. No root.
- **Updates:** the service checks GitHub (same cadence and `TANDEM_UPDATE_REPO` override as Android), downloads the
  AppImage, verifies its **Ed25519 signature** against a public key built into the app, replaces
  `Tandem.AppImage` atomically when sync is idle, and restarts the service and UI. A settings switch turns automatic
  installs off. *(Claude's call: a signature, because the Android updater's trust comes from the APK signing key and
  a downloaded executable needs the same; a SHA-256 from the same release proves nothing. Cost: one new repository
  secret, which needs the owner's OK at release time.)*
- **Uninstall** (Settings): `systemctl --user disable --now tandem`, removes the unit, `.desktop` files, icon and the
  installed AppImage; keeps `~/.local/state/tandem` and backups, and says where they are. Optionally signs the device
  out first.

### Server and web

- `platform = "linux"`. Protocol changes are additive only: `DeliveryDto.FromDeviceName` (nullable) and the
  `not_supported_on_platform` refusal (see Calls made after the builder check).
- Web: Devices shows the platform ("Linux PC") and never a Shizuku line for a Linux device; the pairing page text
  says "device" rather than "handheld" where it applies.
- README: Linux client section (download, first run, what syncs, uninstall); supported-emulators table gains a Linux
  column; `docs/FEATURES.md` ticked as items land.

## Calls made after the builder check

Settled by Claude; the owner can override any of them.

- **Config and vault deliveries to a Linux device.** Both ends refuse them. The server rejects joining a config group
  and sending a vault item for a `linux` device (409 `not_supported_on_platform`), and the web hides those actions
  for it. The client, as a second guard, never writes a config or vault delivery on Linux: it acks `Failed` with
  "Not supported on Linux yet". `DeliveryApplier` gets a per-host switch for this; Android's behaviour is unchanged.
- **Running a downloaded AppImage when one is installed.** The window compares versions. If newer: "Update the
  installed Tandem to X?", which replaces the installed copy and restarts the service and tray. If the same or older:
  it starts the installed copy's window and exits. The socket carries a protocol version in its first message; on a
  mismatch the UI shows "Tandem was updated, restarting" and relaunches from the installed copy.
- **Window toolkit on Wayland.** Compose for Desktop runs through XWayland. The owner's display is at scale 1, so
  there is no blur; fractional scaling is a known limit, noted in the README.
- **Pause syncing for 1 hour.** Desktop only, in the host, not in `SyncSession`: the session ends while paused (no
  uploads, no writes), the expiry is stored so it survives a restart, and resume (or expiry) starts a session with a
  full scan, which picks up everything that changed and applies waiting saves the normal way. Tray, window and
  status line show "Paused until 21:40". The server sees the device as quiet; nothing else changes.
- **"Recent" in the window.** Local events: uploads and writes this PC made. For "arrived from Thor", `DeliveryDto`
  gains an optional `FromDeviceName` (additive, nullable; older apps ignore it). If absent, the line says "arrived".

- **Update signing key (owner approved, 2026-11-28).** Claude generates an Ed25519 key pair on the owner's PC; the
  private half is kept at `~/.config/tandem/linux-update-ed25519.pem` (beside `release.jks`) and stored as the repo
  secret `LINUX_UPDATE_SIGNING_KEY`; the public half is built into the app. Never committed.

## Testing

- `:core`: every test that covered moved code keeps passing; `SyncSession` gets tests through a fake host (scan,
  apply waits while running, apply after exit, event stream down → poll).
- `:app`: full `testDebugUnitTest` green after the extraction, before desktop work starts.
- `:desktop`: Eden Linux profile against fixture trees (XDG default, Flatpak, overridden folder, `qt-config.ini`
  with `save_directory` set and empty, gamedirs with special names); `/proc` process check against a fake `/proc`
  (fails closed); socket protocol round-trips; installer writes the right unit and `.desktop` files into a temp
  home; updater rejects a bad signature; window states rendered with Compose UI tests.
- End to end on the owner's PC before release: pair, a save made on a handheld arrives once Eden closes, a save made
  on the PC reaches a handheld, a conflict shows in window + notification, reboot keeps syncing, uninstall cleans up.

## Left to the builder

- Library choices (D-Bus binding, Compose for Desktop version matching Kotlin 2.4.21).
- The exact JSON shapes on the local socket.
- Gradle wiring of the three modules and CI changes (`ci.yml` runs `:core` and `:desktop` tests too).
- Icon artwork for the tray states, following the mockup's two-block mark.
