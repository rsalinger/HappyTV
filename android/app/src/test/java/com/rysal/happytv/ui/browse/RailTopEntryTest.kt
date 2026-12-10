package com.rysal.happytv.ui.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #293: Down from the title bar enters the rail at its first row, scrolled to the top. */
class RailTopEntryTest {
    private fun row(key: String, selected: Boolean = false) =
        RailEntry.Row(key = key, label = key, count = 1, icon = null, selected = selected)

    @Test
    fun catalogRail_topEntryIsFirstRow_evenWhenAnotherRowIsSelected() {
        val entries = listOf(RailEntry.Header("Pinned"), row("fav"), RailEntry.Divider, row("drama", selected = true), row("comedy"))
        assertEquals("drama", railEntryKeyOf(entries))
        assertEquals("fav", railTopEntryKey(entries))
    }

    @Test
    fun catalogRail_topEntryIsNullWithoutRows() {
        assertNull(railTopEntryKey(listOf(RailEntry.Header("x"), RailEntry.Divider)))
        assertNull(railTopEntryKey(emptyList<RailEntry>()))
    }

    @Test
    fun liveRail_topEntryIsFirstRow_whileSelectedEntryIsLower() {
        val items = listOf(
            LiveCategoryItem.Header("Pinned"),
            LiveCategoryItem.AllChannels(id = "first", label = "First", count = 5, selected = false),
            LiveCategoryItem.AllChannels(id = "second", label = "Second", count = 5, selected = true),
        )
        assertEquals("second", railEntryKey(items))
        assertEquals("first", railTopEntryKey(items))
    }

    @Test
    fun scrollIndex_fromTopIsZero_otherwiseTheRowIndex() {
        assertEquals(0, railEntryScrollIndex(rowIndex = 14, fromTop = true))
        assertEquals(14, railEntryScrollIndex(rowIndex = 14, fromTop = false))
        assertEquals(0, railEntryScrollIndex(rowIndex = -1, fromTop = false))
    }
}
