package dev.muntedcrocodile.filexplorer.remote

/** Application payload/RPC limits, not encrypted-wire or server-work accounting. */
data class ObservedRemoteLimits(val maxPayloadBytes: Long = 256L * 1024 * 1024,
    val maxMetadataRequests: Int = 512, val maxDataRequests: Int = 32768,
    val maxComponents: Int = 64, val maxLiveWriters: Int = 16) {
    init { require(maxPayloadBytes >= 0 && maxMetadataRequests in 1..100_000 && maxDataRequests in 1..1_000_000 && maxComponents in 1..256 && maxLiveWriters in 1..16) }
}
internal class ObservedRemoteBudget(private val limits: ObservedRemoteLimits) {
    private var metadata = 0; private var requests = 0; private var payload = 0L
    fun metadata() { if (++metadata > limits.maxMetadataRequests) unsupported("Observed metadata RPC budget exhausted") }
    fun readRequest(max: Int): Int {
        val remaining = limits.maxPayloadBytes - payload
        if (remaining <= 0) unsupported("Observed read payload cap exhausted before another request; EOF unknown")
        request(); return minOf(max.toLong(), remaining).toInt()
    }
    fun request() { if (++requests > limits.maxDataRequests) unsupported("Observed data RPC budget exhausted") }
    fun data(count: Int) {
        if (count < 0 || count.toLong() > limits.maxPayloadBytes - payload)
            unsupported("Observed payload/request budget exhausted")
        payload += count
    }
}
