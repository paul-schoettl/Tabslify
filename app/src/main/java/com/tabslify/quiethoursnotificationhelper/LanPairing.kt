package com.tabslify.quiethoursnotificationhelper

import android.content.Context
import android.content.Context.MODE_PRIVATE
import android.net.Uri
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class LanPairingEntry(
    val kidHex: String,
    val pcName: String,
    val root: ByteArray,
    val pcPubB64: String,
    val uuid: String,
    val createdAt: Long,
    val lastIp: String
)

internal data class LanPairingOffer(
    val pcName: String,
    val sid: String,
    val pcPubB64: String,
    val ips: List<String>,
    val port: Int,
    val uuid: String
)

internal sealed class LanPairingResult {
    data class Success(val pairing: LanPairingEntry, val ip: String) : LanPairingResult()
    data class Failure(val message: String) : LanPairingResult()
}

private const val PREFS_LAN_PAIRINGS = "lan_pairings"
private const val KEY_PAIRS_JSON = "pairs_json"
private const val KEY_ACTIVE_PC = "active_pc"
private val pairingLock = Any()
private val lanIpv4Regex = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
private val lanSidRegex = Regex("""^[0-9a-f]{32}$""")

private fun parsePairingEntry(kidHex: String, obj: JSONObject): LanPairingEntry? {
    val pcName = obj.optString("pc_name", "").trim()
    val rootB64 = obj.optString("root", "")
    val pcPub = obj.optString("pc_pub", "")
    if (pcName.isEmpty() || rootB64.isEmpty()) return null
    val root = lanB64UrlDecode(rootB64) ?: return null
    if (root.size != 32) return null
    return LanPairingEntry(
        kidHex = kidHex,
        pcName = pcName,
        root = root,
        pcPubB64 = pcPub,
        uuid = obj.optString("uuid", "NO_UUID"),
        createdAt = obj.optLong("created_at", 0L),
        lastIp = obj.optString("last_ip", "")
    )
}

internal fun loadLanPairings(context: Context): List<LanPairingEntry> = synchronized(pairingLock) {
    val prefs = context.getSharedPreferences(PREFS_LAN_PAIRINGS, MODE_PRIVATE)
    val raw = prefs.getString(KEY_PAIRS_JSON, "{}") ?: "{}"
    runCatching {
        val root = JSONObject(raw)
        val keys = root.keys()
        val list = mutableListOf<LanPairingEntry>()
        while (keys.hasNext()) {
            val kid = keys.next()
            val obj = root.optJSONObject(kid) ?: continue
            parsePairingEntry(kid, obj)?.let { list.add(it) }
        }
        list
    }.getOrDefault(emptyList())
}

internal fun saveLanPairing(context: Context, entry: LanPairingEntry) = synchronized(pairingLock) {
    val prefs = context.getSharedPreferences(PREFS_LAN_PAIRINGS, MODE_PRIVATE)
    val root = runCatching { JSONObject(prefs.getString(KEY_PAIRS_JSON, "{}") ?: "{}") }.getOrDefault(JSONObject())
    root.put(
        entry.kidHex,
        JSONObject().apply {
            put("pc_name", entry.pcName)
            put("root", lanB64UrlEncode(entry.root))
            put("pc_pub", entry.pcPubB64)
            put("uuid", entry.uuid)
            put("created_at", entry.createdAt)
            put("last_ip", entry.lastIp)
        }
    )
    prefs.edit {
        putString(KEY_PAIRS_JSON, root.toString())
        putString(KEY_ACTIVE_PC, entry.pcName)
    }
}

internal fun findLanPairingByKid(context: Context, kid: ByteArray): LanPairingEntry? =
    loadLanPairings(context).firstOrNull { it.kidHex == lanHex(kid) }

internal fun resolveLanRootByKid(context: Context, kid: ByteArray): ByteArray? =
    findLanPairingByKid(context, kid)?.root

internal fun findLanPairingByPcName(context: Context, pcName: String): LanPairingEntry? =
    loadLanPairings(context).firstOrNull { it.pcName.equals(pcName, ignoreCase = true) }

internal fun findLanPairingByRoot(context: Context, root: ByteArray): LanPairingEntry? =
    loadLanPairings(context).firstOrNull { it.root.contentEquals(root) }

internal fun clearLanPairings(context: Context) = synchronized(pairingLock) {
    val prefs = context.getSharedPreferences(PREFS_LAN_PAIRINGS, MODE_PRIVATE)
    prefs.edit {
        putString(KEY_PAIRS_JSON, "{}")
        remove(KEY_ACTIVE_PC)
    }
}

internal fun removeLanPairingsForPc(context: Context, pcName: String) = synchronized(pairingLock) {
    val prefs = context.getSharedPreferences(PREFS_LAN_PAIRINGS, MODE_PRIVATE)
    val root = runCatching { JSONObject(prefs.getString(KEY_PAIRS_JSON, "{}") ?: "{}") }.getOrDefault(JSONObject())
    val keys = root.keys()
    val toRemove = mutableListOf<String>()
    while (keys.hasNext()) {
        val kid = keys.next()
        val obj = root.optJSONObject(kid) ?: continue
        if (obj.optString("pc_name", "").equals(pcName, ignoreCase = true)) toRemove.add(kid)
    }
    toRemove.forEach { root.remove(it) }
    prefs.edit { putString(KEY_PAIRS_JSON, root.toString()) }
}

internal fun parseLanPairingOffer(raw: String): LanPairingOffer? {
    if (raw.length > 8192) return null
    val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
    if (!uri.scheme.equals("tabslify-pair", ignoreCase = true)) return null
    if (uri.host != "v1") return null
    val pcName = uri.getQueryParameter("pc")?.trim().orEmpty()
    if (pcName.isEmpty() || pcName.length > 64) return null
    val sid = uri.getQueryParameter("sid")?.trim()?.lowercase(Locale.US).orEmpty()
    if (!lanSidRegex.matches(sid)) return null
    val pcPubB64 = uri.getQueryParameter("pk")?.trim().orEmpty()
    if (pcPubB64.isEmpty()) return null
    val pubBytes = lanB64UrlDecode(pcPubB64) ?: return null
    if (lanParseEcdhPublic(pubBytes) == null) return null
    val port = uri.getQueryParameter("port")?.trim()?.toIntOrNull() ?: return null
    if (port !in 1024..65535) return null
    val ips = uri.getQueryParameter("ips").orEmpty()
        .split(",")
        .map { it.trim() }
        .filter { lanIpv4Regex.matches(it) }
        .distinct()
    if (ips.isEmpty()) return null
    val uuid = uri.getQueryParameter("uuid")?.trim().orEmpty().ifEmpty { "NO_UUID" }
    return LanPairingOffer(pcName, sid, pcPubB64, ips, port, uuid)
}

private fun readLineLimited(input: BufferedInputStream, maxBytes: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    while (true) {
        val b = input.read()
        if (b < 0) return if (out.size() > 0) out.toByteArray() else null
        if (b == '\n'.code) return out.toByteArray()
        if (out.size() >= maxBytes) return null
        out.write(b)
    }
}

internal suspend fun pairWithPc(context: Context, offer: LanPairingOffer): LanPairingResult = withContext(Dispatchers.IO) {
    val ctx = context.applicationContext
    val pcPubSpki = lanB64UrlDecode(offer.pcPubB64)
        ?: return@withContext LanPairingResult.Failure("Ungültiger PC-Schlüssel")
    if (lanParseEcdhPublic(pcPubSpki) == null) {
        return@withContext LanPairingResult.Failure("Ungültiger PC-Schlüssel")
    }
    val phoneKey = lanGenerateEcdhKeyPair()
    val phonePubB64 = lanB64UrlEncode(phoneKey.publicKeySpki)
    val shared = lanEcdhSharedSecret(phoneKey.privateKey, pcPubSpki)
        ?: return@withContext LanPairingResult.Failure("Schlüsselaustausch fehlgeschlagen")
    val root = lanRootFromEcdh(shared, offer.sid)
    val kidBytes = lanKid(root)
    val kidHex = lanHex(kidBytes)
    val transcript = "${offer.sid}|${offer.pcPubB64}|$phonePubB64"
    val proof = lanHex(lanHmacSha256(root, "tabslify-pair-handy-v1|$transcript".toByteArray(Charsets.UTF_8)))
    val expectedProofPc = lanHex(lanHmacSha256(root, "tabslify-pair-pc-v1|$transcript".toByteArray(Charsets.UTF_8)))
    val requestBytes = JSONObject().apply {
        put("v", 1)
        put("sid", offer.sid)
        put("phone_pub", phonePubB64)
        put("proof", proof)
    }.toString().toByteArray(Charsets.UTF_8) + "\n".toByteArray(Charsets.UTF_8)

    var lastError = "PC nicht erreichbar"
    for (ip in offer.ips) {
        try {
            val responseBytes = Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, offer.port), 3_000)
                socket.soTimeout = 8_000
                socket.getOutputStream().apply {
                    write(requestBytes)
                    flush()
                    socket.shutdownOutput()
                }
                val input = BufferedInputStream(socket.getInputStream())
                readLineLimited(input, 8192)
            }
            val response = runCatching { JSONObject(String(responseBytes ?: ByteArray(0), Charsets.UTF_8)) }.getOrNull()
            if (response == null) {
                lastError = "Ungültige Antwort von $ip"
                continue
            }
            val ok = response.optBoolean("ok", false)
            val pcProof = response.optString("proof_pc", "")
            val proofMatches = MessageDigest.isEqual(
                expectedProofPc.toByteArray(Charsets.UTF_8),
                pcProof.toByteArray(Charsets.UTF_8)
            )
            if (response.optInt("v", 0) != 1 || !ok || !proofMatches) {
                lastError = "PC-Bestätigung fehlgeschlagen"
                continue
            }
            val createdAt = System.currentTimeMillis()
            val entry = LanPairingEntry(
                kidHex = kidHex,
                pcName = offer.pcName,
                root = root,
                pcPubB64 = offer.pcPubB64,
                uuid = offer.uuid,
                createdAt = createdAt,
                lastIp = ip
            )
            saveLanPairing(ctx, entry)
            val nowStr = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date(createdAt))
            ctx.getSharedPreferences("registered_pcs", MODE_PRIVATE).edit {
                putString(offer.pcName, "QR-Pairing $nowStr")
            }
            ctx.getSharedPreferences("pc_uuids", MODE_PRIVATE).edit {
                putString(offer.pcName, offer.uuid)
            }
            ctx.getSharedPreferences("pending_pcs", MODE_PRIVATE).edit { remove(offer.pcName) }
            ensureRandomSyncSecret(ctx, offer.pcName)
            laptopName = offer.pcName
            laptopIp = ip
            return@withContext LanPairingResult.Success(entry, ip)
        } catch (e: Exception) {
            lastError = e.message ?: "Verbindung zu $ip fehlgeschlagen"
        }
    }
    LanPairingResult.Failure(lastError)
}
