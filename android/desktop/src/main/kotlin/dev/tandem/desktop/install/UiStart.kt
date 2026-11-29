package dev.tandem.desktop.install

import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What `tandem ui` does before it shows anything. The AppImage it runs from is looked at first, before the
 * single-UI lock, so a newer download is offered as an upgrade even while the installed tray holds the lock.
 * [prompt] shows "Update the installed Tandem to X?" and blocks until it is answered: it calls `update` (which
 * returns null, or what went wrong) or `keep`, or neither when closed.
 */
class UiStart(
    private val dir: File,
    private val installer: Installer,
    private val appImage: File?,
    private val myVersion: String,
    private val serviceLock: File,
    private val prompt: (version: String, installedVersion: String?, update: () -> String?, keep: () -> Unit) -> Unit,
    private val spawn: (List<String>) -> Unit = ::spawnDetached,
    private val log: (String) -> Unit = {},
) {
    /** This process is the UI and holds the returned instance; null when it is done and should exit. */
    fun start(trayOnly: Boolean, onRelaunch: () -> Unit, onShow: () -> Unit, onOpen: (String) -> Unit = {}): UiInstance? {
        when (val d = launchDecision(appImage, installer.installed, installer::installedVersion, myVersion)) {
            Launch.OpenInstalled -> { openInstalled(trayOnly); return null }
            is Launch.OfferUpgrade -> {
                prompt(d.version, installer.installedVersion(), {
                    try {
                        installer.upgradeFrom(appImage!!)
                        if (!installer.restartService(serviceLock)) log("the service runs the old version until it restarts")
                        // The running UI (the tray, usually) restarts itself from the new copy; else start it.
                        if (!UiInstance.tell(dir, UiInstance.RELAUNCH)) spawnInstalled(false)
                        null
                    } catch (e: Exception) {
                        "The update failed (${e.message ?: e.javaClass.simpleName}). The installed copy is unchanged."
                    }
                }, { openInstalled(false) })
                return null
            }
            Launch.RunHere -> {}
        }
        val claimed = UiInstance.claim(dir, onRelaunch = onRelaunch, onOpen = onOpen, onShow = onShow)
        if (claimed == null && !trayOnly && !UiInstance.askToShow(dir)) log("another Tandem window is starting")
        return claimed
    }

    /** The installed copy's window: the running UI shows it, else the installed copy starts. */
    private fun openInstalled(trayOnly: Boolean) {
        if (UiInstance.isRunning(dir)) { if (!trayOnly) UiInstance.askToShow(dir); return }
        spawnInstalled(trayOnly)
    }

    private fun spawnInstalled(trayOnly: Boolean) =
        spawn(listOf(installer.installed.path, "ui") + if (trayOnly) listOf("--tray") else emptyList())
}

/**
 * The service a first run keeps inside the UI process (from the downloaded file) so setup has one to talk to,
 * until [finish] hands over to the installed one. [launch] starts it and returns its job.
 */
class FirstRunService(private val launch: () -> Job, private val stopTimeoutMillis: Long = 10_000, private val startTimeoutMillis: Long = 30_000) {
    @Volatile var job: Job? = null
        private set

    fun start() { job = launch() }

    /**
     * Stops the in-process service (bounded), [install]s, and waits until [connected] says the installed service
     * answers. If the install fails, the in-process service is started again and the failure is thrown, so setup
     * shows it and Finish can be pressed again.
     */
    suspend fun finish(connected: StateFlow<Boolean>, install: () -> Unit) {
        val temp = job
        if (temp != null) {
            withTimeoutOrNull(stopTimeoutMillis) { temp.cancelAndJoin() }
                ?: throw IOException("the setup service didn't stop")
            job = null
            withTimeoutOrNull(5_000) { connected.first { !it } }
        }
        try {
            withContext(Dispatchers.IO) { install() }
        } catch (e: Exception) {
            if (temp != null) start()
            throw e
        }
        withTimeoutOrNull(startTimeoutMillis) { connected.first { it } }
            ?: throw IOException("the background service didn't start")
    }
}
