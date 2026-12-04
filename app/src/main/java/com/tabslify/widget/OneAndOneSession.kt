package com.tabslify.widget

import android.content.Context
import android.util.Base64
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.Config
import com.tabslify.quiethoursnotificationhelper.laptopName
import com.tabslify.quiethoursnotificationhelper.resolveSyncSecret
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Columns
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.security.SecureRandom

object OneAndOneSession {

    private const val TAG = "OneAndOneWidget"
    private const val TABLE = "oneandone_sso"
    private const val ROW_ID = "paul"
    private const val KEY_VERSION = 1
    private const val KEY_INFO = "oneandone-sso-v1"

    data class Credentials(val identity: String, val session: String)

    suspend fun load(context: Context): Credentials? {
        if (!Config.hasAuthSession() && !Config.ensureAuthSession()) {
            Log.w(TAG, "Keine Auth-Session – Cloud-Cookie nicht lesbar")
            return null
        }
        val row = runCatching {
            Config.safeCall {
                Config.client
                    .from(TABLE)
                    .select(columns = Columns.list("key_version", "envelope", "pushed_at")) {
                        filter { eq("id", ROW_ID) }
                    }.data
            }
        }.getOrElse {
            Log.w(TAG, "Cloud-Cookie nicht lesbar: ${it.message}")
            return null
        }
        val entry = JSONArray(row).optJSONObject(0) ?: return null
        val version = entry.optInt("key_version", 0)
        val envelope = entry.optString("envelope").takeIf { it.isNotBlank() } ?: return null
        if (version != KEY_VERSION) {
            Log.w(TAG, "Envelope-Version $version wird nicht unterstützt")
            return null
        }
        val secret = resolveSecret(context)
        if (secret.isBlank()) {
            Log.w(TAG, "Kein Sync-Secret – Cloud-Cookie nicht entschlüsselbar")
            return null
        }
        return runCatching { decrypt(secret, envelope) }
            .onFailure { Log.w(TAG, "Cloud-Cookie nicht entschlüsselbar: ${it.message}") }
            .getOrNull()
    }

    fun decrypt(secret: String, envelope: String): Credentials {
        val prefix = "v$KEY_VERSION."
        require(envelope.startsWith(prefix)) { "unbekannte Envelope-Version" }
        val raw = Base64.decode(envelope.substring(prefix.length), Base64.NO_WRAP)
        require(raw.size > 12 + 16) { "Envelope zu kurz" }
        val iv = raw.copyOfRange(0, 12)
        val body = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(hkdf(secret), "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(ROW_ID.toByteArray(Charsets.UTF_8))
        val plaintext = String(cipher.doFinal(body), Charsets.UTF_8)
        val json = JSONObject(plaintext)
        val identity = json.optString("keycloakIdentity")
        require(identity.isNotBlank()) { "leere Identity" }
        return Credentials(identity, json.optString("keycloakSession"))
    }

    private fun hkdf(secret: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(secret.trim().toByteArray(Charsets.UTF_8))
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(KEY_INFO.toByteArray(Charsets.UTF_8))
        mac.update(1)
        return mac.doFinal().copyOf(32)
    }

    private fun resolveSecret(context: Context): String {
        val secrets = context.getSharedPreferences("pc_secrets", Context.MODE_PRIVATE)
        val registered = context.getSharedPreferences("registered_pcs", Context.MODE_PRIVATE)
        val names = linkedSetOf<String>()
        if (laptopName.isNotBlank()) names.add(laptopName)
        names.addAll(registered.all.keys)
        names.addAll(secrets.all.keys)
        for (name in names) {
            resolveSyncSecret(context, name)?.let { if (it.isNotBlank()) return it }
        }
        return ""
    }
}

object OneAndOneApi {

    private const val TAG = "OneAndOneWidget"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; Tabslify) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
    private const val AUTH_URL = "https://access.1und1.de/realms/ciam/protocol/openid-connect/auth"
    private const val REDIRECT_URI = "https://control-center.1und1.de/login/oauth2/code/authorization-code-grant"
    private const val API = "https://control-center.1und1.de/service/mssa"
    private const val CONTRACTS_URL = "$API/contracts?omit-simcards=true&shallow=true"
    private const val TIMEOUT = 20_000

    class Expired(message: String) : Exception(message)
    class Unreachable(message: String) : Exception(message)

    private class CookieJar {
        private val cookies = LinkedHashMap<String, String>()

        fun store(headerValues: List<String>) {
            for (header in headerValues) {
                val pair = header.substringBefore(';')
                val name = pair.substringBefore('=', "").trim()
                val value = pair.substringAfter('=', "").trim()
                if (name.isNotEmpty() && value.isNotEmpty()) cookies[name] = value
            }
        }

        fun value(name: String): String? = cookies[name]

        fun header(): String = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private class Response(val code: Int, val body: String, val location: String?)

    fun fetch(credentials: OneAndOneSession.Credentials): OneAndOneSnapshot {
        val jar = CookieJar()
        jar.store(
            listOf(
                "KEYCLOAK_IDENTITY=${credentials.identity}",
                "KEYCLOAK_SESSION=${credentials.session}"
            )
        )
        val session = mintSession(jar)
        val contract = contractId(session)
        return usage(session, contract)
    }

    private fun mintSession(jar: CookieJar): String {
        val verifier = randomToken(48)
        val challenge = b64Url(sha256(verifier.toByteArray(Charsets.UTF_8)))
        val query = listOf(
            "response_type" to "code",
            "client_id" to "control_center_web_bs",
            "scope" to "openid",
            "state" to randomToken(32),
            "redirect_uri" to REDIRECT_URI,
            "nonce" to randomToken(32),
            "code_challenge" to challenge,
            "code_challenge_method" to "S256"
        ).joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, "UTF-8")}" }

        var url = "$AUTH_URL?$query"
        var hops = 0
        while (hops < 10) {
            hops++
            val response = request(url, jar, html = true)
            if (response.code == 429) throw Unreachable("1&1 drosselt (HTTP 429)")
            if (response.code in 300..399) {
                val location = response.location ?: throw Expired("Redirect ohne Ziel")
                url = resolve(url, location)
                continue
            }
            if (response.code !in 200..299) throw Expired("SSO HTTP ${response.code}")
            if (!response.body.contains("name=\"is-logged-in\" content=\"true\"")) {
                throw Expired("SSO-Session abgelaufen")
            }
            val minted = jar.value("SESSION")
            if (minted.isNullOrBlank()) throw Expired("keine SESSION gemintet")
            return minted
        }
        throw Expired("zu viele Redirects")
    }

    private fun resolve(current: String, location: String): String {
        if (location.startsWith("http")) return location
        val base = URL(current)
        return if (location.startsWith("/")) {
            "${base.protocol}://${base.authority}$location"
        } else {
            URL(base, location).toString()
        }
    }

    private fun contractId(session: String): Int {
        val payload = JSONObject(requestJson(CONTRACTS_URL, session))
        val contracts = payload.optJSONArray("contract") ?: throw Expired("kein Vertrag")
        for (index in 0 until contracts.length()) {
            val item = contracts.optJSONObject(index) ?: continue
            if (item.optString("contractType") == "MOBILE_INTERNET") {
                return item.optInt("contractId")
            }
        }
        throw Expired("kein Mobilfunkvertrag gefunden")
    }

    private fun usage(session: String, contract: Int): OneAndOneSnapshot {
        val payload = JSONObject(requestJson("$API/contracts/$contract/consumption/aggregations", session))
        val volume = payload.optJSONObject("dataVolume") ?: throw Expired("keine Verbrauchsdaten")
        val used = readNumber(volume, "totalConsumption", "value")
        val cap = readNumber(volume, "includedVolume", "value")
        if (used == null || cap == null) throw Expired("keine Verbrauchsdaten")
        return OneAndOneSnapshot(
            usedGb = used,
            capGb = cap,
            resetDay = if (volume.has("resetDay") && !volume.isNull("resetDay")) volume.optInt("resetDay") else null,
            updatedAt = volume.optString("dataUpdatedAt").takeIf { it.isNotBlank() },
            stale = false
        )
    }

    private fun readNumber(section: JSONObject, vararg path: String): Double? {
        var node: Any = section
        for (key in path) {
            node = (node as? JSONObject)?.opt(key) ?: return null
            if (node == JSONObject.NULL) return null
        }
        return when (node) {
            is Number -> node.toDouble()
            is String -> node.toDoubleOrNull()
            else -> null
        }
    }

    private fun requestJson(url: String, session: String): String {
        val connection = open(url)
        return try {
            connection.setRequestProperty("Accept", "*/*")
            connection.setRequestProperty("Cookie", "SESSION=$session")
            val code = connection.responseCode
            if (code == 403) throw Expired("HTTP 403")
            if (code !in 200..299) throw Expired("HTTP $code")
            connection.inputStream.bufferedReader().use { it.readText() }
        } catch (error: Expired) {
            throw error
        } catch (error: Exception) {
            throw Unreachable(error.message ?: "Netzwerkfehler")
        } finally {
            connection.disconnect()
        }
    }

    private fun request(url: String, jar: CookieJar, html: Boolean): Response {
        val connection = open(url)
        return try {
            connection.instanceFollowRedirects = false
            connection.setRequestProperty(
                "Accept",
                if (html) "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8" else "*/*"
            )
            connection.setRequestProperty("Cookie", jar.header())
            val code = connection.responseCode
            val headers = connection.headerFields
            val setCookies = headers.filterKeys { it?.equals("Set-Cookie", ignoreCase = true) == true }
                .values.flatten()
            jar.store(setCookies)
            val location = connection.getHeaderField("Location")
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            Response(code, body, location)
        } catch (error: Exception) {
            throw Unreachable(error.message ?: "SSO nicht erreichbar")
        } finally {
            connection.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT
        connection.readTimeout = TIMEOUT
        connection.requestMethod = "GET"
        connection.setRequestProperty("User-Agent", USER_AGENT)
        return connection
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun b64Url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)

    private fun randomToken(size: Int): String {
        val bytes = ByteArray(size)
        SecureRandom().nextBytes(bytes)
        return b64Url(bytes)
    }
}
