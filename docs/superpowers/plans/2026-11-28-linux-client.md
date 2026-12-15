# Tandem for Linux Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A Linux PC client (one AppImage: background sync service + tray + status window + notifications) that syncs Eden saves with the handhelds through the existing server.

**Architecture:** `android/` becomes a three-module Gradle build: `:core` (Android-free sync code, moved unchanged, plus a shared session loop), `:app` (Android, now a host of that loop) and `:desktop` (Kotlin/JVM + Compose for Desktop). The desktop service runs the shared loop over plain file access; the tray/window process talks to it over a Unix socket. Small additive server/web changes refuse config/vault for Linux devices and name the source device of a delivery.

**Tech Stack:** Kotlin 2.4.21, Java 21, Gradle (AGP 9.5.1 for `:app`), OkHttp 5.5.1, kotlinx.serialization 1.13.0, kotlinx.coroutines 1.10.2, Compose for Desktop (version matching Kotlin 2.4.21), a D-Bus binding (dbus-java expected), JDK `Ed25519` signatures, appimagetool; server ASP.NET Core (.NET 10); web Svelte 5 + Vitest.

**Spec:** `docs/superpowers/specs/2026-11-28-linux-client-design.md` (read it; its "Calls made after the builder check" section is binding).

## Global Constraints

- Never write into an emulator's folders while it runs; back up before overwriting; never overwrite unsynced data. The process check fails closed.
- The Android app's behaviour does not change. `./gradlew :app:testDebugUnitTest` stays green after every task.
- Package names of moved code stay `dev.tandem.app.*`.
- Linux: `platform = "linux"`, `ShizukuOk = true`, auto-apply default **on**, Eden saves only (no config bundle, no vault writes).
- Files: state `$XDG_STATE_HOME/tandem` (default `~/.local/state/tandem`), device key file mode 0600; backups `$XDG_DATA_HOME/tandem/backups`; installed AppImage `~/.local/share/tandem/Tandem.AppImage`; socket `$XDG_RUNTIME_DIR/tandem/ui.sock` (dir 0700); systemd user unit `tandem.service`; autostart `tandem-tray.desktop`.
- Update signature: Ed25519; private key `~/.config/tandem/linux-update-ed25519.pem`, repo secret `LINUX_UPDATE_SIGNING_KEY`; never committed.
- Release asset names: `Tandem-x86_64.AppImage`, `Tandem-x86_64.AppImage.sha256`, `Tandem-x86_64.AppImage.sig`.
- UI copy and look as in the mockups (`.superpowers/brainstorm/1564258-1795930695/content/linux-window.html` direction A, `linux-setup.html`): app tokens (`web/src/styles/tokens.css`), Barlow / Barlow Semi Condensed / JetBrains Mono (bundled OFL fonts from `android/app/src/main/res/font`), amber = wait, red = problem, inverted-ink focus row. No purple, gradients, glow, pills, cards in cards.
- Server/protocol changes are additive only. Never push; never commit secrets.
- .NET commands: prefix `export DOTNET_ROOT=$HOME/.dotnet PATH=$HOME/.dotnet:$PATH`.

## Review Focus

1. Eden running while a delivery arrives on the PC → nothing written until Eden's process is gone; a `/proc` read error counts as running. (Task 6 test `process check fails closed`.)
2. The UI process opened when the service isn't running, or from an older/newer AppImage → red "not syncing" with Start syncing, or the upgrade prompt; never a second syncing process. (Tasks 8, 11.)
3. A save folder appearing after start (first game saved on the PC creates `<profile>/<TitleID>/`) → picked up by the recursive watcher without a restart. (Task 6 test `new subfolder is watched`.)
4. Signed out / revoked while running → service stops syncing, notification once, window shows sign-in. (Task 7 test.)
5. Pause across a reboot → still paused until expiry, then a full scan applies what waited. (Task 7 test.)

---

### Task 1: Three-module build, Android-free code moved to `:core`

**Files:**
- Modify: `android/settings.gradle.kts` (include `:core`, `:desktop` comes in Task 5), `android/build.gradle.kts` (add `kotlin("jvm")` plugin apply false), `android/app/build.gradle.kts` (`implementation(project(":core"))`).
- Create: `android/core/build.gradle.kts` (kotlin jvm, toolchain 21, serialization plugin; deps okhttp, okhttp-sse, kotlinx-serialization-json, kotlinx-coroutines-core; tests junit 4.13.2, coroutines-test, mockwebserver3).
- Move (git mv, unchanged content) from `android/app/src/main/kotlin/dev/tandem/app/` to `android/core/src/main/kotlin/dev/tandem/app/`: `api/*`, `model/*`, `modules/**`, `sync/*`, `fs/Fs.kt`, `fs/LocalFs.kt`, `service/ExitDetector.kt`, `WorkQueue.kt`, `SyncWork.kt`, `SessionFlows.kt`, `StatusText.kt`, `shell/ProbeParse.kt`, `shell/ProcessProbe.kt`, `shell/ShellFsCore.kt`, `shell/WatchTree.kt`, `shell/ErrCodec.kt`, and `update/Release.kt`, `ReleaseTag.kt`, `Decision.kt`, `UpdateStore.kt` — each only if it has no `android.*`/`androidx.*` import and nothing it uses stays in `:app`. Move their JUnit (non-Robolectric) tests the same way to `android/core/src/test/...`.

**Interfaces:**
- Produces: module `:core` exposing all moved types under their existing names.

- [ ] **Step 1:** Wire the modules and move the files. Anything with an Android dependency that blocks a move (for example `BuildConfig`, `Log`) stays in `:app`; record each such file in the ledger.
- [ ] **Step 2:** Run `cd android && ./gradlew :core:test :app:testDebugUnitTest assembleDebug`. Expected: BUILD SUCCESSFUL, the same total test count as before the move (record the before count from `main`).
- [ ] **Step 3:** Update `.github/workflows/ci.yml` android job to `./gradlew :core:test :app:testDebugUnitTest assembleDebug`.
- [ ] **Step 4:** Commit `refactor(android): move the Android-free sync code into a :core module`.

### Task 2: Shared session loop `SyncSession` in `:core`

**Files:**
- Create: `android/core/src/main/kotlin/dev/tandem/app/service/SyncSession.kt`, `SessionHost.kt`.
- Modify: `android/app/src/main/kotlin/dev/tandem/app/service/SyncService.kt` (becomes a host; keeps Shizuku gate, foreground notification, screen state, AppGraph, updater).
- Test: `android/core/src/test/kotlin/dev/tandem/app/service/SyncSessionTest.kt`.

**Interfaces:**
- Produces:
```kotlin
interface SessionHost {
    val fs: Fs
    fun watch(dirs: List<String>, onChanged: (dir: String) -> Unit)
    fun unwatchAll()
    fun screenOn(): Boolean                 // desktop: always true
    fun elapsedRealtime(): Long
    fun log(msg: String)
    fun publish()                           // host refreshes its status view
    fun synced()                            // a sync reached the server with nothing failing
    fun onRevoked(key: String)
    val flows: SessionFlows; val token: SessionFlows.Token
    suspend fun installUpdateIfIdle(activity: SyncActivity)   // Android: AppUpdates; desktop: Task 10
    fun versionOf(pkg: String): String?
}
class SyncSession(host: SessionHost, store: StateStore, registry: ModuleRegistry, url: String, key: String,
                  appVersion: String, shizukuOk: () -> Boolean, onConflict: (SyncConflict) -> Unit,
                  alert: (String) -> Unit, cacheDir: File, platform: String,
                  applier: DeliveryApplierOptions = DeliveryApplierOptions()) {
    suspend fun run(): Nothing            // the body of today's runSession after sign-in checks and shell bind
    fun offer(work: SyncWork)             // ApplyRequested, FullScan from the host
    val online: Boolean?
    fun activity(): SyncActivity
}
```
`DeliveryApplierOptions` is defined in Task 4; until then pass defaults.
- Consumes: Task 1 modules.

- [ ] **Step 1: Write failing tests** in `SyncSessionTest` with a fake host over a temp-dir `LocalFs` and `MockWebServer`: `initial full scan runs before the queue starts`; `an apply waits while the emulator runs and runs after exit` (fake process check alive → dead); `stream down falls back to polling` (no SSE → GET deliveries after pollFallbackMillis with a test clock); `FsUnavailableException ends run`.
- [ ] **Step 2:** `./gradlew :core:test --tests '*SyncSessionTest*'` → FAIL (class missing).
- [ ] **Step 3:** Move `runSession`'s body (from `prepareSession` through the `finally`), `handle`, `monitor`, `rewatch`, `every`, `rescanAfter` into `SyncSession`. `SyncService` keeps sign-in/revoked checks, the Shizuku bind, `updates()`, `reportShizukuOff`, and implements `SessionHost`. Behaviour identical; `platform` = `"android"` there.
- [ ] **Step 4:** `./gradlew :core:test :app:testDebugUnitTest` → all pass (existing SyncService/SyncWork/WorkPlanner/UpdateGate tests unchanged).
- [ ] **Step 5:** Commit `refactor(android): the sync session loop lives in :core behind SessionHost`.

### Task 3: Server and web: Linux devices refuse configs and vault; deliveries name their source

**Files:**
- Modify: `src/Tandem.Protocol/Deliveries.cs` (`DeliveryDto` gains trailing `string? FromDeviceName = null`), `src/Tandem.Server/Delivery/DeliveryService.cs` (fill it from the version's uploading device for Save deliveries), `src/Tandem.Server/Configs/ConfigService.cs` (`JoinAsync`), `src/Tandem.Server/Vault/VaultService.cs` (`SendAsync`): device with `Platform == "linux"` → `ApiException(409, "not_supported_on_platform", "Linux devices sync saves only for now.")`.
- Modify web: `web/src/lib/deviceStatus.ts` (no Shizuku text when `platform === "linux"`), `web/src/pages/Devices.svelte` and `Device.svelte` (platform label: `android` → "Android", `linux` → "Linux PC"), `Device.svelte` (hide join-group actions for linux), `Vault.svelte` (linux devices not offered as send targets), `Pair.svelte` (say "device" where it says "handheld" for pairing in general), `web/src/lib/api/types.ts` (`fromDeviceName?: string | null` on the delivery type if present).
- Test: `tests/Tandem.Server.Tests/ConfigSyncTests*.cs`/`VaultTests.cs`/a delivery test; `web/test/deviceStatus.test.ts` and the page tests that exist for Device/Vault.

- [ ] **Step 1: Failing tests:** server `Join_group_is_refused_for_a_linux_device` (409, code `not_supported_on_platform`), `Vault_send_is_refused_for_a_linux_device`, `Save_delivery_names_the_uploading_device` (`FromDeviceName == "Thor"`); web `linux device never shows Shizuku off`, `platform label reads Linux PC`.
- [ ] **Step 2:** Run them → FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** `dotnet test Tandem.slnx` all pass; `npm --prefix web test && npm --prefix web run check` pass.
- [ ] **Step 5:** Commit `feat(server,web): Linux devices sync saves only; deliveries name their source device`.

### Task 4: Delivery options per host; the Android client reads `fromDeviceName`

**Files:**
- Modify: `android/core/.../sync/DeliveryApplier.kt`, `android/core/.../api/*` (delivery DTO gains `fromDeviceName: String? = null`), `ReceivedDelivery` gains `fromDeviceName: String?`.
- Test: `android/core/src/test/.../sync/DeliveryApplierTest.kt`.

**Interfaces:**
- Produces: `data class DeliveryApplierOptions(val configAndVault: Boolean = true, val vaultRoot: String = DeliveryApplier.DEFAULT_VAULT_ROOT)`; `DeliveryApplier(..., options: DeliveryApplierOptions = DeliveryApplierOptions())` replacing the `vaultRoot` parameter. With `configAndVault = false`, Config and Vault deliveries ack `Failed` with detail exactly `Not supported on Linux yet` and write nothing.

- [ ] **Step 1: Failing tests:** `config delivery is refused when configAndVault is off` (ack Failed, detail text above, target dir untouched), `vault delivery is refused when configAndVault is off`, `received delivery carries the source device name`.
- [ ] **Step 2:** Run → FAIL. **Step 3:** Implement; SyncSession passes its `applier` options through. **Step 4:** `./gradlew :core:test :app:testDebugUnitTest` pass.
- [ ] **Step 5:** Commit `feat(core): a host can refuse config and vault deliveries`.

### Task 5: `:desktop` module and Eden's Linux layout

**Files:**
- Modify: `android/settings.gradle.kts` (include `:desktop`), `android/build.gradle.kts` (Compose Multiplatform plugin apply false).
- Create: `android/desktop/build.gradle.kts` (kotlin jvm + compose desktop + serialization; `implementation(project(":core"))`, `compose.desktop.currentOs`, dbus binding; main class `dev.tandem.desktop.MainKt`).
- Modify: `android/core/.../modules/eden/EdenModule.kt`: constructor takes `layout: EdenLayout = EdenLayout.Android(internalRoot)`.
- Create: `android/core/.../modules/eden/EdenLayout.kt`.
- Test: `android/core/src/test/.../modules/eden/EdenLinuxLayoutTest.kt` (fixture trees in a temp dir).

**Interfaces:**
- Produces:
```kotlin
sealed interface EdenLayout {
    data class Android(val internalRoot: String = "/storage/emulated/0") : EdenLayout
    /** [home] = $HOME; [dataHome]/[configHome] = XDG dirs; [override] = Settings › Change folder (a data root). */
    data class Linux(val home: String, val dataHome: String, val configHome: String, val override: String? = null) : EdenLayout
}
```
On Linux, `detect` returns `Detected("eden", pkg = <install kind: "override" | "flatpak:<appId>" | "xdg">, version = "", dataRoot, extraRoots = saveRoot/nand)`; the order is override, Flatpak (`<home>/.var/app/<id>/data/eden` for any `<id>` containing `eden`, case-insensitive), XDG (`<dataHome>/eden`); the first with a `nand` folder wins (override: wins if it exists). Config read from `<configRoot>/qt-config.ini` (XDG: `<configHome>/eden`; Flatpak: `<home>/.var/app/<id>/config/eden`; override: `<override>/../config` is not assumed — read `qt-config.ini` from XDG config). `packages = listOf("eden")` on Linux. `configBundle` → empty map. `vaultTarget` → null. Installed games: gamedirs that are real folders; `UserNAND` → `<nand>/user/Contents/registered`; `SDMC`, `SysNAND` skipped; plus save title ids.

- [ ] **Step 1: Failing tests:** `xdg install is detected with nand from qt-config`, `flatpak install is detected`, `override wins`, `save_directory set moves the save root`, `empty save_directory falls back to nand`, `UserNAND gamedir scans registered contents`, `config bundle is empty on linux`, `android layout unchanged` (existing EdenModule tests pass untouched).
- [ ] **Step 2:** Run → FAIL. **Step 3:** Implement; `:desktop` builds with an empty `main`. **Step 4:** `./gradlew :core:test :desktop:build :app:testDebugUnitTest` pass.
- [ ] **Step 5:** Commit `feat(core): Eden's Linux layout; add the :desktop module`.

### Task 6: Linux file access, watching and process check

**Files:**
- Create: `android/desktop/src/main/kotlin/dev/tandem/desktop/fs/LinuxFs.kt`, `RecursiveWatcher.kt`.
- Test: `android/desktop/src/test/kotlin/dev/tandem/desktop/fs/LinuxFsTest.kt`, `RecursiveWatcherTest.kt`.

**Interfaces:**
- Produces: `class LinuxFs(procRoot: File = File("/proc")) : Fs` (file ops via `ShellFsCore`; `isAnyProcessAlive(pkgs)` true if any `/proc/<pid>/comm` or basename of `/proc/<pid>/exe` link target equals one of `pkgs`, throws `FsUnavailableException` if `procRoot` can't be listed; `installedPackages()` = `setOf("eden")`); `class RecursiveWatcher(onChanged: (dir: String) -> Unit) : AutoCloseable { fun watch(dirs: List<String>); fun unwatchAll() }` over `java.nio.file.WatchService`, registering new subdirectories on `ENTRY_CREATE`, capped by `WatchTree(4000)`.

- [ ] **Step 1: Failing tests:** `process check finds eden by comm`, `process check finds an AppImage eden by exe`, `process check fails closed when proc is unreadable` (throws), `writeAtomic leaves no temp file`, `new subfolder is watched` (create `<root>/A/B/file` after `watch(root)` → callback for `<root>/A/B` within 2 s), `unwatchAll stops callbacks`.
- [ ] **Step 2:** Run → FAIL. **Step 3:** Implement. **Step 4:** `./gradlew :desktop:test` pass.
- [ ] **Step 5:** Commit `feat(desktop): file access, recursive watching and the process check`.

### Task 7: The desktop sync service

**Files:**
- Create in `android/desktop/src/main/kotlin/dev/tandem/desktop/service/`: `DesktopPaths.kt`, `DesktopService.kt` (supervisor + `SessionHost`), `PauseState.kt`, `Notifications.kt` (org.freedesktop.Notifications over D-Bus), `ServiceState.kt`.
- Test: `android/desktop/src/test/.../service/DesktopServiceTest.kt`, `PauseStateTest.kt`, `NotificationsPolicyTest.kt`.

**Interfaces:**
- Produces:
```kotlin
data class DesktopPaths(val state: File, val data: File, val runtime: File, val home: File) {
    companion object { fun fromEnv(env: Map<String, String> = System.getenv()): DesktopPaths }
}
@Serializable data class ServiceState(
    val signedIn: Boolean, val serverUrl: String?, val deviceName: String?, val online: Boolean?,
    val lastCheckMillis: Long?, val pausedUntilMillis: Long?, val revoked: Boolean,
    val needsYou: List<NeedsYou>, val waiting: List<Waiting>, val recent: List<RecentEvent>,
    val emulators: List<EmulatorRow>, val settings: DesktopSettings, val appVersion: String,
)
@Serializable data class DesktopSettings(val autoApply: Boolean = true, val notifications: Boolean = true,
    val startAtLogin: Boolean = true, val trayIcon: Boolean = true, val autoUpdate: Boolean = true, val edenFolder: String? = null)
class DesktopService(paths: DesktopPaths, api: (url: String, key: String) -> Api, fs: Fs, notifier: Notifications, clock: () -> Long) {
    val state: StateFlow<ServiceState>
    suspend fun run()
    fun syncNow(); fun pause(millis: Long); fun resume()
    fun setCredentials(url: String, key: String, deviceName: String); fun signOut()
    fun updateSettings(s: DesktopSettings)
}
```
`NeedsYou(kind: "conflict" | "firstSync", title: String, webPath: String)`, `Waiting(title: String, fromDevice: String?, sinceMillis: Long)`, `RecentEvent(text: String, atMillis: Long)` (last 10), `EmulatorRow(id: String, name: String, folder: String, games: Int, running: Boolean)`. Conflicts/first-sync come from the server's existing endpoints the Android app already uses for its Conflicts screen.
- Behaviour: StateStore at `paths.state/state.json`; key file `paths.state/device.key` mode 0600; LocalBackups under `paths.data/backups`; `SyncSession(platform = "linux", shizukuOk = { true }, applier = DeliveryApplierOptions(configAndVault = false))`; registry = only `EdenModule(EdenLayout.Linux(...))`; `PauseState` persisted in `paths.state/pause.json`: while paused no session runs; on expiry or `resume()` a session starts (its first work is a full scan). Notifications (when enabled): one per waiting delivery ("<Game> waits for Eden to close"), one per conflict ("<Game> has two different saves"), revoked/signed out, server unreachable ≥ 30 min (once until it recovers).

- [ ] **Step 1: Failing tests:** `key file is written with mode 0600`; `paused across a restart stays paused until expiry, then scans`; `revoked stops the session and notifies once`; `waiting delivery notifies once`; `unreachable for 30 minutes notifies once and again only after recovery`; `config delivery acked Failed on linux` (end to end with MockWebServer).
- [ ] **Step 2:** Run → FAIL. **Step 3:** Implement. **Step 4:** `./gradlew :desktop:test` pass.
- [ ] **Step 5:** Commit `feat(desktop): the background sync service`.

### Task 8: Local socket between service and UI

**Files:**
- Create: `android/desktop/src/main/kotlin/dev/tandem/desktop/ipc/Protocol.kt`, `IpcServer.kt`, `IpcClient.kt`.
- Test: `android/desktop/src/test/.../ipc/IpcTest.kt`.

**Interfaces:**
- Produces: JSON lines over `UnixDomainSocketAddress` at `paths.runtime/tandem/ui.sock` (dir created 0700). First line from server: `{"type":"hello","protocol":1,"appVersion":"…"}`. Requests (`type`): `getState`, `syncNow`, `pause{millis}`, `resume`, `setCredentials{url,key,deviceName}`, `signOut`, `updateSettings{settings}`, `checkUpdate`, `uninstall`. Server pushes `{"type":"state","state":ServiceState}` on every change. `class IpcClient(socket: Path) { val state: StateFlow<ServiceState?>; val connected: StateFlow<Boolean>; val serverProtocol: Int?; suspend fun send(req: IpcRequest) }`. `const val IPC_PROTOCOL = 1`.

- [ ] **Step 1: Failing tests:** `client receives hello and state`, `requests reach the service`, `socket dir is 0700`, `client reports not connected when no service`, `protocol mismatch is visible to the client`.
- [ ] **Step 2:** Run → FAIL. **Step 3:** Implement. **Step 4:** `./gradlew :desktop:test` pass.
- [ ] **Step 5:** Commit `feat(desktop): the service and UI talk over a local socket`.

### Task 9: Window, settings and first-launch setup

**Files:**
- Create in `android/desktop/src/main/kotlin/dev/tandem/desktop/ui/`: `Theme.kt` (tokens from `web/src/styles/tokens.css`, both themes, fonts copied to `android/desktop/src/main/resources/font/`), `StatusSheet.kt`, `SettingsPage.kt`, `Setup.kt`, `WindowApp.kt`.
- Test: `android/desktop/src/test/.../ui/StatusSheetTest.kt`, `SetupTest.kt`, `SettingsPageTest.kt` (Compose desktop UI tests).

**Interfaces:**
- Consumes: `IpcClient`, `ServiceState`, `DesktopSettings` (Tasks 7–8); `ApiClient` from `:core` for setup (server-info check, redeem pairing code, sign in).
- Produces: `fun statusTitle(s: ServiceState): Pair<String, Tone>` with `enum class Tone { Ink, Wait, Fault }`: not connected to service → ("Not syncing", Fault); revoked/signed out → ("Signed out", Fault); needsYou n>0 → ("$n save(s) to choose", Fault); paused → ("Paused until HH:mm", Wait); waiting n>0 → ("Waiting for Eden to close", Wait); offline → ("Can't reach the server", Wait); else ("Synced", Ink).
- Copy exactly as in the mockups. Window sections in order: Needs you, Waiting for Eden to close, Recent, Emulators on this PC; empty ones hidden; bottom bar Settings · Sync now · Open web UI ↗. "Choose ↗" opens `serverUrl + webPath` with `xdg-open`. Not connected → red line "Tandem isn't syncing" + action "Start syncing" (`systemctl --user start tandem`). Setup steps 1–4 as in `linux-setup.html`; Finish calls the installer (Task 11) and `setCredentials`. Keyboard: arrows/Tab move the focus row, Enter activates, Esc back.

- [ ] **Step 1: Failing tests:** `statusTitle` table for every row above; `empty sections are hidden`; `choose opens the web page path`; `not connected shows Start syncing`; `setup refuses a server that does not answer server-info`; `settings toggle sends updateSettings`.
- [ ] **Step 2:** Run → FAIL. **Step 3:** Implement. **Step 4:** `./gradlew :desktop:test` pass; render the window with fixture state to PNG (Compose `ImageComposeScene`) for both themes and look at it.
- [ ] **Step 5:** Commit `feat(desktop): status window, settings and first-launch setup`.

### Task 10: Tray icon

**Files:**
- Create: `android/desktop/src/main/kotlin/dev/tandem/desktop/tray/Tray.kt` (StatusNotifierItem + com.canonical.dbusmenu over D-Bus), `TrayIcons.kt` (the two-block mark, four states, rendered to ARGB pixmaps 22/32/48 px).
- Test: `android/desktop/src/test/.../tray/TrayModelTest.kt`.

**Interfaces:**
- Produces: `fun trayModel(s: ServiceState?, connected: Boolean): TrayModel` with `TrayModel(icon: TrayIcon /* Synced | Waiting | Fault | Off */, statusLine: String, subLine: String, items: List<TrayItem>)`; items in order: Open Tandem, Open web UI, Sync now, "Pause syncing for 1 hour" (or "Resume syncing" while paused), separator, Hide tray icon (note "Syncing keeps running without it.").

- [ ] **Step 1: Failing tests:** model per state (synced, waiting, needs you, paused, not connected); `hide tray icon updates settings`.
- [ ] **Step 2:** Run → FAIL. **Step 3:** Implement; manual check on KDE that the icon appears and the menu works. **Step 4:** `./gradlew :desktop:test` pass.
- [ ] **Step 5:** Commit `feat(desktop): tray icon and menu`.

### Task 11: Entry point, installer, upgrade and uninstall

**Files:**
- Create: `android/desktop/src/main/kotlin/dev/tandem/desktop/Main.kt` (`tandem service` | `tandem ui` | no args = ui), `install/Installer.kt`.
- Test: `android/desktop/src/test/.../install/InstallerTest.kt` (temp `$HOME`, fake `systemctl` runner).

**Interfaces:**
- Produces: `class Installer(home: File, appImage: File?, run: (List<String>) -> Int)`: `install(startAtLogin, tray, menuEntry)` copies `$APPIMAGE` to `~/.local/share/tandem/Tandem.AppImage` (atomic), writes `~/.config/systemd/user/tandem.service` (`ExecStart=<installed> service`, `Restart=on-failure`, `WantedBy=default.target`), `~/.config/autostart/tandem-tray.desktop` (`Exec=<installed> ui --tray`), `~/.local/share/applications/tandem.desktop`, icon in `~/.local/share/icons/hicolor/256x256/apps/tandem.png`, then `systemctl --user daemon-reload` and `enable --now tandem`; `installedVersion(): String?`; `upgradeFrom(newer: File)`; `uninstall()` (disable --now, remove those files and the installed AppImage, keep state and backups, return their paths). Without systemd (`systemctl` missing or failing), write `~/.config/autostart/tandem-service.desktop` with `Exec=<installed> service` instead. On `ui` start: if `$APPIMAGE` is set and differs from the installed copy → newer: prompt "Update the installed Tandem to X?"; same/older: exec the installed copy's ui and exit. Only one service per user (lock file `paths.runtime/tandem/service.lock`).

- [ ] **Step 1: Failing tests:** `install writes unit, desktop entries and icon`; `install without systemd uses an autostart entry`; `uninstall keeps state and backups`; `newer download offers an upgrade`; `older download opens the installed copy`; `second service exits when the lock is held`.
- [ ] **Step 2:** Run → FAIL. **Step 3:** Implement. **Step 4:** `./gradlew :desktop:test` pass.
- [ ] **Step 5:** Commit `feat(desktop): one-file install, upgrade and uninstall`.

### Task 12: Signed self-update

**Files:**
- Create: `android/desktop/src/main/kotlin/dev/tandem/desktop/update/DesktopUpdater.kt`, `Ed25519Check.kt`; public key resource `android/desktop/src/main/resources/update-key.pub` (generated in Task 13).
- Test: `android/desktop/src/test/.../update/DesktopUpdaterTest.kt`.

**Interfaces:**
- Consumes: `Release`, `ReleaseTag`, `Decision`, `UpdateStore` from `:core`; `Installer.upgradeFrom`; `SessionHost.installUpdateIfIdle` (Task 2) with `installBlocker`.
- Produces: `DesktopUpdater(repo: String = System.getenv("TANDEM_UPDATE_REPO") ?: "YoruDev-Ryland/Tandem", publicKey: PublicKey, ...)`: `check()`, `wantsInstall()`, `install()`; same cadence as Android; downloads `Tandem-x86_64.AppImage` and `.sig`, verifies with JDK `Signature.getInstance("Ed25519")`, then replaces atomically and restarts (`systemctl --user restart tandem`, relaunch ui). Off when `DesktopSettings.autoUpdate` is false (Check now still works and installs on request).

- [ ] **Step 1: Failing tests:** `a valid signature installs`; `a bad signature is refused and nothing is replaced`; `a missing sig asset is refused`; `waits while sync is busy` (installBlocker non-null).
- [ ] **Step 2:** Run → FAIL. **Step 3:** Implement with a test key pair generated in the test. **Step 4:** `./gradlew :desktop:test` pass.
- [ ] **Step 5:** Commit `feat(desktop): signed self-update from GitHub releases`.

### Task 13: AppImage build, release and signing key

**Files:**
- Create: `android/desktop/packaging/build-appimage.sh` (runs `:desktop:createReleaseDistributable` with a jlinked Java 21 runtime, assembles an AppDir with `AppRun` → `bin/Tandem`, the `.desktop` and icon, runs `appimagetool`), `android/desktop/packaging/tandem.desktop`, icon PNG.
- Modify: `.github/workflows/release.yml` (job `linux`: ubuntu, JDK 21, build the AppImage with `TANDEM_VERSION_*` env like the APK, write `.sha256`, sign with `openssl pkeyutl -sign -rawin -inkey` from secret `LINUX_UPDATE_SIGNING_KEY` into `.sig`, verify against `update-key.pub`, attach the three assets), `.github/workflows/ci.yml` (`:desktop:test`).
- Owner-approved setup (not committed): generate `~/.config/tandem/linux-update-ed25519.pem` with `openssl genpkey -algorithm ed25519`, export the public half to `update-key.pub` (committed), and `gh secret set LINUX_UPDATE_SIGNING_KEY < ~/.config/tandem/linux-update-ed25519.pem`.

- [ ] **Step 1:** Build locally: `android/desktop/packaging/build-appimage.sh` → `Tandem-x86_64.AppImage`; run `./Tandem-x86_64.AppImage --version` → prints the version.
- [ ] **Step 2:** Sign locally with the key and verify with the app's check (`tandem verify <file> <sig>` hidden subcommand or a test) → OK.
- [ ] **Step 3:** Commit `build(desktop): AppImage packaging and release job`.

### Task 14: Docs

**Files:** `README.md` (Linux PC section: download, first run, what syncs, uninstall, fractional-scaling note; Linux column in the emulator table; requirements row), `CHANGELOG.md` (new version entry), `docs/FEATURES.md` (tick what shipped).

- [ ] **Step 1:** Write them. **Step 2:** Commit `docs: Tandem for Linux`.

### Task 15: End-to-end check on the owner's PC (with the owner)

Not a code task: before merge, on this PC with the locally built AppImage — first run and pairing; a save from a handheld arrives only after Eden closes; a save made on the PC reaches a handheld; a conflict shows in the window and as a notification; reboot keeps syncing; uninstall cleans up. Record results in the ledger.
