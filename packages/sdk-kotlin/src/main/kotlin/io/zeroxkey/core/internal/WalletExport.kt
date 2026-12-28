package io.zeroxkey.core.internal

import android.content.Context
import io.zeroxkey.core.models.Session
import io.zeroxkey.crypto.models.RawP256KeyPair
import io.zeroxkey.crypto.decryptExportBundle
import io.zeroxkey.crypto.generateP256KeyPair
import io.zeroxkey.http.ZeroXKeyClient
import io.zeroxkey.http.utils.ActivityPollerConfig
import io.zeroxkey.http.utils.ZeroXKeyHttpError
import io.zeroxkey.stamper.internal.storage.SecureStore
import io.zeroxkey.types.TExportWalletBody
import io.zeroxkey.types.TGetActivityBody
import io.zeroxkey.types.V1Activity
import io.zeroxkey.types.V1ActivityStatus
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The one-time key a waiting export will be encrypted to. [toString] leaves the key out. */
@Serializable
internal data class PendingExport(
    val organizationId: String,
    val userId: String,
    val privateKey: String,
    val createdAtMillis: Long,
) {
    override fun toString() = "PendingExport(organizationId=$organizationId, userId=$userId)"
}

/** Keeps [PendingExport]s by activity ID. */
internal interface PendingExportStore {
    fun save(activityId: String, export: PendingExport)
    fun load(activityId: String): PendingExport?
    fun activityIds(): List<String>
    fun delete(activityId: String)
}

/** Encrypted with an AES key that cannot leave AndroidKeyStore. */
internal class SecurePendingExportStore(private val context: Context) : PendingExportStore {
    override fun save(activityId: String, export: PendingExport) = SecureStore.set(
        context, Json.encodeToString(PendingExport.serializer(), export).toByteArray(), activityId, ACCOUNT,
    )

    override fun load(activityId: String): PendingExport? =
        SecureStore.get(context, activityId, ACCOUNT)?.let { Json.decodeFromString(PendingExport.serializer(), it.decodeToString()) }

    override fun activityIds(): List<String> = SecureStore.listKeys(context, ACCOUNT)

    override fun delete(activityId: String) = SecureStore.delete(context, activityId, ACCOUNT)

    private companion object {
        const val ACCOUNT = "wallet-export"
    }
}

/**
 * Exports a wallet's mnemonic. The bundle is encrypted to a one-time key. It stays in memory unless
 * the activity has to wait for MFA or approvals: then it is stored until the export was read, was
 * refused, is discarded, the user signs out, or [MAX_AGE_MILLIS] have passed.
 */
internal class WalletExport(
    private val store: PendingExportStore,
    private val signerOverride: String?,
    private val poller: ActivityPollerConfig = ActivityPollerConfig(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val generateKeyPair: () -> RawP256KeyPair = ::generateP256KeyPair,
) {
    suspend fun start(client: ZeroXKeyClient, session: Session, walletId: String): String {
        val (targetPublicKey, _, privateKey) = generateKeyPair()
        val export = PendingExport(session.organizationId, session.userId, privateKey, nowMillis())
        val bundle = try {
            client.exportWallet(
                TExportWalletBody(
                    organizationId = session.organizationId, targetPublicKey = targetPublicKey, walletId = walletId,
                )
            ).result.exportBundle
        } catch (e: ZeroXKeyHttpError.ActivityNotCompleted) {
            if (e.activity.status !in REFUSED) {
                // The caller needs the activity in any case, so a storage problem must not replace it.
                runCatching { store.save(e.activity.id, export) }.onFailure(e::addSuppressed)
            }
            throw e
        }
        return decrypt(bundle, export)
    }

    suspend fun resume(client: ZeroXKeyClient, session: Session, activityId: String): String {
        val export = store.load(activityId)?.takeUnless(::isTooOld)
            ?: throw IllegalStateException("No waiting export for activity $activityId on this device")
        check(export.organizationId == session.organizationId && export.userId == session.userId) {
            "The export was started by another user"
        }

        val activity = settledActivity(client, export.organizationId, activityId)
        val bundle = activity.result?.exportWalletResult?.exportBundle
        if (activity.status != V1ActivityStatus.ACTIVITY_STATUS_COMPLETED || bundle == null) {
            if (activity.status in REFUSED) store.delete(activityId)
            throw ZeroXKeyHttpError.ActivityNotCompleted(activity, GET_ACTIVITY)
        }
        return decrypt(bundle, export).also { store.delete(activityId) }
    }

    fun discard(activityId: String) = store.delete(activityId)

    fun discardOf(session: Session) =
        deleteWhere { it.organizationId == session.organizationId && it.userId == session.userId }

    fun purge() = deleteWhere(::isTooOld)

    /** An entry that cannot be read can never be used again, so it goes as well. */
    private fun deleteWhere(condition: (PendingExport) -> Boolean) = store.activityIds().forEach { id ->
        if (runCatching { store.load(id) }.getOrNull()?.let(condition) != false) store.delete(id)
    }

    private fun isTooOld(export: PendingExport) = nowMillis() - export.createdAtMillis > MAX_AGE_MILLIS

    /** An approved activity may still be running for a moment. */
    private suspend fun settledActivity(client: ZeroXKeyClient, organizationId: String, activityId: String): V1Activity {
        var attempt = 0
        while (true) {
            val activity = client.getActivity(TGetActivityBody(activityId = activityId, organizationId = organizationId)).activity
            if (activity.status !in RUNNING || attempt++ >= poller.numRetries) return activity
            delay(poller.intervalMs)
        }
    }

    private fun decrypt(bundle: String, export: PendingExport): String = decryptExportBundle(
        exportBundle = bundle,
        organizationId = export.organizationId,
        embeddedPrivateKey = export.privateKey,
        dangerouslyOverrideSignerPublicKey = signerOverride,
        returnMnemonic = true,
    )

    companion object {
        /** Longer than any activity waits for approvals. */
        const val MAX_AGE_MILLIS = 24 * 60 * 60 * 1000L
        private const val GET_ACTIVITY = "/public/v1/query/get_activity"
        private val RUNNING = setOf(V1ActivityStatus.ACTIVITY_STATUS_CREATED, V1ActivityStatus.ACTIVITY_STATUS_PENDING)
        private val REFUSED = setOf(V1ActivityStatus.ACTIVITY_STATUS_FAILED, V1ActivityStatus.ACTIVITY_STATUS_REJECTED)
    }
}
