package com.tabslify.widget

object PcLanGate {

    private const val BACKOFF_MS = 10 * 60_000L

    @Volatile
    private var failedPrefix = ""

    @Volatile
    private var failedAt = 0L

    fun allowsScan(prefix: String): Boolean =
        prefix != failedPrefix || System.currentTimeMillis() - failedAt >= BACKOFF_MS

    fun noteScanFailure(prefix: String) {
        failedPrefix = prefix
        failedAt = System.currentTimeMillis()
    }

    fun noteReachable() {
        failedPrefix = ""
        failedAt = 0L
    }
}
