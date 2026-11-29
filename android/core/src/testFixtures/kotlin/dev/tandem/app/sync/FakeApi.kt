package dev.tandem.app.sync

import dev.tandem.app.api.Api
import dev.tandem.app.api.ApiException
import dev.tandem.app.model.*
import java.io.ByteArrayInputStream
import java.io.InputStream

/** An [Api] for tests: deliveries, blobs, acks and uploads are scripted or recorded; the rest is unused. */
class FakeApi : Api {
    override suspend fun games(emulator: String?): List<GameRow> = error("unused")
    override suspend fun game(emulatorId: String, gameKey: String): GameDetail = error("unused")
    override suspend fun conflicts(): List<ConflictRow> = error("unused")
    override suspend fun resolveConflict(itemId: String, req: ResolveConflictRequest) = error("unused")
    override suspend fun firstSync(req: BulkFirstSyncRequest) = error("unused")
    override suspend fun configs(): ConfigOverview = error("unused")
    override suspend fun joinGroup(groupId: String, deviceId: String) = error("unused")
    override suspend fun applyConfig(req: ApplyConfigRequest): ApplyConfigResponse = error("unused")
    override suspend fun keepOwn(deviceId: String, emulatorId: String) = error("unused")
    override suspend fun setup(deviceId: String): SetupChecklist = error("unused")
    override suspend fun activity(device: String?, before: Long?, limit: Int): ActivityPage = error("unused")
    override suspend fun devices(): List<DeviceSummary> = error("unused")
    override suspend fun me(): DeviceSummary = error("unused")
    override suspend fun serverInfo(): ServerInfo = error("unused")

    /** Each deliveries() call pops the next list; when empty, returns [standing]. */
    val pages = ArrayDeque<List<DeliveryDto>>()
    var standing: List<DeliveryDto> = emptyList()
    var deliveryCalls = 0
    val blobs = HashMap<String, ByteArray>()
    val acks = mutableListOf<Pair<String, AckRequest>>()
    val ackErrors = HashMap<String, ApiException>()
    var onGetBlob: (String) -> Unit = {}
    val saves = mutableListOf<SaveUploadRequest>()
    val configs = mutableListOf<ConfigUploadRequest>()
    var saveStatus = SaveUploadStatus.Accepted
    var configStatus = SaveUploadStatus.Accepted
    var uploadError: Exception? = null
    private var n = 0

    override suspend fun register(email: String, password: String, deviceName: String) = error("unused")
    override suspend fun login(email: String, password: String, deviceName: String) = error("unused")
    override suspend fun redeemPairing(code: String, deviceName: String) = error("unused")
    override suspend fun putStatus(req: DeviceStatusRequest) {}
    override suspend fun putInstalls(emulatorId: String, games: List<InstalledGame>) = InstallsResponse()
    override suspend fun forget(emulatorIds: List<String>) {}
    override suspend fun missingBlobs(hashes: List<String>): List<String> = hashes
    override suspend fun putBlob(hash: String, size: Long, source: () -> InputStream) { source().use { it.readBytes() } }
    override suspend fun getBlob(hash: String): InputStream {
        onGetBlob(hash)
        return ByteArrayInputStream(blobs[hash] ?: throw ApiException(404, "blob_not_found", "no blob"))
    }
    override suspend fun uploadSave(req: SaveUploadRequest): SaveUploadResponse {
        uploadError?.let { throw it }
        saves += req; n++
        return SaveUploadResponse(saveStatus, "item", "up$n", "up$n")
    }
    override suspend fun uploadConfig(req: ConfigUploadRequest): ConfigUploadResponse {
        uploadError?.let { throw it }
        configs += req; n++
        return ConfigUploadResponse(configStatus, "bundle", "cup$n")
    }
    var deliveriesError: Throwable? = null
    override suspend fun deliveries(): List<DeliveryDto> {
        deliveriesError?.let { throw it }
        deliveryCalls++
        val acked = acks.map { it.first }.toSet()
        return (pages.removeFirstOrNull() ?: standing).filter { it.id !in acked }
    }
    override suspend fun ack(id: String, req: AckRequest) {
        acks += id to req
        ackErrors[id]?.let { throw it }
    }
    var vaultItems: List<VaultItemDto> = emptyList()
    var vaultError: Exception? = null
    var vaultCalls = 0
    override suspend fun vault(): List<VaultItemDto> { vaultCalls++; vaultError?.let { throw it }; return vaultItems }
}
