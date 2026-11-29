# Tandem feature list

As of 2026-11-29. Tandem 0.1.4 is released; 0.2.0 (the Linux client) is in progress.
Checked items are shipped; unchecked items are planned. Tick items as they
ship and add new ones under the section they belong to.

## Server

- [x] One Docker container, linux/amd64 and linux/arm64 images on ghcr.io
- [x] SQLite or Postgres database, migrations at start-up with a database snapshot first
- [x] Accounts: first account becomes admin, registration toggle, `ADMIN_EMAIL`
- [x] Several users per server, each with their own saves
- [x] Device pairing by code or QR, per-device keys, revoke a device
- [x] Saves and save states stored with the last 30 versions each
- [x] Pinned versions and variants (kept alternatives of a save)
- [x] Conflicts and first-sync reviews: nothing overwritten, the user chooses
- [x] Deliveries only to devices that have the game installed
- [x] Config bundles: back up per device, config groups, paths kept per device
- [x] Vault: BIOS, keys, firmware and system files, offered to a device on request
- [x] Lost & found for saves of deleted games
- [x] Live updates to devices and the web over server-sent events
- [x] Notifications: ntfy, Discord, webhooks; silent-device alerts
- [x] Game names from public title lists; cover art and case spines from libretro-thumbnails and GameTDB
- [x] Scheduled backups to a folder or S3, optional encryption, restore command
- [x] Free-space floor (`MIN_FREE_BYTES`): uploads refused below it
- [x] Storage figures by emulator, game and kind (0.1.4)
- [x] Move the stored files to another folder while running, with a short device hold (0.1.4)
- [x] Change email, in the web UI and as an admin command (0.1.4)
- [x] Admin commands: list-users, create-user, reset-password, change-email, revoke-device
- [x] OpenAPI description at `/v1/openapi.json`
- [x] Reports its real version (0.1.4)

## Android app

- [x] Watches emulator folders through Shizuku; no launcher
- [x] Uploads a save as soon as the emulator writes it
- [x] Never writes while the emulator runs; incoming saves wait until it closes
- [x] Backs up whatever it overwrites on the device
- [x] Auto-apply switch for incoming saves
- [x] Finds each emulator's folders and installed games itself, including config path overrides
- [x] One active variant per emulator (for example Eden stable or a fork)
- [x] First-sync review when a device already has saves
- [x] Settles conflicts on the device
- [x] Library shelf of case spines with each device's sync state
- [x] New-device setup flow, sign-in or pairing QR
- [x] Shows a wait, not an error, while the server is moving files (0.1.4)
- [x] Fully usable with D-pad and face buttons
- [x] Self-updates from GitHub releases, silently while Shizuku runs
- [ ] Several emulator profiles per device (v1 assumes one)

## Web UI

- [x] Home: an attention list of what needs you, with marks on each page tab
- [x] Games: shelf of case spines, cover card, per-device state; arrow keys and mouse wheel (0.1.4)
- [x] Game page: versions, pin, variants, download, restore
- [x] Conflicts and first-sync review, side by side
- [x] Devices: list, detail, pair a new device by QR
- [x] Configs: groups, solo configs, diffs, editing in the browser, config conflicts
- [x] Vault: upload, list, send to a device
- [x] Lost & found
- [x] Activity log
- [x] Settings: Account, Appearance, Notifications, Retention, Backup, Users (admin)
- [x] Settings › Storage with Map, Bars and Blocks views (0.1.4)
- [x] Move files dialog with checks and progress (admin, 0.1.4)
- [x] Change email form (0.1.4)
- [x] Gamepad controls; light and dark themes; reduced motion

## Emulators

All seven sync on Android today. Linux is starting with Eden saves.

| Emulator | System | Android saves | Android states | Android settings | Linux saves |
| :--- | :--- | :---: | :---: | :---: | :---: |
| Eden | Switch | Yes | No states in Eden | Yes | Yes (saves) |
| RetroArch | Many | Yes | Yes | Yes | Later |
| Dolphin | GameCube, Wii | Yes | Yes | Yes | Later |
| melonDS | DS | Yes | Yes | Yes | Later |
| Azahar | 3DS | Yes | Yes | Yes | Later |
| PPSSPP | PSP | Yes | Yes | Yes | Later |
| Vita3K | PS Vita | Yes | No | Yes | Later |

## Planned

### Linux PC client (0.2.0, saves only)

- [x] Design approved
- [x] Share the sync code between the Android app and a Linux program
- [x] Sync keeps running in the background, started at login
- [x] Sign in or pair with a code from the web UI
- [x] Watch save folders and upload changes
- [x] Detect a running emulator and hold incoming saves until it closes
- [x] Eden on Linux: find its folders (AppImage, package, Flatpak) and its installed games
- [x] Eden saves move between the PC and the handhelds
- [x] Tray icon with status and a short menu
- [x] Window from the tray: one status sheet with what needs you, what is waiting and recent events (no library shelf yet)
- [x] Desktop notifications (save waiting for Eden to close, conflict, sign-in problem)
- [x] Web UI shows a Linux device sensibly (no Shizuku line)
- [x] Install and update the Linux client from GitHub releases (first release pending)

### After that

- [ ] Eden settings on Linux (different file format from Android; own group)
- [ ] More emulators on Linux: RetroArch, Dolphin, melonDS, Azahar, PPSSPP, Vita3K
- [ ] Steam Deck: Desktop and Gaming Mode, EmuDeck and RetroDECK paths
- [ ] Maybe a Decky plugin for status on the Deck
- [ ] Several emulator profiles per device
- [ ] Windows client (no plans yet)

## Release and operations

- [x] Public repository, GPL-3.0
- [x] CI on every push: server, web and app tests
- [x] A `vX.Y.Z` tag builds the server image and the signed APK and publishes the GitHub release
- [x] Home server runs the image and updates through Watchtower
- [x] Nightly backups to the NAS, 7 kept
- [ ] Docker waits for the NAS mount before starting Tandem
