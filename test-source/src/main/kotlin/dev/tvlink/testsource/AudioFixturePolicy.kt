package dev.tvlink.testsource
internal object AudioFixturePolicy {
    fun requested(explicit: Boolean, ownerAlive: Boolean, matchingDisplay: Boolean, privateDisplay: Boolean, sameSignature: Boolean) =
        explicit && ownerAlive && matchingDisplay && privateDisplay && sameSignature
}
