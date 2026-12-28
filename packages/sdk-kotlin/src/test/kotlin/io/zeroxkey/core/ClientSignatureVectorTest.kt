package io.zeroxkey.core

import io.zeroxkey.core.internal.utils.ClientSignature
import io.zeroxkey.core.internal.utils.Helpers
import io.zeroxkey.core.models.CreateSubOrgAuthenticator
import io.zeroxkey.core.models.CreateSubOrgParams
import io.zeroxkey.core.models.OtpOverrireParams
import io.zeroxkey.core.models.OtpType
import io.zeroxkey.core.models.ZeroXKeyConfig
import io.zeroxkey.types.V1Attestation
import io.zeroxkey.types.V1AuthenticatorTransport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/** Client-signature messages checked byte-for-byte against the 0xkey JS SDK (see FIXTURES.md). */
class ClientSignatureVectorTest {
    private val fixture: JsonObject = Json.parseToJsonElement(
        javaClass.getResource("/fixtures/client-signature.json")!!.readText()
    ).jsonObject

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    @Test
    fun `login message matches sdk-js for token key and session key`() {
        val token = fixture.str("verificationToken")
        val cases = fixture.getValue("loginCases").jsonArray.map { it.jsonObject }
        assertEquals(2, cases.size)
        for (c in cases) {
            val sessionKey = c.getValue("input").jsonObject["sessionPublicKey"]?.jsonPrimitive?.content
            val payload = ClientSignature.forLogin(token, sessionKey)
            assertEquals(c.str("message"), payload.message, c.str("label"))
            assertEquals(c.str("publicKey"), payload.clientSignaturePublicKey, c.str("label"))
        }
    }

    private inline fun <reified T> JsonObject.list(key: String): List<T> =
        Json.decodeFromJsonElement(getValue(key))

    @Test
    fun `sign-up message matches sdk-js`() {
        val cases = fixture.getValue("signupCases").jsonArray.map { it.jsonObject }
        assertEquals(2, cases.size)
        for (c in cases) {
            val input = c.getValue("input").jsonObject
            val payload = ClientSignature.forSignUp(
                verificationToken = fixture.str("verificationToken"),
                email = input["email"]?.jsonPrimitive?.content,
                phoneNumber = input["phoneNumber"]?.jsonPrimitive?.content,
                apiKeys = input.list("apiKeys"),
                authenticators = input.list("authenticators"),
                oauthProviders = input.list("oauthProviders"),
            )
            assertEquals(c.str("message"), payload.message, c.str("label"))
            assertEquals(c.str("publicKey"), payload.clientSignaturePublicKey, c.str("label"))
        }
    }

    /**
     * One-step sign-up: two passkeys and a verified email. The Signer compares every member of
     * `signup` with the request, so the signed message has to carry all of it.
     */
    @Test
    fun `a sign-up with two passkeys signs exactly what it submits`() {
        val token = fixture.str("verificationToken")
        fun passkey(n: Int) = CreateSubOrgAuthenticator(
            authenticatorName = "passkey-$n",
            challenge = "Y2hhbGxlbmdl",
            attestation = V1Attestation(
                attestationObject = "o2N", clientDataJson = "e30", credentialId = "Y3JlZC$n",
                transports = listOf(V1AuthenticatorTransport.AUTHENTICATOR_TRANSPORT_INTERNAL),
            ),
        )
        val params = Helpers.getCreateSubOrgParams(
            CreateSubOrgParams(authenticators = listOf(passkey(1), passkey(2))),
            ZeroXKeyConfig(organizationId = "org"),
            OtpOverrireParams(OtpType.OTP_TYPE_EMAIL, "Alice@example.org", token),
        )
        val body = Helpers.buildSignUpBody(params)
        val message = ClientSignature.forSignUp(
            verificationToken = token, email = body.userEmail, phoneNumber = body.userPhoneNumber,
            apiKeys = body.apiKeys, authenticators = body.authenticators, oauthProviders = body.oauthProviders,
        ).message

        val sent = Json.encodeToJsonElement(body).jsonObject
        val signed = Json.parseToJsonElement(message).jsonObject
        assertEquals(setOf("signup", "tokenId", "type"), signed.keys)
        val signup = signed.getValue("signup").jsonObject
        assertEquals(2, signup.getValue("authenticators").jsonArray.size)
        for (member in listOf("apiKeys", "authenticators", "oauthProviders")) {
            assertEquals(sent.getValue(member), signup.getValue(member), member)
        }
        assertEquals("Alice@example.org", signup.str("email"))
        assertEquals(sent.getValue("userEmail"), signup.getValue("email"))
        assertEquals(token, sent.str("verificationToken"))
    }
}
