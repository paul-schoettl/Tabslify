package com.tabslify.widget

import android.content.Context
import com.tabslify.core.functions.EnvelopeCrypto
import com.tabslify.core.functions.resolvePcSecret
import com.tabslify.core.logging.Log
import com.tabslify.core.logging.LogThrottle
import com.tabslify.core.objects.Config
import com.tabslify.privatetabslifyapp.hasValidatedInternet
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Columns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object CommandCodeCredentials {

    private const val TAG = "CommandCodeWidget"
    private const val TABLE = "commandcode_credentials"
    private const val ROW_ID = "paul"
    private const val KEY_VERSION = 1
    private const val KEY_INFO = "commandcode-credentials-v1"
    private const val CACHE_MS = 60_000L
    private const val KEY_OFFLINE = "commandcode-offline"
    private const val KEY_NO_SESSION = "commandcode-no-session"
    private const val KEY_HTTP = "commandcode-cloud-http"

    data class Payload(
        val legacy: String,
        val accounts: List<String>,
        private val cookies: Map<String, String>
    ) {
        fun cookie(account: String): String? {
            val key = if (account.isBlank() || account == "default") legacy else account
            return cookies[key]
                ?: cookies[legacy]
                ?: cookies[account]
                ?: cookies.values.firstOrNull()
        }
    }

    @Volatile
    private var cached: Payload? = null

    @Volatile
    private var cachedAt = 0L

    fun invalidate() {
        cached = null
        cachedAt = 0L
    }

    suspend fun load(context: Context, force: Boolean = false): Payload? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val current = cached
        if (!force && current != null && now - cachedAt < CACHE_MS) return@withContext current
        if (!hasValidatedInternet(context)) {
            LogThrottle.warnOnceUntilRecovered(
                TAG,
                KEY_OFFLINE,
                "Kein Internet – Cloud-Credentials werden übersprungen"
            )
            return@withContext null
        }
        if (!Config.hasAuthSession() && !Config.ensureAuthSession()) {
            LogThrottle.warnOnceUntilRecovered(
                TAG,
                KEY_NO_SESSION,
                "Keine Auth-Session – Cloud-Credentials nicht lesbar"
            )
            return@withContext null
        }
        val row = try {
            Config.safeCall {
                Config.client
                    .from(TABLE)
                    .select(columns = Columns.list("key_version", "envelope")) {
                        filter { eq("id", ROW_ID) }
                    }.data
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogThrottle.warn(TAG, KEY_HTTP, "Cloud-Credentials nicht lesbar: ${e.message}")
            return@withContext null
        }
        val entry = JSONArray(row).optJSONObject(0) ?: return@withContext null
        val version = entry.optInt("key_version", 0)
        if (version != KEY_VERSION) {
            Log.w(TAG, "Credential-Envelope-Version $version wird nicht unterstützt")
            return@withContext null
        }
        val envelope = entry.optString("envelope").takeIf { it.isNotBlank() } ?: return@withContext null
        val secret = resolvePcSecret(context)
        if (secret.isBlank()) {
            Log.w(TAG, "Kein Sync-Secret – Cloud-Credentials nicht entschlüsselbar")
            return@withContext null
        }
        val payload = runCatching {
            parse(EnvelopeCrypto.decrypt(secret, envelope, KEY_VERSION, KEY_INFO, ROW_ID))
        }.onFailure {
            LogThrottle.warn(TAG, "commandcode-decrypt", "Cloud-Credentials nicht entschlüsselbar: ${it.message}")
        }.getOrNull() ?: return@withContext null
        cached = payload
        cachedAt = now
        LogThrottle.recovered(TAG, KEY_OFFLINE, "Internet wieder verfügbar – Cloud-Credentials lesbar")
        LogThrottle.recovered(TAG, KEY_NO_SESSION, "Auth-Session wieder vorhanden – Cloud-Credentials lesbar")
        LogThrottle.recovered(TAG, KEY_HTTP, "Cloud-Credentials wieder lesbar")
        payload
    }

    private fun parse(plaintext: String): Payload {
        val json = JSONObject(plaintext)
        val legacy = json.optString("legacy").takeIf { it.isNotBlank() } ?: "default"
        val array = json.optJSONArray("accounts") ?: JSONArray()
        val cookies = LinkedHashMap<String, String>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val account = item.optString("account").takeIf { it.isNotBlank() } ?: legacy
            val cookie = item.optString("cookie").takeIf { it.isNotBlank() } ?: continue
            cookies[account] = cookie
        }
        if (cookies.isEmpty()) return Payload(legacy, emptyList(), emptyMap())
        return Payload(legacy, cookies.keys.toList(), cookies)
    }
}
