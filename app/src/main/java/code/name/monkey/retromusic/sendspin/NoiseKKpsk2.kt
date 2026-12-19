package code.name.monkey.retromusic.sendspin

import android.util.Base64
import android.util.Log
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** base64url without padding, as Sendspin uses for ids, keys and Noise bytes. */
internal object B64Url {
    private const val FLAGS = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
    fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, FLAGS)
    fun decode(text: String): ByteArray = Base64.decode(text, FLAGS)
}

internal fun sha256(vararg parts: ByteArray): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    parts.forEach(md::update)
    return md.digest()
}

/** A Curve25519 static or ephemeral keypair. */
class X25519KeyPair(val privateKey: ByteArray, val publicKey: ByteArray) {
    fun dh(remotePublic: ByteArray): ByteArray {
        val out = ByteArray(X25519.POINT_SIZE)
        if (!X25519.calculateAgreement(privateKey, 0, remotePublic, 0, out, 0)) {
            throw GeneralSecurityException("X25519 produced an all-zero shared secret")
        }
        return out
    }

    companion object {
        fun generate(random: SecureRandom = SecureRandom()): X25519KeyPair {
            val priv = ByteArray(X25519.SCALAR_SIZE)
            X25519.generatePrivateKey(random, priv)
            return fromPrivate(priv)
        }

        fun fromPrivate(priv: ByteArray): X25519KeyPair {
            val pub = ByteArray(X25519.POINT_SIZE)
            X25519.generatePublicKey(priv, 0, pub, 0)
            return X25519KeyPair(priv, pub)
        }
    }
}

/** The two Noise cipher suites Sendspin defines; servers must support both. */
enum class NoiseSuite(val wireName: String) {
    CHACHA_POLY("25519_ChaChaPoly_SHA256"),
    AES_GCM("25519_AESGCM_SHA256");

    val protocolName: String get() = "Noise_KKpsk2_$wireName"

    companion object {
        fun fromWire(name: String): NoiseSuite? = entries.firstOrNull { it.wireName == name }
    }
}

/** Noise CipherState: one AEAD key and a 64-bit nonce counter. */
class NoiseCipherState(private val suite: NoiseSuite, private val key: ByteArray?) {
    private var nonce = 0L

    val hasKey: Boolean get() = key != null

    fun encrypt(ad: ByteArray, plaintext: ByteArray): ByteArray {
        val k = key ?: return plaintext
        return aead(true, k, nonce++, ad, plaintext)
    }

    fun decrypt(ad: ByteArray, ciphertext: ByteArray): ByteArray {
        val k = key ?: return ciphertext
        // The nonce only advances on success; a failure aborts the connection anyway.
        val out = aead(false, k, nonce, ad, ciphertext)
        nonce++
        return out
    }

    fun copy(): NoiseCipherState = NoiseCipherState(suite, key).also { it.nonce = nonce }

    private fun aead(encrypt: Boolean, k: ByteArray, n: Long, ad: ByteArray, input: ByteArray): ByteArray =
        when (suite) {
            NoiseSuite.CHACHA_POLY -> {
                // 32 zero bits followed by the little-endian counter.
                val iv = ByteArray(12)
                for (i in 0 until 8) iv[4 + i] = (n ushr (8 * i)).toByte()
                val cipher = ChaCha20Poly1305()
                cipher.init(encrypt, AEADParameters(KeyParameter(k), 128, iv, ad))
                val out = ByteArray(cipher.getOutputSize(input.size))
                var len = cipher.processBytes(input, 0, input.size, out, 0)
                try {
                    len += cipher.doFinal(out, len)
                } catch (e: Exception) {
                    throw GeneralSecurityException("ChaChaPoly authentication failed", e)
                }
                if (len == out.size) out else out.copyOf(len)
            }
            NoiseSuite.AES_GCM -> {
                // 32 zero bits followed by the big-endian counter.
                val iv = ByteArray(12)
                for (i in 0 until 8) iv[11 - i] = (n ushr (8 * i)).toByte()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
                    SecretKeySpec(k, "AES"),
                    GCMParameterSpec(128, iv),
                )
                cipher.updateAAD(ad)
                cipher.doFinal(input)
            }
        }
}

/** Noise SymmetricState for the SHA-256 hash. */
class NoiseSymmetricState private constructor(
    private val suite: NoiseSuite,
    private var ck: ByteArray,
    var h: ByteArray,
    private var cipher: NoiseCipherState,
) {
    constructor(suite: NoiseSuite) : this(
        suite,
        protocolHash(suite),
        protocolHash(suite),
        NoiseCipherState(suite, null),
    )

    fun copy() = NoiseSymmetricState(suite, ck.copyOf(), h.copyOf(), cipher.copy())

    fun mixHash(data: ByteArray) {
        h = sha256(h, data)
    }

    fun mixKey(ikm: ByteArray) {
        val (newCk, k) = hkdf(ck, ikm, 2)
        ck = newCk
        cipher = NoiseCipherState(suite, k)
    }

    fun mixKeyAndHash(ikm: ByteArray) {
        val (newCk, tempH, k) = hkdf(ck, ikm, 3)
        ck = newCk
        mixHash(tempH)
        cipher = NoiseCipherState(suite, k)
    }

    fun encryptAndHash(plaintext: ByteArray): ByteArray =
        cipher.encrypt(h, plaintext).also(::mixHash)

    fun decryptAndHash(ciphertext: ByteArray): ByteArray =
        cipher.decrypt(h, ciphertext).also { mixHash(ciphertext) }

    /** Returns (initiator→responder, responder→initiator) transport ciphers. */
    fun split(): Pair<NoiseCipherState, NoiseCipherState> {
        val (k1, k2) = hkdf(ck, ByteArray(0), 2)
        return NoiseCipherState(suite, k1) to NoiseCipherState(suite, k2)
    }

    companion object {
        private fun protocolHash(suite: NoiseSuite): ByteArray {
            val name = suite.protocolName.toByteArray(Charsets.US_ASCII)
            return if (name.size <= 32) name.copyOf(32) else sha256(name)
        }

        private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                doFinal(data)
            }

        fun hkdf(chainingKey: ByteArray, ikm: ByteArray, outputs: Int): List<ByteArray> {
            val temp = hmac(chainingKey, ikm)
            val result = ArrayList<ByteArray>(outputs)
            var prev = ByteArray(0)
            for (i in 1..outputs) {
                prev = hmac(temp, prev + byteArrayOf(i.toByte()))
                result += prev
            }
            return result
        }
    }
}

/**
 * Sendspin's `KKpsk2` handshake, server side. The server is always the Noise initiator:
 *
 * ```
 * -> s
 * <- s
 * ...
 * -> e, es, ss
 * <- e, ee, se, psk
 * ```
 *
 * Because of the psk modifier, each `e` token also mixes the ephemeral key into the key.
 */
class NoiseInitiator(
    private val suite: NoiseSuite,
    private val localStatic: X25519KeyPair,
    private val remoteStatic: ByteArray,
    prologue: ByteArray,
) {
    private val state = NoiseSymmetricState(suite)
    private val ephemeral = X25519KeyPair.generate()

    /** Handshake hash after the handshake completed; the prologue of a re-handshake. */
    var handshakeHash: ByteArray = ByteArray(0)
        private set

    init {
        state.mixHash(prologue)
        // Pre-messages: initiator's static first, then the responder's.
        state.mixHash(localStatic.publicKey)
        state.mixHash(remoteStatic)
    }

    /** Builds Noise message 1 carrying [payload] (encrypted without the PSK). */
    fun writeMessage1(payload: ByteArray): ByteArray {
        Log.d("NoiseInitiator", "Writing Noise message 1")
        state.mixHash(ephemeral.publicKey)
        state.mixKey(ephemeral.publicKey)
        state.mixKey(ephemeral.dh(remoteStatic)) // es
        state.mixKey(localStatic.dh(remoteStatic)) // ss
        return ephemeral.publicKey + state.encryptAndHash(payload)
    }

    /**
     * Processes Noise message 2 with [psk]. Returns the decrypted payload and the transport
     * ciphers (send, receive), or null if the message does not authenticate under [psk]. The
     * state is left untouched on failure, so the caller can retry with the Sentinel PSK.
     */
    fun readMessage2(message: ByteArray, psk: ByteArray): Result? {
        if (message.size < X25519.POINT_SIZE + 16) {
            Log.w("NoiseInitiator", "Noise message 2 too short: ${message.size}")
            return null
        }
        val s = state.copy()
        val remoteEphemeral = message.copyOfRange(0, X25519.POINT_SIZE)
        return try {
            s.mixHash(remoteEphemeral)
            s.mixKey(remoteEphemeral)
            s.mixKey(ephemeral.dh(remoteEphemeral)) // ee
            s.mixKey(localStatic.dh(remoteEphemeral)) // se
            s.mixKeyAndHash(psk)
            val payload = s.decryptAndHash(message.copyOfRange(X25519.POINT_SIZE, message.size))
            val (send, receive) = s.split()
            handshakeHash = s.h
            Log.d("NoiseInitiator", "Noise message 2 processed successfully")
            Result(payload, send, receive, s.h)
        } catch (e: GeneralSecurityException) {
            Log.w("NoiseInitiator", "Noise message 2 decryption/authentication failed")
            null
        }
    }

    class Result(
        val payload: ByteArray,
        val send: NoiseCipherState,
        val receive: NoiseCipherState,
        val handshakeHash: ByteArray,
    )
}

object SendspinPsk {
    /** SHA-256("sendspin-sentinel-psk-v1"); public, so it authenticates nothing. */
    val SENTINEL: ByteArray = sha256("sendspin-sentinel-psk-v1".toByteArray(Charsets.UTF_8))

    fun pskId(psk: ByteArray): String =
        B64Url.encode(sha256("sendspin-psk-id-v1".toByteArray(Charsets.UTF_8), psk))
}
