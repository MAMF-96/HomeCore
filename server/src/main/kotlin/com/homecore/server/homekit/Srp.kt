package com.homecore.server.homekit

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SRP-6a (RFC 5054 style) with the 3072-bit group and SHA-512, as HAP pair-setup uses it (HAP R2, section 5.6). The prime is the
 * RFC 3526 group 15 modulus, which RFC 5054 also uses for its 3072-bit group; generator 5. The server side keeps the verifier
 * only; [Session] is the accessory's half of one pairing attempt.
 */
object Srp {
    /** The group modulus N (768 hex digits). */
    val N: BigInteger = BigInteger(
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
    "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
    "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
    "83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
    "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
    "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
    "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
    "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
        16,
    )
    val G: BigInteger = BigInteger.valueOf(5)

    /** Bytes of N: values in `u`, `k` and the padded public values are this long. */
    val LENGTH: Int = (N.bitLength() + 7) / 8

    private val random = SecureRandom()

    fun pad(x: BigInteger): ByteArray {
        val raw = minimal(x)
        require(raw.size <= LENGTH)
        return ByteArray(LENGTH - raw.size) + raw
    }

    fun minimal(x: BigInteger): ByteArray {
        val b = x.toByteArray()
        return if (b.size > 1 && b[0].toInt() == 0) b.copyOfRange(1, b.size) else b
    }

    private fun h(vararg parts: ByteArray): ByteArray = HapCrypto.sha512(*parts)

    private fun big(b: ByteArray) = BigInteger(1, b)

    /** `k = H(N | PAD(g))`. */
    val k: BigInteger = big(h(pad(N), pad(G)))

    /** `x = H(salt | H(I ":" P))`. */
    fun x(salt: ByteArray, username: String, password: String): BigInteger =
        big(h(salt, h("$username:$password".toByteArray(Charsets.UTF_8))))

    /** `v = g^x mod N`, the verifier stored instead of the password. */
    fun verifier(salt: ByteArray, username: String, password: String): BigInteger = G.modPow(x(salt, username, password), N)

    /** The result of [Session.verify]: `m2` goes back to the controller, `key` (K) derives the message keys. */
    class Outcome(val m2: ByteArray, val key: ByteArray)

    /** One pair-setup attempt on the accessory side. */
    class Session(private val username: String, private val salt: ByteArray, private val v: BigInteger) {
        private val b: BigInteger = BigInteger(256, random).add(BigInteger.ONE)
        val publicB: BigInteger = (k.multiply(v).add(G.modPow(b, N))).mod(N)

        /** Checks the controller's `A` and proof `M1`; null when they do not match (the attempt failed). */
        fun verify(a: BigInteger, m1: ByteArray): Outcome? {
            if (a.signum() <= 0 || a >= N || a.mod(N).signum() == 0) return null
            val u = big(h(pad(a), pad(publicB)))
            if (u.signum() == 0) return null
            val s = a.multiply(v.modPow(u, N)).mod(N).modPow(b, N)
            val key = h(minimal(s))
            val hn = h(minimal(N))
            val hg = h(minimal(G))
            val xor = ByteArray(hn.size) { (hn[it].toInt() xor hg[it].toInt()).toByte() }
            val expected = h(xor, h(username.toByteArray(Charsets.UTF_8)), salt, minimal(a), minimal(publicB), key)
            if (!MessageDigest.isEqual(expected, m1)) return null
            return Outcome(h(minimal(a), m1, key), key)
        }
    }

    /** The controller's half, used by the tests and by any tool that pairs with the bridge. */
    class Client(private val username: String, private val password: String) {
        private val a: BigInteger = BigInteger(256, random).add(BigInteger.ONE)
        val publicA: BigInteger = G.modPow(a, N)

        /** Proof `M1` for the server's `salt` and `B`, and the session key K. */
        fun proof(salt: ByteArray, publicB: BigInteger): Pair<ByteArray, ByteArray> {
            val u = big(h(pad(publicA), pad(publicB)))
            val x = x(salt, username, password)
            val gx = G.modPow(x, N)
            val s = publicB.subtract(k.multiply(gx).mod(N)).mod(N).modPow(a.add(u.multiply(x)), N)
            val key = h(minimal(s))
            val hn = h(minimal(N))
            val hg = h(minimal(G))
            val xor = ByteArray(hn.size) { (hn[it].toInt() xor hg[it].toInt()).toByte() }
            return h(xor, h(username.toByteArray(Charsets.UTF_8)), salt, minimal(publicA), minimal(publicB), key) to key
        }
    }
}
