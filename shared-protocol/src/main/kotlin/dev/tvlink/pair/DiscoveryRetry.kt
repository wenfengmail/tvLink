package dev.tvlink.pair
/** One retry belongs to one live discovery/advertisement generation. */
class DiscoveryRetry {
    private var epoch=0L
    private val retried=mutableSetOf<String>()
    @Synchronized fun begin(value: Long) { epoch=value;retried.clear() }
    @Synchronized fun allow(value: Long, operation: String): Boolean = value==epoch && retried.add(operation)
}
