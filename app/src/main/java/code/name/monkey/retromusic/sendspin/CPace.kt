package code.name.monkey.retromusic.sendspin

import android.util.Log
import org.bouncycastle.math.ec.rfc7748.X25519
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * CPACE-X25519-SHA512 (draft-irtf-cfrg-cpace-21), initiator side (party A), with the explicit
 * mutual confirmation flow (MCF) Sendspin uses. A Python prototype of exactly these steps
 * reproduces the draft's B.1 test vectors (generator, Ya, ISK).
 *
 * One instance is one CPace run (one pairing round).
 */
class CPaceInitiator(prs: ByteArray, private val sid: ByteArray, ci: ByteArray = ByteArray(0)) {

    private val ya = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val generator = calculateGenerator(prs, ci, sid)

    /** Ya, sent as `pake_msg_1`. */
    val publicShare: ByteArray = ByteArray(32).also { X25519.scalarMult(ya, 0, generator, 0, it, 0) }

    /** Set by [receive]: the 64-byte intermediate session key. */
    var isk: ByteArray? = null
        private set
    private var macKey: ByteArray? = null
    private var remoteShare: ByteArray? = null

    /** Processes Yb; returns false (abort) for a bad share or the neutral element. */
    fun receive(yb: ByteArray): Boolean {
        if (yb.size != 32) {
            Log.w(TAG, "CPace receive: bad remote share size (${yb.size})")
            return false
        }
        val k = ByteArray(32)
        if (!X25519.calculateAgreement(ya, 0, yb, 0, k, 0)) {
            Log.w(TAG, "CPace receive: DH failed (neutral element?)")
            return false
        }
        val transcript = lvCat(publicShare, AD_A) + lvCat(yb, AD_B)
        val key = sha512(lvCat(DSI + "_ISK".toByteArray(), sid, k) + transcript)
        isk = key
        macKey = sha512("CPaceMac".toByteArray() + sid + key)
        remoteShare = yb
        Log.d(TAG, "CPace receive: ISK derived")
        return true
    }

    /** Ta, sent as `server_kc`. */
    fun serverTag(): ByteArray {
        Log.d(TAG, "CPace: generating server tag")
        return hmac(macKey!!, lvCat(publicShare, AD_A))
    }

    /** Checks Tb (`client_kc`) in constant time. */
    fun verifyClientTag(tag: ByteArray): Boolean {
        val expected = hmac(macKey!!, lvCat(remoteShare!!, AD_B))
        val ok = MessageDigest.isEqual(expected, tag)
        if (!ok) Log.w(TAG, "CPace: client tag verification failed")
        else Log.d(TAG, "CPace: client tag verified")
        return ok
    }

    companion object {
        private const val TAG = "CPace"
        private val DSI = "CPace255".toByteArray()
        private val AD_A = "server".toByteArray()
        private val AD_B = "client".toByteArray()
        private const val S_IN_BYTES = 128
        private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        private val A = BigInteger.valueOf(486662)

        fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)

        private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA512").run {
            init(SecretKeySpec(key, "HmacSHA512"))
            doFinal(data)
        }

        private fun leb128(value: Int): ByteArray {
            val out = ByteArrayOutputStream()
            var v = value
            while (true) {
                val b = v and 0x7F
                v = v ushr 7
                if (v != 0) out.write(b or 0x80) else {
                    out.write(b)
                    return out.toByteArray()
                }
            }
        }

        private fun prependLen(data: ByteArray) = leb128(data.size) + data

        fun lvCat(vararg parts: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            parts.forEach { out.write(prependLen(it)) }
            return out.toByteArray()
        }

        fun generatorString(prs: ByteArray, ci: ByteArray, sid: ByteArray): ByteArray {
            val zpad = maxOf(0, S_IN_BYTES - 1 - prependLen(prs).size - prependLen(DSI).size)
            return lvCat(DSI, prs, ByteArray(zpad), ci, sid)
        }

        private fun calculateGenerator(prs: ByteArray, ci: ByteArray, sid: ByteArray): ByteArray {
            val hash = sha512(generatorString(prs, ci, sid)).copyOf(32)
            hash[31] = (hash[31].toInt() and 0x7F).toByte() // decodeUCoordinate, 255 bits
            return elligator2(littleEndian(hash))
        }

        private fun littleEndian(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray())

        private fun toLittleEndian32(v: BigInteger): ByteArray {
            val be = v.toByteArray()
            val out = ByteArray(32)
            for (i in be.indices) {
                val idx = be.size - 1 - i
                if (i < 32) out[i] = be[idx]
            }
            return out
        }

        /** RFC 9380 Elligator 2 for Curve25519 (Z = 2), returning the u-coordinate. */
        private fun elligator2(r: BigInteger): ByteArray {
            val z = BigInteger.valueOf(2)
            val denominator = BigInteger.ONE.add(z.multiply(r).multiply(r)).mod(P)
            val v = A.negate().multiply(denominator.modInverse(P)).mod(P)
            val rhs = v.pow(3).add(A.multiply(v).multiply(v)).add(v).mod(P)
            var eps = rhs.modPow(P.subtract(BigInteger.ONE).shiftRight(1), P)
            if (eps == P.subtract(BigInteger.ONE)) eps = BigInteger.ONE.negate()
            val halfA = A.multiply(BigInteger.valueOf(2).modInverse(P))
            val x = eps.multiply(v).subtract(BigInteger.ONE.subtract(eps).multiply(halfA)).mod(P)
            return toLittleEndian32(x)
        }
    }
}
