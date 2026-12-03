package dev.ferrofoundry.ferrostore.adb

import android.content.Context
import android.util.Base64
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher

class AdbKeyManager(context: Context) {

    private val privateFile = File(context.filesDir, "adbkey.pkcs8")
    private val publicFile = File(context.filesDir, "adbkey.x509")

    val keyPair: KeyPair by lazy { loadOrCreateKeyPair() }

    private fun loadOrCreateKeyPair(): KeyPair {
        if (privateFile.exists() && publicFile.exists()) {
            val kf = KeyFactory.getInstance("RSA")
            val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privateFile.readBytes()))
            val pub = kf.generatePublic(X509EncodedKeySpec(publicFile.readBytes()))
            return KeyPair(pub, priv)
        }
        val gen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val pair = gen.generateKeyPair()
        privateFile.writeBytes(pair.private.encoded)
        publicFile.writeBytes(pair.public.encoded)
        return pair
    }

    /**
     * adbd verifies the 20-byte AUTH token as a pre-computed SHA-1 hash via RSA_verify(NID_sha1).
     * Prepending the 15-byte ASN.1 DigestInfo header and encrypting with RSA/ECB/PKCS1Padding
     * produces the exact 256-byte signature adbd expects.
     */
    fun signToken(token: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, keyPair.private)
        return cipher.doFinal(SHA1_DIGEST_INFO_PREFIX + token)
    }

    /**
     * Encodes the public key in Android's 524-byte RSAPublicKey binary struct, Base64-encoded
     * with identifier and null terminator for AUTH_RSAPUBLICKEY.
     */
    fun adbPublicKeyPayload(userHost: String = "ferrostore@jio-stb"): ByteArray {
        val pub = keyPair.public as RSAPublicKey
        val modulus = pub.modulus
        val r32 = BigInteger.ONE.shiftLeft(32)
        val mask32 = r32.subtract(BigInteger.ONE)

        val n0inv = r32.subtract(modulus.mod(r32).modInverse(r32)).toInt()
        val r = BigInteger.ONE.shiftLeft(2048)
        val rr = r.multiply(r).mod(modulus)

        val buf = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(KEY_LENGTH_WORDS)
        buf.putInt(n0inv)

        var nTmp = modulus
        for (i in 0 until KEY_LENGTH_WORDS) {
            buf.putInt(nTmp.and(mask32).toInt())
            nTmp = nTmp.shiftRight(32)
        }

        var rrTmp = rr
        for (i in 0 until KEY_LENGTH_WORDS) {
            buf.putInt(rrTmp.and(mask32).toInt())
            rrTmp = rrTmp.shiftRight(32)
        }

        buf.putInt(pub.publicExponent.toInt())

        val b64 = Base64.encodeToString(buf.array(), Base64.NO_WRAP)
        return "$b64 $userHost\u0000".toByteArray(Charsets.UTF_8)
    }

    companion object {
        private const val KEY_LENGTH_WORDS = 64 // 2048 / 32
        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
        )
    }
}
