package io.zeroxkey.core.internal

import io.zeroxkey.core.models.Session
import io.zeroxkey.core.testing.MockGateway
import io.zeroxkey.crypto.models.RawP256KeyPair
import io.zeroxkey.http.utils.ActivityPollerConfig
import io.zeroxkey.http.utils.ZeroXKeyHttpError
import io.zeroxkey.stamper.Stamper
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class WalletExportTest {
    private val fixture = Json.parseToJsonElement(
        javaClass.getResource("/fixtures/export-bundle.json")!!.readText()
    ).jsonObject
    private val mnemonicCase = fixture.getValue("cases").jsonArray.first().jsonObject
    private val bundle = mnemonicCase.getValue("bundle").jsonPrimitive.content
    private val mnemonic = mnemonicCase.getValue("expected").jsonPrimitive.content
    private val organizationId = fixture.getValue("organizationId").jsonPrimitive.content
    private val target = fixture.getValue("embedded").jsonObject.let {
        fun hex(name: String) = it.getValue(name).jsonPrimitive.content
        RawP256KeyPair(hex("publicKeyUncompressed"), hex("publicKey"), hex("privateKey"))
    }
    private val sessionKey = target // any valid pair signs the requests
    private val gateway = MockGateway()
    private val client = gateway.client(Stamper(sessionKey.component2(), sessionKey.component3()), organizationId = organizationId)

    private var now = 1_800_000_000_000L
    private val saved = mutableMapOf<String, PendingExport>()
    private val store = object : PendingExportStore {
        override fun save(activityId: String, export: PendingExport) { saved[activityId] = export }
        override fun load(activityId: String) = saved[activityId]
        override fun activityIds() = saved.keys.toList()
        override fun delete(activityId: String) { saved.remove(activityId) }
    }

    /** Every use is a new object, as after an app restart. */
    private fun export() = WalletExport(
        store = store,
        signerOverride = fixture.getValue("signerPublicKey").jsonPrimitive.content,
        poller = ActivityPollerConfig(intervalMs = 0, numRetries = 2),
        nowMillis = { now },
        generateKeyPair = { target },
    )

    private fun session(userId: String = "user-1") =
        Session(userId, organizationId, 0.0, "900", "pk", "token", "SESSION_TYPE_READ_WRITE")

    private val submit = "/api/public/v1/submit/export_wallet"
    private val read = "/api/public/v1/query/get_activity"

    private fun activity(status: String, result: String = "{}") =
        MockGateway.activityWithStatus("ACTIVITY_TYPE_EXPORT_WALLET", "ACTIVITY_STATUS_$status", id = "export-1")
            .replace(""""result":{}""", """"result":$result""")

    private val done = activity(
        "COMPLETED", """{"exportWalletResult":{"walletId":"w","exportBundle":${JsonPrimitive(bundle)}}}""",
    )

    private suspend fun held(status: String = "AUTHENTICATORS_NEEDED") {
        gateway.json(submit, activity(status))
        gateway.json(read, activity(status))
        val error = assertFailsWith<ZeroXKeyHttpError.ActivityNotCompleted> { export().start(client, session(), "w") }
        assertEquals("export-1", error.activity.id)
        assertEquals("fp", error.activity.fingerprint)
    }

    @AfterTest
    fun tearDown() = gateway.close()

    @Test
    fun `an export that need not wait stores nothing`() = runTest {
        gateway.json(submit, done)
        assertEquals(mnemonic, export().start(client, session(), "w"))
        assertEquals(emptyMap(), saved)
    }

    @Test
    fun `an export held for MFA is finished after the approval`() = runTest {
        held()
        assertEquals(setOf("export-1"), saved.keys)

        // Not approved yet: the same answer again, and the key stays.
        assertFailsWith<ZeroXKeyHttpError.ActivityNotCompleted.AuthenticatorsNeeded> { export().resume(client, session(), "export-1") }
        assertEquals(setOf("export-1"), saved.keys)

        // Approved, still running at the first read.
        val answers = ArrayDeque(listOf(activity("PENDING"), done))
        gateway.route(read) { MockResponse(body = answers.removeFirst()) }
        assertEquals(mnemonic, export().resume(client, session(), "export-1"))
        assertEquals(emptyMap(), saved)
        assertEquals(1, gateway.requestsTo(submit).size, "the export is submitted once")
    }

    @Test
    fun `an export waiting for approvers is kept too`() = runTest {
        held("CONSENSUS_NEEDED")
        gateway.json(read, done)
        assertEquals(mnemonic, export().resume(client, session(), "export-1"))
    }

    @Test
    fun `the key survives a network failure and goes with a refusal`() = runTest {
        held()
        gateway.json(read, "{}", 503)
        assertFailsWith<ZeroXKeyHttpError.RequestFailed> { export().resume(client, session(), "export-1") }
        assertEquals(setOf("export-1"), saved.keys)

        gateway.json(read, activity("REJECTED"))
        assertFailsWith<ZeroXKeyHttpError.ActivityNotCompleted.Rejected> { export().resume(client, session(), "export-1") }
        assertEquals(emptyMap(), saved)
    }

    @Test
    fun `an export refused at once stores nothing`() = runTest {
        gateway.json(submit, activity("FAILED"))
        assertFailsWith<ZeroXKeyHttpError.ActivityNotCompleted.Failed> { export().start(client, session(), "w") }
        assertEquals(emptyMap(), saved)
    }

    @Test
    fun `another user can neither finish nor remove the export`() = runTest {
        held()
        gateway.json(read, done)
        assertFailsWith<IllegalStateException> { export().resume(client, session("user-2"), "export-1") }
        export().discardOf(session("user-2"))
        assertEquals(setOf("export-1"), saved.keys)
    }

    @Test
    fun `discarding, signing out and age delete the key`() = runTest {
        held()
        export().discard("export-1")
        assertEquals(emptyMap(), saved)

        held()
        export().discardOf(session())
        assertEquals(emptyMap(), saved)

        held()
        now += WalletExport.MAX_AGE_MILLIS
        export().purge()
        assertEquals(setOf("export-1"), saved.keys)
        now += 1
        assertFailsWith<IllegalStateException> { export().resume(client, session(), "export-1") }
        export().purge()
        assertEquals(emptyMap(), saved)
    }

    @Test
    fun `a storage failure does not hide the waiting activity`() = runTest {
        gateway.json(submit, activity("AUTHENTICATORS_NEEDED"))
        val broken = object : PendingExportStore by store {
            override fun save(activityId: String, export: PendingExport) = throw IllegalStateException("no storage")
        }
        val error = assertFailsWith<ZeroXKeyHttpError.ActivityNotCompleted.AuthenticatorsNeeded> {
            WalletExport(broken, signerOverride = null).start(client, session(), "w")
        }
        assertEquals("export-1", error.activity.id)
        assertEquals("no storage", error.suppressed.single().message)
    }

    @Test
    fun `the key is not printed`() {
        assertFalse(target.component3() in PendingExport("o", "u", target.component3(), 0).toString())
    }
}
