package io.zeroxkey.core.testing

import io.zeroxkey.crypto.TrustAnchors
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Signs session JWTs in the notarizer's format with a key made for the test. */
class SessionJwtMint {
    private val notarizer = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    val anchors: TrustAnchors = (notarizer.public as ECPublicKey).w.let { w ->
        TrustAnchors.dangerouslyOverride(
            (byteArrayOf(4) + w.affineX.fixed32() + w.affineY.fixed32()).joinToString("") { "%02x".format(it) }
        )
    }

    fun jwt(publicKey: String, lifetimeSeconds: Double): String {
        val exp = System.currentTimeMillis() / 1000.0 + lifetimeSeconds
        val claims = """{"exp":$exp,"organization_id":"org-1","public_key":"$publicKey","session_type":"SESSION_TYPE_READ_WRITE","user_id":"user-1"}"""
        val input = b64("""{"alg":"ES256","typ":"JWT"}""".toByteArray()) + "." + b64(claims.toByteArray())
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        val der = Signature.getInstance("SHA256withECDSA").run { initSign(notarizer.private); update(digest); sign() }
        return "$input.${b64(raw(der))}"
    }

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun BigInteger.fixed32(): ByteArray = toByteArray().let {
        if (it.size >= 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it
    }

    private fun raw(der: ByteArray): ByteArray {
        var i = 2
        fun int(): BigInteger {
            val length = der[i + 1].toInt()
            return BigInteger(1, der.copyOfRange(i + 2, i + 2 + length)).also { i += 2 + length }
        }
        return int().fixed32() + int().fixed32()
    }
}
