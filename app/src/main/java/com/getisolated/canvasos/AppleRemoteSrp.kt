package com.getisolated.canvasos

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Local addition: the server side of the pairing-code exchange the iPhone's Apple TV Remote uses
 * (SRP-6a as HomeKit does it: the 3072-bit group of RFC 5054, SHA-512). The numbers are hashed the
 * way the srptools library hashes them (as pyatv's server uses it), which is what iPhones pair with:
 * big-endian with no leading zero bytes, padded to the group's size only where noted.
 */
class AppleRemoteSrp(pin: String) {
    val salt: ByteArray = ByteArray(16).also { s -> do RANDOM.nextBytes(s) while (s[0].toInt() == 0) }
    private val v: BigInteger
    private val b: BigInteger
    private val pubB: BigInteger
    /** The session key, once [proof] has accepted the phone's. */
    var key: ByteArray? = null
        private set

    init {
        val x = BigInteger(1, h(salt, h("$USER:$pin".toByteArray())))
        v = G.modPow(x, N)
        var priv: BigInteger
        var pub: BigInteger
        // A public value a byte short would be hashed differently by those who pad it: not sent.
        do {
            priv = BigInteger(512, RANDOM)
            pub = K.multiply(v).add(G.modPow(priv, N)).mod(N)
        } while (bytes(pub).size != SIZE)
        b = priv
        pubB = pub
    }

    val public: ByteArray get() = bytes(pubB)

    /** The answer to the phone's proof [m1] for its public value [a], or null when the code was wrong. */
    fun proof(a: ByteArray, m1: ByteArray): ByteArray? {
        val pubA = BigInteger(1, a)
        if (pubA.mod(N).signum() == 0) return null
        val u = BigInteger(1, h(pad(pubA), pad(pubB)))
        val s = pubA.multiply(v.modPow(u, N)).modPow(b, N)
        val k = h(bytes(s))
        val group = BigInteger(1, h(bytes(N))).xor(BigInteger(1, h(bytes(G))))
        val user = BigInteger(1, h(USER.toByteArray()))
        val expected = h(bytes(group), bytes(user), salt, bytes(pubA), bytes(pubB), k)
        if (!MessageDigest.isEqual(expected, m1)) return null
        key = k
        return h(bytes(pubA), expected, k)
    }

    companion object {
        private const val USER = "Pair-Setup"
        private const val SIZE = 384
        private val RANDOM = SecureRandom()
        private val N = BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
        "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
        "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F" +
        "83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
        "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA0510" +
        "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
        "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
        "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF", 16)
        private val G: BigInteger = BigInteger.valueOf(5)
        private val K = BigInteger(1, h(bytes(N), pad(G)))

        private fun h(vararg parts: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-512").apply { parts.forEach { update(it) } }.digest()

        private fun bytes(i: BigInteger): ByteArray {
            val raw = i.toByteArray()
            return if (raw.size > 1 && raw[0].toInt() == 0) raw.copyOfRange(1, raw.size) else raw
        }

        private fun pad(i: BigInteger): ByteArray {
            val raw = bytes(i)
            return if (raw.size >= SIZE) raw else ByteArray(SIZE - raw.size) + raw
        }
    }
}
