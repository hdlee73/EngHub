package com.hdlee73.englishstudy.study

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class DailyStudyTest {
    @Test fun checkedOnlyWhenAnyAreaReachesTenMinutes() {
        assertFalse(StudyDay("d", 599, 599, 599).checked)
        assertTrue(StudyDay("d", 0, 600, 0).checked)
    }

    @Test fun codecRoundTrips() {
        val d = StudyDay("2026-12-22", 5, 600, 7)
        assertEquals(d, DailyStudyCodec.decode("2026-12-22", DailyStudyCodec.encode(d)))
        assertEquals(StudyDay("x"), DailyStudyCodec.decode("x", "bad"))
    }

    @Test fun streakCountsBackFromTodayOrYesterday() {
        val today = LocalDate.of(2026, 12, 22)
        assertEquals(3, DailyStudyCodec.streak(setOf("2026-12-22", "2026-12-21", "2026-12-20", "2026-12-18"), today))
        assertEquals(2, DailyStudyCodec.streak(setOf("2026-12-21", "2026-12-20"), today))
        assertEquals(0, DailyStudyCodec.streak(setOf("2026-12-19"), today))
    }
}
