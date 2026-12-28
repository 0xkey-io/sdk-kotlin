package io.zeroxkey.core

import io.zeroxkey.core.internal.storage.sessions.AutoRefreshStore
import io.zeroxkey.core.internal.storage.sessions.JwtSessionStore
import io.zeroxkey.core.internal.storage.sessions.SelectedSessionStore
import io.zeroxkey.core.models.AuthState
import io.zeroxkey.core.models.Session
import io.zeroxkey.core.models.SessionStorage.DEFAULT_SESSION_KEY
import io.zeroxkey.core.models.ZeroXKeyConfig
import io.zeroxkey.core.testing.FakeContext
import io.zeroxkey.core.testing.FakeSessionKeys
import io.zeroxkey.core.testing.MockGateway
import io.zeroxkey.core.testing.SessionJwtMint
import io.zeroxkey.http.TransportSecurity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Runs the real [ZeroXKeyContext] on in-memory storage against a local gateway. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionLifecycleTest {
    private val gateway = MockGateway()
    private val mint = SessionJwtMint()
    private lateinit var keys: FakeSessionKeys
    private lateinit var context: FakeContext
    private val expired = mutableListOf<Session>()
    private val refreshed = mutableListOf<Session>()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Default)
        keys = FakeSessionKeys()
        context = FakeContext()
        ZeroXKeyContext.appContext = context
        val config = ZeroXKeyConfig(
            organizationId = "org-parent",
            apiBaseUrl = gateway.apiBaseUrl,
            onSessionExpired = { expired += it },
            onSessionRefreshed = { refreshed += it },
            transportSecurity = TransportSecurity.DANGEROUSLY_ALLOW_CLEARTEXT_LOOPBACK,
            trustAnchors = mint.anchors,
        )
        ZeroXKeyContext::class.java.getDeclaredField("config").apply { isAccessible = true }.set(ZeroXKeyContext, config)
        online()
    }

    @AfterTest
    fun tearDown() = runBlocking {
        ZeroXKeyContext.clearAllSessions()
        ZeroXKeyContext.restoreSelectedSession(context)
        keys.close()
        gateway.close()
        Dispatchers.resetMain()
    }

    private fun online() {
        gateway.json("/api/public/v1/query/get_user", """{"user":{"userId":"user-1","userName":"n","authenticators":[],"apiKeys":[],"userTags":[],"oauthProviders":[],"mfaPolicies":[],"createdAt":{"seconds":"0","nanos":"0"},"updatedAt":{"seconds":"0","nanos":"0"}}}""")
        gateway.json("/api/public/v1/query/list_wallets", """{"wallets":[]}""")
        gateway.json("/api/public/v1/query/list_wallet_accounts", """{"accounts":[]}""")
    }

    private fun failing(code: Int) = listOf("get_user", "list_wallets", "list_wallet_accounts").forEach {
        gateway.json("/api/public/v1/query/$it", """{"code":16,"message":"refused","details":[]}""", code)
    }

    private fun jwt(publicKey: String, lifetimeSeconds: Double = 900.0) = mint.jwt(publicKey, lifetimeSeconds)

    private suspend fun signedIn(lifetimeSeconds: Double = 900.0, autoRefresh: String? = null): Session =
        ZeroXKeyContext.createSession(jwt(ZeroXKeyContext.createKeyPair(), lifetimeSeconds), refreshedSessionTTLSeconds = autoRefresh)

    @Test
    fun `a start without network keeps the user signed in`() = runBlocking {
        val session = signedIn()
        failing(503)

        assertTrue(ZeroXKeyContext.restoreSelectedSession(context))

        assertEquals(AuthState.authenticated, ZeroXKeyContext.authState.value)
        assertEquals(session, ZeroXKeyContext.session.value)
        assertEquals(DEFAULT_SESSION_KEY, SelectedSessionStore.load(context))
    }

    @Test
    fun `a session the server refuses is not restored`() = runBlocking {
        signedIn()
        failing(401)

        assertFalse(ZeroXKeyContext.restoreSelectedSession(context))
        assertEquals(AuthState.unauthenticated, ZeroXKeyContext.authState.value)
        assertNull(ZeroXKeyContext.session.value)
    }

    @Test
    fun `signing in succeeds when loading the user fails`() = runBlocking {
        failing(503)
        val session = signedIn()
        assertEquals(AuthState.authenticated, ZeroXKeyContext.authState.value)
        assertEquals(session, ZeroXKeyContext.session.value)
    }

    @Test
    fun `signing in again replaces the session and its key`() = runBlocking {
        val first = signedIn(autoRefresh = "600")
        val second = signedIn()

        assertNotEquals(first.publicKey, second.publicKey)
        assertEquals(second, ZeroXKeyContext.session.value)
        assertEquals(second, JwtSessionStore.load(context, DEFAULT_SESSION_KEY))
        assertEquals(setOf(second.publicKey), keys.privateKeys.keys.toSet())
        assertNull(AutoRefreshStore.durationSeconds(context, DEFAULT_SESSION_KEY))
        ZeroXKeyContext.refreshUser()
    }

    @Test
    fun `a JWT that does not verify leaves the current session alone`() = runBlocking {
        val session = signedIn()
        val forged = SessionJwtMint().jwt(ZeroXKeyContext.createKeyPair(), 900.0)
        assertTrue(runCatching { ZeroXKeyContext.createSession(forged) }.isFailure)
        // Also one whose key is not on this device.
        assertTrue(runCatching { ZeroXKeyContext.createSession(jwt("02" + "ab".repeat(32))) }.isFailure)

        assertEquals(session, ZeroXKeyContext.session.value)
        assertEquals(session, JwtSessionStore.load(context, DEFAULT_SESSION_KEY))
        assertTrue(session.publicKey in keys.privateKeys)
    }

    private fun answerRefresh() = gateway.route("/api/public/v1/submit/stamp_login") { request ->
        val key = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("parameters")
            .jsonObject.getValue("publicKey").jsonPrimitive.content
        mockwebserver3.MockResponse(
            body = MockGateway.completedActivity(
                "ACTIVITY_TYPE_STAMP_LOGIN", """{"stampLoginResult":{"session":"${jwt(key)}"}}""",
            ),
        )
    }

    private suspend fun eventually(condition: () -> Boolean) = withTimeout(9_000) { while (!condition()) delay(20) }

    @Test
    fun `the automatic refresh keeps the user signed in with the new session`() = runBlocking {
        answerRefresh()
        // The timer fires five seconds before the end, here after about 0.3 s.
        val first = signedIn(lifetimeSeconds = 5.3, autoRefresh = "900")
        eventually { refreshed.isNotEmpty() || expired.isNotEmpty() }

        val stored = assertNotNull(JwtSessionStore.load(context, DEFAULT_SESSION_KEY))
        assertNotEquals(first.publicKey, stored.publicKey)
        assertEquals(emptyList(), expired)
        assertEquals(AuthState.authenticated, ZeroXKeyContext.authState.value)
        assertEquals(stored, ZeroXKeyContext.session.value)
        assertEquals(setOf(stored.publicKey), keys.privateKeys.keys.toSet())
        assertEquals("900", AutoRefreshStore.durationSeconds(context, DEFAULT_SESSION_KEY))
        ZeroXKeyContext.refreshUser()
    }

    @Test
    fun `a failed automatic refresh lets the session run to its end`() = runBlocking {
        gateway.json("/api/public/v1/submit/stamp_login", "{}", 503)
        signedIn(lifetimeSeconds = 5.3, autoRefresh = "900")
        eventually { gateway.requestsTo("/api/public/v1/submit/stamp_login").isNotEmpty() }
        delay(300)
        assertEquals(AuthState.authenticated, ZeroXKeyContext.authState.value)

        eventually { ZeroXKeyContext.authState.value == AuthState.unauthenticated }
        assertEquals(1, expired.size)
        assertNull(JwtSessionStore.load(context, DEFAULT_SESSION_KEY))
    }
}
