package dev.datapagan.heatmap

import org.junit.Assert.assertEquals
import org.junit.Test

class FloorNameTest {
    @Test
    fun suggestsTheFirstUnusedNumber() {
        fun named(vararg names: String) = names.map { Floor("Home", it) }.freeFloorName("Home")
        assertEquals("Floor 1", named())
        assertEquals("Floor 1", named("Floor 2")) // after deleting Floor 1
        assertEquals("Floor 3", named("Floor 1", "Attic", "Floor 2"))
        assertEquals("Floor 1", listOf(Floor("Office", "Floor 1")).freeFloorName("Home"))
    }
}
