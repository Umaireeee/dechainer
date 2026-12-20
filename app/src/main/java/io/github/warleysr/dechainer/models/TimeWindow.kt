package io.github.warleysr.dechainer.models

data class TimeWindow(val startMinute: Int, val endMinute: Int) {
    /** Handles windows that span midnight (e.g. start=22:00, end=02:00). */
    fun contains(minuteOfDay: Int): Boolean =
        if (startMinute <= endMinute) minuteOfDay in startMinute until endMinute
        else minuteOfDay >= startMinute || minuteOfDay < endMinute

    /** Minutes remaining until this window closes, assuming [minuteOfDay] is inside it. */
    fun minutesUntilEnd(minuteOfDay: Int): Int =
        if (endMinute > minuteOfDay) endMinute - minuteOfDay else (1440 - minuteOfDay) + endMinute

    /** Minutes until this window next opens or closes (always in 1..1440). */
    fun nextBoundaryDelayMinutes(minuteOfDay: Int): Int =
        listOf(startMinute, endMinute).minOf { boundary ->
            val diff = boundary - minuteOfDay
            if (diff > 0) diff else diff + 1440
        }.coerceIn(1, 1440)

    fun formatted(): String = "%02d:%02d - %02d:%02d".format(
        startMinute / 60, startMinute % 60, endMinute / 60, endMinute % 60
    )

    /** Splits into non-wrapping [start, end) segments (end may be 1440, i.e. midnight). */
    private fun segments(): List<Pair<Int, Int>> =
        if (startMinute <= endMinute) listOf(startMinute to endMinute)
        else listOf(startMinute to 1440, 0 to endMinute)

    companion object {
        /**
         * Sentinel for a configured intersection that allows no minute of the day. Unlike an empty
         * list (unrestricted), a non-empty list containing this window blocks all day.
         */
        val ALWAYS_BLOCKED = TimeWindow(0, 0)

        /**
         * The time actually allowed when two independent restrictions both apply (e.g. a group's
         * windows and an app's own windows) — the overlap of both, not a replacement of either.
         * An empty list means "no restriction", so it acts as the identity for intersection.
         * When both inputs are configured but do not overlap, the result is [ALWAYS_BLOCKED].
         */
        fun intersect(a: List<TimeWindow>, b: List<TimeWindow>): List<TimeWindow> {
            if (a.isEmpty()) return b
            if (b.isEmpty()) return a

            val segmentsA = a.flatMap { it.segments() }
            val segmentsB = b.flatMap { it.segments() }
            val result = mutableListOf<TimeWindow>()

            for ((startA, endA) in segmentsA) {
                for ((startB, endB) in segmentsB) {
                    val start = maxOf(startA, startB)
                    val end = minOf(endA, endB)
                    if (start < end) result.add(TimeWindow(start, end))
                }
            }

            return if (result.isEmpty()) listOf(ALWAYS_BLOCKED) else result
        }
    }
}
