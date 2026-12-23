package io.github.wilderns.sleepsync.shared

/**
 * Window arithmetic for the sleep schedule — no Android API, therefore unit-tested.
 *
 * Time is expressed as minutes from midnight in local time. A 21:00–08:00 window crosses midnight,
 * so "inside" means either late evening or early morning.
 */
object ScheduleWindow {

    fun normalize(minuteOfDay: Int): Int = ((minuteOfDay % MINUTES_PER_DAY) + MINUTES_PER_DAY) % MINUTES_PER_DAY

    /**
     * Whether [minuteOfDay] falls inside the window [[startMinuteOfDay], [endMinuteOfDay]).
     *
     * Start is inclusive, end is exclusive (at 08:00 sleep is already over).
     * If start and end are equal the window is treated as the whole day.
     */
    fun isWithin(startMinuteOfDay: Int, endMinuteOfDay: Int, minuteOfDay: Int): Boolean {
        val start = normalize(startMinuteOfDay)
        val end = normalize(endMinuteOfDay)
        val now = normalize(minuteOfDay)
        if (start == end) return true
        return if (start < end) {
            now >= start && now < end
        } else {
            now >= start || now < end
        }
    }

    fun isWithin(schedule: SleepSchedule, minuteOfDay: Int): Boolean =
        isWithin(schedule.startMinuteOfDay, schedule.endMinuteOfDay, minuteOfDay)

    /** Minutes from [nowMinuteOfDay] until the next occurrence of [targetMinuteOfDay] (0..1439). */
    fun minutesUntil(nowMinuteOfDay: Int, targetMinuteOfDay: Int): Int {
        val delta = normalize(targetMinuteOfDay) - normalize(nowMinuteOfDay)
        return if (delta < 0) delta + MINUTES_PER_DAY else delta
    }

    /** Minutes until the next window starts; 0 if it is already active. */
    fun minutesUntilWindowStart(schedule: SleepSchedule, nowMinuteOfDay: Int): Int =
        if (isWithin(schedule, nowMinuteOfDay)) 0
        else minutesUntil(nowMinuteOfDay, schedule.startMinuteOfDay)

    fun isWithinWindow(schedule: SleepSchedule, nowMinuteOfDay: Int): Boolean =
        isWithin(schedule, nowMinuteOfDay)

    /** Minutes until the current window ends; a whole-day window ends after 24 h, not at its own start. */
    fun minutesUntilWindowEnd(schedule: SleepSchedule, nowMinuteOfDay: Int): Int =
        if (!isWithin(schedule, nowMinuteOfDay)) 0
        else if (normalize(schedule.startMinuteOfDay) == normalize(schedule.endMinuteOfDay)) MINUTES_PER_DAY
        else minutesUntil(nowMinuteOfDay, schedule.endMinuteOfDay)

    /** Minutes elapsed since the current tracking window started; 0 when it is not active. */
    fun minutesSinceWindowStart(schedule: SleepSchedule, nowMinuteOfDay: Int): Int =
        if (!isWithin(schedule, nowMinuteOfDay)) 0
        else normalize(nowMinuteOfDay - schedule.startMinuteOfDay)

    /** Whether [minuteOfDay] is inside the separate silent-mode window. */
    fun isWithinSilent(schedule: SleepSchedule, minuteOfDay: Int): Boolean =
        isWithin(schedule.silentStartMinuteOfDay, schedule.silentEndMinuteOfDay, minuteOfDay)

    /** Minutes until the silent window starts; 0 if it is already active. */
    fun minutesUntilSilentStart(schedule: SleepSchedule, nowMinuteOfDay: Int): Int =
        if (isWithinSilent(schedule, nowMinuteOfDay)) 0
        else minutesUntil(nowMinuteOfDay, schedule.silentStartMinuteOfDay)

    /** Minutes until the silent window ends; a whole-day window ends after 24 h. */
    fun minutesUntilSilentEnd(schedule: SleepSchedule, nowMinuteOfDay: Int): Int =
        if (!isWithinSilent(schedule, nowMinuteOfDay)) 0
        else if (normalize(schedule.silentStartMinuteOfDay) == normalize(schedule.silentEndMinuteOfDay)) {
            MINUTES_PER_DAY
        } else {
            minutesUntil(nowMinuteOfDay, schedule.silentEndMinuteOfDay)
        }
}
