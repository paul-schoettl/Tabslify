package com.tabslify.widget

import android.content.Context
import androidx.core.content.edit
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.Config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class CookieExpiredException(message: String) : Exception(message)

class CommandCodeBlockedException(message: String) : Exception(message)

class CommandCodeServerException(message: String) : Exception(message)

data class CommandCodeUsage(
    val planId: String,
    val used: Double,
    val cap: Double,
    val pct: Double,
    val pacePct: Double,
    val offlineDays: Int
)

data class AccountUsage(
    val account: String,
    val usage: CommandCodeUsage?,
    val error: String?,
    val missing: Boolean,
    val expired: Boolean,
    val blocked: Boolean = false
)

object CommandCodeUsageRepository {

    private const val TAG = "CommandCodeWidget"
    private const val PREFS = "commandcode_usage"
    private const val KEY_COOKIE = "cookie"
    private const val KEY_COOKIE_FROM_PC = "cookie_from_pc"
    private const val KEY_DEAD_UNTIL = "account_dead_until."
    private const val DEAD_COOLDOWN_MS = 30 * 60_000L
    private const val CREDITS_URL = "https://api.commandcode.ai/internal/billing/credits"
    private const val SUBSCRIPTIONS_URL =
        "https://api.commandcode.ai/internal/billing/subscriptions?withPending=true"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; Tabslify) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
    private const val DAY_MS = 86_400_000L

    private val tierCredits = mapOf(
        "individual-provider" to 15.0,
        "individual-go" to 10.0,
        "individual-go-v1" to 10.0,
        "individual-pro" to 30.0,
        "individual-pro-v1" to 80.0,
        "individual-goat" to 70.0,
        "individual-max" to 150.0,
        "individual-ultra" to 300.0,
        "teams-pro" to 40.0
    )

    suspend fun loadAccounts(context: Context, force: Boolean = false): List<AccountUsage> =
        withContext(Dispatchers.IO) {
            val accounts = resolveAccounts(context)
            val offline = fetchOfflineRanges()
            accounts.map { account -> loadAccount(context, account, offline, force) }
        }

    private fun deadUntil(context: Context, account: String): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_DEAD_UNTIL + account, 0L)

    private fun markDead(context: Context, account: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putLong(KEY_DEAD_UNTIL + account, System.currentTimeMillis() + DEAD_COOLDOWN_MS)
        }
    }

    private fun clearDead(context: Context, account: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_DEAD_UNTIL + account)) return
        prefs.edit { remove(KEY_DEAD_UNTIL + account) }
    }

    private suspend fun resolveAccounts(context: Context): List<String> {
        val fetched = PcUsageClient.fetchAccounts(context)
        if (!fetched.isNullOrEmpty()) return fetched
        val cached = PcUsageClient.knownAccounts(context)
        if (cached.isNotEmpty()) return cached
        return listOf("default")
    }

    private suspend fun loadAccount(
        context: Context,
        account: String,
        offline: List<Pair<Long, Long>>,
        force: Boolean
    ): AccountUsage = coroutineScope {
        if (!force && deadUntil(context, account) > System.currentTimeMillis()) {
            return@coroutineScope AccountUsage(
                account,
                null,
                null,
                missing = false,
                expired = true
            )
        }
        var cookie = readCookie(context, account)
        if (cookie.isEmpty() || !cookieIsFromPc(context, account)) {
            val fresh = refreshCookie(context, account)
            if (fresh.isNotEmpty()) {
                cookie = fresh
                markCookieFromPc(context, account)
            } else if (cookie.isEmpty()) {
                return@coroutineScope AccountUsage(
                    account,
                    null,
                    "kein Cookie",
                    missing = true,
                    expired = false
                )
            }
        }
        try {
            val usage = fetchUsage(cookie, offline)
            clearDead(context, account)
            AccountUsage(account, usage, null, missing = false, expired = false)
        } catch (expired: CookieExpiredException) {
            val refreshed = refreshCookie(context, account, forceRefresh = true)
            if (refreshed.isEmpty() || refreshed == cookie) {
                markDead(context, account)
                AccountUsage(account, null, expired.message, missing = false, expired = true)
            } else {
                markCookieFromPc(context, account)
                Log.i(TAG, "Cookie für $account war abgelaufen, neuer Versuch mit frischem Cookie")
                runCatching { fetchUsage(refreshed, offline) }
                    .fold(
                        onSuccess = { usage ->
                            clearDead(context, account)
                            AccountUsage(account, usage, null, missing = false, expired = false)
                        },
                        onFailure = { cause ->
                            markDead(context, account)
                            AccountUsage(account, null, cause.message, missing = false, expired = false)
                        }
                    )
            }
        } catch (blocked: CommandCodeBlockedException) {
            markDead(context, account)
            AccountUsage(account, null, blocked.message, missing = false, expired = false, blocked = true)
        } catch (e: Exception) {
            AccountUsage(account, null, e.message, missing = false, expired = false)
        }
    }

    private suspend fun fetchUsage(
        cookie: String,
        offline: List<Pair<Long, Long>>
    ): CommandCodeUsage = coroutineScope {
        val creditsDeferred = async { httpGet(CREDITS_URL, listOf("Cookie" to cookie)) }
        val subscriptionsDeferred = async { httpGet(SUBSCRIPTIONS_URL, listOf("Cookie" to cookie)) }

        val creditsText = creditsDeferred.await()
        val subscriptionsText = subscriptionsDeferred.await()

        val creditsRoot = JSONObject(creditsText)
        val credits = creditsRoot.optJSONObject("credits") ?: creditsRoot
        if (!credits.has("monthlyCredits") && !credits.has("monthlyCreditsGranted")) {
            throw CommandCodeServerException("unerwartete Antwort")
        }
        val granted = credits.optDouble("monthlyCreditsGranted", 0.0)
        val remaining = credits.optDouble("monthlyCredits", 0.0)

        val subscriptionsRoot = JSONObject(subscriptionsText)
        val data: JSONObject? = when (val value = subscriptionsRoot.opt("data")) {
            is JSONObject -> value
            is org.json.JSONArray -> if (value.length() > 0) value.optJSONObject(0) else null
            null -> null
            else -> null
        }
        val planId = data?.optString("planId", "").orEmpty()
        val quantity = data?.optInt("quantity", 1) ?: 1
        val periodStart = parseIso(data?.optString("currentPeriodStart"))
        val periodEnd = parseIso(data?.optString("currentPeriodEnd"))

        val seats = if (planId.startsWith("teams") && quantity > 1) quantity else 1
        val tierTotal = (tierCredits[planId] ?: 0.0) * seats
        val cap = maxOf(granted, tierTotal)
        val used = (cap - remaining).coerceIn(0.0, if (cap > 0.0) cap else 0.0)
        val pct = if (cap > 0.0) (used / cap) * 100.0 else 0.0

        val now = System.currentTimeMillis()
        val pacePct = if (periodStart != null && periodEnd != null && periodEnd > periodStart) {
            onlinePct(offline, periodStart, periodEnd, now)
        } else {
            0.0
        }
        val offlineDays = if (periodStart != null && periodEnd != null) {
            (overlap(offline, periodStart, periodEnd) / DAY_MS).toInt()
        } else {
            0
        }

        Log.d(TAG, "Direkt von CommandCode: ${String.format(Locale.US, "%.2f", pct)}% / Pace ${String.format(Locale.US, "%.2f", pacePct)}%")
        CommandCodeUsage(planId, used, cap, pct, pacePct, offlineDays)
    }

    private suspend fun refreshCookie(context: Context, account: String, forceRefresh: Boolean = false): String {
        val fresh = PcUsageClient.fetchCookie(context, account, forceRefresh)?.let { sanitizeCookie(it) }.orEmpty()
        if (fresh.isNotEmpty()) {
            writeCookie(context, account, fresh)
        }
        return fresh
    }

    private fun cookiePrefsKey(context: Context, account: String): String =
        if (account.isBlank() || account == "default" || account == PcUsageClient.legacyLabel(context)) {
            KEY_COOKIE
        } else {
            "$KEY_COOKIE::$account"
        }

    private fun cookieIsFromPc(context: Context, account: String): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(fromPcKey(context, account), false)

    private fun fromPcKey(context: Context, account: String): String =
        "$KEY_COOKIE_FROM_PC::${cookiePrefsKey(context, account)}"

    private fun markCookieFromPc(context: Context, account: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit { putBoolean(fromPcKey(context, account), true) }
    }

    private fun readCookie(context: Context, account: String): String = sanitizeCookie(
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(cookiePrefsKey(context, account), "").orEmpty()
    )

    private fun writeCookie(context: Context, account: String, value: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit { putString(cookiePrefsKey(context, account), sanitizeCookie(value)) }
    }

    private fun sanitizeCookie(raw: String): String {
        var value = raw.replace("\r", "").replace("\n", "").replace("\t", "")
            .replace("\"", "").trim()
        if (value.startsWith("cookie:", ignoreCase = true)) {
            value = value.substring("cookie:".length).trim()
        }
        while (value.endsWith(">")) {
            value = value.dropLast(1).trimEnd()
        }
        return value
    }

    private suspend fun fetchOfflineRanges(): List<Pair<Long, Long>> = withContext(Dispatchers.IO) {
        runCatching {
            val text = httpGet(
                "${Config.SUPABASE_URL}/rest/v1/commandcode_offline_ranges" +
                    "?owner=eq.paul&select=from_ts,to_ts&order=from_ts.asc",
                listOf(
                    "apikey" to Config.SUPABASE_PUBLISHABLE_KEY,
                    "Authorization" to "Bearer ${Config.SUPABASE_PUBLISHABLE_KEY}"
                )
            )
            val array = org.json.JSONArray(text)
            (0 until array.length()).mapNotNull { index ->
                val entry = array.optJSONObject(index) ?: return@mapNotNull null
                val from = parseIso(entry.optString("from_ts"))
                val to = parseIso(entry.optString("to_ts"))
                if (from != null && to != null && to > from) from to to else null
            }
        }.getOrDefault(emptyList())
    }

    private fun httpGet(url: String, headers: List<Pair<String, String>>): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 8_000
            connection.readTimeout = 10_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", USER_AGENT)
            headers.forEach { [name, value] -> connection.setRequestProperty(name, value) }
            val code = connection.responseCode
            if (code == 401) throw CookieExpiredException("HTTP 401")
            if (code == 403) throw CommandCodeBlockedException("HTTP 403")
            if (code !in 200..299) {
                val body = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val detail = runCatching { JSONObject(body).optString("message") }.getOrNull().orEmpty()
                throw CommandCodeServerException(detail.ifEmpty { "HTTP $code" })
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun overlap(ranges: List<Pair<Long, Long>>, from: Long, to: Long): Long {
        if (to <= from) return 0L
        var total = 0L
        for ([rangeFrom, rangeTo] in ranges) {
            val start = maxOf(from, rangeFrom)
            val end = minOf(to, rangeTo)
            if (end > start) total += end - start
        }
        return total
    }

    private fun onlinePct(ranges: List<Pair<Long, Long>>, start: Long, end: Long, now: Long): Double {
        val span = end - start
        if (span <= 0L) return 0.0
        val clampedNow = now.coerceIn(start, end)
        val offlineNow = overlap(ranges, start, clampedNow)
        val offlineAll = overlap(ranges, start, end)
        val denominator = (span - offlineAll).toDouble()
        if (denominator <= 0.0) return 0.0
        return (((clampedNow - start - offlineNow).toDouble() / denominator) * 100.0).coerceIn(0.0, 100.0)
    }

    private fun parseIso(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        return runCatching { java.time.Instant.parse(value).toEpochMilli() }.getOrElse {
            runCatching {
                java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli()
            }.getOrNull()
        }
    }
}
