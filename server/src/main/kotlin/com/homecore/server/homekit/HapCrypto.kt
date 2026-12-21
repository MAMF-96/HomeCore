package com.homecore.server.homekit

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.crypto.Cipher

/**
 * The primitives HAP needs, on the JDK (X25519 and Ed25519 since JDK 15, ChaCha20-Poly1305 since 11, HKDF-SHA512 built on
 * HmacSHA512). Raw 32-byte keys are wrapped in the fixed ASN.1 prefixes of RFC 8410.
 */
object HapCrypto {
    private val random = SecureRandom()

    private val X25519_PUBLIC_PREFIX = hex("302a300506032b656e032100")
    private val X25519_PRIVATE_PREFIX = hex("302e020100300506032b656e04220420")
    private val ED25519_PUBLIC_PREFIX = hex("302a300506032b6570032100")
    private val ED25519_PRIVATE_PREFIX = hex("302e020100300506032b657004220420")

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun sha512(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    /** HKDF-SHA512 (RFC 5869) with an output of [length] bytes (at most 64). */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        require(length in 1..64)
        val prk = hmac(salt, ikm)
        return hmac(prk, info + byteArrayOf(1)).copyOf(length)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(if (key.isEmpty()) ByteArray(64) else key, "HmacSHA512"))
        return mac.doFinal(data)
    }

    /** ChaCha20-Poly1305 nonce of a HAP message label such as `PS-Msg05`: four zero bytes, then the label (8 bytes). */
    fun nonce(label: String): ByteArray {
        val b = label.toByteArray(Charsets.US_ASCII)
        require(b.size == 8)
        return byteArrayOf(0, 0, 0, 0) + b
    }

    fun seal(key: ByteArray, nonce12: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("ChaCha20-Poly1305")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce12))
        if (aad.isNotEmpty()) c.updateAAD(aad)
        return c.doFinal(plain)
    }

    /** Decrypts [cipher]; null when the authentication tag does not match. */
    fun open(key: ByteArray, nonce12: ByteArray, aad: ByteArray, cipher: ByteArray): ByteArray? = try {
        val c = Cipher.getInstance("ChaCha20-Poly1305")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce12))
        if (aad.isNotEmpty()) c.updateAAD(aad)
        c.doFinal(cipher)
    } catch (e: java.security.GeneralSecurityException) {
        null
    }

    /** A new X25519 key pair as raw 32-byte `(private, public)`. */
    fun x25519(): Pair<ByteArray, ByteArray> {
        val kp = KeyPairGenerator.getInstance("X25519").generateKeyPair()
        return kp.private.encoded.takeLast(32).toByteArray() to kp.public.encoded.takeLast(32).toByteArray()
    }

    /** The X25519 shared secret of our raw [privateKey] and the peer's raw [publicKey]; null for a point that is not valid. */
    fun x25519Shared(privateKey: ByteArray, publicKey: ByteArray): ByteArray? = try {
        val priv = KeyFactory.getInstance("X25519").generatePrivate(PKCS8EncodedKeySpec(X25519_PRIVATE_PREFIX + privateKey))
        val pub = KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(X25519_PUBLIC_PREFIX + publicKey))
        KeyAgreement.getInstance("X25519").run { init(priv); doPhase(pub, true); generateSecret() }
    } catch (e: java.security.GeneralSecurityException) {
        null
    }

    /** A new Ed25519 key pair as raw 32-byte `(private seed, public key)`. */
    fun ed25519(): Pair<ByteArray, ByteArray> {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        return kp.private.encoded.takeLast(32).toByteArray() to kp.public.encoded.takeLast(32).toByteArray()
    }

    fun ed25519Sign(privateSeed: ByteArray, message: ByteArray): ByteArray {
        val priv = KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(ED25519_PRIVATE_PREFIX + privateSeed))
        return Signature.getInstance("Ed25519").run { initSign(priv); update(message); sign() }
    }

    fun ed25519Verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = try {
        val pub = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(ED25519_PUBLIC_PREFIX + publicKey))
        Signature.getInstance("Ed25519").run { initVerify(pub); update(message); verify(signature) }
    } catch (e: java.security.GeneralSecurityException) {
        false
    }

    fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun toHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
}
