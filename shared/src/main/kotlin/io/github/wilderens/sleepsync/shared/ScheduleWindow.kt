package io.github.wilderens.sleepsync.shared

/**
 * Чиста математика вікна сну — без Android API, тому покрита unit-тестами.
 *
 * Час задається хвилинами від півночі в локальному часі. Вікно 21:00–08:00 переходить
 * через північ, тобто "всередині" — це або пізно ввечері, або рано вранці.
 */
object ScheduleWindow {

    fun normalize(minuteOfDay: Int): Int = ((minuteOfDay % MINUTES_PER_DAY) + MINUTES_PER_DAY) % MINUTES_PER_DAY

    /**
     * Чи момент [minuteOfDay] лежить усередині вікна [startMinuteOfDay, endMinuteOfDay).
     *
     * Початок включно, кінець — ні (о 08:00 сон уже завершений).
     * Якщо початок і кінець збігаються, вікно вважається повною добою.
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

    /** Скільки хвилин від [nowMinuteOfDay] до наступного настання [targetMinuteOfDay] (0..1439). */
    fun minutesUntil(nowMinuteOfDay: Int, targetMinuteOfDay: Int): Int {
        val delta = normalize(targetMinuteOfDay) - normalize(nowMinuteOfDay)
        return if (delta < 0) delta + MINUTES_PER_DAY else delta
    }

    /** Скільки хвилин до початку наступного вікна; 0, якщо воно вже активне. */
    fun minutesUntilWindowStart(schedule: SleepSchedule, nowMinuteOfDay: Int): Int =
        if (isWithin(schedule, nowMinuteOfDay)) 0
        else minutesUntil(nowMinuteOfDay, schedule.startMinuteOfDay)

    /** Скільки хвилин до завершення поточного вікна (0, якщо вікно не активне). */
    fun minutesUntilWindowEnd(schedule: SleepSchedule, nowMinuteOfDay: Int): Int =
        if (!isWithin(schedule, nowMinuteOfDay)) 0
        else minutesUntil(nowMinuteOfDay, schedule.endMinuteOfDay)
}
