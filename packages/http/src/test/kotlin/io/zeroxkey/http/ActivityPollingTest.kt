package io.zeroxkey.http

import io.zeroxkey.http.TransportSecurity.DANGEROUSLY_ALLOW_CLEARTEXT_LOOPBACK
import io.zeroxkey.http.utils.ActivityPollerConfig
import io.zeroxkey.http.utils.ZeroXKeyHttpError
import io.zeroxkey.stamper.Stamper
import io.zeroxkey.types.TApproveActivityBody
import io.zeroxkey.types.TCreateUserTagBody
import io.zeroxkey.types.TRejectActivityBody
import io.zeroxkey.types.V1ActivityStatus
import io.zeroxkey.types.V1ActivityType
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ActivityPollingTest {

    private fun activity(status: String, type: String = "ACTIVITY_TYPE_SIGN_RAW_PAYLOAD_V2") = MockResponse(
        body = """{"activity":{"id":"target","organizationId":"sub-org","status":"ACTIVITY_STATUS_$status",
            "type":"$type","intent":{},"result":{},"votes":[],"fingerprint":"sha256:target",
            "canApprove":false,"canReject":false,"timestampMs":"1",
            "createdAt":{"seconds":"1","nanos":"0"},"updatedAt":{"seconds":"1","nanos":"0"}}}""",
    )

    private suspend fun withClient(
        vararg responses: MockResponse,
        block: suspend (ZeroXKeyClient, List<RecordedRequest>) -> Unit,
    ) {
        val server = MockWebServer()
        // Answers an unexpected request at once instead of leaving it waiting.
        val queue = ArrayDeque(responses.toList())
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return queue.removeFirstOrNull() ?: MockResponse(code = 404)
            }
        }
        server.start()
        try {
            block(
                ZeroXKeyClient(
                    apiBaseUrl = server.url("/").toString().trimEnd('/'),
                    stamper = Stamper(apiPublicKey = PUBLIC_KEY, apiPrivateKey = PRIVATE_KEY),
                    organizationId = "parent-org",
                    activityPoller = ActivityPollerConfig(intervalMs = 0, numRetries = 1),
                    transportSecurity = DANGEROUSLY_ALLOW_CLEARTEXT_LOOPBACK,
                ),
                requests,
            )
        } finally {
            server.close()
        }
    }

    /** The server answers a vote with the activity it was cast on, which may wait for more approvers. */
    @Test
    fun `a vote returns the voted activity without polling it`() = runTest {
        withClient(activity("CONSENSUS_NEEDED"), activity("PENDING")) { client, requests ->
            val approved = client.approveActivity(TApproveActivityBody(organizationId = "sub-org", fingerprint = "sha256:target"))
            assertEquals("target", approved.activity.id)
            assertEquals(V1ActivityStatus.ACTIVITY_STATUS_CONSENSUS_NEEDED, approved.activity.status)
            assertEquals(V1ActivityType.ACTIVITY_TYPE_SIGN_RAW_PAYLOAD_V2, approved.activity.type)

            val rejected = client.rejectActivity(TRejectActivityBody(organizationId = "sub-org", fingerprint = "sha256:target"))
            assertEquals(V1ActivityStatus.ACTIVITY_STATUS_PENDING, rejected.activity.status)
            assertEquals(2, requests.size)
        }
    }

    @Test
    fun `polling asks the organization the activity belongs to`() = runTest {
        withClient(
            activity("PENDING", "ACTIVITY_TYPE_CREATE_USER_TAG"),
            activity("COMPLETED", "ACTIVITY_TYPE_CREATE_USER_TAG"),
        ) { client, requests ->
            // The stub carries no result, which is reported only after polling.
            assertFailsWith<ZeroXKeyHttpError.ActivityNotCompleted> {
                client.createUserTag(TCreateUserTagBody(organizationId = "sub-org", userTagName = "tag", userIds = emptyList()))
            }
            assertEquals(2, requests.size)
            val poll = requests[1]
            assertEquals("/public/v1/query/get_activity", poll.url.encodedPath)
            val body = Json.parseToJsonElement(poll.body!!.utf8()).jsonObject
            assertEquals("sub-org", body.getValue("organizationId").jsonPrimitive.content)
            assertEquals("target", body.getValue("activityId").jsonPrimitive.content)
        }
    }

    private companion object {
        // Generated for this test; belongs to no account.
        const val PRIVATE_KEY = "0000000000000000000000000000000000000000000000000000000000000001"
        const val PUBLIC_KEY = "036b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296"
    }
}
