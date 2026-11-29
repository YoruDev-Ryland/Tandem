package dev.tandem.desktop.service

import kotlinx.serialization.Serializable

/** What the service shows the tray and window (served to them by the local socket). */
@Serializable
data class ServiceState(
    val signedIn: Boolean,
    val serverUrl: String?,
    val deviceName: String?,
    /** The server event stream: null while no session runs or before its first connect attempt. */
    val online: Boolean?,
    /** The last time the server answered this PC (a status it accepted, a sync that reached it); null when never. */
    val lastCheckMillis: Long?,
    val pausedUntilMillis: Long?,
    val revoked: Boolean,
    val needsYou: List<NeedsYou>,
    val waiting: List<Waiting>,
    val recent: List<RecentEvent>,
    val emulators: List<EmulatorRow>,
    val settings: DesktopSettings,
    val appVersion: String,
    /** What the updater has to say on Settings' version row; null when nothing. Additive. */
    val update: UpdateNote? = null,
)

/** "Downloading 0.2.1…", "0.2.1 installs once sync is idle (…)", "0.2.1 wasn't installed: …" ([failed]). */
@Serializable
data class UpdateNote(val text: String, val failed: Boolean = false)

/** A conflict this PC is part of: [kind] "conflict" or "firstSync"; [webPath] is the web UI page that settles it. */
@Serializable
data class NeedsYou(val kind: String, val title: String, val webPath: String)

/** A save that arrived while its emulator runs; it is written when the emulator closes. */
@Serializable
data class Waiting(val title: String, val fromDevice: String?, val sinceMillis: Long)

/** "Mario Kart 8 arrived from Thor", "Mario Kart 8 sent to the server": this PC's writes and uploads, the last 10, newest first. */
@Serializable
data class RecentEvent(val text: String, val atMillis: Long)

/** A detected emulator: [folder] is its data folder, [games] how many save items it tracks. */
@Serializable
data class EmulatorRow(val id: String, val name: String, val folder: String, val games: Int, val running: Boolean)

/** The desktop's settings; [edenFolder] overrides Eden's data folder (Settings › Change folder). */
@Serializable
data class DesktopSettings(
    val autoApply: Boolean = true,
    val notifications: Boolean = true,
    val startAtLogin: Boolean = true,
    val trayIcon: Boolean = true,
    val autoUpdate: Boolean = true,
    val edenFolder: String? = null,
)
