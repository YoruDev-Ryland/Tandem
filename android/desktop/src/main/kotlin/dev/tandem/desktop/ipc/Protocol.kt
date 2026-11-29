package dev.tandem.desktop.ipc

import dev.tandem.desktop.service.DesktopSettings
import dev.tandem.desktop.service.ServiceState
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Bumped when a request or message changes in a way an older peer can't read. The first line the server sends says which it speaks. */
const val IPC_PROTOCOL = 1

/** One JSON object per line; the `type` field says which request or message it is. */
internal val ipcJson = Json { classDiscriminator = "type"; ignoreUnknownKeys = true; encodeDefaults = true }

/** What the tray and window ask of the service. */
@Serializable
sealed interface IpcRequest {
    /** Answered with a [IpcMessage.State]. */
    @Serializable @SerialName("getState") data object GetState : IpcRequest
    @Serializable @SerialName("syncNow") data object SyncNow : IpcRequest
    @Serializable @SerialName("pause") data class Pause(val millis: Long) : IpcRequest
    @Serializable @SerialName("resume") data object Resume : IpcRequest

    /** Carries the device key: [toString] hides it, and nothing logs a request body. */
    @Serializable @SerialName("setCredentials")
    data class SetCredentials(val url: String, val key: String, val deviceName: String, val deviceId: String? = null) : IpcRequest {
        override fun toString() = "SetCredentials(url=$url, key=<hidden>, deviceName=$deviceName)"
    }
    @Serializable @SerialName("signOut") data object SignOut : IpcRequest
    @Serializable @SerialName("updateSettings") data class UpdateSettings(val settings: DesktopSettings) : IpcRequest

    /** Settings' Check now: answered with an [IpcMessage.UpdateCheck] (`not_supported` where no updater runs). */
    @Serializable @SerialName("checkUpdate") data object CheckUpdate : IpcRequest
    @Serializable @SerialName("uninstall") data object Uninstall : IpcRequest
    /** Exit (no reply): an upgrade without systemd restarts the service this way. Additive. */
    @Serializable @SerialName("shutdown") data object Shutdown : IpcRequest
}

/** What the service says to the tray and window. */
@Serializable
sealed interface IpcMessage {
    /** The first line of every connection. */
    @Serializable @SerialName("hello") data class Hello(val protocol: Int, val appVersion: String) : IpcMessage

    /** Sent right after the hello, on every change, and as the answer to getState. */
    @Serializable @SerialName("state") data class State(val state: ServiceState) : IpcMessage

    /** [code]: `bad_request`, `too_large`, `not_supported`, `internal_error`. [message] is for people and never echoes a request. */
    @Serializable @SerialName("error") data class Error(val code: String, val message: String? = null) : IpcMessage

    /** The answer to uninstall: Tandem is removed; [kept] are the folders left in place (state, backups). Additive. */
    @Serializable @SerialName("uninstalled") data class Uninstalled(val kept: List<String>) : IpcMessage

    /**
     * The answer to checkUpdate, in words for the version row: "Up to date (0.2.0)", "Updating to 0.2.1…",
     * "Couldn't check: …" ([failed]). Additive.
     */
    @Serializable @SerialName("updateCheck") data class UpdateCheck(val text: String, val failed: Boolean = false) : IpcMessage
}

internal fun encodeLine(m: IpcMessage): String = ipcJson.encodeToString(IpcMessage.serializer(), m) + "\n"
internal fun encodeLine(r: IpcRequest): String = ipcJson.encodeToString(IpcRequest.serializer(), r) + "\n"
