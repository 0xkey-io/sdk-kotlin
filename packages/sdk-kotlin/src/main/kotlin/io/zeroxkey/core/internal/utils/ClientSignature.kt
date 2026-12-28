// Modified by 0xkey
package io.zeroxkey.core.internal.utils

import io.zeroxkey.core.models.ClientSignaturePayload
import io.zeroxkey.core.models.errors.ZeroXKeyKotlinError
import io.zeroxkey.types.V1ApiKeyParamsV2
import io.zeroxkey.types.V1AuthenticatorParamsV2
import io.zeroxkey.types.V1LoginUsage
import io.zeroxkey.types.V1OauthProviderParamsV2
import io.zeroxkey.types.V1TokenUsage
import io.zeroxkey.types.V1UsageType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Utils for building client signature payloads for our OTP auth flows
 *
 * Client signature ensures two things:
 * 1. Only the owner of the public key in the verification token's  claim can use the token
 * 2. the intent has not been tampered with and was directly approved by the key owner
 */
object ClientSignature {
    /**
     * Creates a client signature payload for login flows
     *
     * @param verificationToken the JWT verification token to decode
     * @param sessionPublicKey optional public key to use instead of the one in the token
     * @return ClientSignaturePayload - a tuple containing the JSON string to sign and the public key for client signature
     * @throws `ZeroXKeyKotlinError.FailedToBuildClientSignature`
     */
    fun forLogin(
        verificationToken: String,
        sessionPublicKey: String? = null
    ): ClientSignaturePayload {
        try {
            val decoded = Helpers.decodeVerificationToken(verificationToken)

            if (decoded.publicKey.isNullOrEmpty()) throw ZeroXKeyKotlinError.InvalidParameter("Verification token is missing a public key")
            val verificationPublicKey = decoded.publicKey

            // if a sessionPublicKey is passed in, we use it instead
            val resolvedSessionPublicKey = sessionPublicKey ?: verificationPublicKey

            val usage = V1LoginUsage(resolvedSessionPublicKey)
            val payload = V1TokenUsage(login = usage, tokenId = decoded.id, type = V1UsageType.USAGE_TYPE_LOGIN)

            val jsonString: String = Json.encodeToString(V1TokenUsage.serializer(), payload)

            return ClientSignaturePayload(message = jsonString, clientSignaturePublicKey = verificationPublicKey)
        } catch (t: Throwable) {
            throw ZeroXKeyKotlinError.FailedToBuildClientSignature(t)
        }
    }

    /**
     * Creates a client signature payload for sign up
     *
     * @param verificationToken the jwt verification token to decode
     * @param email optional email address
     * @param phoneNumber optional phone number
     * @param apiKeys optional array of api keys
     * @param authenticators optional list of authenticators
     * @param oauthProviders optional list of OAuth providers
     * @return `ClientSignaturePayload` - a tuple containing the JSON string to sign and the public key for client signature
     * @throws `ZeroXKeyKotlinErrors.FailedToBuildClientSignature`
     */
    fun forSignUp(
        verificationToken: String,
        email: String? = null,
        phoneNumber: String? = null,
        apiKeys: List<V1ApiKeyParamsV2>? = null,
        authenticators: List<V1AuthenticatorParamsV2>? = null,
        oauthProviders: List<V1OauthProviderParamsV2>? = null
    ): ClientSignaturePayload {
        try {
            val decoded = Helpers.decodeVerificationToken(verificationToken)

            if (decoded.publicKey.isNullOrEmpty()) throw ZeroXKeyKotlinError.InvalidParameter("Verification token is missing a public key")
            val verificationPublicKey = decoded.publicKey

            // The Signer reads the member `signup` and compares it with the request. Members are in
            // the order sdk-js writes them, so that all SDKs sign the same bytes.
            val message = buildJsonObject {
                putJsonObject("signup") {
                    apiKeys?.let { put("apiKeys", it.toJson("apiKeyName", "publicKey", "curveType")) }
                    authenticators?.let { put("authenticators", it.toJson("authenticatorName", "challenge")) }
                    oauthProviders?.let { put("oauthProviders", it.toJson("providerName")) }
                    if (!email.isNullOrEmpty()) put("email", email)
                    if (!phoneNumber.isNullOrEmpty()) put("phoneNumber", phoneNumber)
                }
                put("tokenId", decoded.id)
                put("type", V1UsageType.USAGE_TYPE_SIGNUP.name)
            }
            val jsonString = Json.encodeToString(JsonObject.serializer(), message)

            return ClientSignaturePayload(message = jsonString, clientSignaturePublicKey = verificationPublicKey)
        } catch (t: Throwable) {
            throw ZeroXKeyKotlinError.FailedToBuildClientSignature(t)
        }
    }

    /** Each element with the members [first] in front and `attestation` in the order of sdk-js. */
    private inline fun <reified T> List<T>.toJson(vararg first: String): JsonElement = JsonArray(
        map { element ->
            val json = Json.encodeToJsonElement(element) as JsonObject
            val attestation = (json["attestation"] as? JsonObject)
                ?.startingWith("credentialId", "clientDataJson", "attestationObject")
            (if (attestation == null) json else JsonObject(json + ("attestation" to attestation))).startingWith(*first)
        }
    )

    private fun JsonObject.startingWith(vararg first: String) =
        JsonObject(first.filter { it in this }.associateWith { getValue(it) } + this)
}
