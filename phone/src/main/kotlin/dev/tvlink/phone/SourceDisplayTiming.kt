package dev.tvlink.phone

/** Fixed numeric wire format. No object dumps, names, arbitrary fields or display selectors. */
internal object SourceDisplayTiming {
    const val VERSION = 1L
    const val MEASURED = 1L
    const val ABSENT = 2L
    const val UNKNOWN = 3L
    val fields = listOf("displayId", "modeId", "defaultModeId", "nativeWidth", "nativeHeight",
        "refreshRateOverride", "renderFrameRate", "getRefreshRate", "appVsyncOffsetNanos",
        "presentationDeadlineNanos", "sourceUidRateOverride", "phoneUidRateOverride")
    private val rates = setOf(5, 6, 7, 10, 11)
    data class Value(val state: Long, val number: Number?)
    data class Snapshot(val status: Long, val ns: Long, val sourceUid: Long, val phoneUid: Long,
        val values: Map<String, Value>)

    fun read(info: Any?, ns: Long, sourceUid: Int, phoneUid: Int): LongArray {
        val out = LongArray(5 + fields.size * 2)
        out[0] = VERSION; out[1] = if (info == null) UNKNOWN else MEASURED
        out[2] = ns; out[3] = sourceUid.toLong(); out[4] = phoneUid.toLong()
        fun put(index: Int, read: () -> Number) {
            val offset = 5 + index * 2
            try {
                val number = read()
                if (index in rates) {
                    val rate = number.toFloat()
                    check(rate.isFinite() && rate >= 0f)
                    out[offset + 1] = rate.toRawBits().toLong()
                } else out[offset + 1] = number.toLong()
                out[offset] = MEASURED
            } catch (_: NoSuchFieldException) { out[offset] = ABSENT
            } catch (_: NoSuchMethodException) { out[offset] = ABSENT
            } catch (_: Exception) { out[offset] = UNKNOWN }
        }
        if (info == null) {
            fields.indices.forEach { out[5 + it * 2] = UNKNOWN }
            return out
        }
        fun field(name: String) = info.javaClass.getField(name).get(info) as Number
        for (index in listOf(0, 1, 2, 5, 6, 8, 9)) put(index) { field(fields[index]) }
        for (index in listOf(3, 4)) put(index) {
            val mode = checkNotNull(info.javaClass.getMethod("getMode").invoke(info))
            mode.javaClass.getMethod(if (index == 3) "getPhysicalWidth" else "getPhysicalHeight").invoke(mode) as Number
        }
        put(7) { info.javaClass.getMethod("getRefreshRate").invoke(info) as Number }
        // AOSP DisplayInfo has no such field. A vendor may expose it; copy only our two UIDs.
        for ((index, uid) in listOf(10 to sourceUid, 11 to phoneUid)) put(index) {
            val overrides = info.javaClass.getField("frameRateOverrides").get(info) as Array<*>
            val own = overrides.filterNotNull().firstOrNull {
                (it.javaClass.getField("uid").get(it) as Number).toInt() == uid
            } ?: error("Own UID override unknown")
            own.javaClass.getField("frameRateHz").get(own) as Number
        }
        return out
    }

    fun parse(wire: LongArray): Snapshot? {
        if (wire.size != 5 + fields.size * 2 || wire[0] != VERSION ||
            wire[1] !in setOf(MEASURED, UNKNOWN) || wire[2] < 0 || wire[3] < 0 || wire[4] < 0) return null
        val values = linkedMapOf<String, Value>()
        for (i in fields.indices) {
            val state = wire[5 + i * 2]; val raw = wire[6 + i * 2]
            if (state !in setOf(MEASURED, ABSENT, UNKNOWN) || (state != MEASURED && raw != 0L)) return null
            val number: Number? = if (state != MEASURED) null else if (i in rates) {
                if (raw != raw.toInt().toLong()) return null
                Float.fromBits(raw.toInt()).also { if (!it.isFinite() || it < 0f) return null }
            } else raw
            values[fields[i]] = Value(state, number)
        }
        if (wire[1] == UNKNOWN && values.values.any { it.state == MEASURED }) return null
        return Snapshot(wire[1], wire[2], wire[3], wire[4], values)
    }
}
