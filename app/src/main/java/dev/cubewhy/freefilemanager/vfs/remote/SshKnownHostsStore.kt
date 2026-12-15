package dev.cubewhy.freefilemanager.vfs.remote

import android.content.Context
import android.util.Base64
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

data class KnownSshHost(
    val hostKeyId: String,
    val host: String,
    val port: Int,
    val keyType: String,
    val keyBase64: String,
    val fingerprintSha256: String,
    val addedAt: Long
) {
    fun toOpenSshKnownHostsLine(): String = "$hostKeyId $keyType$keyBase64"
}

class SshKnownHostsStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    private val _hosts = MutableStateFlow(loadInternal())
    val hosts: StateFlow<List<KnownSshHost>> = _hosts.asStateFlow()

    fun findByHostKeyId(hostKeyId: String): List<KnownSshHost> = synchronized(lock) {
        _hosts.value.filter { it.hostKeyId == hostKeyId }
    }

    fun trustOrReplace(
        host: String,
        port: Int,
        keyType: String,
        keyBlob: ByteArray
    ): KnownSshHost = synchronized(lock) {
        val hostKeyId = formatHostKeyId(host, port)
        val entry = KnownSshHost(
            hostKeyId = hostKeyId,
            host = host.trim(),
            port = port,
            keyType = keyType,
            keyBase64 = encodeKeyBase64(keyBlob),
            fingerprintSha256 = sha256Fingerprint(keyBlob),
            addedAt = System.currentTimeMillis()
        )
        val updated = _hosts.value
            .filterNot { it.hostKeyId == hostKeyId } + entry
        persistInternal(updated)
        entry
    }

    fun remove(hostKeyId: String) = synchronized(lock) {
        val updated = _hosts.value.filterNot { it.hostKeyId == hostKeyId }
        if (updated.size != _hosts.value.size) {
            persistInternal(updated)
        }
    }

    fun clear() = synchronized(lock) {
        if (_hosts.value.isNotEmpty()) {
            persistInternal(emptyList())
        }
    }

    private fun loadInternal(): List<KnownSshHost> {
        val raw = prefs.getString(KEY_KNOWN_HOSTS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val hostKeyId = obj.optString("hostKeyId")
                    val host = obj.optString("host")
                    val port = obj.optInt("port", 22)
                    val keyType = obj.optString("keyType")
                    val keyBase64 = obj.optString("keyBase64")
                    val fingerprint = obj.optString("fingerprintSha256")
                    val addedAt = obj.optLong("addedAt", 0L)
                    if (hostKeyId.isNotBlank() && keyBase64.isNotBlank() && fingerprint.isNotBlank()) {
                        add(
                            KnownSshHost(
                                hostKeyId = hostKeyId,
                                host = host.ifBlank { hostKeyId },
                                port = port,
                                keyType = keyType.ifBlank { "unknown" },
                                keyBase64 = keyBase64,
                                fingerprintSha256 = fingerprint,
                                addedAt = addedAt
                            )
                        )
                    }
                }
            }.sortedByDescending { it.addedAt }
        }.getOrDefault(emptyList())
    }

    private fun persistInternal(list: List<KnownSshHost>) {
        val sorted = list.sortedByDescending { it.addedAt }
        val array = JSONArray()
        sorted.forEach { item ->
            array.put(
                JSONObject().apply {
                    put("hostKeyId", item.hostKeyId)
                    put("host", item.host)
                    put("port", item.port)
                    put("keyType", item.keyType)
                    put("keyBase64", item.keyBase64)
                    put("fingerprintSha256", item.fingerprintSha256)
                    put("addedAt", item.addedAt)
                }
            )
        }
        prefs.edit { putString(KEY_KNOWN_HOSTS, array.toString()) }
        _hosts.value = sorted
    }

    companion object {
        private const val PREFS_NAME = "ffm_ssh_known_hosts"
        private const val KEY_KNOWN_HOSTS = "known_hosts_v1"

        @Volatile
        private var instance: SshKnownHostsStore? = null

        fun attach(store: SshKnownHostsStore) {
            instance = store
        }

        fun current(): SshKnownHostsStore? = instance

        fun formatHostKeyId(host: String, port: Int): String {
            val normalizedHost = host.trim().lowercase(Locale.US)
            return if (port == 22) normalizedHost else "[$normalizedHost]:$port"
        }

        fun encodeKeyBase64(keyBlob: ByteArray): String =
            Base64.encodeToString(keyBlob, Base64.NO_WRAP)

        fun decodeKeyBase64(keyBase64: String): ByteArray =
            Base64.decode(keyBase64, Base64.NO_WRAP)

        fun parseKeyType(keyBlob: ByteArray): String {
            if (keyBlob.size < 4) return "unknown"
            val len = ((keyBlob[0].toInt() and 0xFF) shl 24) or
                    ((keyBlob[1].toInt() and 0xFF) shl 16) or
                    ((keyBlob[2].toInt() and 0xFF) shl 8) or
                    (keyBlob[3].toInt() and 0xFF)
            if (len <= 0 || 4 + len > keyBlob.size) return "unknown"
            return String(keyBlob, 4, len, Charsets.US_ASCII)
        }

        fun sha256Fingerprint(keyBlob: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(keyBlob)
            val encoded = Base64.encodeToString(digest, Base64.NO_WRAP or Base64.NO_PADDING)
            return "SHA256:$encoded"
        }
    }
}