package dev.tvlink.receiver
internal object PairEntryPolicy {
    fun localReplay(debug: Boolean, explicit: Boolean, present: Boolean, recreated: Boolean, token: String?) =
        debug && explicit && present && !recreated && token?.matches(Regex("[0-9a-f]{32}")) == true
}
