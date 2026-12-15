package dev.tandem.app.service

import dev.tandem.app.api.Api
import dev.tandem.app.model.DeviceStatusRequest

/**
 * Passes calls through and remembers the last status the server accepted (for the Shizuku-off report), but only
 * while [token]'s session is live.
 */
class StatusRecordingApi(
    private val inner: Api,
    private val flows: SessionFlows,
    private val token: SessionFlows.Token,
    private val onStatus: (DeviceStatusRequest) -> Unit,
) : Api by inner {
    override suspend fun putStatus(req: DeviceStatusRequest) {
        inner.putStatus(req)
        record(req)
    }

    override suspend fun putStatus(req: DeviceStatusRequest, callTimeoutMillis: Long) {
        inner.putStatus(req, callTimeoutMillis)
        record(req)
    }

    /** A call that returns after its session ended must not replace what the Shizuku-off report resends. */
    private fun record(req: DeviceStatusRequest) = flows.ifLive(token) { onStatus(req) }
}
