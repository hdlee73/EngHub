package com.hdlee73.englishstudy.study

import android.content.Context
import java.time.LocalDate

/** The three kinds of practice that count toward the daily check. */
enum class StudyArea(val label: String) { SPEAKING("스피킹"), LISTENING("리스닝"), READING("리딩") }

/** Seconds studied in each area on one day. */
data class StudyDay(val date: String, val speaking: Long = 0, val listening: Long = 0, val reading: Long = 0) {
    fun seconds(area: StudyArea): Long = when (area) {
        StudyArea.SPEAKING -> speaking
        StudyArea.LISTENING -> listening
        StudyArea.READING -> reading
    }

    /** The day counts as studied when at least one area reached the goal. */
    val checked: Boolean get() = StudyArea.values().any { seconds(it) >= DailyStudy.GOAL_SECONDS }
    val best: Long get() = StudyArea.values().maxOf { seconds(it) }
}

/** Pure encoding / streak logic, kept apart from Android so it can be unit-tested. */
object DailyStudyCodec {
    fun encode(d: StudyDay): String = "${d.speaking},${d.listening},${d.reading}"

    fun decode(date: String, value: String?): StudyDay {
        val p = value?.split(',')?.map { it.toLongOrNull() ?: 0L } ?: emptyList()
        return StudyDay(date, p.getOrElse(0) { 0 }, p.getOrElse(1) { 0 }, p.getOrElse(2) { 0 })
    }

    fun add(d: StudyDay, area: StudyArea, seconds: Long): StudyDay = when (area) {
        StudyArea.SPEAKING -> d.copy(speaking = d.speaking + seconds)
        StudyArea.LISTENING -> d.copy(listening = d.listening + seconds)
        StudyArea.READING -> d.copy(reading = d.reading + seconds)
    }

    /** Consecutive checked days ending today; if today is not checked yet, the run ending yesterday still counts. */
    fun streak(checked: Set<String>, today: LocalDate): Int {
        var day = if (today.toString() in checked) today else today.minusDays(1)
        var n = 0
        while (day.toString() in checked) { n++; day = day.minusDays(1) }
        return n
    }
}

/** Stores per-day practice time (any of speaking / listening / reading for 10 minutes checks the day). */
object DailyStudy {
    const val GOAL_SECONDS = 10 * 60L
    private const val PREFS = "daily_study"
    private val lock = Any()
    private var days: MutableMap<String, StudyDay>? = null
    private var dirty = 0

    private fun load(context: Context): MutableMap<String, StudyDay> = days ?: run {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val m = linkedMapOf<String, StudyDay>()
        prefs.all.forEach { (k, v) -> if (v is String) m[k] = DailyStudyCodec.decode(k, v) }
        days = m
        m
    }

    /** Adds [seconds] of practice to today. Cheap: writes to storage every few seconds. */
    fun add(context: Context, area: StudyArea, seconds: Long) {
        if (seconds <= 0) return
        synchronized(lock) {
            val m = load(context)
            val key = LocalDate.now().toString()
            m[key] = DailyStudyCodec.add(m[key] ?: StudyDay(key), area, seconds)
            if (++dirty >= 5) saveLocked(context)
        }
    }

    fun flush(context: Context) = synchronized(lock) { if (dirty > 0) saveLocked(context) }

    private fun saveLocked(context: Context) {
        dirty = 0
        val e = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        days?.forEach { (k, v) -> e.putString(k, DailyStudyCodec.encode(v)) }
        e.apply()
    }

    fun day(context: Context, date: LocalDate): StudyDay = synchronized(lock) { load(context)[date.toString()] ?: StudyDay(date.toString()) }

    fun streak(context: Context): Int = synchronized(lock) {
        DailyStudyCodec.streak(load(context).values.filter { it.checked }.map { it.date }.toSet(), LocalDate.now())
    }

    fun checkedDates(context: Context): Set<String> = synchronized(lock) { load(context).values.filter { it.checked }.map { it.date }.toSet() }

    fun totalChecked(context: Context): Int = checkedDates(context).size
}
