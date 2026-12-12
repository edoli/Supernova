package com.supernova.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PopupRowsTest {
    @Test
    fun existingHomePreferencesKeepTheIconSizeRow() {
        val iconSize = setOf(PopupExtraRow.ICON_SIZE)
        assertEquals(iconSize, PopupRows.decodeHome(""))
        assertEquals(iconSize, PopupRows.decodeHome("NONE"))
        assertEquals(iconSize + PopupExtraRow.PLAY_STORE, PopupRows.decodeHome("PLAY_STORE"))
    }

    @Test
    fun theHomeCheckboxRoundTripsWithOrWithoutOtherRows() {
        val store = setOf(PopupExtraRow.PLAY_STORE)
        val iconSize = setOf(PopupExtraRow.ICON_SIZE)
        for (selected in listOf(emptySet(), store, iconSize, store + iconSize)) {
            assertEquals(selected, PopupRows.decodeHome(PopupRows.encodeHome(selected)))
        }
    }
}
