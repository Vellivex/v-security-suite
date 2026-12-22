package com.vellivex.messenger

import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** A time window follows local wall time. Its selected days refer to the start of the window. */
internal data class QuietHours(
    val start: Int = 22 * 60,
    val end: Int = 7 * 60,
    val days: Int = DAILY,
    val allowCalls: Boolean = false,
) {
    init { require(start in 0..1439 && end in 0..1439 && days in 1..DAILY) }

    fun active(now: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        val local = Instant.ofEpochMilli(now).atZone(zone)
        val minute = 60 * local.hour + local.minute
        val offset = when {
            start == end -> return false
            start < end -> if (minute in start until end) 0 else return false
            minute >= start -> 0
            minute < end -> 1
            else -> return false
        }
        return days and (1 shl (local.dayOfWeek.minus(offset.toLong()).value - 1)) != 0
    }

    fun encode(): String {
        require(start != end)
        return "1/$start/$end/$days/$allowCalls"
    }

    val dayLabel: String get() = when (days) {
        DAILY -> "Every day"
        WEEKDAYS -> "Weekdays"
        WEEKEND -> "Weekends"
        else -> dayNames.filterIndexed { i, _ -> days and (1 shl i) != 0 }.joinToString(" ")
    }

    companion object {
        const val DAILY = 127
        const val WEEKDAYS = 31
        const val WEEKEND = 96
        val dayNames = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        fun time(value: Int): String = String.format(Locale.ROOT, "%02d:%02d", value / 60, value % 60)
        fun decode(raw: String): QuietHours {
            require(raw.length <= 32)
            val fields = raw.split('/')
            require(fields.size == 5 && fields.first() == "1")
            return QuietHours(fields[1].toInt(), fields[2].toInt(), fields[3].toInt(),
                fields[4].toBooleanStrict()).also { require(it.encode() == raw) }
        }
    }
}
