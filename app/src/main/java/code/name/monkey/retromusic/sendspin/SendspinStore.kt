package code.name.monkey.retromusic.sendspin

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/** A user-defined set of speakers that plays as one route. */
data class SpeakerGroup(val id: String, val name: String, val keys: List<String>)

/** A client the user typed in, for networks where mDNS discovery does not work. */
data class ManualClient(val host: String, val port: Int, val path: String) {
    val key: String get() = "manual:$host:$port$path"
}

/**
 * Sendspin secrets and per-client records: the server's static key, long-term PSKs from pairing,
 * operator approvals for unpaired access, and manually added clients.
 *
 * Kept in a private file under noBackupFilesDir (never in shared preferences or backups) since
 * it holds the server's private key and the pairing PSKs. All access is synchronized; callers
 * should stay off the main thread for the first read.
 */
class SendspinStore(context: Context) {

    private val file = File(context.noBackupFilesDir, "sendspin.json")
    private val lock = Any()
    private var loaded: JSONObject? = null

    private fun data(): JSONObject {
        loaded?.let { return it }
        val obj = runCatching { if (file.exists()) JSONObject(file.readText()) else null }
            .onFailure { Log.w(TAG, "Unreadable Sendspin store, starting fresh") }
            .getOrNull() ?: JSONObject()
        loaded = obj
        return obj
    }

    private fun save() {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(data().toString())
        if (!tmp.renameTo(file)) {
            file.writeText(data().toString())
            tmp.delete()
        }
    }

    /** The server's long-lived identity; generated once per install. */
    val serverKey: X25519KeyPair
        get() = synchronized(lock) {
            val d = data()
            val existing = d.optString(KEY_SERVER_PRIVATE).ifEmpty { null }
            if (existing != null) {
                X25519KeyPair.fromPrivate(B64Url.decode(existing))
            } else {
                Log.d(TAG, "Generating new server identity key")
                X25519KeyPair.generate().also {
                    d.put(KEY_SERVER_PRIVATE, B64Url.encode(it.privateKey))
                    save()
                }
            }
        }

    val serverId: String get() = B64Url.encode(serverKey.publicKey)

    /** 32 random bytes identifying this server's single group; stable across restarts. */
    val groupId: String
        get() = synchronized(lock) {
            val d = data()
            d.optString(KEY_GROUP_ID).ifEmpty { null } ?: B64Url.encode(
                ByteArray(32).also { SecureRandom().nextBytes(it) }
            ).also {
                Log.d(TAG, "Generating new server group ID")
                d.put(KEY_GROUP_ID, it)
                save()
            }
        }

    fun longTermPsk(clientId: String): ByteArray? = synchronized(lock) {
        data().optJSONObject(KEY_PAIRED)?.optString(clientId)?.ifEmpty { null }?.let(B64Url::decode)
    }

    fun setLongTermPsk(clientId: String, psk: ByteArray?): Unit = synchronized(lock) {
        val d = data()
        val paired = d.optJSONObject(KEY_PAIRED) ?: JSONObject().also { d.put(KEY_PAIRED, it) }
        if (psk == null) {
            Log.d(TAG, "Removing long-term PSK for $clientId")
            paired.remove(clientId)
        } else {
            Log.d(TAG, "Saving long-term PSK for $clientId")
            paired.put(clientId, B64Url.encode(psk))
            // Approval for unpaired access is discarded on a successful pairing.
            approvals().remove(clientId)
        }
        save()
    }

    fun isPaired(clientId: String) = longTermPsk(clientId) != null

    private fun approvals(): JSONObject {
        val d = data()
        return d.optJSONObject(KEY_APPROVED) ?: JSONObject().also { d.put(KEY_APPROVED, it) }
    }

    fun isApproved(clientId: String): Boolean = synchronized(lock) { approvals().has(clientId) }

    fun setApproved(clientId: String, approved: Boolean): Unit = synchronized(lock) {
        Log.d(TAG, "Setting approval for $clientId: $approved")
        if (approved) approvals().put(clientId, true) else approvals().remove(clientId)
        save()
    }

    private fun sourceApprovals(): JSONObject {
        val d = data()
        return d.optJSONObject(KEY_SOURCE_APPROVED) ?: JSONObject().also { d.put(KEY_SOURCE_APPROVED, it) }
    }

    /**
     * Explicit operator approval to use an unpaired client as an audio source. The spec does not
     * let playing to a device stand in for this one, so it is kept apart from [isApproved].
     */
    fun isSourceApproved(clientId: String): Boolean = synchronized(lock) { sourceApprovals().has(clientId) }

    fun setSourceApproved(clientId: String, approved: Boolean): Unit = synchronized(lock) {
        Log.d(TAG, "Setting source approval for $clientId: $approved")
        if (approved) sourceApprovals().put(clientId, true) else sourceApprovals().remove(clientId)
        save()
    }

    /**
     * Last name, discovery key and offered roles seen for each client id, so settings can show
     * clients offline and offer role-specific actions before connecting.
     */
    fun rememberClient(clientId: String, name: String, deviceKey: String, roles: List<String>): Unit = synchronized(lock) {
        val d = data()
        val known = d.optJSONObject(KEY_KNOWN) ?: JSONObject().also { d.put(KEY_KNOWN, it) }
        val current = known.optJSONObject(clientId)
        val rolesJson = JSONArray(roles)
        if (current?.optString("name") == name && current.optString("key") == deviceKey &&
            current.optJSONArray("roles")?.toString() == rolesJson.toString()
        ) return@synchronized
        Log.d(TAG, "Remembering client $clientId as '$name'")
        known.put(clientId, JSONObject().put("name", name).put("key", deviceKey).put("roles", rolesJson))
        save()
    }

    /** Roles the client offered in its last `client/hello`. */
    fun knownRoles(clientId: String): List<String> = synchronized(lock) {
        val roles = data().optJSONObject(KEY_KNOWN)?.optJSONObject(clientId)?.optJSONArray("roles")
            ?: return@synchronized emptyList()
        (0 until roles.length()).map { roles.optString(it) }
    }

    /** client_id → (name, discovery key) of every client a handshake completed with. */
    fun knownClients(): Map<String, Pair<String, String>> = synchronized(lock) {
        val known = data().optJSONObject(KEY_KNOWN) ?: return@synchronized emptyMap()
        known.keys().asSequence().associateWith { id ->
            val o = known.getJSONObject(id)
            o.optString("name") to o.optString("key")
        }
    }

    fun clientIdForDevice(deviceKey: String): String? =
        knownClients().entries.firstOrNull { it.value.second == deviceKey }?.key

    fun forgetClient(clientId: String): Unit = synchronized(lock) {
        Log.d(TAG, "Forgetting client $clientId")
        val d = data()
        d.optJSONObject(KEY_PAIRED)?.remove(clientId)
        approvals().remove(clientId)
        sourceApprovals().remove(clientId)
        d.optJSONObject(KEY_KNOWN)?.remove(clientId)
        save()
    }

    fun manualClients(): List<ManualClient> = synchronized(lock) {
        val array = data().optJSONArray(KEY_MANUAL) ?: return@synchronized emptyList()
        (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            ManualClient(o.optString("host"), o.optInt("port", DEFAULT_CLIENT_PORT), o.optString("path", DEFAULT_PATH))
        }
    }

    fun setManualClients(clients: List<ManualClient>): Unit = synchronized(lock) {
        Log.d(TAG, "Setting manual clients: ${clients.size}")
        data().put(KEY_MANUAL, JSONArray().apply {
            clients.forEach { put(JSONObject().put("host", it.host).put("port", it.port).put("path", it.path)) }
        })
        save()
    }

    fun speakerGroups(): List<SpeakerGroup> = synchronized(lock) {
        val array = data().optJSONArray(KEY_GROUPS) ?: return@synchronized emptyList()
        (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            val keys = o.optJSONArray("keys") ?: return@mapNotNull null
            SpeakerGroup(o.optString("id"), o.optString("name"), (0 until keys.length()).map { keys.getString(it) })
        }
    }

    fun setSpeakerGroups(groups: List<SpeakerGroup>): Unit = synchronized(lock) {
        Log.d(TAG, "Setting speaker groups: ${groups.size}")
        data().put(KEY_GROUPS, JSONArray().apply {
            groups.forEach { g -> put(JSONObject().put("id", g.id).put("name", g.name).put("keys", JSONArray(g.keys))) }
        })
        save()
    }

    companion object {
        private const val TAG = "SendspinStore"
        private const val KEY_GROUPS = "speaker_groups"
        private const val KEY_SERVER_PRIVATE = "server_private_key"
        private const val KEY_GROUP_ID = "group_id"
        private const val KEY_PAIRED = "long_term_psks"
        private const val KEY_APPROVED = "approved"
        private const val KEY_SOURCE_APPROVED = "source_approved"
        private const val KEY_KNOWN = "known_clients"
        private const val KEY_MANUAL = "manual_clients"

        const val DEFAULT_CLIENT_PORT = 8928
        const val DEFAULT_PATH = "/sendspin"
    }
}

/**
 * Pairing tokens (`SP:` + version + transliterated base32). Version 0 carries the client's
 * public key and pairing PSK; version 1 carries a dynamic pairing code in the `qr_code` format.
 * A QR code holds the token verbatim, so scanning and pasting decode the same way.
 */
class PairingToken(val clientKey: ByteArray, val pairingPsk: ByteArray) {
    val clientId: String get() = B64Url.encode(clientKey)

    companion object {
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        /** Dynamic pairing code length in the `qr_code` format. */
        const val QR_CODE_BYTES = 24

        /** Decodes `SP:0…` leniently, as the spec asks. Returns null for malformed input. */
        fun parse(input: String): PairingToken? {
            val bytes = decode(input, '0') ?: return null
            if (bytes.size < 64) return null
            return PairingToken(bytes.copyOfRange(0, 32), bytes.copyOfRange(32, 64))
        }

        /** Decodes `SP:1…` into the 24-byte dynamic pairing code, or null. */
        fun parseDynamicCode(input: String): ByteArray? {
            val bytes = decode(input, '1') ?: return null
            // Bytes beyond the version's payload are reserved and ignored.
            return if (bytes.size < QR_CODE_BYTES) null else bytes.copyOf(QR_CODE_BYTES)
        }

        /** The token version of [input] ('0', '1', …), or null if it isn't a token at all. */
        fun versionOf(input: String): Char? {
            val text = normalize(input)
            return text.firstOrNull()?.takeIf { it.isLetterOrDigit() && text.length > 1 }
        }

        private fun normalize(input: String): String {
            val text = input.trim().uppercase()
            return if (text.startsWith("SP:")) text.removePrefix("SP:") else text
        }

        private fun decode(input: String, version: Char): ByteArray? {
            val text = normalize(input)
            if (text.isEmpty() || text[0] != version) return null
            return base32Decode(text.substring(1).replace('9', '2'))
        }

        private fun base32Decode(text: String): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            var buffer = 0
            var bits = 0
            for (c in text) {
                if (c == '=') break
                val v = ALPHABET.indexOf(c)
                if (v < 0) return null
                buffer = (buffer shl 5) or v
                bits += 5
                if (bits >= 8) {
                    bits -= 8
                    out.write((buffer shr bits) and 0xFF)
                }
            }
            return out.toByteArray()
        }
    }
}
