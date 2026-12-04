package com.tabslify.widget

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

enum class RingState { DATA, STALE, MISSING, EXPIRED, BLOCKED, ERROR }

data class UsageRing(
    val label: String,
    val pct: Double,
    val pacePct: Double?,
    val state: RingState,
    val paceDeltaMb: Long? = null
) {
    val overPace: Boolean get() = pacePct != null && pct > pacePct
}

data class UsageRingSnapshot(val rings: List<UsageRing>) {

    fun withRing(ring: UsageRing): UsageRingSnapshot =
        UsageRingSnapshot(rings.map { if (it.label == ring.label) ring else it })

    companion object {

        const val ACCOUNT_SLOTS = 2
        const val ONEANDONE_LABEL = "1&1"

        fun from(
            accounts: List<AccountUsage>,
            oneAndOne: OneAndOneSnapshot?,
            previous: UsageRingSnapshot?
        ): UsageRingSnapshot {
            val accountRings = if (accounts.isEmpty()) {
                previous?.rings.orEmpty()
                    .filter { it.label != ONEANDONE_LABEL }
                    .take(ACCOUNT_SLOTS)
                    .map { it.copy(state = RingState.STALE) }
            } else {
                accounts.take(ACCOUNT_SLOTS).map { account ->
                    val usage = account.usage
                    val state = when {
                        usage != null -> RingState.DATA
                        account.expired -> RingState.EXPIRED
                        account.blocked -> RingState.BLOCKED
                        account.missing -> RingState.MISSING
                        else -> RingState.ERROR
                    }
                    val ring = UsageRing(
                        label = account.account,
                        pct = usage?.pct ?: 0.0,
                        pacePct = usage?.pacePct,
                        state = state
                    )
                    if (state == RingState.DATA) ring else carryOver(ring, previous)
                }
            }
            val oneAndOneRing = UsageRing(
                label = ONEANDONE_LABEL,
                pct = oneAndOne?.pct ?: 0.0,
                pacePct = oneAndOne?.pacePct,
                state = when {
                    oneAndOne == null -> RingState.ERROR
                    oneAndOne.stale -> RingState.STALE
                    else -> RingState.DATA
                },
                paceDeltaMb = oneAndOne?.paceDeltaMb
            )
            val finalOneAndOne = if (oneAndOne != null) oneAndOneRing else carryOver(oneAndOneRing, previous)
            return UsageRingSnapshot(accountRings + finalOneAndOne)
        }

        private fun carryOver(ring: UsageRing, previous: UsageRingSnapshot?): UsageRing {
            val old = previous?.rings?.firstOrNull { it.label == ring.label } ?: return ring
            if (old.state != RingState.DATA && old.state != RingState.STALE) return ring
            return ring.copy(
                pct = old.pct,
                pacePct = old.pacePct,
                state = RingState.STALE,
                paceDeltaMb = old.paceDeltaMb
            )
        }
    }
}

object WidgetSnapshotStore {

    private const val PREFS = "commandcode_widget_snapshot"
    private const val KEY_RINGS = "rings"

    fun save(context: Context, snapshot: UsageRingSnapshot) {
        val array = JSONArray()
        for (ring in snapshot.rings) {
            array.put(
                JSONObject().apply {
                    put("label", ring.label)
                    put("pct", ring.pct)
                    put("pace", ring.pacePct ?: JSONObject.NULL)
                    put("state", ring.state.name)
                    put("paceDeltaMb", ring.paceDeltaMb ?: JSONObject.NULL)
                }
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit { putString(KEY_RINGS, array.toString()) }
    }

    fun read(context: Context): UsageRingSnapshot? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_RINGS, null) ?: return null
        val parsed = runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val entry = array.optJSONObject(index) ?: return@mapNotNull null
                val label = entry.optString("label")
                val state = runCatching {
                    RingState.valueOf(entry.optString("state"))
                }.getOrDefault(RingState.ERROR)
                val pace = if (entry.isNull("pace")) null else entry.optDouble("pace")
                val paceDelta = if (entry.isNull("paceDeltaMb")) null else entry.optLong("paceDeltaMb")
                UsageRing(label, entry.optDouble("pct"), pace, state, paceDelta)
            }
        }.getOrNull()
        if (parsed.isNullOrEmpty()) return null
        return UsageRingSnapshot(parsed)
    }
}
