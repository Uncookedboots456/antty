package dev.antty.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class SnowViewTest {
    @Test fun season() {
        val days = generateSequence(LocalDate.of(2026, 1, 1)) { it.plusDays(1) }.take(365).filter(SnowView::inSeason).toList()
        // 1 月 1、2 日和 12 月 18～31 日
        assertEquals(2 + 14, days.size)
        assertEquals(listOf(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2), LocalDate.of(2026, 12, 18)), days.take(3))
    }
}
